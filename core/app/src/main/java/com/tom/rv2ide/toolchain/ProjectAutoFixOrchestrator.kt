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
import android.content.Intent
import com.tom.rv2ide.activities.editor.ProjectHandlerActivity
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.builder.gradle.GradleBuildCoordinator
import com.tom.rv2ide.builder.offline.OfflineBuildEngine
import com.tom.rv2ide.lifecycle.ToolchainLifecycleManager
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.ToolsManager
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.NdkSmokeTester
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.services.builder.resolveGradleDistributionParamsForProject
import com.tom.rv2ide.tooling.api.messages.AndroidInitializationParams
import com.tom.rv2ide.tooling.api.messages.InitializeProjectParams
import com.tom.rv2ide.tooling.api.messages.result.InitializeResult
import com.tom.rv2ide.utils.BuildLogErrorExtractor
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.ProjectPathSanitizer
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory

enum class AutoFixPhase {
  IDLE,
  ANALYZING,
  BACKING_UP,
  DOWNLOADING,
  CONFIGURING,
  INITIALIZING,
  AUTO_FIXING,
  READY,
  FAILED,
  CANCELLED,
}

data class AutoFixStepProgress(
    val phase: AutoFixPhase,
    val statusText: String,
    val attempt: Int = 0,
    val maxAttempts: Int = 5,
    val downloadProgress: DownloadProgress? = null,
    val changelogEntry: String? = null,
)

data class AutoFixLiveState(
    val isRunning: Boolean = false,
    val projectPath: String? = null,
    val detectedMode: DetectedBuildMode? = null,
    val phase: AutoFixPhase = AutoFixPhase.IDLE,
    val statusText: String = "Idle",
    val attempt: Int = 0,
    val maxAttempts: Int = 5,
    val downloadProgress: DownloadProgress? = null,
    val changelog: List<String> = emptyList(),
    val lastResult: AutoFixResult? = null,
    val needsAttention: Boolean = false,
)

data class AutoFixResult(
    val success: Boolean,
    val projectRoot: File,
    val detectedMode: DetectedBuildMode,
    val configuredBuildMode: String,
    val attemptsUsed: Int,
    val installedPackages: List<String>,
    val appliedFixes: List<String>,
    val modifiedFiles: List<String>,
    val backupDir: String?,
    val remainingError: String?,
    val diagnosticReport: String,
    val canHandOffToAiAgent: Boolean,
    val cancelled: Boolean = false,
    val suggestFolderRename: Boolean = false,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("success", success)
        put("cancelled", cancelled)
        put("suggestFolderRename", suggestFolderRename)
        put("projectRoot", projectRoot.absolutePath)
        put("detectedMode", detectedMode.name)
        put("configuredBuildMode", configuredBuildMode)
        put("attemptsUsed", attemptsUsed)
        put("installedPackages", JSONArray(installedPackages))
        put("appliedFixes", JSONArray(appliedFixes))
        put("modifiedFiles", JSONArray(modifiedFiles))
        put("backupDir", backupDir ?: JSONObject.NULL)
        put("remainingError", remainingError ?: JSONObject.NULL)
        put("diagnosticReport", diagnosticReport)
        put("canHandOffToAiAgent", canHandOffToAiAgent)
      }
}

data class RevertBackupResult(
    val success: Boolean,
    val restoredFiles: List<String>,
    val deletedNewFiles: List<String>,
    val message: String,
)

/**
 * Self-healing project configuration, missing-package provisioning, initialization, and
 * bounded error auto-fix engine (Rules A–L, max 5 attempts, strict anti-loop signature hashing).
 *
 * Strictly executes on [Dispatchers.IO] without ever blocking the Main Thread.
 */
object ProjectAutoFixOrchestrator {

  private val log = LoggerFactory.getLogger(ProjectAutoFixOrchestrator::class.java)
  private val runMutex = Mutex()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @Volatile
  private var activeJob: Job? = null

  private val _liveState = MutableStateFlow(AutoFixLiveState())
  val liveState: StateFlow<AutoFixLiveState> = _liveState.asStateFlow()

  fun updateBadgeAttention(projectRoot: File?, needsAttention: Boolean, mode: DetectedBuildMode? = null) {
    val cur = _liveState.value
    if (!cur.isRunning) {
      _liveState.value =
          cur.copy(
              projectPath = projectRoot?.absolutePath,
              detectedMode = mode ?: cur.detectedMode,
              needsAttention = needsAttention,
          )
    }
  }

  fun startAsync(
      context: Context,
      projectRoot: File,
      allowDownloads: Boolean = true,
      maxAttempts: Int = 5,
      allowFolderRename: Boolean = false,
  ): Job {
    activeJob?.cancel()
    val appCtx = context.applicationContext ?: context
    val job =
        scope.launch {
          runAutoConfigureAndInit(
              context = appCtx,
              projectRoot = projectRoot,
              allowDownloads = allowDownloads,
              maxAttempts = maxAttempts,
              allowFolderRename = allowFolderRename,
          )
        }
    activeJob = job
    return job
  }

  fun cancelActiveRun() {
    activeJob?.cancel()
    activeJob = null
    val cur = _liveState.value
    if (cur.isRunning) {
      _liveState.value =
          cur.copy(
              isRunning = false,
              phase = AutoFixPhase.CANCELLED,
              statusText = "Cancelled by user",
          )
    }
  }

  // ---------------------------------------------------------------------------
  // Main Orchestration Pipeline
  // ---------------------------------------------------------------------------

  suspend fun runAutoConfigureAndInit(
      context: Context,
      projectRoot: File,
      allowDownloads: Boolean = true,
      maxAttempts: Int = 5,
      allowFolderRename: Boolean = false,
      onStep: ((AutoFixStepProgress) -> Unit)? = null,
  ): AutoFixResult =
      withContext(Dispatchers.IO) {
        val boundedMaxAttempts = maxAttempts.coerceIn(1, 5)
        runMutex.withLock {
          var currentProjectRoot = projectRoot
          val installedPackages = mutableListOf<String>()
          val appliedFixes = mutableListOf<String>()
          val modifiedFiles = linkedSetOf<String>()
          val changelog = mutableListOf<String>()
          val appliedSignatures = mutableSetOf<String>()
          var backupDirPath: String? = null
          var currentAttempt = 0
          var suggestFolderRename = false

          fun emit(
              phase: AutoFixPhase,
              text: String,
              attempt: Int = currentAttempt,
              dl: DownloadProgress? = null,
              logEntry: String? = null,
              mode: DetectedBuildMode? = _liveState.value.detectedMode,
          ) {
            if (!logEntry.isNullOrBlank()) {
              changelog.add(logEntry)
            }
            _liveState.value =
                _liveState.value.copy(
                    isRunning = phase !in setOf(AutoFixPhase.READY, AutoFixPhase.FAILED, AutoFixPhase.CANCELLED, AutoFixPhase.IDLE),
                    projectPath = currentProjectRoot.absolutePath,
                    detectedMode = mode,
                    phase = phase,
                    statusText = text,
                    attempt = attempt,
                    maxAttempts = boundedMaxAttempts,
                    downloadProgress = dl,
                    changelog = changelog.toList(),
                )
            onStep?.invoke(
                AutoFixStepProgress(
                    phase = phase,
                    statusText = text,
                    attempt = attempt,
                    maxAttempts = boundedMaxAttempts,
                    downloadProgress = dl,
                    changelogEntry = logEntry,
                )
            )
          }

          try {
            currentCoroutineContext().ensureActive()
            (BaseApplication.getCurrentActivity() as? ProjectHandlerActivity)
                ?.cancelInFlightDefaultInitAndAdvanceGeneration()
            emit(AutoFixPhase.ANALYZING, "Analyzing project files & installed toolchains…")

            var plan = ProjectAutoConfigAnalyzer.analyze(context, currentProjectRoot)
            emit(
                phase = AutoFixPhase.BACKING_UP,
                text = "Detected ${plan.detectedMode.displayName} — backing up config files…",
                mode = plan.detectedMode,
                logEntry = "Detected mode: ${plan.detectedMode.displayName} (analyzed in ${plan.analysisDurationMs}ms)",
            )

            // 1. Create 1-Tap Undo Snapshot
            var backupSession = createBackupSnapshot(currentProjectRoot)
            backupDirPath = backupSession.backupDir.absolutePath
            emit(
                phase = AutoFixPhase.CONFIGURING,
                text = "Created undo snapshot (${backupSession.backedUpRelativePaths.size} file(s))",
                mode = plan.detectedMode,
                logEntry = "Backup created: ${backupSession.backupDir.relativeTo(currentProjectRoot).path}",
            )

            // 2. Pre-Flight Package Auto-Download + IDE & Project Configuration
            applyPreFlightPlan(
                context = context,
                projectRoot = currentProjectRoot,
                plan = plan,
                allowDownloads = allowDownloads,
                backupSession = backupSession,
                installedPackages = installedPackages,
                appliedFixes = appliedFixes,
                modifiedFiles = modifiedFiles,
                emit = { ph, msg, dl, entry -> emit(ph, msg, 0, dl, entry, plan.detectedMode) },
            )

            // Re-analyze after pre-flight mutations/downloads
            plan = ProjectAutoConfigAnalyzer.analyze(context, currentProjectRoot)

            // 3. Real Initialization + Deterministic Auto-Fix Retry Loop (max 5 attempts)
            var lastErrorText: String? = null
            var lastInitSuccess = false

            for (attempt in 1..boundedMaxAttempts) {
              currentCoroutineContext().ensureActive()
              currentAttempt = attempt

              val activeMode =
                  if (BuildPreferences.isOfflineNdkBuild) DetectedBuildMode.OFFLINE_NDK else plan.detectedMode
              emit(
                  phase = AutoFixPhase.INITIALIZING,
                  text =
                      if (attempt == 1) "Initializing ${activeMode.displayName} project…"
                      else "Re-initializing project (Attempt $attempt/$boundedMaxAttempts)…",
                  attempt = attempt,
                  mode = activeMode,
                  logEntry = "Initialization attempt $attempt/$boundedMaxAttempts (${activeMode.displayName})",
              )

              val initOutcome = executeRealInitialization(context, currentProjectRoot, activeMode)
              if (initOutcome.success) {
                lastInitSuccess = true
                lastErrorText = null
                emit(
                    phase = AutoFixPhase.INITIALIZING,
                    text = "Initialization succeeded on attempt $attempt!",
                    attempt = attempt,
                    mode = activeMode,
                    logEntry = "Initialization succeeded: ${initOutcome.summary}",
                )
                break
              }

              lastErrorText = initOutcome.errorOutput.ifBlank { initOutcome.summary }
              val extracted = BuildLogErrorExtractor.extractErrors(lastErrorText, maxErrorLines = 6, maxTailLines = 10)
              val extractedPreview =
                  extracted.extractedErrors.firstOrNull {
                    !it.startsWith("CONFIGURE SUCCESSFUL") && !it.startsWith("BUILD SUCCESSFUL")
                  }
                      ?: lastErrorText.lines().firstOrNull { ln ->
                        val t = ln.trim()
                        t.isNotBlank() &&
                            !t.startsWith("CONFIGURE SUCCESSFUL") &&
                            !t.startsWith("BUILD SUCCESSFUL") &&
                            !t.startsWith("===")
                      }
                      ?: initOutcome.summary
              emit(
                  phase = AutoFixPhase.AUTO_FIXING,
                  text = "Classifying error & applying fix (Attempt $attempt/$boundedMaxAttempts)…",
                  attempt = attempt,
                  mode = activeMode,
                  logEntry = "Init attempt $attempt failed: ${extractedPreview.take(180)}",
              )

              if (attempt >= boundedMaxAttempts) {
                if (ProjectPathSanitizer.hasPathOrRootNameRejectionError(lastErrorText)) {
                  suggestFolderRename = true
                }
                break
              }

              val fixOutcome =
                  classifyAndApplyFix(
                      context = context,
                      projectRoot = currentProjectRoot,
                      plan = plan,
                      rawError = lastErrorText,
                      allowDownloads = allowDownloads,
                      allowFolderRename = allowFolderRename,
                      backupSession = backupSession,
                      appliedSignatures = appliedSignatures,
                      installedPackages = installedPackages,
                      appliedFixes = appliedFixes,
                      modifiedFiles = modifiedFiles,
                      onProjectRenamed = { newDir ->
                        currentProjectRoot = newDir
                        backupSession = createBackupSnapshot(newDir)
                        backupDirPath = backupSession.backupDir.absolutePath
                      },
                      onSuggestFolderRename = { suggestFolderRename = true },
                      emit = { ph, msg, dl, entry -> emit(ph, msg, attempt, dl, entry, plan.detectedMode) },
                  )

              if (!fixOutcome.applied) {
                emit(
                    phase = AutoFixPhase.AUTO_FIXING,
                    text = fixOutcome.reason,
                    attempt = attempt,
                    mode = plan.detectedMode,
                    logEntry = "Stopped auto-fix: ${fixOutcome.reason}",
                )
                break
              }

              plan = ProjectAutoConfigAnalyzer.analyze(context, currentProjectRoot)
            }

            // Recompute final state and save verified autoconfig_state.json if clean
            val finalPlan = ProjectAutoConfigAnalyzer.analyze(context, currentProjectRoot)
            val activeBuildModeStr = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE"
            val activeNdk =
                if (activeBuildModeStr == "OFFLINE_NDK") finalPlan.inventory.activeOfflineNdk
                else finalPlan.inventory.activeOnlineNdk

            if (lastInitSuccess) {
              ProjectAutoConfigAnalyzer.saveState(
                  projectRoot = currentProjectRoot,
                  plan = finalPlan,
                  configuredBuildMode = activeBuildModeStr,
                  jdkVersion = finalPlan.inventory.activeJdkMajor?.toString(),
                  gradleVersion = finalPlan.inventory.activeGradleVersion,
                  ndkVersion = activeNdk,
                  dontAskAgain = false,
              )
              val successResult =
                  AutoFixResult(
                      success = true,
                      projectRoot = currentProjectRoot,
                      detectedMode = finalPlan.detectedMode,
                      configuredBuildMode = activeBuildModeStr,
                      attemptsUsed = currentAttempt,
                      installedPackages = installedPackages.distinct(),
                      appliedFixes = appliedFixes.distinct(),
                      modifiedFiles = modifiedFiles.toList(),
                      backupDir = backupDirPath,
                      remainingError = null,
                      diagnosticReport = buildDiagnosticReport(finalPlan, appliedFixes, installedPackages, null),
                      canHandOffToAiAgent = false,
                      suggestFolderRename = false,
                  )
              _liveState.value =
                  _liveState.value.copy(
                      isRunning = false,
                      phase = AutoFixPhase.READY,
                      statusText = "Project Configured & Ready",
                      lastResult = successResult,
                      needsAttention = false,
                      downloadProgress = null,
                  )
              onStep?.invoke(AutoFixStepProgress(AutoFixPhase.READY, "Project Configured & Ready", currentAttempt, boundedMaxAttempts))
              return@withLock successResult
            } else {
              val extractedSummary =
                  lastErrorText?.let { raw ->
                    val ext = BuildLogErrorExtractor.extractErrors(raw, maxErrorLines = 18, maxTailLines = 30)
                    val filteredExtracted = ext.extractedErrors.filterNot {
                      it.startsWith("CONFIGURE SUCCESSFUL") || it.startsWith("BUILD SUCCESSFUL")
                    }
                    when {
                      filteredExtracted.isNotEmpty() -> filteredExtracted.joinToString("\n")
                      else -> {
                        val cleanedLines =
                            raw.lines().filterNot { ln ->
                              val t = ln.trim()
                              t.isBlank() ||
                                  t.startsWith("CONFIGURE SUCCESSFUL") ||
                                  t.startsWith("BUILD SUCCESSFUL") ||
                                  t.startsWith("=== Gradle Tooling Output")
                            }
                        if (cleanedLines.isNotEmpty()) cleanedLines.take(20).joinToString("\n")
                        else ext.summary
                      }
                    }
                  }?.takeIf { it.isNotBlank() } ?: lastErrorText
              if (!suggestFolderRename && ProjectPathSanitizer.hasPathOrRootNameRejectionError(lastErrorText.orEmpty())) {
                suggestFolderRename = true
              }
              val report = buildDiagnosticReport(finalPlan, appliedFixes, installedPackages, extractedSummary ?: lastErrorText)
              val failResult =
                  AutoFixResult(
                      success = false,
                      projectRoot = currentProjectRoot,
                      detectedMode = finalPlan.detectedMode,
                      configuredBuildMode = activeBuildModeStr,
                      attemptsUsed = currentAttempt,
                      installedPackages = installedPackages.distinct(),
                      appliedFixes = appliedFixes.distinct(),
                      modifiedFiles = modifiedFiles.toList(),
                      backupDir = backupDirPath,
                      remainingError = extractedSummary ?: lastErrorText,
                      diagnosticReport = report,
                      canHandOffToAiAgent = true,
                      suggestFolderRename = suggestFolderRename,
                  )
              _liveState.value =
                  _liveState.value.copy(
                      isRunning = false,
                      phase = AutoFixPhase.FAILED,
                      statusText = "Auto-fix paused — Hand off to AI Agent or review error",
                      lastResult = failResult,
                      needsAttention = true,
                      downloadProgress = null,
                  )
              onStep?.invoke(AutoFixStepProgress(AutoFixPhase.FAILED, "Needs Attention", currentAttempt, boundedMaxAttempts))
              return@withLock failResult
            }
          } catch (c: CancellationException) {
            val cancelResult =
                AutoFixResult(
                    success = false,
                    projectRoot = currentProjectRoot,
                    detectedMode = _liveState.value.detectedMode ?: DetectedBuildMode.GRADLE_ANDROID,
                    configuredBuildMode = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE",
                    attemptsUsed = currentAttempt,
                    installedPackages = installedPackages.distinct(),
                    appliedFixes = appliedFixes.distinct(),
                    modifiedFiles = modifiedFiles.toList(),
                    backupDir = backupDirPath,
                    remainingError = "Cancelled by user.",
                    diagnosticReport = "Auto-Configure & Fix was cancelled.",
                    canHandOffToAiAgent = false,
                    cancelled = true,
                )
            _liveState.value =
                _liveState.value.copy(
                    isRunning = false,
                    phase = AutoFixPhase.CANCELLED,
                    statusText = "Cancelled",
                    lastResult = cancelResult,
                    downloadProgress = null,
                )
            return@withLock cancelResult
          } catch (t: Throwable) {
            log.error("Unexpected error in ProjectAutoFixOrchestrator", t)
            val errResult =
                AutoFixResult(
                    success = false,
                    projectRoot = currentProjectRoot,
                    detectedMode = _liveState.value.detectedMode ?: DetectedBuildMode.GRADLE_ANDROID,
                    configuredBuildMode = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE",
                    attemptsUsed = currentAttempt,
                    installedPackages = installedPackages.distinct(),
                    appliedFixes = appliedFixes.distinct(),
                    modifiedFiles = modifiedFiles.toList(),
                    backupDir = backupDirPath,
                    remainingError = t.message ?: t.javaClass.simpleName,
                    diagnosticReport = t.stackTraceToString().take(3000),
                    canHandOffToAiAgent = true,
                )
            _liveState.value =
                _liveState.value.copy(
                    isRunning = false,
                    phase = AutoFixPhase.FAILED,
                    statusText = "Error: ${t.message ?: t.javaClass.simpleName}",
                    lastResult = errResult,
                    needsAttention = true,
                    downloadProgress = null,
                )
            return@withLock errResult
          }
        }
      }

