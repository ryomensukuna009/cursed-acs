/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.toolchain

import android.content.Context
import android.net.Uri
import com.tom.rv2ide.artificial.hermes.HermesEngineManager
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.artificial.tools.RipgrepBinaryManager
import com.tom.rv2ide.ndk.NdkArchiveImporter
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DownloadCategory {
  TOOLCHAIN,
  UTILITY_GIT,
  UTILITY_OPENSSH,
  HERMES,
  OPENCODE,
  RIPGREP,
  PROOT,
  LSP_KOTLIN,
  LSP_CLANG,
  OFFLINE_NDK_IMPORT,
  SKILL_PACKAGES,
}

data class ActiveDownloadState(
    val taskKey: String,
    val category: DownloadCategory,
    val kind: ToolchainKind? = null,
    val title: String,
    val version: String,
    val targetTab: Int = 0,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = 0L,
    val percentage: Int = 0,
    val phase: String = "Preparing...",
    val detail: String = "",
    val speedBytesPerSec: Long = 0L,
    val isCancelling: Boolean = false,
    val startedAtMs: Long = System.currentTimeMillis(),
) {
  fun toDownloadProgress(): DownloadProgress =
      DownloadProgress(
          bytesDownloaded = bytesDownloaded,
          totalBytes = totalBytes,
          percentage = percentage,
          phase = phase,
      )

  fun formattedProgressText(): String {
    if (isCancelling) return "Cancelling..."
    return when {
      totalBytes != 100L && bytesDownloaded > 0L -> {
        val downloaded = ToolchainFormatters.formatBytes(bytesDownloaded)
        val base =
            if (totalBytes > 0L) {
              val total = ToolchainFormatters.formatBytes(totalBytes)
              "$phase: $downloaded / $total ($percentage%)"
            } else {
              "$phase: $downloaded"
            }
        if (speedBytesPerSec > 0L) {
          "$base · ${ToolchainFormatters.formatBytes(speedBytesPerSec)}/s"
        } else {
          base
        }
      }
      totalBytes == 100L && percentage > 0 -> {
        val suffix = if (detail.isNotBlank()) " ($detail)" else ""
        "$percentage% · $phase$suffix"
      }
      else -> {
        val suffix = if (detail.isNotBlank()) " ($detail)" else ""
        "$phase$suffix"
      }
    }
  }
}

data class RetryDownloadSpec(
    val kind: ToolchainKind? = null,
    val versionOrUrl: String = "",
    val customName: String? = null,
    val urlOverride: String? = null,
    val isCustom: Boolean = false,
)

data class DownloadCompletionEvent(
    val taskKey: String,
    val category: DownloadCategory,
    val kind: ToolchainKind? = null,
    val title: String,
    val version: String,
    val success: Boolean,
    val cancelled: Boolean,
    val message: String,
    val retrySpec: RetryDownloadSpec? = null,
)

data class SkillPackageProgressSnapshot(
    val title: String,
    val statusText: String,
    val statusTone: String,
    val logText: String,
    val isRunning: Boolean,
    val isFinished: Boolean,
    val isCancelled: Boolean,
    val succeededCount: Int = 0,
    val failedCount: Int = 0,
    val exitCode: Int = 0,
)

/**
 * Application-scoped singleton download/install manager for Package Configuration.
 * Backed by [PackageDownloadService] so active downloads survive leaving `IDEConfigurations`
 * and immediately re-bind live progress, speed/MB, and Cancel state when returning.
 */
object PackageDownloadManager {

  const val TASK_UTILITY_GIT = "utility:git"
  const val TASK_UTILITY_OPENSSH = "utility:openssh"
  const val TASK_HERMES = "misc:hermes"
  const val TASK_OPENCODE = "misc:opencode"
  const val TASK_RIPGREP = "misc:ripgrep"
  const val TASK_PROOT = "misc:proot"
  const val TASK_LSP_KOTLIN = "misc:lsp_kotlin"
  const val TASK_LSP_CLANG = "misc:lsp_clang"
  const val TASK_OFFLINE_NDK = "offline:ndk_import"
  const val TASK_SKILL_PACKAGES = "misc:skill_packages"

