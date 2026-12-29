package com.tom.rv2ide.lifecycle

import android.content.Context
import android.os.Looper
import android.os.Process as AndroidProcess
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.activities.editor.ProjectHandlerActivity
import com.tom.rv2ide.artificial.chat.AgentEngineType
import com.tom.rv2ide.artificial.hermes.AcpAgentClient
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.handlers.LspHandler
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.api.ILanguageServerRegistry
import com.tom.rv2ide.lsp.clang.ClangLanguageServer
import com.tom.rv2ide.lsp.java.JavaLanguageServer
import com.tom.rv2ide.lsp.kotlin.KotlinLanguageServer
import com.tom.rv2ide.lsp.xml.XMLLanguageServer
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Coordinates strict on-demand lifecycle & idle sleep across:
 * 1. Exclusive build modes (Offline NDK vs Standard Gradle + daemon teardown)
 * 2. Per-language LSP registration & shutdown based on open editor tabs
 * 3. Inactive AI agent engine auto-hibernation (60s grace timer for OpenCode / Hermes)
 */
object ToolchainLifecycleManager {

  private val log = LoggerFactory.getLogger(ToolchainLifecycleManager::class.java)
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  private const val AGENT_IDLE_HIBERNATE_MS = 60_000L

  @Volatile private var activeEngine: AgentEngineType = AgentEngineType.CURSED
  private val activeTurnEngines = ConcurrentHashMap.newKeySet<AgentEngineType>()
  private val hibernationJobs = ConcurrentHashMap<AgentEngineType, Job>()
  private val lspCreateMutexes = ConcurrentHashMap<String, Mutex>()
  private val lspOperationJobs = ConcurrentHashMap<String, Job>()
  private val intelliSenseReconfigureJob = AtomicReference<Job?>(null)
  private val buildIsolationJob = AtomicReference<Job?>(null)

  fun isOfflineNdkMode(): Boolean = BuildPreferences.isOfflineNdkBuild

  fun cancelPendingLspOperations() {
    intelliSenseReconfigureJob.getAndSet(null)?.cancel()
    lspOperationJobs.values.forEach { it.cancel() }
    lspOperationJobs.clear()
  }

  fun serverIdForFile(file: File?): String? {
    if (file == null) return null
    return when (file.extension.lowercase(Locale.ROOT)) {
      "java" -> JavaLanguageServer.SERVER_ID
      "kt", "kts" -> KotlinLanguageServer.SERVER_ID
      "c", "cpp", "cc", "cxx", "h", "hpp", "hh", "mk" -> ClangLanguageServer.SERVER_ID
      "xml" -> XMLLanguageServer.SERVER_ID
      else -> null
    }
  }