  // ---------------------------------------------------------------------------
  // Pre-Flight Plan Application
  // ---------------------------------------------------------------------------

  private suspend fun applyPreFlightPlan(
      context: Context,
      projectRoot: File,
      plan: ProjectToolchainPlan,
      allowDownloads: Boolean,
      backupSession: BackupSession,
      installedPackages: MutableList<String>,
      appliedFixes: MutableList<String>,
      modifiedFiles: MutableSet<String>,
      emit: (AutoFixPhase, String, DownloadProgress?, String?) -> Unit,
  ) {
    if (plan.detectedMode == DetectedBuildMode.OFFLINE_NDK) {
      // Flip Offline NDK switch ON & sleep Gradle
      if (!BuildPreferences.isOfflineNdkBuild) {
        ToolchainLifecycleManager.applyBuildModeAndSync(context, offlineNdk = true, restartGradleServiceIfNeeded = false)
        appliedFixes.add("Switched IDE Build Mode to OFFLINE_NDK")
        emit(AutoFixPhase.CONFIGURING, "Switched to Offline NDK Mode", null, "Enabled Offline NDK Mode (Gradle tooling asleep)")
      }

      if (plan.inventory.installedOfflineNdks.isEmpty() && allowDownloads) {
        emit(AutoFixPhase.DOWNLOADING, "Provisioning Offline NDK (aide_ndk_arm64)…", null, "Installing Offline NDK")
        val res =
            ToolchainPackageManager.installPackage(context, "offline_ndk", "aide_ndk_arm64") { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading Offline NDK (${prog.percentage}%)…", prog, null)
            }
        if (res.success) {
          installedPackages.add("offline_ndk:${res.version}")
          appliedFixes.add("Installed Offline NDK ${res.version}")
          emit(AutoFixPhase.CONFIGURING, "Offline NDK ${res.version} ready", null, "Installed Offline NDK ${res.version}")
        }
      }

      // Ensure Offline NDK chmod +x and AAPT2 + android.jar
      NdkResolver.resolveOfflineNdk(projectRoot)?.dir?.let { ndkDir ->
        ToolchainPackageManager.ensureNdkExecutables(ndkDir)
        ToolchainPackageManager.setActiveOfflineNdk(ndkDir.name)
      }
      if (!plan.inventory.aapt2Ready) {
        val aaptRes = ToolchainPackageManager.installPackage(context, "aapt2", "arm64")
        if (aaptRes.success) {
          installedPackages.add("aapt2:arm64")
          appliedFixes.add("Extracted ARM64 AAPT2")
        }
      }
      runCatching { ToolsManager.extractAndroidJar() }

      // Normalize unsupported Application.mk APP_ABI if detected
      val unsupportedAbis = plan.requirements.appAbi.filter { it !in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "all") }
      if (unsupportedAbis.isNotEmpty()) {
        for (rel in plan.requirements.applicationMkPaths) {
          val mk = File(projectRoot, rel)
          if (mk.isFile && normalizeApplicationMkAbi(mk, backupSession)) {
            modifiedFiles.add(rel)
            appliedFixes.add("Normalized APP_ABI in $rel")
            emit(AutoFixPhase.CONFIGURING, "Normalized APP_ABI in $rel", null, "Updated $rel APP_ABI -> arm64-v8a armeabi-v7a")
          }
        }
      }

      fixInvalidResourceFilenames(projectRoot, backupSession, appliedFixes, modifiedFiles, emit)
      return
    }

    // GRADLE_ANDROID or GRADLE_HYBRID_NDK
    if (BuildPreferences.isOfflineNdkBuild) {
      ToolchainLifecycleManager.applyBuildModeAndSync(context, offlineNdk = false, restartGradleServiceIfNeeded = true)
      appliedFixes.add("Switched IDE Build Mode to GRADLE")
      emit(AutoFixPhase.CONFIGURING, "Switched to Gradle Mode", null, "Disabled Offline NDK Mode (Gradle Mode active)")
    }

    // Download missing packages in dependency order
    if (allowDownloads && plan.missingPackages.isNotEmpty()) {
      for (pkg in plan.missingPackages) {
        currentCoroutineContext().ensureActive()
        emit(AutoFixPhase.DOWNLOADING, "Installing ${pkg.displayName}…", null, "Provisioning ${pkg.displayName}")
        val res =
            ToolchainPackageManager.installPackage(context, pkg.category, pkg.version) { prog ->
              val label =
                  if (prog.percentage > 0) "Downloading ${pkg.displayName} (${prog.percentage}%)…"
                  else "${prog.phase}…"
              emit(AutoFixPhase.DOWNLOADING, label, prog, null)
            }
        if (res.success) {
          installedPackages.add("${pkg.category}:${res.version}")
          appliedFixes.add("Installed ${pkg.displayName}")
          emit(AutoFixPhase.CONFIGURING, "Installed ${pkg.displayName}", null, "Installed ${pkg.displayName} -> ${res.installPath ?: "ready"}")
        } else {
          emit(AutoFixPhase.CONFIGURING, "Warning: ${pkg.displayName} install failed: ${res.message}", null, "Warning: ${pkg.displayName}: ${res.message}")
        }
      }
    }

    // Auto-accept SDK licenses
    if (ToolchainPackageManager.ensureSdkLicensesAccepted()) {
      if (!plan.inventory.sdkLicensesAccepted) {
        appliedFixes.add("Accepted Android SDK licenses")
        emit(AutoFixPhase.CONFIGURING, "SDK licenses accepted", null, "Wrote standard SDK licenses in \$ANDROID_HOME/licenses")
      }
    }

    // Select compatible JDK, Gradle, Online NDK
    val targetJdkStr = plan.targetVersions.targetJdkMajor.toString()
    val targetGradleStr = plan.targetVersions.targetGradleVersion
    val targetNdkStr =
        if (plan.detectedMode == DetectedBuildMode.GRADLE_HYBRID_NDK) {
          plan.requirements.ndkVersion
              ?: MultiVersionToolchainManager.listInstalledOnlineNdks(false).firstOrNull()?.version
        } else null