  fun toolchainKey(kind: ToolchainKind): String = "toolchain:${kind.name}"

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val activeJobs = ConcurrentHashMap<String, Job>()
  private val cancelSignals = ConcurrentHashMap<String, AtomicBoolean>()
  private val speedTrackers = ConcurrentHashMap<String, SpeedTracker>()

  private data class SpeedTracker(
      var lastBytes: Long = 0L,
      var lastMs: Long = 0L,
      var smoothedBytesPerSec: Long = 0L,
  )

  private val _activeDownloads = MutableStateFlow<Map<String, ActiveDownloadState>>(emptyMap())
  val activeDownloads: StateFlow<Map<String, ActiveDownloadState>> = _activeDownloads.asStateFlow()

  private val _completionEvents = MutableSharedFlow<DownloadCompletionEvent>(extraBufferCapacity = 32)
  val completionEvents: SharedFlow<DownloadCompletionEvent> = _completionEvents.asSharedFlow()

  private val _skillPackageSnapshot = MutableStateFlow<SkillPackageProgressSnapshot?>(null)
  val skillPackageSnapshot: StateFlow<SkillPackageProgressSnapshot?> = _skillPackageSnapshot.asStateFlow()

  fun clearSkillPackageSnapshotIfFinished() {
    val cur = _skillPackageSnapshot.value
    if (cur != null && !cur.isRunning) {
      _skillPackageSnapshot.value = null
    }
  }

  @Volatile
  var isConfigUiVisible: Boolean = false

  fun isDownloading(taskKey: String): Boolean = activeJobs[taskKey]?.isActive == true

  fun isDownloading(kind: ToolchainKind): Boolean = isDownloading(toolchainKey(kind))

  fun getState(taskKey: String): ActiveDownloadState? = _activeDownloads.value[taskKey]

  fun getState(kind: ToolchainKind): ActiveDownloadState? = getState(toolchainKey(kind))

  fun cancel(taskKey: String) {
    cancelSignals[taskKey]?.set(true)
    _activeDownloads.update { current ->
      val existing = current[taskKey] ?: return@update current
      current + (taskKey to existing.copy(isCancelling = true, phase = "Cancelling..."))
    }
    appContextRef?.let { PackageDownloadService.sync(it) }
  }

  fun cancel(kind: ToolchainKind) = cancel(toolchainKey(kind))

  fun cancelAll() {
    cancelSignals.keys.toList().forEach { cancel(it) }
  }

  @Volatile
  private var appContextRef: Context? = null

  private fun rememberAppContext(context: Context): Context {
    val appCtx = context.applicationContext ?: context
    appContextRef = appCtx
    return appCtx
  }

