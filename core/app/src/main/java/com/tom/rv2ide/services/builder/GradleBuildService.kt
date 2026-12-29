/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.tom.rv2ide.services.builder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.text.TextUtils
import androidx.core.app.NotificationManagerCompat
import com.blankj.utilcode.util.ResourceUtils
import com.blankj.utilcode.util.ZipUtils
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.R.*
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.ToolsManager
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.preferences.internal.DevOpsPreferences
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.services.ToolingServerNotStartedException
import com.tom.rv2ide.services.builder.ToolingServerRunner.OnServerStartListener
import com.tom.rv2ide.tasks.ifCancelledOrInterrupted
import com.tom.rv2ide.tasks.runOnUiThread
import com.tom.rv2ide.tooling.api.ForwardingToolingApiClient
import com.tom.rv2ide.tooling.api.IProject
import com.tom.rv2ide.tooling.api.IToolingApiClient
import com.tom.rv2ide.tooling.api.IToolingApiServer
import com.tom.rv2ide.tooling.api.LogSenderConfig.PROPERTY_LOGSENDER_ENABLED
import com.tom.rv2ide.tooling.api.messages.InitializeProjectParams
import com.tom.rv2ide.tooling.api.messages.LogMessageParams
import com.tom.rv2ide.tooling.api.messages.TaskExecutionMessage
import com.tom.rv2ide.tooling.api.messages.result.BuildCancellationRequestResult
import com.tom.rv2ide.tooling.api.messages.result.BuildInfo
import com.tom.rv2ide.tooling.api.messages.result.BuildResult
import com.tom.rv2ide.tooling.api.messages.result.GradleWrapperCheckResult
import com.tom.rv2ide.tooling.api.messages.result.InitializeResult
import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult
import com.tom.rv2ide.tooling.api.models.ToolingServerMetadata
import com.tom.rv2ide.tooling.events.ProgressEvent
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Objects
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * A foreground service that handles interaction with the Gradle Tooling API.
 *
 * @author Akash Yadav
 */