    val settingsRes =
        ToolchainPackageManager.applyToolchainSettings(
            context = context,
            buildMode = "GRADLE",
            jdkVersion = targetJdkStr,
            gradleVersion = targetGradleStr,
            ndkVersion = targetNdkStr,
            applyArm64Aapt2 = false,
            updateLocalProperties = false,
            projectRoot = projectRoot,
        )
    settingsRes.appliedActions.forEach { act ->
      if (!act.contains("is not installed", ignoreCase = true)) {
        appliedFixes.add(act)
      }
    }

    // Patch local.properties cleanly (sdk.dir, NO deprecated ndk.dir on AGP 8+)
    val agpMajor = ToolchainCompatibilityMatrix.parseMajorMinor(plan.requirements.agpVersion)?.first
    val localPropsFile = File(projectRoot, "local.properties")
    backupSession.snapshotFile(localPropsFile)
    if (ToolchainPackageManager.writeCleanLocalProperties(projectRoot, agpMajor)) {
      modifiedFiles.add("local.properties")
      appliedFixes.add("Configured local.properties (sdk.dir)")
      emit(AutoFixPhase.CONFIGURING, "Updated local.properties", null, "Configured local.properties")
    }

    // Patch gradle.properties cleanly (ARM64 aapt2 + phone-safe JVM heap + org.gradle.java.home + suppressUnsupportedCompileSdk)
    val aapt2Path = ToolchainPackageManager.resolveExistingArm64Aapt2(context)?.absolutePath
    val effectiveJdkHome = MultiVersionToolchainManager.resolveJdkForMajorVersion(plan.targetVersions.targetJdkMajor)
        ?: MultiVersionToolchainManager.getActiveJdkHome()
    val gradlePropsFile = File(projectRoot, "gradle.properties")
    backupSession.snapshotFile(gradlePropsFile)
    if (ToolchainPackageManager.patchGradlePropertiesAapt2AndHeap(
            projectRoot = projectRoot,
            aapt2Path = aapt2Path,
            jdkHome = effectiveJdkHome,
            compileSdk = plan.requirements.compileSdk,
            agpVersion = plan.requirements.agpVersion,
        )
    ) {
      modifiedFiles.add("gradle.properties")
      appliedFixes.add("Configured gradle.properties (ARM64 AAPT2 + safe heap)")
      emit(AutoFixPhase.CONFIGURING, "Updated gradle.properties", null, "Configured gradle.properties (AAPT2 + JVM heap)")
    }

    // Align gradle-wrapper.properties if existing wrapper is older than AGP target Gradle
    val wrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
    if (wrapperProps.isFile) {
      val currentWrapperVer = plan.requirements.gradleWrapperVersion
      val targetVer = plan.targetVersions.targetGradleVersion
      if (currentWrapperVer == null ||
          ToolchainCompatibilityMatrix.compareVersions(currentWrapperVer, plan.targetVersions.compatibilityRule.minGradle) < 0
      ) {
        backupSession.snapshotFile(wrapperProps)
        if (updateWrapperDistributionUrl(wrapperProps, targetVer)) {
          modifiedFiles.add("gradle/wrapper/gradle-wrapper.properties")
          appliedFixes.add("Updated gradle-wrapper.properties to Gradle $targetVer")
          emit(AutoFixPhase.CONFIGURING, "Updated gradle-wrapper.properties ($targetVer)", null, "Aligned wrapper to Gradle $targetVer")
        }
      }
    }

    // Repair missing google() / mavenCentral() or deprecated jcenter() across settings/build files
    repairRepositoriesInProject(projectRoot, backupSession, modifiedFiles, appliedFixes, emit)

    // Pre-flight Android resource filename sanity fixer (e.g. .png.jpg, spaces, uppercase, hyphens)
    fixInvalidResourceFilenames(projectRoot, backupSession, appliedFixes, modifiedFiles, emit)

    // Clean stale Gradle locks & flattened wrapper cache proactively
    runCatching {
      val report = GradleBuildCoordinator.runPreFlightHousekeeping(projectRoot)
      if (report.repairedWrapperDirs.isNotEmpty() || report.clearedLockFiles.isNotEmpty()) {
        appliedFixes.add("Cleaned stale Gradle caches/locks")
      }
    }