  /**
   * Non-blocking LSP acquisition:
   * - Never runs LSP creation, client connection, or workspace indexing synchronously on Main.
   * - Dispatches server creation + client connection + workspace setup on [Dispatchers.IO] and
   *   invokes [onReady] on Main once ready (if still enabled and valid).
   */
  fun ensureLanguageServerForFileAsync(
      context: Context,
      file: File,
      skipHeavyAnalysis: Boolean = false,
      onReady: ((ILanguageServer) -> Unit)? = null,
  ): Job? {
    if (skipHeavyAnalysis || !EditorPreferences.enableIntelliSense) return null
    val serverId = serverIdForFile(file) ?: return null
    val appCtx = context.applicationContext ?: context
    val registry = ILanguageServerRegistry.getDefault()

    // Fast lock-free cache hit if server already registered
    val fastExisting = registry.getServer(serverId)
    if (fastExisting != null) {
      if (fastExisting.client == null) {
        val job =
            scope.launch {
              runCatching {
                LspHandler.getLastClient()?.let { client ->
                  if (fastExisting.client == null) {
                    fastExisting.connectClient(client)
                  }
                }
              }.onFailure { err ->
                log.warn("Lazy connectClient failed for {}: {}", serverId, err.message)
              }
            }
        lspOperationJobs.put(serverId, job)
      }
      onReady?.invoke(fastExisting)
      return null
    }

    val job =
        scope.launch {
          if (!file.isFile || !EditorPreferences.enableIntelliSense) return@launch
          val mutex = lspCreateMutexes.computeIfAbsent(serverId) { Mutex() }
          var newlyCreated = false
          val server =
              mutex.withLock {
                registry.getServer(serverId)
                    ?: runCatching {
                      kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        when (serverId) {
                          JavaLanguageServer.SERVER_ID -> JavaLanguageServer()
                          KotlinLanguageServer.SERVER_ID -> KotlinLanguageServer(appCtx)
                          ClangLanguageServer.SERVER_ID -> ClangLanguageServer(appCtx)
                          XMLLanguageServer.SERVER_ID -> XMLLanguageServer()
                          else -> null
                        }
                      }?.also { created ->
                        registry.register(created)
                        newlyCreated = true
                      }
                    }.onFailure { err ->
                      if (err is kotlinx.coroutines.CancellationException) throw err
                      log.warn("Failed to create/register LSP server {}: {}", serverId, err.message, err)
                    }.getOrNull()
              }

          if (server != null && EditorPreferences.enableIntelliSense) {
            LspHandler.getLastClient()?.let { client ->
              if (newlyCreated || server.client == null) {
                runCatching { server.connectClient(client) }
                    .onFailure { err ->
                      log.warn("Lazy connectClient failed for {}: {}", serverId, err.message)
                    }
              }
            }
            if (newlyCreated) {
              runCatching {
                val pm = IProjectManager.getInstance()
                val workspace = if (pm.isProjectOpened) pm.getWorkspace() else null
                if (workspace != null) {
                  server.setupWorkspace(workspace)
                }
              }.onFailure { err ->
                log.warn("Lazy setupWorkspace failed for {}: {}", serverId, err.message)
              }
            }
            if (onReady != null && EditorPreferences.enableIntelliSense) {
              kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                onReady.invoke(server)
              }
            }
          }
        }
    lspOperationJobs[serverId] = job
    return job
  }

  /**
   * Starts ONLY the language server matching [file] if not already running, without blocking Main.
   * Returns any already-registered instance immediately and triggers async startup/connect in IO.
   */
  fun ensureLanguageServerForFile(
      context: Context,
      file: File,
      skipHeavyAnalysis: Boolean = false,
  ): ILanguageServer? {
    if (skipHeavyAnalysis || !EditorPreferences.enableIntelliSense) return null
    val serverId = serverIdForFile(file) ?: return null
    val existing = ILanguageServerRegistry.getDefault().getServer(serverId)
    ensureLanguageServerForFileAsync(context, file, skipHeavyAnalysis = false, onReady = null)
    return existing
  }

  /**
   * Asynchronously reconciles LSP state when the user toggles IntelliSense without blocking
   * Settings navigation or Main Thread callbacks.
   */
  fun reconfigureIntelliSenseAsync(
      context: Context,
      enabled: Boolean,
      openFiles: List<File> = emptyList(),
  ) {
    val appCtx = context.applicationContext ?: context
    val nextJob =
        scope.launch {
          if (!enabled) {
            lspOperationJobs.values.forEach { it.cancel() }
            lspOperationJobs.clear()
            return@launch
          }
          openFiles.forEach { f ->
            if (!EditorPreferences.enableIntelliSense) return@launch
            ensureLanguageServerForFileAsync(appCtx, f, skipHeavyAnalysis = false, onReady = null)
          }
        }
    intelliSenseReconfigureJob.getAndSet(nextJob)?.cancel()
  }

  /**
   * Gracefully shuts down the LSP server matching [closedFile] when no remaining open tab uses it.
   */
  fun onFileTabClosed(closedFile: File, remainingOpenFiles: List<File>) {
    val closedServerId = serverIdForFile(closedFile) ?: return
    val stillNeeded = remainingOpenFiles.any { serverIdForFile(it) == closedServerId }
    if (!stillNeeded) {
      shutdownLanguageServer(closedServerId)
    }
  }

  fun onAllFileTabsClosed() {
    shutdownLanguageServer(JavaLanguageServer.SERVER_ID)
    shutdownLanguageServer(KotlinLanguageServer.SERVER_ID)
    shutdownLanguageServer(ClangLanguageServer.SERVER_ID)
    shutdownLanguageServer(XMLLanguageServer.SERVER_ID)
  }

  fun shutdownLanguageServer(serverId: String) {
    lspOperationJobs.remove(serverId)?.cancel()
    val job =
        scope.launch {
          val mutex = lspCreateMutexes.computeIfAbsent(serverId) { Mutex() }
          val removed: ILanguageServer? =
              mutex.withLock {
                val registry = ILanguageServerRegistry.getDefault()
                val srv = registry.getServer(serverId)
                if (srv != null) {
                  runCatching { registry.unregister(serverId) }
                }
                srv
              }
          if (removed != null) {
            runCatching {
              removed.shutdown()
              log.info("Shut down idle language server: {}", serverId)
            }.onFailure { err ->
              log.warn("Error shutting down language server {}: {}", serverId, err.message)
            }
          }
        }
    lspOperationJobs[serverId] = job
  }

  /**
   * Enforces exclusive Offline NDK vs Gradle lifecycle strictly on [Dispatchers.IO].
   */
  fun enforceBuildModeIsolation(context: Context, openFiles: List<File>? = null) {
    val appCtx = context.applicationContext ?: context
    val capturedFiles =
        openFiles
            ?: (context as? EditorHandlerActivity)?.editorViewModel?.getOpenedFiles()
            ?: emptyList()

    val job =
        scope.launch {
          if (BuildPreferences.isOfflineNdkBuild) {
            runCatching {
              (Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService)
                  ?.stopToolingServerForIdle()
            }
            stopGradleDaemonsIfAlive(appCtx)

            if (capturedFiles.none { serverIdForFile(it) == JavaLanguageServer.SERVER_ID }) {
              shutdownLanguageServer(JavaLanguageServer.SERVER_ID)
            }
            if (capturedFiles.none { serverIdForFile(it) == KotlinLanguageServer.SERVER_ID }) {
              shutdownLanguageServer(KotlinLanguageServer.SERVER_ID)
            }
          } else {
            if (capturedFiles.none { serverIdForFile(it) == ClangLanguageServer.SERVER_ID }) {
              shutdownLanguageServer(ClangLanguageServer.SERVER_ID)
            }
          }
        }
    buildIsolationJob.getAndSet(job)?.cancel()
  }

  fun onBuildModeChanged(context: Context) {
    enforceBuildModeIsolation(context)
    if (!BuildPreferences.isOfflineNdkBuild && context is ProjectHandlerActivity) {
      context.startServices()
    }
  }

  suspend fun applyBuildModeAndSync(
      context: Context,
      offlineNdk: Boolean,
      restartGradleServiceIfNeeded: Boolean = true,
  ) {
    val appCtx = context.applicationContext ?: context
    val targetMode =
        if (offlineNdk) BuildPreferences.BUILD_MODE_OFFLINE_NDK else BuildPreferences.BUILD_MODE_GRADLE
    val changed = BuildPreferences.buildMode != targetMode
    BuildPreferences.buildMode = targetMode
    if (offlineNdk) {
      runCatching {
        (Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService)
            ?.stopToolingServerForIdle()
      }
      kotlinx.coroutines.withContext(Dispatchers.IO) {
        stopGradleDaemonsIfAlive(appCtx)
      }
      shutdownLanguageServer(JavaLanguageServer.SERVER_ID)
      shutdownLanguageServer(KotlinLanguageServer.SERVER_ID)
    } else {
      shutdownLanguageServer(ClangLanguageServer.SERVER_ID)
      if ((changed || restartGradleServiceIfNeeded) && context is ProjectHandlerActivity) {
        kotlinx.coroutines.withContext(Dispatchers.Main) {
          if (!context.isFinishing && !context.isDestroyed) {
            context.startServices()
          }
        }
      }
    }
  }

  suspend fun stopGradleDaemonsAwait(context: Context) {
    if (activeTurnEngines.isNotEmpty()) return
    val appCtx = context.applicationContext ?: context
    kotlinx.coroutines.withContext(Dispatchers.IO) {
      runCatching {
        (Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService)
            ?.stopToolingServerForIdle()
      }
      stopGradleDaemonsIfAlive(appCtx)
    }
  }

  fun stopGradleDaemonsIfAlive(context: Context) {
    if (activeTurnEngines.isNotEmpty()) return
    val appCtx = context.applicationContext ?: context
    if (Looper.myLooper() == Looper.getMainLooper()) {
      scope.launch { stopGradleDaemonsIfAlive(appCtx) }
      return
    }
    if (!hasAliveGradleDaemonProcess(appCtx)) return
    try {
      val projectDir =
          runCatching { IProjectManager.getInstance().projectDir }.getOrNull()?.takeIf { it.isDirectory }
      val gradlew = projectDir?.let { File(it, "gradlew").takeIf { f -> f.isFile && f.canExecute() } }
      val gradleBin =
          gradlew?.absolutePath
              ?: findGradleExecutable()
              ?: return
      val cmd = listOf(gradleBin, "--stop", "--no-daemon")
      val pb = ProcessBuilder(cmd)
      if (projectDir != null) pb.directory(projectDir)
      pb.redirectErrorStream(true)
      val envs = pb.environment()
      runCatching { Environment.JAVA_HOME?.let { envs["JAVA_HOME"] = it.absolutePath } }
      val proc = pb.start()
      proc.waitFor(10, TimeUnit.SECONDS)
      if (proc.isAlive) proc.destroyForcibly()
      log.info("Executed `{} --stop` to hibernate idle Gradle daemon", cmd.first())
    } catch (e: Throwable) {
      log.warn("Failed to run gradle --stop: {}", e.message)
    }
  }

  private fun hasAliveGradleDaemonProcess(context: Context): Boolean {
    // Fast /proc scan (zero subprocess/JVM spawn if nothing is running)
    val myUid = AndroidProcess.myUid()
    runCatching {
      File("/proc").listFiles()?.forEach { dir ->
        if (!dir.isDirectory || !dir.name.all { it.isDigit() }) return@forEach
        val cmdlineFile = File(dir, "cmdline")
        val cmd = runCatching { cmdlineFile.readText().replace('\u0000', ' ') }.getOrNull().orEmpty()
        if (cmd.contains("GradleDaemon") || cmd.contains("org.gradle.launcher.daemon")) {
          return true
        }
      }
    }
    // Check standard Gradle daemon status directory fallback only if lock files exist
    val homeDir = runCatching { Environment.HOME }.getOrNull() ?: context.filesDir
    val daemonDir = File(homeDir, ".gradle/daemon")
    if (daemonDir.isDirectory) {
      val hasLocks =
          daemonDir.walkTopDown().maxDepth(3).any { it.isFile && it.name.endsWith(".lock") }
      if (hasLocks) return true
    }
    return false
  }

  private fun findGradleExecutable(): String? {
    val homeDir = runCatching { Environment.HOME }.getOrNull()
    val candidates =
        listOfNotNull(
            homeDir?.let { File(it, ".androidide/bin/gradle") },
            homeDir?.let { File(it, "gradle/bin/gradle") },
            runCatching { Environment.BIN_DIR?.let { File(it, "gradle") } }.getOrNull(),
        )
    return candidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
  }

  /**
   * Called whenever the user switches agent engine (OpenCode / Hermes / CURSED).
   * Cancels pending hibernation for [newEngine] and schedules a 60s idle teardown
   * for any other running engine daemon.
   */
  fun onAgentEngineSelected(context: Context, newEngine: AgentEngineType) {
    val appCtx = context.applicationContext ?: context
    activeEngine = newEngine
    hibernationJobs.remove(newEngine)?.cancel()

    scheduleIdleHibernationIfNeeded(appCtx, AgentEngineType.OPENCODE, newEngine)
    scheduleIdleHibernationIfNeeded(appCtx, AgentEngineType.HERMES, newEngine)
  }

  fun onAgentTurnStarted(engine: AgentEngineType) {
    activeTurnEngines.add(engine)
    hibernationJobs.remove(engine)?.cancel()
  }

  fun onAgentTurnFinished(context: Context, engine: AgentEngineType) {
    activeTurnEngines.remove(engine)
    if (activeEngine != engine) {
      val appCtx = context.applicationContext ?: context
      scheduleIdleHibernationIfNeeded(appCtx, engine, activeEngine)
    }
  }

  @JvmStatic
  fun hasActiveAgentTurn(): Boolean = activeTurnEngines.isNotEmpty()

  private fun scheduleIdleHibernationIfNeeded(
      appCtx: Context,
      candidate: AgentEngineType,
      current: AgentEngineType,
  ) {
    if (candidate == current || activeTurnEngines.isNotEmpty()) return
    val isRunning =
        when (candidate) {
          AgentEngineType.OPENCODE ->
              OpenCodeEngineManager.getInstance(appCtx).getRunningServerIfAlive() != null
          AgentEngineType.HERMES -> AcpAgentClient.isWarmDaemonAlive()
          AgentEngineType.CURSED -> false
        }
    if (!isRunning) return
    if (hibernationJobs[candidate]?.isActive == true) return

    val job =
        scope.launch {
          delay(AGENT_IDLE_HIBERNATE_MS)
          if (activeEngine == candidate || activeTurnEngines.contains(candidate)) {
            return@launch
          }
          when (candidate) {
            AgentEngineType.OPENCODE -> {
              if (OpenCodeEngineManager.getInstance(appCtx).getRunningServerIfAlive() != null) {
                log.info("Auto-hibernating idle OpenCode server after 60s")
                OpenCodeEngineManager.getInstance(appCtx).stopDaemon()
              }
            }
            AgentEngineType.HERMES -> {
              if (AcpAgentClient.isWarmDaemonAlive()) {
                log.info("Auto-hibernating idle Hermes PRoot daemon after 60s")
                AcpAgentClient.shutdownDaemon()
              }
            }
            AgentEngineType.CURSED -> Unit
          }
        }
    val prev = hibernationJobs.put(candidate, job)
    prev?.cancel()
  }
}