class GradleBuildService :
    Service(), BuildService, IToolingApiClient, ToolingServerRunner.Observer {

  private var mBinder: GradleServiceBinder? = null
  private var isToolingServerStarted = false
  @Volatile
  private var isBuildInProgressFlag = false
  override var isBuildInProgress: Boolean
    get() = isBuildInProgressFlag
    set(value) {
      val prev = isBuildInProgressFlag
      isBuildInProgressFlag = value
      if (prev != value) {
        buildStateListeners.forEach { listener -> runCatching { listener(value) } }
      }
    }

  private val buildLifecycleLock = Any()
  private val buildRunSeq = java.util.concurrent.atomic.AtomicLong(0L)
  @Volatile private var activeBuildRunToken: Long = 0L
  @Volatile private var activeBuildFuture: CompletableFuture<*>? = null
  private val buildStateListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

  fun addBuildStateListener(listener: (Boolean) -> Unit) {
    if (!buildStateListeners.contains(listener)) {
      buildStateListeners.add(listener)
    }
  }

  fun removeBuildStateListener(listener: (Boolean) -> Unit) {
    buildStateListeners.remove(listener)
  }

  fun hasUiEventListener(): Boolean = eventListener != null

  fun cancelAndWaitForIdle(timeoutMs: Long = 5_000L): Boolean {
    if (!isBuildInProgress && activeBuildFuture == null) return true
    try {
      activeBuildFuture?.cancel(true)
    } catch (_: Throwable) {}
    try {
      cancelCurrentBuild()
    } catch (_: Throwable) {}
    val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(500L)
    while (isBuildInProgress && System.currentTimeMillis() < deadline) {
      try {
        Thread.sleep(50L)
      } catch (_: InterruptedException) {
        break
      }
    }
    if (isBuildInProgress) {
      synchronized(buildLifecycleLock) {
        log.warn("Force-clearing stale isBuildInProgress lock after {}ms cancel wait", timeoutMs)
        activeBuildRunToken = 0L
        activeBuildFuture = null
        isBuildInProgress = false
      }
      return false
    }
    return true
  }

  /**
   * We do not provide direct access to GradleBuildService instance to the Tooling API launcher as
   * it may cause memory leaks. Instead, we create another client object which forwards all calls to
   * us. So, when the service is destroyed, we release the reference to the service from this
   * client.
   */
  private var _toolingApiClient: ForwardingToolingApiClient? = null
  private var toolingServerRunner: ToolingServerRunner? = null
  @Volatile private var runningToolingJavaHome: File? = null
  private var outputReaderJob: Job? = null
  private var notificationManager: NotificationManager? = null
  private var server: IToolingApiServer? = null
  private var eventListener: EventListener? = null
  private var isReleaseVariant = false
  private val supplementalLogListeners = java.util.concurrent.CopyOnWriteArrayList<(String) -> Unit>()
  private val recentBuildLogLines = ArrayDeque<String>(240)
  private val recentServerErrLines = ArrayDeque<String>(120)
  private val fullOperationLog = StringBuilder()
  private val MAX_FULL_LOG_CHARS = 512_000
  @Volatile private var activeOpProjectDir: File? = null
  @Volatile private var activeOpIsInit: Boolean = false
  @Volatile private var activeOpTasks: List<String> = emptyList()

  fun addSupplementalLogListener(listener: (String) -> Unit) {
    supplementalLogListeners.add(listener)
  }

  fun removeSupplementalLogListener(listener: (String) -> Unit) {
    supplementalLogListeners.remove(listener)
  }

  fun clearRecentLogBuffers() {
    synchronized(recentBuildLogLines) { recentBuildLogLines.clear() }
    synchronized(recentServerErrLines) { recentServerErrLines.clear() }
    synchronized(fullOperationLog) { fullOperationLog.setLength(0) }
  }

  private fun appendToFullOperationLog(line: String) {
    synchronized(fullOperationLog) {
      if (fullOperationLog.length > MAX_FULL_LOG_CHARS) {
        val drop = fullOperationLog.length - (MAX_FULL_LOG_CHARS * 3 / 4)
        if (drop > 0) fullOperationLog.delete(0, drop)
      }
      fullOperationLog.append(line).append('\n')
    }
  }

  fun getRecentFullOutputAndStderr(): String {
    val full = synchronized(fullOperationLog) { fullOperationLog.toString() }
    val err = synchronized(recentServerErrLines) { recentServerErrLines.toList() }
    return buildString {
      if (full.isNotBlank()) append(full.trimEnd())
      val missingErr = err.filter { it.isNotBlank() && !full.contains(it) }
      if (missingErr.isNotEmpty()) {
        if (isNotEmpty()) appendLine().appendLine()
        appendLine("=== Tooling Server stderr ===")
        missingErr.forEach { appendLine(it) }
      }
    }.trim()
  }

  fun getRecentCombinedErrorTail(maxLines: Int = 120): String {
    val out = synchronized(recentBuildLogLines) { recentBuildLogLines.toList() }
    val err = synchronized(recentServerErrLines) { recentServerErrLines.toList() }
    return (out + err).takeLast(maxLines).joinToString("\n")
  }

  private val buildServiceScope =
      CoroutineScope(Dispatchers.Default + CoroutineName("GradleBuildService"))

  private val isGradleWrapperAvailable: Boolean
    get() {
      val projectManager = ProjectManagerImpl.getInstance()
      val projectDir = projectManager.projectDirPath
      if (TextUtils.isEmpty(projectDir)) {
        return false
      }

      val projectRoot = Objects.requireNonNull(projectManager.projectDir)
      if (!projectRoot.exists()) {
        return false
      }

      val gradlew = File(projectRoot, "gradlew")
      val gradleWrapperJar = File(projectRoot, "gradle/wrapper/gradle-wrapper.jar")
      val gradleWrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
      return gradlew.exists() && gradleWrapperJar.exists() && gradleWrapperProps.exists()
    }

  companion object {

    private val log = LoggerFactory.getLogger(GradleBuildService::class.java)
    private val NOTIFICATION_ID = R.string.app_name
    private val SERVER_System_err = LoggerFactory.getLogger("ToolingApiErrorStream")
  }

  override fun onCreate() {
    notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    showNotification(getString(R.string.build_status_idle), false)
    Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, this)
  }

  override fun isToolingServerStarted(): Boolean {
    return isToolingServerStarted && server != null
  }

  private fun showNotification(
      message: String,
      @Suppress("SameParameterValue") isProgress: Boolean,
  ) {
    log.info("Showing notification to user...")
    createNotificationChannels()
    startForeground(NOTIFICATION_ID, buildNotification(message, isProgress))
  }

  private fun createNotificationChannels() {
    val buildNotificationChannel =
        NotificationChannel(
            BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE,
            getString(string.title_gradle_service_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
    NotificationManagerCompat.from(this).createNotificationChannel(buildNotificationChannel)
  }

  private fun buildNotification(message: String, isProgress: Boolean): Notification {
    val ticker = getString(R.string.title_gradle_service_notification_ticker)
    val title = getString(R.string.title_gradle_service_notification)
    val launch = packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
    val intent = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT)
    val builder =
        Notification.Builder(this, BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_notification)
            .setTicker(ticker)
            .setWhen(System.currentTimeMillis())
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(intent)

    // Checking whether to add a ProgressBar to the notification
    if (isProgress) {
      // Add ProgressBar to Notification
      builder.setProgress(100, 0, true)
    }
    return builder.build()
  }

  override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
    // No point in restarting the service if it really gets killed.
    return START_NOT_STICKY
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    log.info("Application task removed from recents. Cancelling any active builds...")
    try {
      if (isBuildInProgress) {
        cancelCurrentBuild()
      }
      com.tom.rv2ide.builder.SharedBuildOrchestrator.cancelCurrentBuild()
    } catch (_: Throwable) {}
    stopSelf()
  }

  override fun onDestroy() {
    mBinder?.release()
    mBinder = null

    log.info("Service is being destroyed. Dismissing the shown notification...")
    notificationManager!!.cancel(NOTIFICATION_ID)

    val lookup = Lookup.getDefault()
    lookup.unregister(BuildService.KEY_BUILD_SERVICE)
    lookup.unregister(BuildService.KEY_PROJECT_PROXY)

    server?.also { server ->
      try {
        log.info("Shutting down Tooling API server...")
        // send the shutdown request but do not wait for the server to respond
        // the service should not block the onDestroy call in order to avoid timeouts
        // the tooling server must release resources and exit automatically
        server.shutdown().get(1, TimeUnit.SECONDS)
      } catch (e: Throwable) {
        log.error("Failed to shutdown Tooling API server", e)
      }
    }

    log.debug("Cancelling tooling server runner...")
    toolingServerRunner?.release()
    toolingServerRunner = null

    _toolingApiClient?.client = null
    _toolingApiClient = null

    log.debug("Cancelling tooling server output reader job...")
    outputReaderJob?.cancel()
    outputReaderJob = null

    isToolingServerStarted = false
  }

  override fun onBind(intent: Intent): IBinder? {
    if (mBinder == null) {
      mBinder = GradleServiceBinder(this)
    }
    return mBinder
  }

  /** Creates a Gradle init script that injects the logger plugin into user projects. */
  private fun createLoggerInitScript(): File {
    val repoDir = ensureLoggerMavenRepo()
    val repoPath = repoDir.absolutePath.replace("\\", "/").replace("'", "\\'")
    val initScript = File(Environment.TMP_DIR, "ide-logger-init.gradle")
    initScript.writeText(
        """
          def repoUri = new File('$repoPath').toURI()
          gradle.ext.set('ideFailOnProjectRepos', false)

          gradle.settingsEvaluated { settings ->
              try {
                  def drm = settings.dependencyResolutionManagement
                  if (drm != null) {
                      try {
                          drm.repositories {
                              maven {
                                  name = 'IdeLocalLogger'
                                  url = repoUri
                              }
                          }
                      } catch (Throwable ignored) {}

                      try {
                          def mode = null
                          if (drm.repositoriesMode instanceof org.gradle.api.provider.Provider) {
                              mode = drm.repositoriesMode.getOrNull()
                          } else {
                              mode = drm.repositoriesMode
                          }
                          if (mode != null && mode.toString().contains('FAIL_ON_PROJECT_REPOS')) {
                              gradle.ext.set('ideFailOnProjectRepos', true)
                          }
                      } catch (Throwable ignored) {}
                  }
              } catch (Throwable ignored) {}
          }

          gradle.allprojects { project ->
              def failOnProjectRepos = false
              try {
                  if (gradle.ext.has('ideFailOnProjectRepos')) {
                      failOnProjectRepos = (gradle.ext.get('ideFailOnProjectRepos') == true)
                  }
              } catch (Throwable ignored) {}

              if (!failOnProjectRepos) {
                  try {
                      project.repositories {
                          maven {
                              name = 'IdeLocalLogger'
                              url = repoUri
                          }
                      }
                  } catch (Throwable ignored) {}
              }

              project.afterEvaluate {
                  if (project.plugins.hasPlugin('com.android.application') || 
                      project.plugins.hasPlugin('com.android.library')) {
                      
                      try {
                          project.android {
                              compileOptions {
                                  coreLibraryDesugaringEnabled = true
                              }
                          }
                      } catch (Throwable ignored) {}
                      
                      try {
                          project.dependencies {
                              implementation 'com.tom.rv2ide:logger-runtime:1.0.0'
                              coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs:2.0.4'
                          }
                      } catch (Throwable ignored) {}
                  }
              }
          }
      """
            .trimIndent()
    )
    return initScript
  }

  /** Gets or creates the logger plugin directory. */
  private fun getLoggerPluginDir(): File {
    val dir = File(Environment.HOME, "plugins/logger")
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir
  }

  /** Extracts and returns the logger runtime AAR file. */
  private fun getLoggerRuntimeAar(): File {
    val aar = File(getLoggerPluginDir(), "logger-runtime.aar")
    if (!aar.exists()) {
      // First try extracting directly from assets root
      val extracted =
          try {
            ResourceUtils.copyFileFromAssets("logger-runtime.aar", aar.absolutePath)
          } catch (t: Throwable) {
            false
          }
      if (!extracted) {
        // Fallback to data/common asset location
        if (
            !ResourceUtils.copyFileFromAssets(
                ToolsManager.getCommonAsset("logger-runtime.aar"),
                aar.absolutePath,
            )
        ) {
          log.error("Failed to extract logger-runtime.aar from assets")
        }
      }
    }
    return aar
  }

  /** Ensures the local Maven repository for logger-runtime exists and returns its root directory. */
  private fun ensureLoggerMavenRepo(): File {
    val loggerDir = getLoggerPluginDir()
    val repoDir = File(loggerDir, "repo")
    val artifactDir = File(repoDir, "com/tom/rv2ide/logger-runtime/1.0.0")
    if (!artifactDir.exists()) {
      artifactDir.mkdirs()
    }

    val sourceAar = getLoggerRuntimeAar()
    val targetAar = File(artifactDir, "logger-runtime-1.0.0.aar")
    if (sourceAar.exists()) {
      if (!targetAar.exists() || targetAar.length() != sourceAar.length() || targetAar.lastModified() < sourceAar.lastModified()) {
        try {
          sourceAar.copyTo(targetAar, overwrite = true)
        } catch (e: Exception) {
          log.error("Failed to copy logger AAR to local Maven repo", e)
        }
      }
    }

    val pomFile = File(artifactDir, "logger-runtime-1.0.0.pom")
    if (!pomFile.exists()) {
      try {
        pomFile.writeText(
            """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.tom.rv2ide</groupId>
  <artifactId>logger-runtime</artifactId>
  <version>1.0.0</version>
  <packaging>aar</packaging>
  <description>Android Code Studio Logger Runtime</description>
</project>
""".trimIndent()
        )
      } catch (e: Exception) {
        log.error("Failed to write logger POM to local Maven repo", e)
      }
    }

    return repoDir
  }

  /** Check if tasks include debug builds (not release-only). */
  private fun isDebugBuild(tasks: List<String>): Boolean {
    // Check if any task contains "Debug" or doesn't contain "Release"
    val hasDebugTask =
        tasks.any { task ->
          task.contains("Debug", ignoreCase = true) ||
              task.contains("assembleDebug", ignoreCase = true)
        }

    val hasOnlyRelease =
        tasks.all { task ->
          task.contains("Release", ignoreCase = true) ||
              task.contains("assembleRelease", ignoreCase = true)
        }

    // If it's explicitly debug, or not explicitly release-only, treat as debug
    return hasDebugTask || !hasOnlyRelease
  }

  /**
   * Inject logger by adding init script to Gradle arguments. This modifies the system property that
   * will be read by the Tooling API.
   */
  private fun injectLoggerForCurrentBuild() {
    val initScript = createLoggerInitScript()
    // Set property that will be picked up by Tooling API
    System.setProperty("ide.logger.init.script", initScript.absolutePath)
  }

  override fun onListenerStarted(
      server: IToolingApiServer,
      projectProxy: IProject,
      errorStream: InputStream,
  ) {
    startServerOutputReader(errorStream)
    this.server = server
    Lookup.getDefault().update(BuildService.KEY_PROJECT_PROXY, projectProxy)
    isToolingServerStarted = true
  }

  override fun onServerExited(exitCode: Int) {
    log.warn("Tooling API process terminated with exit code: {}", exitCode)
    stopForeground(STOP_FOREGROUND_REMOVE)
  }

  override fun getClient(): IToolingApiClient {
    if (_toolingApiClient == null) {
      _toolingApiClient = ForwardingToolingApiClient(this)
    }
    return _toolingApiClient!!
  }

  override fun logMessage(params: LogMessageParams) {
    val logger = LoggerFactory.getLogger(params.tag)
    when (params.level) {
      'D' -> logger.debug(params.message)
      'W' -> logger.warn(params.message)
      'E' -> logger.error(params.message)
      'I' -> logger.info(params.message)

      else -> logger.trace(params.message)
    }
    if (params.level == 'E' || params.level == 'W' || params.level == 'I') {
      val line = "[${params.tag}] ${params.message}"
      appendToFullOperationLog(line)
      if (params.level == 'E' || params.level == 'W') {
        synchronized(recentBuildLogLines) {
          if (recentBuildLogLines.size >= 240) recentBuildLogLines.removeFirst()
          recentBuildLogLines.addLast(line)
        }
        supplementalLogListeners.forEach { runCatching { it(line) } }
      }
    }
  }

  override fun logOutput(line: String) {
    appendToFullOperationLog(line)
    synchronized(recentBuildLogLines) {
      if (recentBuildLogLines.size >= 240) recentBuildLogLines.removeFirst()
      recentBuildLogLines.addLast(line)
    }
    supplementalLogListeners.forEach { runCatching { it(line) } }
    eventListener?.onOutput(line)
  }

  override fun prepareBuild(buildInfo: BuildInfo) {
    updateNotification(getString(R.string.build_status_in_progress), true)
    eventListener?.prepareBuild(buildInfo)
  }

  override fun onBuildSuccessful(result: BuildResult) {
    updateNotification(getString(R.string.build_status_sucess), false)
    persistActiveOperationLogAsync(isInit = activeOpIsInit, success = true, failureInfo = null)
    eventListener?.onBuildSuccessful(result.tasks)
  }

  override fun onBuildFailed(result: BuildResult) {
    updateNotification(getString(R.string.build_status_failed), false)
    persistActiveOperationLogAsync(isInit = activeOpIsInit, success = false, failureInfo = "Failed tasks: ${result.tasks}")
    eventListener?.onBuildFailed(result.tasks)
  }

  override fun onProgressEvent(event: ProgressEvent) {
    eventListener?.onProgressEvent(event)
  }

  override fun getBuildArguments(): CompletableFuture<List<String>> {
    val extraArgs = ArrayList<String>()
    
    if (DevOpsPreferences.logsenderEnabled) {
      injectLoggerForCurrentBuild()
      if (!isReleaseVariant) {
        val initScriptPath = System.getProperty("ide.logger.init.script")
        if (initScriptPath != null) {
          extraArgs.add("--init-script")
          extraArgs.add(initScriptPath)
          System.clearProperty("ide.logger.init.script")
        }
      }
    }

    // Override AAPT2 binary
    runCatching {
      Environment.ensureAapt2Executable()
      if (Environment.AAPT2 == null || !Environment.AAPT2.exists() || Environment.AAPT2.length() == 0L) {
        com.tom.rv2ide.managers.ToolsManager.extractAapt2()
      }
    }
    Environment.AAPT2?.let { aapt2 ->
      extraArgs.add("-Pandroid.aapt2FromMavenOverride=" + aapt2.absolutePath)
    }
    extraArgs.add("-Pandroid.sync.suppressAgpWarnings=UNSUPPORTED_PROJECT_OPTION_USE,EXTERNAL_NATIVE_BUILD_CONFIGURATION")
    extraArgs.add("-P${PROPERTY_LOGSENDER_ENABLED}=${DevOpsPreferences.logsenderEnabled}")

    try {
      val projectDir = ProjectManagerImpl.getInstance().projectDir
      val effectiveJdk =
          com.tom.rv2ide.toolchain.ProjectToolchainResolver.resolveEffectiveJdkHome(projectDir)
              ?: Environment.JAVA_HOME
      if (effectiveJdk != null && effectiveJdk.isDirectory && File(effectiveJdk, "bin/java").exists()) {
        extraArgs.add("-Dorg.gradle.java.home=${effectiveJdk.absolutePath}")
      }
    } catch (_: Throwable) {}

    if (BuildPreferences.isStacktraceEnabled) {
      extraArgs.add("--stacktrace")
    }
    if (BuildPreferences.isInfoEnabled) {
      extraArgs.add("--info")
    }
    if (BuildPreferences.isDebugEnabled) {
      extraArgs.add("--debug")
    }
    if (BuildPreferences.isScanEnabled) {
      extraArgs.add("--scan")
    }
    if (BuildPreferences.isWarningModeAllEnabled) {
      extraArgs.add("--warning-mode")
      extraArgs.add("all")
    }
    if (BuildPreferences.isBuildCacheEnabled) {
      extraArgs.add("--build-cache")
    }
    if (BuildPreferences.isOfflineEnabled) {
      extraArgs.add("--offline")
    }

    return CompletableFuture.completedFuture(extraArgs)
  }

  override fun checkGradleWrapperAvailability(): CompletableFuture<GradleWrapperCheckResult> {
    return if (isGradleWrapperAvailable)
        CompletableFuture.completedFuture(GradleWrapperCheckResult(true))
    else installWrapper()
  }

  internal fun setServerListener(listener: OnServerStartListener?) {
    if (toolingServerRunner != null) {
      toolingServerRunner!!.setListener(listener)
    }
  }

  private fun installWrapper(): CompletableFuture<GradleWrapperCheckResult> {
    eventListener?.also { eventListener ->
      eventListener.onOutput("-------------------- NOTE --------------------")
      eventListener.onOutput(getString(R.string.msg_installing_gradlew))
      eventListener.onOutput("----------------------------------------------")
    }
    return CompletableFuture.supplyAsync { doInstallWrapper() }
  }

  private fun doInstallWrapper(): GradleWrapperCheckResult {
    val extracted = File(Environment.TMP_DIR, "gradle-wrapper.zip")
    if (
        !ResourceUtils.copyFileFromAssets(
            ToolsManager.getCommonAsset("gradle-wrapper.zip"),
            extracted.absolutePath,
        )
    ) {
      log.error("Unable to extract gradle-plugin.zip from IDE resources.")
      return GradleWrapperCheckResult(false)
    }
    try {
      val projectDir = ProjectManagerImpl.getInstance().projectDir
      val files = ZipUtils.unzipFile(extracted, projectDir)
      if (files != null && files.isNotEmpty()) {
        return GradleWrapperCheckResult(true)
      }
    } catch (e: IOException) {
      log.error("An error occurred while extracting Gradle wrapper", e)
    }
    return GradleWrapperCheckResult(false)
  }

  private fun updateNotification(message: String, isProgress: Boolean) {
    runOnUiThread { doUpdateNotification(message, isProgress) }
  }

  private fun doUpdateNotification(message: String, isProgress: Boolean) {
    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(
        NOTIFICATION_ID,
        buildNotification(message, isProgress),
    )
  }

  override fun metadata(): CompletableFuture<ToolingServerMetadata> {
    checkServerStarted()
    return server!!.metadata()
  }

  private fun persistActiveOperationLogAsync(
      isInit: Boolean,
      success: Boolean,
      failureInfo: String?,
      explicitProjectDir: File? = activeOpProjectDir,
  ) {
    val projDir =
        explicitProjectDir
            ?: runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull()
            ?: return
    val raw = buildString {
      val captured = getRecentFullOutputAndStderr()
      if (captured.isNotBlank()) appendLine(captured)
      if (!failureInfo.isNullOrBlank()) {
        appendLine()
        appendLine(failureInfo)
      }
    }.trim()
    val meta =
        if (isInit) {
          "Operation: GRADLE_PROJECT_INIT | Status: ${if (success) "SUCCESS" else "FAILED"} | Project: ${projDir.name}"
        } else {
          "Mode: GRADLE | Tasks: ${activeOpTasks.joinToString(" ").ifBlank { "(none)" }} | Status: ${if (success) "SUCCESS" else "FAILED"}"
        }
    buildServiceScope.launch(Dispatchers.IO) {
      if (isInit) {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeInitLogAtomically(projDir, raw, meta)
      } else {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeBuildLogAtomically(projDir, raw, meta)
      }
    }
  }

  override fun initializeProject(
      params: InitializeProjectParams
  ): CompletableFuture<InitializeResult> {
    checkServerStarted()
    Objects.requireNonNull(params)
    val projDir = File(params.directory)
    activeOpProjectDir = projDir
    activeOpIsInit = true
    activeOpTasks = emptyList()
    clearRecentLogBuffers()
    runCatching {
      com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.runPreFlightHousekeeping(projDir)
    }
    return performBuildTasksLocked { server!!.initialize(params) }.whenComplete { result, err ->
      val isOk = err == null && result?.isSuccessful == true
      val failureDetail = buildString {
        if (result?.failure != null) appendLine("Failure enum: ${result.failure}")
        if (err != null) {
          appendLine("Exception: ${err.javaClass.name}: ${err.message}")
          appendLine(err.stackTraceToString())
        }
      }.trim().takeIf { it.isNotBlank() }
      persistActiveOperationLogAsync(
          isInit = true,
          success = isOk,
          failureInfo = failureDetail,
          explicitProjectDir = projDir,
      )
    }
  }

  override fun executeTasks(vararg tasks: String): CompletableFuture<TaskExecutionResult> {
    checkServerStarted()
    val projDir = runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull()
    activeOpProjectDir = projDir
    activeOpIsInit = false
    activeOpTasks = tasks.toList()
    clearRecentLogBuffers()
    runCatching {
      com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.runPreFlightHousekeeping(projDir)
    }
    val message = TaskExecutionMessage(listOf(*tasks))
    return performBuildTasksLocked { server!!.executeTasks(message) }.whenComplete { result, err ->
      val isOk = err == null && result?.isSuccessful == true
      val failureDetail = buildString {
        if (result?.failure != null) appendLine("Failure enum: ${result.failure}")
        if (err != null) {
          appendLine("Exception: ${err.javaClass.name}: ${err.message}")
          appendLine(err.stackTraceToString())
        }
      }.trim().takeIf { it.isNotBlank() }
      persistActiveOperationLogAsync(
          isInit = false,
          success = isOk,
          failureInfo = failureDetail,
          explicitProjectDir = projDir,
      )
    }
  }

  override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> {
    try {
      activeBuildFuture?.cancel(true)
    } catch (_: Throwable) {}
    if (!isToolingServerStarted()) {
      return CompletableFuture.completedFuture(
          BuildCancellationRequestResult(
              wasEnqueued = false,
              failureReason = BuildCancellationRequestResult.Reason.NO_RUNNING_BUILD,
          )
      )
    }
    return try {
      server!!.cancelCurrentBuild()
    } catch (t: Throwable) {
      log.warn("Tooling server cancelCurrentBuild failed: {}", t.message)
      CompletableFuture.completedFuture(
          BuildCancellationRequestResult(
              wasEnqueued = false,
              failureReason = BuildCancellationRequestResult.Reason.CANCELLATION_ERROR,
          )
      )
    }
  }

  private fun <T> performBuildTasksLocked(futureSupplier: () -> CompletableFuture<T>): CompletableFuture<T> {
    val acquiredToken: Long = try {
      onPrepareBuildRequest()
    } catch (e: Throwable) {
      return CompletableFuture<T>().apply { completeExceptionally(e) }
    }
    val innerFuture = try {
      futureSupplier()
    } catch (e: Throwable) {
      synchronized(buildLifecycleLock) {
        if (activeBuildRunToken == acquiredToken) {
          activeBuildRunToken = 0L
          activeBuildFuture = null
          isBuildInProgress = false
        }
      }
      return CompletableFuture<T>().apply { completeExceptionally(e) }
    }
    activeBuildFuture = innerFuture
    return innerFuture.whenComplete { _, _ ->
      synchronized(buildLifecycleLock) {
        if (activeBuildRunToken == acquiredToken) {
          activeBuildRunToken = 0L
          activeBuildFuture = null
          isBuildInProgress = false
        }
      }
    }
  }

  private fun <T> performBuildTasks(future: CompletableFuture<T>): CompletableFuture<T> {
    val acquiredToken = try {
      onPrepareBuildRequest()
    } catch (e: Throwable) {
      return CompletableFuture<T>().apply { completeExceptionally(e) }
    }
    activeBuildFuture = future
    return future.whenComplete { _, _ ->
      synchronized(buildLifecycleLock) {
        if (activeBuildRunToken == acquiredToken) {
          activeBuildRunToken = 0L
          activeBuildFuture = null
          isBuildInProgress = false
        }
      }
    }
  }

  private fun onPrepareBuildRequest(): Long {
    checkServerStarted()
    ensureTmpdir()
    synchronized(buildLifecycleLock) {
      if (isBuildInProgress) {
        logBuildInProgress()
        throw BuildInProgressException()
      }
      val token = buildRunSeq.incrementAndGet()
      activeBuildRunToken = token
      isBuildInProgress = true
      return token
    }
  }

  @Throws(ToolingServerNotStartedException::class)
  private fun checkServerStarted() {
    if (!isToolingServerStarted()) {
      throw ToolingServerNotStartedException()
    }
  }

  private fun ensureTmpdir() {
    Environment.mkdirIfNotExits(Environment.TMP_DIR)
  }

  private fun logBuildInProgress() {
    log.warn("A build is already in progress!")
  }

  @Suppress("UNUSED_PARAMETER")
  private fun <T> markBuildAsFinished(result: T, throwable: Throwable?): T {
    isBuildInProgress = false
    return result
  }

  internal fun getRunningToolingServerJavaHome(): File? = runningToolingJavaHome

  internal fun restartToolingServer(listener: OnServerStartListener? = null) {
    if (isBuildInProgress) {
      log.warn("Cannot restart Tooling API server while a build is in progress.")
      return
    }
    log.info("Restarting Tooling API server with JAVA_HOME={}", Environment.JAVA_HOME?.absolutePath)
    try {
      server?.shutdown()?.get(2, TimeUnit.SECONDS)
    } catch (_: Throwable) {}
    server = null
    isToolingServerStarted = false
    toolingServerRunner?.release()
    toolingServerRunner = null
    runningToolingJavaHome = null
    startToolingServer(listener)
  }

  fun stopToolingServerForIdle() {
    try {
      server?.shutdown()?.get(1, TimeUnit.SECONDS)
    } catch (_: Throwable) {}
    server = null
    isToolingServerStarted = false
    toolingServerRunner?.release()
    toolingServerRunner = null
  }

  internal fun startToolingServer(listener: OnServerStartListener?) {
    if (toolingServerRunner?.isStarted != true) {
      val envs = TermuxShellEnvironment().getEnvironment(this, false)
      runningToolingJavaHome = Environment.JAVA_HOME
      toolingServerRunner = ToolingServerRunner(listener, this).also { it.startAsync(envs) }
      return
    }

    if (toolingServerRunner!!.isStarted && listener != null) {
      listener.onServerStarted(toolingServerRunner!!.pid!!)
    } else {
      setServerListener(listener)
    }
  }

  fun setEventListener(eventListener: EventListener?): GradleBuildService {
    if (eventListener == null) {
      this.eventListener = null
      return this
    }
    this.eventListener = wrap(eventListener)
    return this
  }

  private fun wrap(listener: EventListener?): EventListener? {
    return if (listener == null) {
      null
    } else
        object : EventListener {
          override fun prepareBuild(buildInfo: BuildInfo) {
            runOnUiThread { listener.prepareBuild(buildInfo) }
          }

          override fun onBuildSuccessful(tasks: List<String?>) {
            runOnUiThread { listener.onBuildSuccessful(tasks) }
          }

          override fun onProgressEvent(event: ProgressEvent) {
            runOnUiThread { listener.onProgressEvent(event) }
          }

          override fun onBuildFailed(tasks: List<String?>) {
            runOnUiThread { listener.onBuildFailed(tasks) }
          }

          override fun onOutput(line: String?) {
            runOnUiThread { listener.onOutput(line) }
          }
        }
  }

  private fun startServerOutputReader(input: InputStream) {
    if (outputReaderJob?.isActive == true) {
      return
    }

    outputReaderJob =
        buildServiceScope.launch(Dispatchers.IO + CoroutineName("ToolingServerErrorReader")) {
          val reader = input.bufferedReader()
          try {
            reader.forEachLine { line ->
              appendToFullOperationLog(line)
              SERVER_System_err.error(line)
              synchronized(recentServerErrLines) {
                if (recentServerErrLines.size >= 120) recentServerErrLines.removeFirst()
                recentServerErrLines.addLast(line)
              }
              supplementalLogListeners.forEach { runCatching { it(line) } }
            }
          } catch (e: Throwable) {
            e.ifCancelledOrInterrupted(suppress = true) {
              // will be suppressed
              return@launch
            }

            // log the error and fail silently
            log.error("Failed to read tooling server output", e)
          }
        }
  }

  /** Handles events received from a Gradle build. */
  interface EventListener {

    /**
     * Called just before a build is started.
     *
     * @param buildInfo The information about the build to be executed.
     * @see IToolingApiClient.prepareBuild
     */
    fun prepareBuild(buildInfo: BuildInfo)

    /**
     * Called when a build is successful.
     *
     * @param tasks The tasks that were run.
     * @see IToolingApiClient.onBuildSuccessful
     */
    fun onBuildSuccessful(tasks: List<String?>)

    /**
     * Called when a progress event is received from the Tooling API server.
     *
     * @param event The event model describing the event.
     */
    fun onProgressEvent(event: ProgressEvent)

    /**
     * Called when a build fails.
     *
     * @param tasks The tasks that were run.
     * @see IToolingApiClient.onBuildFailed
     */
    fun onBuildFailed(tasks: List<String?>)

    /**
     * Called when the output line is received.
     *
     * @param line The line of the build output.
     */
    fun onOutput(line: String?)
  }
}