    // Proactively add missing AGP 8+ namespace across ALL discovered modules if manifest package is known
    if (plan.requirements.modulesMissingNamespace.isNotEmpty() && (agpMajor == null || agpMajor >= 8)) {
      for (rel in plan.requirements.modulesMissingNamespace) {
        val bf = File(projectRoot, rel)
        val pkg = resolveModuleManifestPackage(bf.parentFile) ?: plan.requirements.manifestPackage
        if (!pkg.isNullOrBlank() && injectNamespaceIntoBuildFile(bf, pkg, backupSession)) {
          modifiedFiles.add(rel)
          appliedFixes.add("Added namespace='$pkg' to $rel")
          emit(AutoFixPhase.CONFIGURING, "Added namespace to $rel", null, "Added namespace '$pkg' to $rel")
        }
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Real Project Initialization Runner
  // ---------------------------------------------------------------------------

  private data class InitOutcome(val success: Boolean, val summary: String, val errorOutput: String)

  private suspend fun executeRealInitialization(
      context: Context,
      projectRoot: File,
      mode: DetectedBuildMode,
  ): InitOutcome {
    if (mode == DetectedBuildMode.OFFLINE_NDK) {
      return executeOfflineNdkPreflightInit(context, projectRoot)
    }

    // Gradle / Gradle+NDK real initialization via GradleBuildService Tooling API
    val activity = BaseApplication.getCurrentActivity() as? ProjectHandlerActivity
    var buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService

    if (buildService == null && activity != null) {
      withContext(Dispatchers.Main) {
        if (!activity.isFinishing && !activity.isDestroyed) {
          activity.startServices()
        }
      }
      val waitStart = System.currentTimeMillis()
      while (buildService == null && System.currentTimeMillis() - waitStart < 8_000L) {
        currentCoroutineContext().ensureActive()
        delay(200L)
        buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
      }
    }

    if (buildService != null) {
      // Wait if a previous build is still finishing
      if (buildService.isBuildInProgress) {
        buildService.cancelAndWaitForIdle(3_500L)
      }
      activity?.cancelInFlightDefaultInitAndAdvanceGeneration()

      if (!buildService.isToolingServerStarted()) {
        val startedDeferred = CompletableDeferred<Boolean>()
        withContext(Dispatchers.Main) {
          buildService.startToolingServer { _ ->
            startedDeferred.complete(true)
          }
        }
        val ok = withTimeoutOrNull(18_000L) { startedDeferred.await() } ?: buildService.isToolingServerStarted()
        if (!ok && !buildService.isToolingServerStarted()) {
          return InitOutcome(false, "Tooling API server failed to start", buildService.getRecentCombinedErrorTail())
        }
      }

      val capturedLog = StringBuilder()
      buildService.clearRecentLogBuffers()
      val listener: (String) -> Unit = { line ->
        synchronized(capturedLog) {
          if (capturedLog.length < 32_000) capturedLog.appendLine(line)
        }
      }
      buildService.addSupplementalLogListener(listener)

      try {
        val distParams = resolveGradleDistributionParamsForProject(projectRoot)
        val params =
            InitializeProjectParams(
                projectRoot.absolutePath,
                distParams,
                AndroidInitializationParams.DEFAULT,
            )
        val future = buildService.initializeProject(params)
        var result: InitializeResult? = null
        var failureErr: Throwable? = null
        val doneDeferred = CompletableDeferred<Unit>()
        future.whenComplete { res, err ->
          result = res
          failureErr = err
          doneDeferred.complete(Unit)
        }
        val completed = withTimeoutOrNull(180_000L) { doneDeferred.await() }
        if (completed == null) {
          future.cancel(true)
          return InitOutcome(false, "Gradle initialization timed out", capturedLog.toString())
        }

        val fullOutput =
            buildString {
              synchronized(capturedLog) { append(capturedLog.toString()) }
              val fullSvcLog = buildService.getRecentFullOutputAndStderr()
              if (fullSvcLog.isNotBlank() && !toString().contains(fullSvcLog.take(120))) {
                appendLine()
                append(fullSvcLog)
              }
              failureErr?.let { err ->
                appendLine()
                appendLine("Exception: ${err.javaClass.name}: ${err.message}")
                appendLine(err.stackTraceToString())
              }
              result?.failure?.let { f ->
                appendLine()
                appendLine("Failure enum: ${f.name}")
              }
            }.trim()

        val okResult = result
        if (okResult != null && okResult.isSuccessful && failureErr == null) {
          // Verify BOTH Tooling API success AND actual ProjectManagerImpl workspace loading
          if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
            val (verified, setupErr) =
                activity.applyAutoConfigProjectInitializedAndVerify(okResult, fullOutput, projectRoot)
            if (!verified) {
              val combinedErr = setupErr?.takeIf { it.isNotBlank() }
                  ?: "WorkspaceModelBuilder returned null after Gradle configured cleanly."
              BuildLogErrorExtractor.writeInitLogAtomically(
                  projectRoot = projectRoot,
                  rawLog = combinedErr,
                  headerMeta = "Operation: AUTOCONFIG_GRADLE_INIT | Status: WORKSPACE_VERIFY_FAILED",
              )
              return InitOutcome(false, combinedErr.lines().firstOrNull().orEmpty().ifBlank { "Workspace setup verification failed" }, combinedErr)
            }
          } else {
            val pm = ProjectManagerImpl.getInstance()
            val proxy = Lookup.getDefault().lookup(BuildService.KEY_PROJECT_PROXY)
            if (proxy != null) {
              runCatching {
                pm.openProject(projectRoot)
                pm.cachedInitResult = okResult
                pm.setupProject(proxy)
              }.onFailure { err ->
                val combinedErr = buildString {
                  appendLine("Headless ProjectManagerImpl.setupProject failed: ${err.message}")
                  appendLine(err.stackTraceToString())
                  if (fullOutput.isNotBlank()) {
                    appendLine()
                    appendLine(fullOutput)
                  }
                }.trim()
                BuildLogErrorExtractor.writeInitLogAtomically(
                    projectRoot = projectRoot,
                    rawLog = combinedErr,
                    headerMeta = "Operation: AUTOCONFIG_GRADLE_INIT | Status: HEADLESS_SETUP_FAILED",
                )
                return InitOutcome(false, "Workspace setup failed: ${err.message}", combinedErr)
              }
              if (pm.getWorkspace() == null || pm.lastSetupError != null) {
                val combinedErr = buildString {
                  pm.lastSetupError?.let { appendLine(it) }
                  pm.lastSetupStackTrace?.let { appendLine(it) }
                  if (fullOutput.isNotBlank()) {
                    appendLine()
                    appendLine(fullOutput)
                  }
                }.trim().ifBlank { "WorkspaceModelBuilder returned null." }
                BuildLogErrorExtractor.writeInitLogAtomically(
                    projectRoot = projectRoot,
                    rawLog = combinedErr,
                    headerMeta = "Operation: AUTOCONFIG_GRADLE_INIT | Status: WORKSPACE_NULL",
                )
                return InitOutcome(false, "Workspace structure could not be loaded", combinedErr)
              }
              pm.projectInitialized = true
            }
          }
          BuildLogErrorExtractor.writeInitLogAtomically(
              projectRoot = projectRoot,
              rawLog = fullOutput.ifBlank { "Gradle Tooling API & workspace verified successfully." },
              headerMeta = "Operation: AUTOCONFIG_GRADLE_INIT | Status: SUCCESS",
          )
          return InitOutcome(true, "Gradle Tooling API & workspace verified", fullOutput)
        } else {
          BuildLogErrorExtractor.writeInitLogAtomically(
              projectRoot = projectRoot,
              rawLog = fullOutput.ifBlank { "Gradle initialization failed (${result?.failure?.name ?: "ERROR"})." },
              headerMeta = "Operation: AUTOCONFIG_GRADLE_INIT | Status: FAILED",
          )
          return InitOutcome(false, "Gradle initialization failed (${result?.failure?.name ?: "ERROR"})", fullOutput)
        }
      } finally {
        buildService.removeSupplementalLogListener(listener)
      }
    }

    // Headless CLI fallback when GradleBuildService isn't bound
    return executeGradleCliPreflight(projectRoot)
  }

  private fun executeGradleCliPreflight(projectRoot: File): InitOutcome {
    val gradleHome =
        MultiVersionToolchainManager.getActiveGradleHome()
            ?: return InitOutcome(false, "No Gradle distribution installed", "Could not install Gradle distribution")
    val gradleBin = File(gradleHome, "bin/gradle")
    gradleBin.setExecutable(true, false)
    val effectiveJdk =
        ProjectToolchainResolver.resolveEffectiveJdkHome(projectRoot) ?: Environment.JAVA_HOME
    val aapt2 = Environment.AAPT2?.absolutePath
    val cmd =
        mutableListOf(
            gradleBin.absolutePath,
            "help",
            "--no-daemon",
            "--max-workers=1",
            "--console=plain",
        )
    if (!aapt2.isNullOrBlank()) {
      cmd.add("-Pandroid.aapt2FromMavenOverride=$aapt2")
    }
    if (effectiveJdk != null && effectiveJdk.isDirectory) {
      cmd.add("-Dorg.gradle.java.home=${effectiveJdk.absolutePath}")
    }
    return try {
      val pb = ProcessBuilder(cmd).directory(projectRoot).redirectErrorStream(true)
      val env = pb.environment()
      Environment.putEnvironment(env, false)
      if (effectiveJdk != null) env["JAVA_HOME"] = effectiveJdk.absolutePath
      val proc = ProcessTreeKiller.startIsolated(pb)
      val out = proc.inputStream.bufferedReader().use { it.readText() }
      val finished = proc.waitFor(120L, TimeUnit.SECONDS)
      if (!finished) {
        ProcessTreeKiller.killProcessTree(proc, forceImmediate = true)
        return InitOutcome(false, "Gradle preflight timed out", out)
      }
      val rc = proc.exitValue()
      InitOutcome(rc == 0, if (rc == 0) "Gradle CLI preflight succeeded" else "Gradle CLI exited $rc", out)
    } catch (t: Throwable) {
      InitOutcome(false, t.message ?: "Gradle CLI error", t.stackTraceToString())
    }
  }

  private fun executeOfflineNdkPreflightInit(context: Context, projectRoot: File): InitOutcome {
    val offlineNdk = NdkResolver.resolveOfflineNdk(projectRoot)?.dir
    if (offlineNdk == null || !offlineNdk.isDirectory) {
      return InitOutcome(
          false,
          "Offline NDK missing",
          "Offline NDK not found in ${NdkResolver.getOfflineNdkBaseDir().absolutePath}",
      )
    }
    ToolchainPackageManager.ensureNdkExecutables(offlineNdk)
    ToolchainPackageManager.setActiveOfflineNdk(offlineNdk.name)

    val aapt2 = ToolchainPackageManager.resolveExistingArm64Aapt2(context)
    if (aapt2 == null || !aapt2.canExecute()) {
      return InitOutcome(false, "ARM64 AAPT2 missing or not executable", "AAPT2 Permission denied or missing")
    }

    val engine = OfflineBuildEngine()
    val contract = engine.inspectProject(projectRoot)
    if (contract == null) {
      // Allow pure Android.mk native projects even if standard Java layout isn't complete
      val hasMk =
          listOf("jni/Android.mk", "src/main/jni/Android.mk", "app/src/main/jni/Android.mk", "Android.mk")
              .any { File(projectRoot, it).isFile }
      if (!hasMk) {
        return InitOutcome(
            false,
            "Invalid Offline NDK project contract",
            "Missing AndroidManifest.xml or Android.mk in ${projectRoot.name}",
        )
      }
    }

    // Dry-run ndk-build -n if Android.mk exists
    val androidMk =
        listOf("jni/Android.mk", "src/main/jni/Android.mk", "app/src/main/jni/Android.mk", "Android.mk")
            .map { File(projectRoot, it) }
            .firstOrNull { it.isFile }
    val initLogBuf = StringBuilder()
    if (androidMk != null) {
      val ndkBuild =
          File(offlineNdk, "ndk-build").takeIf { it.isFile }
              ?: File(offlineNdk, "build/ndk-build").takeIf { it.isFile }
              ?: run {
                val msg = "Permission denied or missing ndk-build in ${offlineNdk.absolutePath}"
                BuildLogErrorExtractor.writeInitLogAtomically(projectRoot, msg, "Operation: OFFLINE_NDK_INIT | Status: FAILED")
                return InitOutcome(false, "ndk-build missing", msg)
              }
      ndkBuild.setExecutable(true, false)
      val rawNdkProjDir = if (androidMk.parentFile?.name == "jni") androidMk.parentFile?.parentFile ?: projectRoot else androidMk.parentFile ?: projectRoot
      val safeNdkProjDir = ProjectPathSanitizer.getOrCreateSafeSymlink(rawNdkProjDir)
      val safeAndroidMk =
          if (safeNdkProjDir.absolutePath != rawNdkProjDir.absolutePath) {
            val relMk = runCatching { androidMk.relativeTo(rawNdkProjDir).path }.getOrDefault(androidMk.name)
            File(safeNdkProjDir, relMk)
          } else androidMk
      val appMk = File(androidMk.parentFile, "Application.mk").takeIf { it.isFile }
      val safeAppMk =
          appMk?.let { mk ->
            if (safeNdkProjDir.absolutePath != rawNdkProjDir.absolutePath) {
              val relAppMk = runCatching { mk.relativeTo(rawNdkProjDir).path }.getOrDefault(mk.name)
              File(safeNdkProjDir, relAppMk)
            } else mk
          }
      val shBin = NdkSmokeTester(context).resolveShellBinary(offlineNdk)
      val cmd =
          mutableListOf(
              shBin,
              ndkBuild.absolutePath,
              "-n",
              "NDK_PROJECT_PATH=${safeNdkProjDir.absolutePath}",
              "APP_BUILD_SCRIPT=${safeAndroidMk.absolutePath}",
          )
      if (safeAppMk != null) {
        cmd.add("NDK_APPLICATION_MK=${safeAppMk.absolutePath}")
      }
      val (rc, out) =
          runCatching {
            val pb = ProcessBuilder(cmd).directory(safeNdkProjDir).redirectErrorStream(true)
            val env = pb.environment()
            Environment.putEnvironment(env, false)
            env.putAll(NdkResolver.getNdkEnvironment(offlineNdk))
            val proc = ProcessTreeKiller.startIsolated(pb)
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            val done = proc.waitFor(30L, TimeUnit.SECONDS)
            if (!done) {
              ProcessTreeKiller.killProcessTree(proc, forceImmediate = true)
              -1 to "ndk-build -n timed out\n$text"
            } else {
              proc.exitValue() to text
            }
          }.getOrElse { -1 to (it.message ?: "ndk-build error\n${it.stackTraceToString()}") }

      initLogBuf.appendLine(out)
      if (rc != 0) {
        BuildLogErrorExtractor.writeInitLogAtomically(
            projectRoot,
            initLogBuf.toString(),
            "Operation: OFFLINE_NDK_INIT | Status: FAILED | Exit: $rc",
        )
        return InitOutcome(false, "Offline NDK dry-run failed (exit $rc)", out)
      }
    }

    BuildLogErrorExtractor.writeInitLogAtomically(
        projectRoot,
        initLogBuf.toString().ifBlank { "Offline NDK preflight passed (${offlineNdk.name})." },
        "Operation: OFFLINE_NDK_INIT | Status: SUCCESS",
    )

    // Update active ProjectHandlerActivity UI state if open
    val activity = BaseApplication.getCurrentActivity() as? ProjectHandlerActivity
    if (activity != null && !activity.isFinishing && !activity.isDestroyed) {
      scope.launch(Dispatchers.Main) {
        if (!activity.isFinishing && !activity.isDestroyed) {
          activity.notifyAutoConfigOfflineReady()
        }
      }
    }
    return InitOutcome(true, "Offline NDK preflight passed (${offlineNdk.name})", "")
  }

  // ---------------------------------------------------------------------------
  // Deterministic Auto-Fix Classifier & Patcher (Rules A–L)
  // ---------------------------------------------------------------------------

  private data class FixOutcome(val applied: Boolean, val reason: String)

  private suspend fun classifyAndApplyFix(
      context: Context,
      projectRoot: File,
      plan: ProjectToolchainPlan,
      rawError: String,
      allowDownloads: Boolean,
      allowFolderRename: Boolean = false,
      backupSession: BackupSession,
      appliedSignatures: MutableSet<String>,
      installedPackages: MutableList<String>,
      appliedFixes: MutableList<String>,
      modifiedFiles: MutableSet<String>,
      onProjectRenamed: (File) -> Unit = {},
      onSuggestFolderRename: () -> Unit = {},
      emit: (AutoFixPhase, String, DownloadProgress?, String?) -> Unit,
  ): FixOutcome {
    val lower = rawError.lowercase(Locale.ROOT)

    fun trySignature(category: String, signature: String, fixId: String): Boolean {
      val hash = sha256("$category|$signature|$fixId")
      return appliedSignatures.add(hash)
    }

    // Rule A: Build Mode Mismatch
    val missingGradleProject =
        lower.contains("settings.gradle") ||
            lower.contains("not a valid gradle project") ||
            (lower.contains("plugin") && lower.contains("not found") && plan.requirements.hasAndroidMk)
    if (!BuildPreferences.isOfflineNdkBuild && missingGradleProject && plan.requirements.hasAndroidMk) {
      if (!trySignature("RULE_A", "switch_offline_ndk", "mode_offline")) {
        return FixOutcome(false, "Anti-loop guard: Rule A already applied.")
      }
      ToolchainLifecycleManager.applyBuildModeAndSync(context, offlineNdk = true, restartGradleServiceIfNeeded = false)
      appliedFixes.add("Rule A: Switched to OFFLINE_NDK mode")
      emit(AutoFixPhase.AUTO_FIXING, "Rule A: Switched to Offline NDK mode", null, "Rule A: Switched to Offline NDK mode")
      return FixOutcome(true, "Switched to Offline NDK")
    }
    if (BuildPreferences.isOfflineNdkBuild && plan.requirements.hasGradleRoot && plan.requirements.hasAndroidGradlePlugin) {
      if (!trySignature("RULE_A", "switch_gradle", "mode_gradle")) {
        return FixOutcome(false, "Anti-loop guard: Rule A already applied.")
      }
      ToolchainLifecycleManager.applyBuildModeAndSync(context, offlineNdk = false, restartGradleServiceIfNeeded = true)
      appliedFixes.add("Rule A: Switched to GRADLE mode")
      emit(AutoFixPhase.AUTO_FIXING, "Rule A: Switched to Gradle mode", null, "Rule A: Switched to Gradle mode")
      return FixOutcome(true, "Switched to Gradle mode")
    }

    // Rule B: Missing / Wrong JDK
    val classMajorMatch = Regex("""unsupported class file major version\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawError)
    val requiresJavaMatch = Regex("""requires? java\s*(\d+)|requires? running on a java\s*(\d+)|java\s*(\d+)\s*or\s*(?:higher|later|newer)""", RegexOption.IGNORE_CASE).find(rawError)
    val isJdkError =
        classMajorMatch != null ||
            requiresJavaMatch != null ||
            lower.contains("invalid source release") ||
            lower.contains("android gradle plugin requires java") ||
            lower.contains("incompatible because this component declares a component, compatible with java")
    if (isJdkError) {
      val desiredMajor =
          classMajorMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { classFileMajorToJdk(it) }
              ?: requiresJavaMatch?.let { m ->
                listOfNotNull(m.groupValues.getOrNull(1), m.groupValues.getOrNull(2), m.groupValues.getOrNull(3))
                    .firstOrNull { it.isNotBlank() }?.toIntOrNull()
              }
              ?: if (lower.contains("17")) 17 else if (lower.contains("21")) 21 else plan.targetVersions.targetJdkMajor
      val clampedMajor = when {
        desiredMajor >= 21 -> 21
        desiredMajor >= 17 -> 17
        else -> 11
      }
      if (!trySignature("RULE_B", "jdk_$clampedMajor", "select_or_install_jdk_$clampedMajor")) {
        return FixOutcome(false, "Anti-loop guard: Rule B (JDK $clampedMajor) already attempted.")
      }
      if (MultiVersionToolchainManager.resolveJdkForMajorVersion(clampedMajor) == null && allowDownloads) {
        emit(AutoFixPhase.DOWNLOADING, "Rule B: Installing OpenJDK $clampedMajor…", null, "Rule B: Installing OpenJDK $clampedMajor")
        val dl =
            ToolchainPackageManager.installPackage(context, "jdk", clampedMajor.toString()) { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading OpenJDK $clampedMajor (${prog.percentage}%)…", prog, null)
            }
        if (dl.success) installedPackages.add("jdk:$clampedMajor")
      }
      val jdkHome = MultiVersionToolchainManager.resolveJdkForMajorVersion(clampedMajor)
      if (jdkHome != null) {
        MultiVersionToolchainManager.setActiveJdk(jdkHome)
        val gradleProps = File(projectRoot, "gradle.properties")
        backupSession.snapshotFile(gradleProps)
        if (ToolchainPackageManager.patchGradlePropertiesAapt2AndHeap(projectRoot, Environment.AAPT2?.absolutePath, jdkHome)) {
          modifiedFiles.add("gradle.properties")
        }
        restartToolingServerSafe()
        appliedFixes.add("Rule B: Applied JDK $clampedMajor (${jdkHome.name})")
        emit(AutoFixPhase.AUTO_FIXING, "Rule B: Switched active JDK to $clampedMajor", null, "Rule B: Switched to JDK $clampedMajor & restarted daemon")
        return FixOutcome(true, "Applied JDK $clampedMajor")
      }
    }

    // Rule C: Gradle Version Mismatch / Corrupt Wrapper / bcprov JAR instrumentation
    val minGradleMatch = Regex("""minimum supported gradle version is\s*([0-9]+(?:\.[0-9]+)+)""", RegexOption.IGNORE_CASE).find(rawError)
    val isGradleMismatch =
        minGradleMatch != null ||
            lower.contains("could not install gradle distribution") ||
            lower.contains("gradlewrappermain") ||
            lower.contains("a gradle distribution must contain exactly one subdirectory") ||
            (lower.contains("failed to create jar file") && lower.contains("bcprov")) ||
            lower.contains("is not compatible with gradle")
    if (isGradleMismatch) {
      val desiredGradle =
          minGradleMatch?.groupValues?.getOrNull(1)
              ?: plan.targetVersions.targetGradleVersion
      if (!trySignature("RULE_C", "gradle_$desiredGradle", "fix_gradle_$desiredGradle")) {
        return FixOutcome(false, "Anti-loop guard: Rule C (Gradle $desiredGradle) already attempted.")
      }
      runCatching {
        val gHome = Environment.GRADLE_USER_HOME ?: File(Environment.HOME, ".gradle")
        GradleBuildCoordinator.repairFlattenedWrapperDistributions(gHome)
        GradleBuildCoordinator.clearStaleJarCacheLocks(gHome)
      }
      if (MultiVersionToolchainManager.resolveGradleHome(desiredGradle) == null && allowDownloads) {
        emit(AutoFixPhase.DOWNLOADING, "Rule C: Downloading Gradle $desiredGradle…", null, "Rule C: Installing Gradle $desiredGradle")
        val dl =
            ToolchainPackageManager.installPackage(context, "gradle", desiredGradle) { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading Gradle $desiredGradle (${prog.percentage}%)…", prog, null)
            }
        if (dl.success) installedPackages.add("gradle:$desiredGradle")
      }
      val activated = MultiVersionToolchainManager.setActiveGradle(desiredGradle)
      val wrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
      if (wrapperProps.isFile) {
        backupSession.snapshotFile(wrapperProps)
        if (updateWrapperDistributionUrl(wrapperProps, desiredGradle)) {
          modifiedFiles.add("gradle/wrapper/gradle-wrapper.properties")
        }
      }
      if (activated || wrapperProps.isFile) {
        appliedFixes.add("Rule C: Configured Gradle $desiredGradle")
        emit(AutoFixPhase.AUTO_FIXING, "Rule C: Switched Gradle to $desiredGradle", null, "Rule C: Configured Gradle $desiredGradle")
        return FixOutcome(true, "Configured Gradle $desiredGradle")
      }
    }

    // Rule D: Missing Online NDK / Wrong ndkVersion / [CXX1104]
    val ndkReqMatch =
        Regex("""no version of ndk matched the requested version\s*([0-9]+(?:\.[0-9]+)+)""", RegexOption.IGNORE_CASE).find(rawError)
            ?: Regex("""ndkVersion\s*["']([0-9]+(?:\.[0-9]+)+)["']""", RegexOption.IGNORE_CASE).find(rawError)
    val isNdkError =
        ndkReqMatch != null ||
            lower.contains("did not have a source.properties") ||
            lower.contains("ndk not configured") ||
            lower.contains("[cxx1104]") ||
            lower.contains("no toolchains found in the ndk toolchains folder")
    if (isNdkError) {
      val requestedNdk = ndkReqMatch?.groupValues?.getOrNull(1) ?: plan.requirements.ndkVersion
      val sigKey = requestedNdk ?: "online_ndk"
      if (!trySignature("RULE_D", sigKey, "fix_ndk_$sigKey")) {
        return FixOutcome(false, "Anti-loop guard: Rule D ($sigKey) already attempted.")
      }
      var resolvedNdkVer: String? = null
      if (!requestedNdk.isNullOrBlank()) {
        val exactDir = File(NdkResolver.getOnlineSdkNdkBaseDir(), requestedNdk)
        if (exactDir.isDirectory && File(exactDir, "source.properties").isFile) {
          resolvedNdkVer = requestedNdk
        } else if (allowDownloads) {
          emit(AutoFixPhase.DOWNLOADING, "Rule D: Downloading Online NDK $requestedNdk…", null, "Rule D: Downloading Online NDK $requestedNdk")
          val dl =
              ToolchainPackageManager.installPackage(context, "online_ndk", requestedNdk) { prog ->
                emit(AutoFixPhase.DOWNLOADING, "Downloading NDK $requestedNdk (${prog.percentage}%)…", prog, null)
              }
          if (dl.success) {
            installedPackages.add("online_ndk:${dl.version}")
            resolvedNdkVer = dl.version
          }
        }
      }
      if (resolvedNdkVer == null) {
        resolvedNdkVer = MultiVersionToolchainManager.listInstalledOnlineNdks(false).firstOrNull()?.version
      }
      if (resolvedNdkVer == null && allowDownloads) {
        val fallbackVer = plan.targetVersions.defaultNdkVersion ?: ToolchainCompatibilityMatrix.DEFAULT_STABLE_NDK
        val dl =
            ToolchainPackageManager.installPackage(context, "online_ndk", fallbackVer) { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading NDK $fallbackVer (${prog.percentage}%)…", prog, null)
            }
        if (dl.success) {
          installedPackages.add("online_ndk:${dl.version}")
          resolvedNdkVer = dl.version
        }
      }
      if (resolvedNdkVer != null) {
        MultiVersionToolchainManager.setActiveOnlineNdk(resolvedNdkVer)
        val agpMaj = ToolchainCompatibilityMatrix.parseMajorMinor(plan.requirements.agpVersion)?.first
        val localProps = File(projectRoot, "local.properties")
        backupSession.snapshotFile(localProps)
        if (ToolchainPackageManager.writeCleanLocalProperties(projectRoot, agpMaj)) {
          modifiedFiles.add("local.properties")
        }
        // Align ndkVersion in module build.gradle* if mismatched
        if (requestedNdk != null && requestedNdk != resolvedNdkVer) {
          alignNdkVersionInProject(projectRoot, resolvedNdkVer, backupSession, modifiedFiles)
        }
        appliedFixes.add("Rule D: Configured Online NDK $resolvedNdkVer")
        emit(AutoFixPhase.AUTO_FIXING, "Rule D: Bound Online NDK $resolvedNdkVer", null, "Rule D: Activated Online NDK $resolvedNdkVer")
        return FixOutcome(true, "Configured Online NDK $resolvedNdkVer")
      }
    }

    // Rule E: Missing SDK Platform / Build-Tools / Licenses
    val missingPlatformMatch = Regex("""failed to find target with hash string ['"]android-(\d+)['"]""", RegexOption.IGNORE_CASE).find(rawError)
    val missingBtMatch = Regex("""failed to find build tools revision\s*([0-9]+\.[0-9]+\.[0-9]+)""", RegexOption.IGNORE_CASE).find(rawError)
    val missingLicense = lower.contains("not accepted the license agreements")
    if (missingPlatformMatch != null || missingBtMatch != null || missingLicense) {
      val api = missingPlatformMatch?.groupValues?.getOrNull(1)
      val bt = missingBtMatch?.groupValues?.getOrNull(1)
      val sig = "sdk:${api.orEmpty()}|bt:${bt.orEmpty()}|lic:$missingLicense"
      if (!trySignature("RULE_E", sig, "fix_sdk_components")) {
        return FixOutcome(false, "Anti-loop guard: Rule E ($sig) already attempted.")
      }
      ToolchainPackageManager.ensureSdkLicensesAccepted()
      appliedFixes.add("Rule E: Accepted Android SDK licenses")
      if (api != null && allowDownloads) {
        emit(AutoFixPhase.DOWNLOADING, "Rule E: Downloading SDK Platform $api…", null, "Rule E: Installing SDK Platform android-$api")
        val dl =
            ToolchainPackageManager.installPackage(context, "sdk_platform", api) { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading SDK $api (${prog.percentage}%)…", prog, null)
            }
        if (dl.success) {
          installedPackages.add("sdk_platform:android-$api")
          appliedFixes.add("Rule E: Installed SDK Platform android-$api")
        }
      }
      if (bt != null && allowDownloads) {
        emit(AutoFixPhase.DOWNLOADING, "Rule E: Downloading Build-Tools $bt…", null, "Rule E: Installing Build-Tools $bt")
        val dl =
            ToolchainPackageManager.installPackage(context, "build_tools", bt) { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading Build-Tools $bt (${prog.percentage}%)…", prog, null)
            }
        if (dl.success) {
          installedPackages.add("build_tools:$bt")
          appliedFixes.add("Rule E: Installed Build-Tools $bt")
        }
      }
      emit(AutoFixPhase.AUTO_FIXING, "Rule E: SDK platforms/licenses updated", null, "Rule E: SDK platforms/licenses ready")
      return FixOutcome(true, "Fixed SDK / Build-Tools / Licenses")
    }

    // Rule F: ARM64 AAPT2 Crash / API 35+ Resource Overlap
    val isAapt2Error =
        lower.contains("aapt2 daemon startup failed") ||
            lower.contains("exec format error") ||
            lower.contains("res_table_type_type entry offsets overlap") ||
            lower.contains("failed to load include path") ||
            (lower.contains("aapt2") && (lower.contains("failed") || lower.contains("permission denied")))
    if (isAapt2Error) {
      if (!trySignature("RULE_F", "aapt2_arm64", "bind_arm64_aapt2")) {
        return FixOutcome(false, "Anti-loop guard: Rule F (AAPT2) already attempted.")
      }
      val aaptRes = ToolchainPackageManager.installPackage(context, "aapt2", "arm64")
      val aaptPath = aaptRes.installPath ?: Environment.AAPT2?.absolutePath
      if (aaptPath != null) {
        val gp = File(projectRoot, "gradle.properties")
        backupSession.snapshotFile(gp)
        if (ToolchainPackageManager.patchGradlePropertiesAapt2AndHeap(projectRoot, aaptPath, MultiVersionToolchainManager.getActiveJdkHome())) {
          modifiedFiles.add("gradle.properties")
        }
        appliedFixes.add("Rule F: Bound ARM64 AAPT2 ($aaptPath)")
        emit(AutoFixPhase.AUTO_FIXING, "Rule F: Bound ARM64 AAPT2 override", null, "Rule F: Re-extracted & bound ARM64 AAPT2")
        return FixOutcome(true, "Bound ARM64 AAPT2")
      }
    }

    // Rule G: Missing local.properties / sdk.dir
    if (lower.contains("sdk location not found") || lower.contains("define a valid sdk location")) {
      if (!trySignature("RULE_G", "local_properties", "write_sdk_dir")) {
        return FixOutcome(false, "Anti-loop guard: Rule G already attempted.")
      }
      val agpMaj = ToolchainCompatibilityMatrix.parseMajorMinor(plan.requirements.agpVersion)?.first
      val lp = File(projectRoot, "local.properties")
      backupSession.snapshotFile(lp)
      ToolchainPackageManager.writeCleanLocalProperties(projectRoot, agpMaj)
      modifiedFiles.add("local.properties")
      appliedFixes.add("Rule G: Wrote local.properties sdk.dir")
      emit(AutoFixPhase.AUTO_FIXING, "Rule G: Repaired local.properties", null, "Rule G: Wrote sdk.dir to local.properties")
      return FixOutcome(true, "Wrote local.properties")
    }

    // Rule H: Phone OOM / Daemon Crash
    if (lower.contains("outofmemoryerror") ||
        lower.contains("gradle build daemon disappeared unexpectedly") ||
        lower.contains("metaspace") ||
        lower.contains("java heap space") ||
        lower.contains("gc overhead limit exceeded")
    ) {
      if (!trySignature("RULE_H", "oom_daemon", "tune_heap_stop_daemons")) {
        return FixOutcome(false, "Anti-loop guard: Rule H (OOM/Daemon) already attempted.")
      }
      ToolchainLifecycleManager.stopGradleDaemonsAwait(context)
      val gp = File(projectRoot, "gradle.properties")
      backupSession.snapshotFile(gp)
      if (ToolchainPackageManager.patchGradlePropertiesAapt2AndHeap(
              projectRoot = projectRoot,
              aapt2Path = Environment.AAPT2?.absolutePath,
              jdkHome = MultiVersionToolchainManager.getActiveJdkHome(),
              forceHeapTuning = true,
          )
      ) {
        modifiedFiles.add("gradle.properties")
      }
      appliedFixes.add("Rule H: Stopped stale daemons & tuned phone-safe JVM heap (-Xmx1024m)")
      emit(AutoFixPhase.AUTO_FIXING, "Rule H: Tuned JVM heap & stopped daemons", null, "Rule H: Applied -Xmx1024m -XX:MaxMetaspaceSize=384m")
      return FixOutcome(true, "Tuned JVM heap & stopped daemons")
    }

    // Rule I: AGP 8+ Missing namespace / AGP 9+ Built-in Kotlin conflict
    if (lower.contains("namespace not specified")) {
      if (!trySignature("RULE_I_NS", "missing_namespace", "inject_namespace")) {
        return FixOutcome(false, "Anti-loop guard: Rule I (namespace) already attempted.")
      }
      var patchedAny = false
      for (rel in plan.requirements.modulesMissingNamespace) {
        val bf = File(projectRoot, rel)
        val pkg = resolveModuleManifestPackage(bf.parentFile) ?: plan.requirements.manifestPackage
        if (pkg != null && injectNamespaceIntoBuildFile(bf, pkg, backupSession)) {
          modifiedFiles.add(rel)
          appliedFixes.add("Rule I: Added namespace='$pkg' to $rel")
          patchedAny = true
        }
      }
      if (patchedAny) {
        emit(AutoFixPhase.AUTO_FIXING, "Rule I: Added AGP 8+ namespace", null, "Rule I: Injected namespace into module build.gradle")
        return FixOutcome(true, "Injected namespace")
      }
    }
    if (lower.contains("cannot add extension with name 'kotlin'") ||
        (lower.contains("org.jetbrains.kotlin.android") && lower.contains("already"))
    ) {
      if (!trySignature("RULE_I_KT", "agp9_kotlin", "guard_kotlin_android_plugin")) {
        return FixOutcome(false, "Anti-loop guard: Rule I (AGP 9 Kotlin) already attempted.")
      }
      if (guardRedundantKotlinAndroidPlugin(projectRoot, backupSession, modifiedFiles)) {
        appliedFixes.add("Rule I: Commented redundant org.jetbrains.kotlin.android for AGP 9+")
        emit(AutoFixPhase.AUTO_FIXING, "Rule I: Resolved AGP 9+ built-in Kotlin conflict", null, "Rule I: Guarded redundant kotlin.android plugin")
        return FixOutcome(true, "Guarded AGP 9+ kotlin.android plugin")
      }
    }

    // Rule J: Offline NDK Permissions / ABI / Script Paths
    if (plan.detectedMode == DetectedBuildMode.OFFLINE_NDK &&
        (lower.contains("permission denied") || lower.contains("app_abi") || lower.contains("app_build_script") || lower.contains("no rule to make target"))
    ) {
      if (!trySignature("RULE_J", "offline_ndk_fix", "chmod_and_abi")) {
        return FixOutcome(false, "Anti-loop guard: Rule J already attempted.")
      }
      NdkResolver.resolveOfflineNdk(projectRoot)?.dir?.let { ndkDir ->
        ToolchainPackageManager.ensureNdkExecutables(ndkDir)
      }
      for (rel in plan.requirements.applicationMkPaths) {
        val mk = File(projectRoot, rel)
        if (mk.isFile && normalizeApplicationMkAbi(mk, backupSession)) {
          modifiedFiles.add(rel)
        }
      }
      appliedFixes.add("Rule J: Repaired Offline NDK binary permissions & APP_ABI")
      emit(AutoFixPhase.AUTO_FIXING, "Rule J: Fixed NDK permissions & ABI", null, "Rule J: Applied chmod +x & normalized APP_ABI")
      return FixOutcome(true, "Repaired Offline NDK permissions/ABI")
    }

    // Rule K: Stale Locks / Corrupt Wrapper Cache / Deprecated jcenter()
    val isLockOrJcenter =
        lower.contains(".lck") ||
            lower.contains(".lock") ||
            lower.contains("timeout waiting to lock") ||
            lower.contains("corrupt") ||
            lower.contains("jcenter()") ||
            lower.contains("jcenter.bintray.com")
    if (isLockOrJcenter) {
      if (!trySignature("RULE_K", "locks_jcenter", "clean_locks_and_jcenter")) {
        return FixOutcome(false, "Anti-loop guard: Rule K already attempted.")
      }
      val gHome = Environment.GRADLE_USER_HOME ?: File(Environment.HOME, ".gradle")
      cleanGradleLocksAndCorruptWrapper(gHome)
      if (lower.contains("jcenter")) {
        replaceDeprecatedJcenter(projectRoot, backupSession, modifiedFiles)
      }
      appliedFixes.add("Rule K: Cleaned stale Gradle locks / corrupt wrapper cache")
      emit(AutoFixPhase.AUTO_FIXING, "Rule K: Cleaned Gradle locks & wrapper cache", null, "Rule K: Cleared stale locks & repaired repositories")
      return FixOutcome(true, "Cleaned locks & repaired repos")
    }

    // Rule K2: Invalid Android resource filename (e.g. .png.jpg, uppercase, spaces, hyphens)
    if (lower.contains("is not a valid file-based resource name character") ||
        lower.contains("invalid file-based resource name") ||
        (lower.contains("resourceexception") && lower.contains("res"))
    ) {
      if (!trySignature("RULE_RES", "invalid_res_name", "sanitize_resources")) {
        return FixOutcome(false, "Anti-loop guard: Resource filename sanitizer already attempted.")
      }
      val fixedCount = fixInvalidResourceFilenames(projectRoot, backupSession, appliedFixes, modifiedFiles, emit)
      if (fixedCount > 0) {
        return FixOutcome(true, "Sanitized $fixedCount invalid resource filename(s)")
      }
    }

    // Rule K3: Unauthenticated private Maven repo (HTTP 401/403 e.g. maven.pkg.github.com)
    if (lower.contains("received status code 401") ||
        lower.contains("received status code 403") ||
        lower.contains("401 unauthorized") ||
        lower.contains("403 forbidden") ||
        lower.contains("maven.pkg.github.com")
    ) {
      val hostMatch = Regex("""https?://([a-zA-Z0-9.-]+)/""").find(rawError)?.groupValues?.getOrNull(1)
          ?: if (lower.contains("maven.pkg.github.com")) "maven.pkg.github.com" else null
      if (hostMatch != null && trySignature("RULE_AUTH_REPO", hostMatch, "comment_unauth_repo")) {
        if (commentOutFailingAuthRepo(projectRoot, hostMatch, backupSession, modifiedFiles)) {
          repairRepositoriesInProject(projectRoot, backupSession, modifiedFiles, appliedFixes, emit)
          appliedFixes.add("Commented unauthenticated private Maven repo ($hostMatch)")
          emit(
              AutoFixPhase.AUTO_FIXING,
              "Disabled unauthenticated repo ($hostMatch)",
              null,
              "Commented failing 401/403 repo '$hostMatch' (backed up for 1-tap Revert)",
          )
          return FixOutcome(true, "Disabled failing unauthenticated Maven repo $hostMatch")
        }
      }
    }

    // Rule K4: Unsupported compileSdk property needed
    val compileSdkSuppressMatch =
        Regex("""android\.suppressUnsupportedCompileSdk\s*=\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawError)
            ?: Regex("""use compileSdk\s*=\s*(\d+)""", RegexOption.IGNORE_CASE).find(rawError)
    if (compileSdkSuppressMatch != null || lower.contains("suppressunsupportedcompilesdk")) {
      val targetSdk = compileSdkSuppressMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: plan.requirements.compileSdk
      if (targetSdk != null && trySignature("RULE_SUPPRESS_SDK", targetSdk.toString(), "suppress_sdk_$targetSdk")) {
        val gp = File(projectRoot, "gradle.properties")
        backupSession.snapshotFile(gp)
        if (ToolchainPackageManager.patchGradlePropertiesAapt2AndHeap(
                projectRoot = projectRoot,
                aapt2Path = Environment.AAPT2?.absolutePath,
                jdkHome = MultiVersionToolchainManager.getActiveJdkHome(),
                compileSdk = targetSdk,
                agpVersion = plan.requirements.agpVersion,
            )
        ) {
          modifiedFiles.add("gradle.properties")
          appliedFixes.add("Added android.suppressUnsupportedCompileSdk=$targetSdk")
          emit(
              AutoFixPhase.AUTO_FIXING,
              "Suppressed compileSdk $targetSdk AGP warning",
              null,
              "Set android.suppressUnsupportedCompileSdk=$targetSdk in gradle.properties",
          )
          return FixOutcome(true, "Suppressed unsupported compileSdk $targetSdk")
        }
      }
    }

    // Rule K5: Missing repository / dependency resolution (add google()/mavenCentral() if missing)
    if ((lower.contains("could not resolve") || lower.contains("plugin") && lower.contains("was not found")) &&
        trySignature("RULE_REPOS", "missing_repos", "repair_repos")
    ) {
      if (repairRepositoriesInProject(projectRoot, backupSession, modifiedFiles, appliedFixes, emit)) {
        return FixOutcome(true, "Repaired repositories in settings/build.gradle")
      }
    }

    // Rule K6: Path / rootProject.name rejection fallback
    if (ProjectPathSanitizer.hasPathOrRootNameRejectionError(rawError)) {
      if (trySignature("RULE_PATH_NAME", "sanitize_root_name", "settings_name") &&
          ProjectPathSanitizer.sanitizeRootProjectNameInSettings(projectRoot) { f -> backupSession.snapshotFile(f) }
      ) {
        modifiedFiles.add("settings.gradle")
        appliedFixes.add("Sanitized rootProject.name in settings.gradle(.kts)")
        emit(
            AutoFixPhase.AUTO_FIXING,
            "Sanitized rootProject.name",
            null,
            "Sanitized rootProject.name in settings.gradle(.kts) (backed up)",
        )
        return FixOutcome(true, "Sanitized rootProject.name in settings.gradle(.kts)")
      }
      if (allowFolderRename && trySignature("RULE_FOLDER_RENAME", projectRoot.name, "rename_folder")) {
        val renameRes = ProjectPathSanitizer.sanitizeAndRenameProjectFolder(context, projectRoot)
        if (renameRes.success) {
          onProjectRenamed(renameRes.newDir)
          appliedFixes.add(renameRes.message)
          emit(AutoFixPhase.AUTO_FIXING, renameRes.message, null, renameRes.message)
          return FixOutcome(true, renameRes.message)
        }
      }
      onSuggestFolderRename()
    }

    // Rule K7: logger-runtime D8/R8 dex transform crash on AGP < 8.3 -> upgrade AGP 8.4.2 + Gradle 8.6
    val isLoggerRuntimeD8Crash =
        (rawError.contains("Failed to transform logger-runtime", ignoreCase = true) ||
            (rawError.contains("logger-runtime", ignoreCase = true) &&
                rawError.contains("D8", ignoreCase = true))) ||
            (rawError.contains("D8: com.android.tools.r8.internal", ignoreCase = true) &&
                rawError.contains("transform", ignoreCase = true))
    if (isLoggerRuntimeD8Crash) {
      val parsedAgp = plan.requirements.agpVersion?.let { ToolchainCompatibilityMatrix.parseMajorMinor(it) }
      val detectedLowAgp = parsedAgp == null || parsedAgp.first < 8 || (parsedAgp.first == 8 && parsedAgp.second < 3)
      if (detectedLowAgp) {
        if (!trySignature("RULE_K7", "logger_runtime_d8_agp842", "upgrade_agp_8_4_2_gradle_8_6")) {
          return FixOutcome(false, "Anti-loop guard: Rule K7 (AGP 8.4.2 + Gradle 8.6) already attempted.")
        }
        val agpFiles = buildList {
          listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "gradle/libs.versions.toml")
              .forEach { rel -> File(projectRoot, rel).takeIf { it.isFile }?.let(::add) }
          projectRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }?.forEach { sub ->
            File(sub, "build.gradle").takeIf { it.isFile }?.let(::add)
            File(sub, "build.gradle.kts").takeIf { it.isFile }?.let(::add)
          }
        }.distinctBy { it.absolutePath }
        val agpChangedFiles = mutableListOf<String>()
        val backupSnap = createBackupSnapshot(projectRoot)
        val agpPluginGroovyRx = Regex("""(id\s*\(\s*['"]com\.android\.(?:application|library)['"]\s*\)\s*version\s*['"])([^'"]+)(['"])""")
        val agpPluginIdRx = Regex("""(id\s+['"]com\.android\.(?:application|library)['"]\s+version\s+['"])([^'"]+)(['"])""")
        val agpClasspathRx = Regex("""(com\.android\.tools\.build:gradle:)(\d+\.\d+[^'"\s]*)""")
        val agpTomlVerRx = Regex("""(?m)^(\s*(?:agp|androidGradlePlugin)\s*=\s*['"])(\d+\.\d+[^'"]*)(['"])""")

        fun needsAgpUpgrade(verStr: String): Boolean {
          val mm = ToolchainCompatibilityMatrix.parseMajorMinor(verStr.trim()) ?: return false
          return mm.first < 8 || (mm.first == 8 && mm.second < 3)
        }

        for (gf in agpFiles) {
          val orig = runCatching { gf.readText(Charsets.UTF_8) }.getOrNull() ?: continue
          var updated = agpPluginGroovyRx.replace(orig) { m ->
            if (needsAgpUpgrade(m.groupValues[2])) "${m.groupValues[1]}8.4.2${m.groupValues[3]}" else m.value
          }
          updated = agpPluginIdRx.replace(updated) { m ->
            if (needsAgpUpgrade(m.groupValues[2])) "${m.groupValues[1]}8.4.2${m.groupValues[3]}" else m.value
          }
          updated = agpClasspathRx.replace(updated) { m ->
            if (needsAgpUpgrade(m.groupValues[2])) "${m.groupValues[1]}8.4.2" else m.value
          }
          if (gf.name.endsWith(".toml")) {
            updated = agpTomlVerRx.replace(updated) { m ->
              if (needsAgpUpgrade(m.groupValues[2])) "${m.groupValues[1]}8.4.2${m.groupValues[3]}" else m.value
            }
          }
          if (updated != orig) {
            backupSnap.snapshotFile(gf)
            gf.writeText(updated, Charsets.UTF_8)
            val rel = runCatching { gf.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(gf.name)
            modifiedFiles.add(rel)
            agpChangedFiles.add(rel)
          }
        }

        val wrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
        var wrapperChanged = false
        if (wrapperProps.isFile) {
          backupSnap.snapshotFile(wrapperProps)
          if (updateWrapperDistributionUrl(wrapperProps, "8.6")) {
            modifiedFiles.add("gradle/wrapper/gradle-wrapper.properties")
            wrapperChanged = true
          }
        }
        runCatching {
          val installedGradle =
              MultiVersionToolchainManager.listInstalledGradle(includeSizes = false)
                  .map { it.version }
                  .firstOrNull { ver ->
                    val mm = ToolchainCompatibilityMatrix.parseMajorMinor(ver)
                    mm != null && (mm.first > 8 || (mm.first == 8 && mm.second >= 6))
                  }
          if (installedGradle != null) {
            MultiVersionToolchainManager.setActiveGradle(installedGradle)
          } else if (allowDownloads) {
            emit(AutoFixPhase.DOWNLOADING, "Rule K7: Installing Gradle 8.6…", null, "Rule K7: Installing Gradle 8.6 for AGP 8.4.2")
            val dlRes = ToolchainPackageManager.installPackage(context, "gradle", "8.6") { prog ->
              emit(AutoFixPhase.DOWNLOADING, "Downloading Gradle 8.6 (${prog.percentage}%)…", prog, null)
            }
            if (dlRes.success) {
              MultiVersionToolchainManager.setActiveGradle("8.6")
            }
          }
        }
        if (agpChangedFiles.isNotEmpty() || wrapperChanged) {
          appliedFixes.add("Rule K7: Upgraded AGP to 8.4.2 & Gradle to 8.6 (logger-runtime D8 fix)")
          emit(
              AutoFixPhase.AUTO_FIXING,
              "Rule K7: Upgraded AGP 8.4.2 & Gradle 8.6",
              null,
              "Rule K7: Applied AGP 8.4.2 + Gradle 8.6 (${agpChangedFiles.joinToString(", ")}) with .acs/autoconfig_backup snapshot",
          )
          return FixOutcome(true, "Upgraded AGP to 8.4.2 & Gradle to 8.6 for logger-runtime D8 crash.")
        }
      }
    }

    // Rule L: Unresolvable / Unrecognized custom script error -> Escalate cleanly
    return FixOutcome(false, "Rule L: Error requires manual inspection or AI Agent handoff.")
  }

  // ---------------------------------------------------------------------------
  // 1-Tap Backup & Undo Helpers
  // ---------------------------------------------------------------------------

  private class BackupSession(val projectRoot: File, val backupDir: File) {
    val backedUpRelativePaths = linkedSetOf<String>()
    private val manifestEntries = JSONArray()

    fun snapshotFile(file: File) {
      val rel = runCatching { file.relativeTo(projectRoot).path.replace('\\', '/') }.getOrNull() ?: return
      if (!backedUpRelativePaths.add(rel)) return
      val entry = JSONObject().put("path", rel)
      if (file.isFile) {
        val dest = File(backupDir, rel)
        dest.parentFile?.mkdirs()
        file.copyTo(dest, overwrite = true)
        entry.put("existed", true)
      } else {
        entry.put("existed", false)
      }
      manifestEntries.put(entry)
      saveManifest()
    }

    private fun saveManifest() {
      backupDir.mkdirs()
      File(backupDir, "manifest.json").writeText(
          JSONObject().put("files", manifestEntries).toString(2),
          Charsets.UTF_8,
      )
    }

    fun recordNewlyCreatedFile(file: File) {
      val rel = runCatching { file.relativeTo(projectRoot).path.replace('\\', '/') }.getOrNull() ?: return
      if (!backedUpRelativePaths.add(rel)) return
      val entry = JSONObject().put("path", rel).put("existed", false)
      manifestEntries.put(entry)
      saveManifest()
    }
  }

  /**
   * Snapshots build/toolchain configuration files before external tools (such as agent
   * `configure_project_toolchain`) modify `local.properties` or `gradle.properties`.
   */
  fun backupProjectConfigFiles(projectRoot: File): String =
      createBackupSnapshot(projectRoot).backupDir.absolutePath

  private fun createBackupSnapshot(projectRoot: File): BackupSession {
    ProjectAutoConfigAnalyzer.ensureIgnoredPatterns(projectRoot)
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val backupDir = File(projectRoot, ".acs/autoconfig_backup/$stamp").apply { mkdirs() }
    val session = BackupSession(projectRoot, backupDir)
    val candidates =
        mutableListOf(
            "local.properties",
            "gradle.properties",
            "settings.gradle",
            "settings.gradle.kts",
            "build.gradle",
            "build.gradle.kts",
            "app/build.gradle",
            "app/build.gradle.kts",
            "gradle/wrapper/gradle-wrapper.properties",
            "gradle/libs.versions.toml",
            "Android.mk",
            "Application.mk",
            "jni/Application.mk",
            "src/main/jni/Application.mk",
            "app/src/main/jni/Application.mk",
        )
    for (modDir in ProjectAutoConfigAnalyzer.parseIncludedModuleDirs(projectRoot)) {
      listOf("build.gradle", "build.gradle.kts").forEach { name ->
        val f = File(modDir, name)
        if (f.isFile) {
          candidates.add(f.relativeTo(projectRoot).path.replace('\\', '/'))
        }
      }
    }
    for (rel in candidates.distinct()) {
      val f = File(projectRoot, rel)
      if (f.isFile) {
        session.snapshotFile(f)
      }
    }
    return session
  }

  suspend fun revertLatestBackup(projectRoot: File): RevertBackupResult =
      withContext(Dispatchers.IO) {
        val backupBase = File(projectRoot, ".acs/autoconfig_backup")
        if (!backupBase.isDirectory) {
          return@withContext RevertBackupResult(false, emptyList(), emptyList(), "No autoconfig backup snapshots found.")
        }
        val latest =
            backupBase.listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
                ?: return@withContext RevertBackupResult(false, emptyList(), emptyList(), "No autoconfig backup snapshots found.")
        val manifestFile = File(latest, "manifest.json")
        if (!manifestFile.isFile) {
          return@withContext RevertBackupResult(false, emptyList(), emptyList(), "Backup manifest missing in ${latest.name}.")
        }
        val restored = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val arr = JSONObject(manifestFile.readText(Charsets.UTF_8)).optJSONArray("files") ?: JSONArray()
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val rel = obj.optString("path", "").takeIf { it.isNotBlank() } ?: continue
          val existed = obj.optBoolean("existed", false)
          val target = File(projectRoot, rel)
          if (existed) {
            val bak = File(latest, rel)
            if (bak.isFile) {
              target.parentFile?.mkdirs()
              bak.copyTo(target, overwrite = true)
              restored.add(rel)
            }
          } else if (target.isFile) {
            if (target.delete()) deleted.add(rel)
          }
        }
        RevertBackupResult(
            success = true,
            restoredFiles = restored,
            deletedNewFiles = deleted,
            message = "Reverted ${restored.size} modified file(s) and removed ${deleted.size} newly created file(s) from ${latest.name}.",
        )
      }

  // ---------------------------------------------------------------------------
  // Patching Helpers
  // ---------------------------------------------------------------------------

  private suspend fun restartToolingServerSafe() {
    val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService ?: return
    if (buildService.isBuildInProgress) {
      buildService.cancelAndWaitForIdle(3_500L)
    }
    val restarted = CompletableDeferred<Boolean>()
    withContext(Dispatchers.Main) {
      buildService.restartToolingServer { _ -> restarted.complete(true) }
    }
    withTimeoutOrNull(15_000L) { restarted.await() }
  }

  private fun classFileMajorToJdk(classMajor: Int): Int =
      when {
        classMajor >= 65 -> 21
        classMajor >= 61 -> 17
        classMajor >= 55 -> 11
        else -> 11
      }

  private fun updateWrapperDistributionUrl(wrapperProps: File, targetGradle: String): Boolean {
    if (!wrapperProps.isFile) return false
    val lines = wrapperProps.readLines(Charsets.UTF_8).toMutableList()
    val newUrl = "https\\://services.gradle.org/distributions/gradle-$targetGradle-bin.zip"
    var changed = false
    val idx = lines.indexOfFirst { it.trim().startsWith("distributionUrl") }
    if (idx >= 0) {
      val line = "distributionUrl=$newUrl"
      if (lines[idx].trim() != line) {
        lines[idx] = line
        changed = true
      }
    } else {
      lines.add("distributionUrl=$newUrl")
      changed = true
    }
    if (changed) {
      wrapperProps.writeText(lines.joinToString("\n").trimEnd() + "\n", Charsets.UTF_8)
    }
    return changed
  }

  private fun alignNdkVersionInProject(
      projectRoot: File,
      resolvedNdkVer: String,
      backupSession: BackupSession,
      modifiedFiles: MutableSet<String>,
  ) {
    listOf("app/build.gradle.kts", "app/build.gradle", "build.gradle.kts", "build.gradle").forEach { rel ->
      val f = File(projectRoot, rel)
      if (!f.isFile) return@forEach
      val text = f.readText(Charsets.UTF_8)
      val rx = Regex("""(\bndkVersion\s*(?:=|\s)\s*["'])([0-9]+(?:\.[0-9]+)+)(["'])""")
      if (rx.containsMatchIn(text)) {
        backupSession.snapshotFile(f)
        val updated = rx.replace(text) { m -> "${m.groupValues[1]}$resolvedNdkVer${m.groupValues[3]}" }
        if (updated != text) {
          f.writeText(updated, Charsets.UTF_8)
          modifiedFiles.add(rel)
        }
      }
    }
  }

  private fun resolveModuleManifestPackage(moduleDir: File?): String? {
    if (moduleDir == null || !moduleDir.isDirectory) return null
    val mf = File(moduleDir, "src/main/AndroidManifest.xml").takeIf { it.isFile }
        ?: File(moduleDir, "AndroidManifest.xml").takeIf { it.isFile }
        ?: return null
    return runCatching {
      Regex("""package\s*=\s*["']([^"']+)["']""").find(mf.readText())?.groupValues?.getOrNull(1)?.trim()
    }.getOrNull()
  }

  private fun injectNamespaceIntoBuildFile(buildFile: File, pkg: String, backupSession: BackupSession): Boolean {
    if (!buildFile.isFile) return false
    val text = buildFile.readText(Charsets.UTF_8)
    if (Regex("""\bnamespace\s*(?:=|\s)""").containsMatchIn(text)) return false
    val androidIdx = Regex("""\bandroid\s*\{""").find(text) ?: return false
    backupSession.snapshotFile(buildFile)
    val insertPos = androidIdx.range.last + 1
    val isKts = buildFile.name.endsWith(".kts")
    val line = if (isKts) "\n    namespace = \"$pkg\"" else "\n    namespace '$pkg'"
    val updated = text.substring(0, insertPos) + line + text.substring(insertPos)
    buildFile.writeText(updated, Charsets.UTF_8)
    return true
  }

  private fun guardRedundantKotlinAndroidPlugin(
      projectRoot: File,
      backupSession: BackupSession,
      modifiedFiles: MutableSet<String>,
  ): Boolean {
    var anyPatched = false
    listOf("app/build.gradle.kts", "app/build.gradle", "build.gradle.kts", "build.gradle").forEach { rel ->
      val f = File(projectRoot, rel)
      if (!f.isFile) return@forEach
      val text = f.readText(Charsets.UTF_8)
      val lines = text.lines().toMutableList()
      var changed = false
      for (i in lines.indices) {
        val l = lines[i]
        if (l.trim().startsWith("//")) continue
        if (l.contains("org.jetbrains.kotlin.android") ||
            l.contains("kotlin(\"android\")") ||
            l.contains("kotlin('android')") ||
            l.contains("libs.plugins.kotlin.android") ||
            l.contains("apply plugin: 'kotlin-android'") ||
            l.contains("apply plugin: \"kotlin-android\"")
        ) {
          lines[i] = "// [ACS AutoFix AGP 9+ built-in Kotlin] ${lines[i]}"
          changed = true
        }
      }
      if (changed) {
        backupSession.snapshotFile(f)
        f.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        modifiedFiles.add(rel)
        anyPatched = true
      }
    }
    return anyPatched
  }

  private fun normalizeApplicationMkAbi(appMk: File, backupSession: BackupSession): Boolean {
    if (!appMk.isFile) return false
    val text = appMk.readText(Charsets.UTF_8)
    val rx = Regex("""^(\s*APP_ABI\s*:?=\s*)(.+)$""", RegexOption.MULTILINE)
    val match = rx.find(text) ?: return false
    backupSession.snapshotFile(appMk)
    val updated = rx.replace(text) { m -> "${m.groupValues[1]}arm64-v8a armeabi-v7a" }
    if (updated != text) {
      appMk.writeText(updated, Charsets.UTF_8)
      return true
    }
    return false
  }

  private fun cleanGradleLocksAndCorruptWrapper(gradleUserHome: File) {
    runCatching {
      GradleBuildCoordinator.repairFlattenedWrapperDistributions(gradleUserHome)
      GradleBuildCoordinator.clearStaleJarCacheLocks(gradleUserHome)
      val lockRoots = listOf("caches", "wrapper/dists", "daemon")
      for (sub in lockRoots) {
        val dir = File(gradleUserHome, sub)
        if (!dir.isDirectory) continue
        dir.walkTopDown().maxDepth(5).forEach { f ->
          if (f.isFile && (f.name.endsWith(".lock") || f.name.endsWith(".lck") || f.name.endsWith(".part"))) {
            f.delete()
          }
        }
      }
    }
  }

  private fun replaceDeprecatedJcenter(
      projectRoot: File,
      backupSession: BackupSession,
      modifiedFiles: MutableSet<String>,
  ) {
    val files =
        (listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts").map { File(projectRoot, it) } +
            ProjectAutoConfigAnalyzer.parseIncludedModuleDirs(projectRoot).flatMap { m ->
              listOf(File(m, "build.gradle"), File(m, "build.gradle.kts"))
            })
            .distinct()
            .filter { it.isFile }
    for (f in files) {
      val text = f.readText(Charsets.UTF_8)
      if (text.contains("jcenter()")) {
        backupSession.snapshotFile(f)
        val updated = text.replace("jcenter()", "mavenCentral()")
        f.writeText(updated, Charsets.UTF_8)
        modifiedFiles.add(f.relativeTo(projectRoot).path.replace('\\', '/'))
      }
    }
  }

  private fun repairRepositoriesInProject(
      projectRoot: File,
      backupSession: BackupSession,
      modifiedFiles: MutableSet<String>,
      appliedFixes: MutableList<String>,
      emit: (AutoFixPhase, String, DownloadProgress?, String?) -> Unit,
  ): Boolean {
    var anyChanged = false
    val targets =
        (listOf("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts").map { File(projectRoot, it) } +
            ProjectAutoConfigAnalyzer.parseIncludedModuleDirs(projectRoot).flatMap { m ->
              listOf(File(m, "build.gradle"), File(m, "build.gradle.kts"))
            })
            .distinct()
            .filter { it.isFile }

    for (f in targets) {
      val original = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
      var updated = original
      if (updated.contains("jcenter()")) {
        updated = updated.replace("jcenter()", "mavenCentral()")
      }
      // Ensure any repositories { ... } block in settings/root build.gradle contains google() and mavenCentral()
      val isTopOrSettings =
          f.name.startsWith("settings.gradle") || f.parentFile == projectRoot
      if (isTopOrSettings && updated.contains("repositories")) {
        updated =
            Regex("""(repositories\s*\{)([\s\S]{0,1200}?)(\})""").replace(updated) { m ->
              val header = m.groupValues[1]
              var body = m.groupValues[2]
              val footer = m.groupValues[3]
              if (!body.contains("google()")) {
                body = "\n        google()$body"
              }
              if (!body.contains("mavenCentral()")) {
                body = "\n        mavenCentral()$body"
              }
              "$header$body$footer"
            }
      }
      if (updated != original) {
        backupSession.snapshotFile(f)
        f.writeText(updated, Charsets.UTF_8)
        val rel = f.relativeTo(projectRoot).path.replace('\\', '/')
        modifiedFiles.add(rel)
        appliedFixes.add("Repaired repositories in $rel")
        emit(AutoFixPhase.CONFIGURING, "Repaired repositories in $rel", null, "Updated repositories in $rel")
        anyChanged = true
      }
    }
    return anyChanged
  }

  private fun commentOutFailingAuthRepo(
      projectRoot: File,
      host: String,
      backupSession: BackupSession,
      modifiedFiles: MutableSet<String>,
  ): Boolean {
    var anyChanged = false
    val targets =
        (listOf("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts").map { File(projectRoot, it) } +
            ProjectAutoConfigAnalyzer.parseIncludedModuleDirs(projectRoot).flatMap { m ->
              listOf(File(m, "build.gradle"), File(m, "build.gradle.kts"))
            })
            .distinct()
            .filter { it.isFile }

    for (f in targets) {
      val lines = runCatching { f.readLines(Charsets.UTF_8) }.getOrNull()?.toMutableList() ?: continue
      val joined = lines.joinToString("\n")
      if (!joined.contains(host, ignoreCase = true)) continue

      var fileChanged = false
      var i = 0
      while (i < lines.size) {
        val line = lines[i]
        if (!line.trimStart().startsWith("//") && line.contains(host, ignoreCase = true)) {
          // Find enclosing `maven {` block if present
          var startIdx = i
          var braceDepth = 0
          for (j in i downTo maxOf(0, i - 8)) {
            val l = lines[j]
            if (l.contains("maven") && l.contains("{")) {
              startIdx = j
              break
            }
          }
          var endIdx = i
          if (lines[startIdx].contains("maven") && lines[startIdx].contains("{")) {
            for (j in startIdx until minOf(lines.size, startIdx + 20)) {
              val l = lines[j]
              braceDepth += l.count { it == '{' } - l.count { it == '}' }
              endIdx = j
              if (braceDepth <= 0) break
            }
          }
          for (k in startIdx..endIdx) {
            if (!lines[k].trimStart().startsWith("//")) {
              lines[k] = "// [ACS AutoFix 401/403 Repo] ${lines[k]}"
              fileChanged = true
            }
          }
          i = endIdx + 1
          continue
        }
        i++
      }
      if (fileChanged) {
        backupSession.snapshotFile(f)
        f.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
        modifiedFiles.add(f.relativeTo(projectRoot).path.replace('\\', '/'))
        anyChanged = true
      }
    }
    return anyChanged
  }

  private fun fixInvalidResourceFilenames(
      projectRoot: File,
      backupSession: BackupSession,
      appliedFixes: MutableList<String>,
      modifiedFiles: MutableSet<String>,
      emit: (AutoFixPhase, String, DownloadProgress?, String?) -> Unit,
  ): Int {
    val invalidFiles = ProjectAutoConfigAnalyzer.findInvalidResourceFiles(projectRoot)
    if (invalidFiles.isEmpty()) return 0

    var fixedCount = 0
    val dupBackupDir = File(backupSession.backupDir, "duplicates").apply { mkdirs() }
    for (srcFile in invalidFiles) {
      if (!srcFile.isFile) continue
      val relSrc = runCatching { srcFile.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(srcFile.name)
      val sanitizedName = sanitizeAndroidResourceFilename(srcFile.name)
      val targetFile = File(srcFile.parentFile, sanitizedName)
      backupSession.snapshotFile(srcFile)

      if (targetFile.exists() && targetFile.canonicalPath != srcFile.canonicalPath) {
        // Avoid overwriting an existing valid resource of the same sanitized name; move duplicate safely to backup
        val dupDest = File(dupBackupDir, relSrc)
        dupDest.parentFile?.mkdirs()
        srcFile.copyTo(dupDest, overwrite = true)
        if (srcFile.delete()) {
          fixedCount++
          modifiedFiles.add(relSrc)
          appliedFixes.add("Moved duplicate invalid resource '$relSrc' to backup")
          emit(
              AutoFixPhase.CONFIGURING,
              "Fixed duplicate resource ${srcFile.name}",
              null,
              "Moved duplicate invalid resource '$relSrc' to .acs/autoconfig_backup/",
          )
        }
      } else if (sanitizedName != srcFile.name) {
        backupSession.recordNewlyCreatedFile(targetFile)
        val moved =
            srcFile.renameTo(targetFile) ||
                runCatching {
                  srcFile.copyTo(targetFile, overwrite = false)
                  srcFile.delete()
                }.getOrDefault(false)
        if (moved) {
          fixedCount++
          val relTarget = runCatching { targetFile.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(sanitizedName)
          modifiedFiles.add(relSrc)
          appliedFixes.add("Renamed resource '$relSrc' -> '$sanitizedName'")
          emit(
              AutoFixPhase.CONFIGURING,
              "Renamed resource ${srcFile.name} -> $sanitizedName",
              null,
              "Renamed '$relSrc' -> '$relTarget'",
          )
        }
      }
    }
    return fixedCount
  }

  private fun sanitizeAndroidResourceFilename(fileName: String): String {
    val lower = fileName.lowercase(Locale.ROOT)
    val knownExts = listOf(".9.png", ".webp", ".jpeg", ".jpg", ".png", ".gif", ".xml", ".ttf", ".otf", ".json", ".raw")
    val ext = knownExts.firstOrNull { lower.endsWith(it) } ?: if (lower.contains('.')) "." + lower.substringAfterLast('.') else ""
    var stem = if (ext.isNotEmpty()) lower.dropLast(ext.length) else lower
    // Strip redundant double image/xml extensions like foo.png.jpg -> foo.jpg
    for (extra in listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".xml")) {
      if (stem.endsWith(extra) && stem.length > extra.length) {
        stem = stem.dropLast(extra.length)
      }
    }
    val cleanStem =
        stem.replace(Regex("""[^a-z0-9_]"""), "_")
            .replace(Regex("""_+"""), "_")
            .trim('_')
            .let { s ->
              when {
                s.isEmpty() -> "res_item"
                s.first().isDigit() -> "res_$s"
                else -> s
              }
            }
    return cleanStem + ext
  }

  private fun buildDiagnosticReport(
      plan: ProjectToolchainPlan,
      fixes: List<String>,
      installed: List<String>,
      remainingError: String?,
  ): String =
      buildString {
        appendLine("Project: ${plan.projectRoot.name} (${plan.projectRoot.absolutePath})")
        appendLine("Detected Mode: ${plan.detectedMode.displayName}")
        appendLine("Active IDE Mode: ${plan.inventory.currentIdeBuildMode}")
        appendLine("AGP: ${plan.requirements.agpVersion ?: "n/a"} | Wrapper: ${plan.requirements.gradleWrapperVersion ?: "n/a"} | compileSdk: ${plan.requirements.compileSdk ?: "n/a"}")
        appendLine("Target JDK: ${plan.targetVersions.targetJdkMajor} (installed: ${plan.inventory.installedJdkMajors})")
        appendLine("Target Gradle: ${plan.targetVersions.targetGradleVersion} (installed: ${plan.inventory.installedGradleVersions})")
        if (installed.isNotEmpty()) appendLine("Installed Packages: ${installed.joinToString(", ")}")
        if (fixes.isNotEmpty()) appendLine("Applied Fixes: ${fixes.joinToString("; ")}")
        if (plan.missingPackages.isNotEmpty()) {
          appendLine("Still Missing: ${plan.missingPackages.joinToString { "${it.displayName} (${it.reason})" }}")
        }
        if (!remainingError.isNullOrBlank()) {
          appendLine("\n=== Last Error Output ===")
          appendLine(remainingError.takeLast(3500))
        }
      }.trim()

  private fun sha256(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.take(12).joinToString("") { "%02x".format(it) }
  }
}