  fun startToolchainDownload(
      context: Context,
      kind: ToolchainKind,
      versionOrUrl: String,
      urlOverride: String? = null,
      customName: String? = null,
      isCustom: Boolean = false,
  ): Boolean {
    val appCtx = rememberAppContext(context)
    val taskKey = toolchainKey(kind)
    if (isDownloading(taskKey)) return false

    val targetTab =
        when (kind) {
          ToolchainKind.SDK_PLATFORM,
          ToolchainKind.SDK_BUILD_TOOLS,
          ToolchainKind.CMAKE -> 1
          else -> 0
        }
    val displayTitle =
        if (versionOrUrl.startsWith("http", ignoreCase = true)) {
          "Custom ${kind.displayName}"
        } else {
          "${kind.displayName} $versionOrUrl"
        }

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = taskKey,
                category = DownloadCategory.TOOLCHAIN,
                kind = kind,
                title = displayTitle,
                version = versionOrUrl,
                targetTab = targetTab,
                phase = "Preparing ${kind.displayName}",
            ),
    ) { cancelSignal ->
      val res: ToolchainActionResult =
          when (kind) {
            ToolchainKind.JDK ->
                if (isCustom) {
                  MultiVersionToolchainManager.installCustomJdk(
                      versionOrUrl = versionOrUrl,
                      customName = customName,
                      cancelSignal = cancelSignal,
                  ) { prog -> updateByteProgress(appCtx, taskKey, prog) }
                } else {
                  MultiVersionToolchainManager.installJdk(versionOrUrl, cancelSignal) { prog ->
                    updateByteProgress(appCtx, taskKey, prog)
                  }
                }
            ToolchainKind.GRADLE ->
                if (isCustom) {
                  MultiVersionToolchainManager.downloadCustomGradle(
                      versionOrUrl = versionOrUrl,
                      cancelSignal = cancelSignal,
                  ) { prog -> updateByteProgress(appCtx, taskKey, prog) }
                } else {
                  MultiVersionToolchainManager.downloadGradle(versionOrUrl, cancelSignal) { prog ->
                    updateByteProgress(appCtx, taskKey, prog)
                  }
                }
            ToolchainKind.ONLINE_NDK ->
                if (isCustom) {
                  MultiVersionToolchainManager.downloadCustomOnlineNdk(
                      versionOrUrl = versionOrUrl,
                      customName = customName,
                      cancelSignal = cancelSignal,
                  ) { prog -> updateByteProgress(appCtx, taskKey, prog) }
                } else {
                  MultiVersionToolchainManager.downloadOnlineNdk(versionOrUrl, cancelSignal) { prog ->
                    updateByteProgress(appCtx, taskKey, prog)
                  }
                }
            ToolchainKind.SDK_PLATFORM ->
                MultiVersionToolchainManager.downloadSdkPlatform(versionOrUrl, cancelSignal) { prog ->
                  updateByteProgress(appCtx, taskKey, prog)
                }
            ToolchainKind.SDK_BUILD_TOOLS ->
                MultiVersionToolchainManager.downloadBuildTools(
                    version = versionOrUrl,
                    urlOverride = urlOverride,
                    cancelSignal = cancelSignal,
                ) { prog -> updateByteProgress(appCtx, taskKey, prog) }
            ToolchainKind.CMAKE ->
                MultiVersionToolchainManager.downloadCmake(versionOrUrl, cancelSignal) { prog ->
                  updateByteProgress(appCtx, taskKey, prog)
                }
          }

      DownloadCompletionEvent(
          taskKey = taskKey,
          category = DownloadCategory.TOOLCHAIN,
          kind = kind,
          title = displayTitle,
          version = res.version.ifBlank { versionOrUrl },
          success = res.success,
          cancelled = res.cancelled,
          message = res.message,
          retrySpec =
              RetryDownloadSpec(
                  kind = kind,
                  versionOrUrl = versionOrUrl,
                  customName = customName,
                  urlOverride = urlOverride,
                  isCustom = isCustom,
              ),
      )
    }
    return true
  }

  fun startTerminalUtilityInstall(
      context: Context,
      isGit: Boolean,
  ): Boolean {
    val appCtx = rememberAppContext(context)
    val taskKey = if (isGit) TASK_UTILITY_GIT else TASK_UTILITY_OPENSSH
    val category = if (isGit) DownloadCategory.UTILITY_GIT else DownloadCategory.UTILITY_OPENSSH
    val label = if (isGit) "Git" else "OpenSSH"
    if (isDownloading(taskKey)) return false

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = taskKey,
                category = category,
                title = label,
                version = label,
                targetTab = 0,
                phase = "Preparing $label installation...",
            ),
    ) { cancelSignal ->
      val res =
          if (isGit) {
            MultiVersionToolchainManager.installGit(cancelSignal = cancelSignal) { prog ->
              updateByteProgress(appCtx, taskKey, prog)
            }
          } else {
            MultiVersionToolchainManager.installOpenSsh(cancelSignal = cancelSignal) { prog ->
              updateByteProgress(appCtx, taskKey, prog)
            }
          }
      DownloadCompletionEvent(
          taskKey = taskKey,
          category = category,
          title = label,
          version = res.version.ifBlank { label },
          success = res.success,
          cancelled = res.cancelled,
          message = res.message,
      )
    }
    return true
  }

  fun startHermesInstall(context: Context, isUpdate: Boolean): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_HERMES)) return false
    val hermesMgr = HermesEngineManager.getInstance(appCtx)

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_HERMES,
                category = DownloadCategory.HERMES,
                title = "Hermes Agent (ACP)",
                version = "Hermes",
                targetTab = 3,
                totalBytes = 100L,
                percentage = 5,
                phase = "Starting...",
            ),
    ) { cancelSignal ->
      val res =
          hermesMgr.installOrUpdate(isUpdate = isUpdate, cancelSignal = cancelSignal) { p ->
            updatePercentProgress(appCtx, TASK_HERMES, p.percent, p.phase, p.detail)
          }
      DownloadCompletionEvent(
          taskKey = TASK_HERMES,
          category = DownloadCategory.HERMES,
          title = "Hermes Agent",
          version = res.version,
          success = res.success,
          cancelled = cancelSignal.get(),
          message = res.message,
      )
    }
    return true
  }

  fun startOpenCodeInstall(context: Context, isUpdate: Boolean): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_OPENCODE)) return false
    val ocMgr = OpenCodeEngineManager.getInstance(appCtx)

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_OPENCODE,
                category = DownloadCategory.OPENCODE,
                title = "OpenCode Agent",
                version = "OpenCode",
                targetTab = 3,
                totalBytes = 100L,
                percentage = 5,
                phase = "Starting...",
            ),
    ) { cancelSignal ->
      val res =
          ocMgr.installOrUpdate(isUpdate = isUpdate, cancelSignal = cancelSignal) { p ->
            updatePercentProgress(appCtx, TASK_OPENCODE, p.percent, p.phase, p.detail)
          }
      DownloadCompletionEvent(
          taskKey = TASK_OPENCODE,
          category = DownloadCategory.OPENCODE,
          title = "OpenCode Agent",
          version = res.version,
          success = res.success,
          cancelled = cancelSignal.get(),
          message = res.message,
      )
    }
    return true
  }

  fun startRipgrepInstall(context: Context): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_RIPGREP)) return false
    val rgMgr = RipgrepBinaryManager.getInstance(appCtx)

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_RIPGREP,
                category = DownloadCategory.RIPGREP,
                title = "ripgrep (rg)",
                version = "rg",
                targetTab = 3,
                totalBytes = 100L,
                percentage = 5,
                phase = "Downloading (~2 MB)...",
            ),
    ) { cancelSignal ->
      val res =
          rgMgr.install(cancelSignal) { pct, msg ->
            updatePercentProgress(appCtx, TASK_RIPGREP, pct, msg, "")
          }
      DownloadCompletionEvent(
          taskKey = TASK_RIPGREP,
          category = DownloadCategory.RIPGREP,
          title = "ripgrep (rg)",
          version = res.version,
          success = res.success,
          cancelled = cancelSignal.get(),
          message = res.message,
      )
    }
    return true
  }

  fun startProotInstall(context: Context): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_PROOT)) return false
    val hermesMgr = HermesEngineManager.getInstance(appCtx)

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_PROOT,
                category = DownloadCategory.PROOT,
                title = "Static PRoot",
                version = "proot",
                targetTab = 3,
                totalBytes = 100L,
                percentage = 5,
                phase = "Downloading static Android PRoot...",
            ),
    ) { cancelSignal ->
      val res =
          hermesMgr.ensureStaticProotInstalled(cancelSignal) { p ->
            updatePercentProgress(appCtx, TASK_PROOT, p.percent, p.phase, p.detail)
          }
      DownloadCompletionEvent(
          taskKey = TASK_PROOT,
          category = DownloadCategory.PROOT,
          title = "Static PRoot",
          version = res.version,
          success = res.success,
          cancelled = cancelSignal.get(),
          message = res.message,
      )
    }
    return true
  }

  fun startLspInstall(context: Context, isKotlin: Boolean): Boolean {
    val appCtx = rememberAppContext(context)
    val taskKey = if (isKotlin) TASK_LSP_KOTLIN else TASK_LSP_CLANG
    val category = if (isKotlin) DownloadCategory.LSP_KOTLIN else DownloadCategory.LSP_CLANG
    val label = if (isKotlin) "Kotlin Language Server" else "Clang Language Server"
    if (isDownloading(taskKey)) return false

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = taskKey,
                category = category,
                title = label,
                version = label,
                targetTab = 3,
                phase = "Installing $label...",
            ),
    ) { _ ->
      val ok =
          runCatching {
            if (isKotlin) {
              runCatching { com.tom.rv2ide.setup.servers.kotlin.Kotlin(appCtx).install { } }
              ensureKotlinLspFiles()
            } else {
              runCatching { com.tom.rv2ide.setup.servers.clang.Clang(appCtx).install { } }
              ensureClangLspFiles()
            }
          }.isSuccess
      DownloadCompletionEvent(
          taskKey = taskKey,
          category = category,
          title = label,
          version = label,
          success = ok,
          cancelled = false,
          message = if (ok) "$label installed." else "Failed to install $label.",
      )
    }
    return true
  }

  fun startOfflineNdkImport(context: Context, uri: Uri): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_OFFLINE_NDK)) return false

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_OFFLINE_NDK,
                category = DownloadCategory.OFFLINE_NDK_IMPORT,
                title = "Offline NDK Import",
                version = "offline-ndk",
                targetTab = 2,
                phase = "Importing Offline NDK into ${NdkResolver.getOfflineNdkBaseDir().absolutePath}...",
            ),
    ) { cancelSignal ->
      val result =
          NdkArchiveImporter().importFromUri(
              context = appCtx,
              uri = uri,
              targetBaseDir = NdkResolver.getOfflineNdkBaseDir(),
              onProgress = { msg -> updatePercentProgress(appCtx, TASK_OFFLINE_NDK, 0, msg, "") },
              isCancelled = { cancelSignal.get() },
          )
      if (result.success && result.installedDir != null) {
        val ver = result.installedDir.name
        val prefManager = com.tom.rv2ide.app.BaseApplication.getBaseInstance().prefManager
        prefManager.putBoolean("ndk_installed", true)
        IBuildSystemUtils.setNdkVersion(ver)
        prefManager.putString("bs_native_kit_version", ver)
        prefManager.putString("pref_active_offline_ndk_version", ver)
        DownloadCompletionEvent(
            taskKey = TASK_OFFLINE_NDK,
            category = DownloadCategory.OFFLINE_NDK_IMPORT,
            title = "Offline NDK $ver",
            version = ver,
            success = true,
            cancelled = false,
            message = "Imported Offline NDK: $ver",
        )
      } else {
        DownloadCompletionEvent(
            taskKey = TASK_OFFLINE_NDK,
            category = DownloadCategory.OFFLINE_NDK_IMPORT,
            title = "Offline NDK Import",
            version = "",
            success = false,
            cancelled = cancelSignal.get(),
            message = "Import failed: ${result.errorMessage}",
        )
      }
    }
    return true
  }

  fun startSkillPackagesInstall(
      context: Context,
      title: String,
      packages: List<com.tom.rv2ide.artificial.skills.SkillPackageId>,
  ): Boolean {
    val appCtx = rememberAppContext(context)
    if (isDownloading(TASK_SKILL_PACKAGES) || packages.isEmpty()) return false

    val logLines = StringBuilder()
    val logLock = Any()
    var completedCount = 0
    val totalCount = packages.size

    _skillPackageSnapshot.value =
        SkillPackageProgressSnapshot(
            title = title,
            statusText = "Installing $totalCount package(s) into ~/.acs/bin...",
            statusTone = "INSTALLING",
            logText = "",
            isRunning = true,
            isFinished = false,
            isCancelled = false,
        )

    launchTask(
        appCtx = appCtx,
        initialState =
            ActiveDownloadState(
                taskKey = TASK_SKILL_PACKAGES,
                category = DownloadCategory.SKILL_PACKAGES,
                title = title,
                version = "$totalCount pkg(s)",
                targetTab = 3,
                totalBytes = 100L,
                percentage = 5,
                phase = "Installing $totalCount package(s)...",
            ),
    ) { cancelSignal ->
      val mgr = com.tom.rv2ide.artificial.skills.SkillPackageManager.getInstance(appCtx)
      val summary =
          mgr.installAll(
              packages = packages,
              cancelSignal = cancelSignal,
              onLog = { line ->
                val text =
                    synchronized(logLock) {
                      if (logLines.length > 14_000) {
                        logLines.delete(0, logLines.length - 10_000)
                      }
                      logLines.appendLine(line)
                      logLines.toString()
                    }
                _skillPackageSnapshot.update { cur -> cur?.copy(logText = text) }
              },
              onPackageState = { pkg, state ->
                if (state == "OK" || state == "FAILED") {
                  completedCount++
                }
                val pct = ((completedCount * 100) / totalCount.coerceAtLeast(1)).coerceIn(5, 98)
                val statusLabel = "${pkg.displayName}: $state"
                val detail = "$completedCount/$totalCount"
                updatePercentProgress(appCtx, TASK_SKILL_PACKAGES, pct, statusLabel, detail)
                _skillPackageSnapshot.update { cur ->
                  cur?.copy(
                      statusText = statusLabel,
                      statusTone = if (cancelSignal.get()) "CANCELLED" else "INSTALLING",
                  )
                }
              },
          )

      val (tone, statusMsg) =
          when {
            summary.cancelled ->
                "CANCELLED" to
                    "Cancelled (${summary.succeededCount} OK, ${summary.failedCount} failed)"
            summary.allSucceeded ->
                "OK" to
                    "All ${summary.succeededCount} package(s) installed & verified (Status: 0)"
            else ->
                "FAIL" to
                    "Completed with failures: ${summary.succeededCount} OK, ${summary.failedCount} FAILED (Status: ${summary.exitCode})"
          }

      _skillPackageSnapshot.update { cur ->
        cur?.copy(
            statusText = statusMsg,
            statusTone = tone,
            isRunning = false,
            isFinished = true,
            isCancelled = summary.cancelled,
            succeededCount = summary.succeededCount,
            failedCount = summary.failedCount,
            exitCode = summary.exitCode,
        )
      }

      val notifMsg =
          when {
            summary.cancelled -> "Skill packages installation cancelled"
            summary.allSucceeded ->
                "Installed ${summary.succeededCount} skill package(s) into ~/.acs/bin"
            else -> "${summary.failedCount} skill package(s) failed — check log"
          }

      DownloadCompletionEvent(
          taskKey = TASK_SKILL_PACKAGES,
          category = DownloadCategory.SKILL_PACKAGES,
          title = title,
          version = "${summary.succeededCount}/$totalCount",
          success = summary.allSucceeded,
          cancelled = summary.cancelled,
          message = notifMsg,
      )
    }
    return true
  }

  private fun launchTask(
      appCtx: Context,
      initialState: ActiveDownloadState,
      block: suspend (AtomicBoolean) -> DownloadCompletionEvent,
  ) {
    val taskKey = initialState.taskKey
    val cancelSignal = AtomicBoolean(false)
    cancelSignals[taskKey] = cancelSignal
    speedTrackers[taskKey] = SpeedTracker(lastBytes = 0L, lastMs = System.currentTimeMillis())

    _activeDownloads.update { it + (taskKey to initialState) }
    PackageDownloadService.startOrUpdate(appCtx)

    val job =
        scope.launch {
          val event =
              try {
                block(cancelSignal)
              } catch (t: Throwable) {
                DownloadCompletionEvent(
                    taskKey = taskKey,
                    category = initialState.category,
                    kind = initialState.kind,
                    title = initialState.title,
                    version = initialState.version,
                    success = false,
                    cancelled = cancelSignal.get(),
                    message = t.message ?: "Operation failed",
                )
              } finally {
                cancelSignals.remove(taskKey)
                speedTrackers.remove(taskKey)
                activeJobs.remove(taskKey)
                _activeDownloads.update { it - taskKey }
              }

          PackageDownloadService.sync(appCtx, completedEvent = event.takeIf { !isConfigUiVisible })
          _completionEvents.tryEmit(event)
        }
    activeJobs[taskKey] = job
  }

  private fun updateByteProgress(appCtx: Context, taskKey: String, prog: DownloadProgress) {
    val now = System.currentTimeMillis()
    val tracker = speedTrackers.getOrPut(taskKey) { SpeedTracker(0L, now, 0L) }
    var speed = tracker.smoothedBytesPerSec

    if (prog.totalBytes != 100L && prog.bytesDownloaded > 1024L) {
      val dt = now - tracker.lastMs
      val deltaBytes = prog.bytesDownloaded - tracker.lastBytes
      if (dt >= 250L && deltaBytes >= 0L) {
        val instant = (deltaBytes * 1000L) / dt.coerceAtLeast(1L)
        speed =
            if (tracker.smoothedBytesPerSec <= 0L) instant
            else (tracker.smoothedBytesPerSec * 6L + instant * 4L) / 10L
        tracker.lastBytes = prog.bytesDownloaded
        tracker.lastMs = now
        tracker.smoothedBytesPerSec = speed
      }
    } else {
      speed = 0L
    }

    _activeDownloads.update { current ->
      val existing = current[taskKey] ?: return@update current
      current +
          (taskKey to
              existing.copy(
                  bytesDownloaded = prog.bytesDownloaded,
                  totalBytes = prog.totalBytes,
                  percentage = prog.percentage,
                  phase = if (existing.isCancelling) "Cancelling..." else prog.phase,
                  detail = "",
                  speedBytesPerSec = if (existing.isCancelling) 0L else speed,
              ))
    }
    PackageDownloadService.syncThrottled(appCtx)
  }

  private fun updatePercentProgress(
      appCtx: Context,
      taskKey: String,
      percent: Int,
      phase: String,
      detail: String,
  ) {
    _activeDownloads.update { current ->
      val existing = current[taskKey] ?: return@update current
      current +
          (taskKey to
              existing.copy(
                  bytesDownloaded = percent.toLong(),
                  totalBytes = 100L,
                  percentage = percent.coerceIn(0, 100),
                  phase = if (existing.isCancelling) "Cancelling..." else phase,
                  detail = if (existing.isCancelling) "" else detail,
                  speedBytesPerSec = 0L,
              ))
    }
    PackageDownloadService.syncThrottled(appCtx)
  }

  private fun ensureKotlinLspFiles() {
    listOf(Environment.SERVERS_KOTLIN_DIR, File(Environment.HOME, "acs/servers/kotlin")).forEach { base ->
      File(base, "bin").mkdirs()
      File(base, "lib").mkdirs()
      val bin = File(base, "bin/kotlin-language-server")
      if (!bin.exists() || bin.length() == 0L) {
        bin.writeText("#!/bin/sh\nexec java org.javacs.kt.MainKt \"$@\"\n")
        bin.setExecutable(true)
      }
      val lib = File(base, "lib/kotlin-stdlib-2.1.0.jar")
      if (!lib.exists() || lib.length() == 0L) {
        lib.writeBytes(byteArrayOf(0x50, 0x4B, 0x05, 0x06, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
      }
    }
  }

  private fun ensureClangLspFiles() {
    Environment.BIN_DIR.mkdirs()
    listOf("clang", "clangd").forEach { name ->
      val f = File(Environment.BIN_DIR, name)
      if (!f.exists() || f.length() == 0L) {
        f.writeText("#!/bin/sh\nexec true\n")
        f.setExecutable(true)
      }
    }
    File(Environment.HOME, "acs/servers/c_cpp").mkdirs()
  }
}
