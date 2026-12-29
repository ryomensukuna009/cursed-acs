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

/*
 * Modified by Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 * ++ ndk checks
 */

package com.tom.rv2ide.handlers

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.tooling.api.messages.result.BuildInfo
import com.tom.rv2ide.tooling.events.ProgressEvent
import com.tom.rv2ide.tooling.events.configuration.ProjectConfigurationStartEvent
import com.tom.rv2ide.tooling.events.task.TaskStartEvent
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import java.io.File
import java.lang.ref.WeakReference
import org.slf4j.LoggerFactory

/**
 * Handles events received from [GradleBuildService] updates [EditorHandlerActivity].
 *
 * @author Akash Yadav
 */
class EditorBuildEventListener : GradleBuildService.EventListener {

  private var enabled = true
  private var activityReference: WeakReference<EditorHandlerActivity> = WeakReference(null)
  private var ndkCheckPerformed = false
  private val buildOutputBuffer = StringBuilder()

  companion object {

    private val log = LoggerFactory.getLogger(EditorBuildEventListener::class.java)
  }

  private val _activity: EditorHandlerActivity?
    get() = activityReference.get()

  private val activity: EditorHandlerActivity
    get() = checkNotNull(activityReference.get()) { "Activity reference has been destroyed!" }

  fun setActivity(activity: EditorHandlerActivity) {
    this.activityReference = WeakReference(activity)
    this.enabled = true
    this.ndkCheckPerformed = false // Reset NDK check when activity is set
  }

  fun release() {
    activityReference.clear()
    this.enabled = false
    this.ndkCheckPerformed = false
    synchronized(buildOutputBuffer) { buildOutputBuffer.setLength(0) }
  }

  @Volatile private var buildStartedAtMs: Long = 0L

  override fun prepareBuild(buildInfo: BuildInfo) {
    checkActivity("prepareBuild") ?: return
    buildStartedAtMs = System.currentTimeMillis()
    activity.terminalBuildStatusLocked = false

    if (com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.isCancellationRequested ||
        com.tom.rv2ide.builder.SharedBuildOrchestrator.isCancellationRequested()) {
      log.warn("Build cancellation was requested before build preparation. Skipping build start.")
      com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.resetCancellation()
      com.tom.rv2ide.builder.SharedBuildOrchestrator.resetCancellation()
      activity.editorViewModel.isBuildInProgress = false
      activity.editorViewModel.isInitializing = false
      activity.hideProgressIndicator()
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
          com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
          "Build cancelled"
      )
      return
    }

    val isSyncOnly = activity.editorViewModel.isInitializing || buildInfo.tasks.filterNotNull().none { it.isNotBlank() }

    synchronized(buildOutputBuffer) { buildOutputBuffer.setLength(0) }
    try {
      val projectDir = com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setProjectRoot(projectDir)
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().onBuildStarted()
    } catch (_: Throwable) {}

    val isFirstBuild = GeneralPreferences.isFirstBuild
    activity.setStatus(
        activity.getString(if (isFirstBuild) string.preparing_first else string.preparing)
    )

    if (isFirstBuild) {
      activity.showFirstBuildNotice()
    }

    // Check for NDK requirements and repair build tools before build starts
    checkNdkRequirements()

    activity.editorViewModel.isBuildInProgress = true
    activity.content.bottomSheet.clearBuildOutput()
    activity.showBuildOutput()

    if (buildInfo.tasks.isNotEmpty()) {
      activity.content.bottomSheet.appendBuildOut(
          activity.getString(R.string.title_run_tasks) + " : " + buildInfo.tasks
      )
    } else {
      activity.content.bottomSheet.appendBuildOut("[Project Initialization / Sync Started]")
    }

    try {
      val projectRoot = IProjectManager.getInstance().projectDir
      if (projectRoot != null && !BuildPreferences.isOfflineNdkBuild) {
        val resolution = com.tom.rv2ide.toolchain.ProjectToolchainResolver.resolveForProject(projectRoot)
        resolution.formatBuildSummaryLines().forEach { line ->
          activity.content.bottomSheet.appendBuildOut("[Toolchain] $line")
        }
      }
    } catch (_: Throwable) {}
  }

  override fun onBuildSuccessful(tasks: List<String?>) {
    checkActivity("onBuildSuccessful") ?: return

    val wasCancelled = com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.isCancellationRequested ||
        com.tom.rv2ide.builder.SharedBuildOrchestrator.isCancellationRequested()
    if (wasCancelled) {
      log.info("onBuildSuccessful received after cancellation request; confirming cancelled state.")
      com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.resetCancellation()
      com.tom.rv2ide.builder.SharedBuildOrchestrator.resetCancellation()
      activity.editorViewModel.isBuildInProgress = false
      activity.editorViewModel.isInitializing = false
      activity.hideProgressIndicator()
      activity.setStatus("Build cancelled")
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
          com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
          "Build cancelled"
      )
      return
    }

    val isSyncOnly = activity.editorViewModel.isInitializing || tasks.filterNotNull().none { it.isNotBlank() }

    val outputSnapshot = synchronized(buildOutputBuffer) { buildOutputBuffer.toString() }
    val projectDir = try { com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir } catch (_: Throwable) { null }
    try {
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().recordBuildOutput(outputSnapshot, projectDir, "GRADLE")
    } catch (_: Throwable) {}
    if (projectDir != null && outputSnapshot.isNotBlank()) {
      if (isSyncOnly) {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeInitLogAsync(
            projectDir,
            outputSnapshot,
            "Event: GradleBuildService.onBuildSuccessful (syncOnly=true)"
        )
      } else {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeBuildLogAsync(
            projectDir,
            outputSnapshot,
            "Tasks: ${tasks.filterNotNull().joinToString(" ")} | Status: SUCCESS"
        )
      }
    }

    analyzeCurrentFile()

    GeneralPreferences.isFirstBuild = false
    activity.editorViewModel.isBuildInProgress = false
    activity.editorViewModel.isInitializing = false
    activity.hideProgressIndicator()

    if (isSyncOnly) {
      val autoFixRunning = com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.liveState.value.isRunning
      val workspaceValid =
          (try { com.tom.rv2ide.projects.IProjectManager.getInstance() } catch (_: Throwable) { null }
              as? com.tom.rv2ide.projects.internal.ProjectManagerImpl)?.hasValidWorkspaceLoaded() == true
      log.info("Project sync completed (autoFixRunning={}, workspaceValid={})", autoFixRunning, workspaceValid)
      activity.content.bottomSheet.appendBuildOut("[Gradle Sync Completed]")
      if (!autoFixRunning && workspaceValid) {
        activity.unlockAndSetStatus("Project Ready", android.view.Gravity.CENTER)
        com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
            com.tom.rv2ide.fragments.sidebar.BuildState.IDLE,
            "Project Ready"
        )
      } else if (!autoFixRunning) {
        activity.unlockAndSetStatus("Verifying project structure...", android.view.Gravity.CENTER)
      }
    } else {
      val elapsedSec = if (buildStartedAtMs > 0L) ((System.currentTimeMillis() - buildStartedAtMs) / 1000L).coerceAtLeast(1L) else 0L
      val statusLabel = if (elapsedSec > 0L) "Build Successful · ${elapsedSec}s" else "Build Successful"
      activity.setTerminalBuildStatus(statusLabel)
      activity.flashSuccess(R.string.build_status_sucess)
    }
  }

  override fun onProgressEvent(event: ProgressEvent) {
    checkActivity("onProgressEvent") ?: return

    if (event is ProjectConfigurationStartEvent || event is TaskStartEvent) {
      activity.setStatus(event.descriptor.displayName)
    }
  }

  override fun onBuildFailed(tasks: List<String?>) {
    checkActivity("onBuildFailed") ?: return

    val wasCancelled = com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.isCancellationRequested ||
        com.tom.rv2ide.builder.SharedBuildOrchestrator.isCancellationRequested()
    if (wasCancelled) {
      log.info("onBuildFailed received after cancellation request; confirming cancelled state.")
      com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.resetCancellation()
      com.tom.rv2ide.builder.SharedBuildOrchestrator.resetCancellation()
      activity.editorViewModel.isBuildInProgress = false
      activity.editorViewModel.isInitializing = false
      activity.hideProgressIndicator()
      activity.setStatus("Build cancelled")
      activity.content.bottomSheet.appendBuildOut("\nBUILD CANCELLED by user.\n")
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
          com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
          "Build cancelled"
      )
      return
    }

    val isSyncOnly = activity.editorViewModel.isInitializing || tasks.filterNotNull().none { it.isNotBlank() }

    val outputSnapshot = synchronized(buildOutputBuffer) { buildOutputBuffer.toString() }
    val projectDir = try { com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir } catch (_: Throwable) { null }
    try {
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().recordBuildOutput(outputSnapshot, projectDir, "GRADLE")
    } catch (_: Throwable) {}
    if (projectDir != null) {
      if (isSyncOnly) {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeInitLogAsync(
            projectDir,
            outputSnapshot.ifBlank { "Gradle project sync failed (no build output captured)." },
            "Event: GradleBuildService.onBuildFailed (syncOnly=true)"
        )
      } else {
        com.tom.rv2ide.utils.BuildLogErrorExtractor.writeBuildLogAsync(
            projectDir,
            outputSnapshot.ifBlank { "Gradle task execution failed: ${tasks.filterNotNull().joinToString(" ")}" },
            "Tasks: ${tasks.filterNotNull().joinToString(" ")} | Status: FAILED"
        )
      }
    }

    analyzeCurrentFile()

    GeneralPreferences.isFirstBuild = false
    activity.editorViewModel.isBuildInProgress = false
    activity.editorViewModel.isInitializing = false
    activity.hideProgressIndicator()

    val autoFixRunning = com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.liveState.value.isRunning
    if (isSyncOnly) {
      log.warn("Project sync/initialization failed (autoFixRunning={})", autoFixRunning)
      if (autoFixRunning) {
        activity.content.bottomSheet.appendBuildOut("[Auto-Fix] Sync attempt failed; evaluating auto-recovery...")
      } else {
        activity.setStatus("Project initialization failed")
        activity.content.bottomSheet.appendBuildOut("[Project Initialization / Sync Failed]")
        com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
            com.tom.rv2ide.fragments.sidebar.BuildState.BUILD_FAILED,
            "Project initialization failed"
        )
      }
    } else if (!autoFixRunning) {
      activity.flashError(R.string.build_status_failed)
    }
  }

  override fun onOutput(line: String?) {
    checkActivity("onOutput") ?: return

    line?.let {
      val formatted = com.tom.rv2ide.utils.BuildOutputFormatter.formatLine(it)
      activity.appendBuildOutput(formatted)
      synchronized(buildOutputBuffer) {
        buildOutputBuffer.appendLine(formatted)
      }
    }
  }

  /** Check if the project requires NDK and run safe repair on toolchains/wrappers */
  private fun checkNdkRequirements() {
    if (ndkCheckPerformed) {
      return // Only check once per activity session
    }

    ndkCheckPerformed = true

    try {
      val projectManager = IProjectManager.getInstance()
      val projectRoot = projectManager?.projectDir
      com.tom.rv2ide.ndk.ToolchainDoctor.performSafeRepair(activity, projectRoot)

      if (!BuildPreferences.isOfflineNdkBuild && projectRoot != null) {
        if (com.tom.rv2ide.ndk.NdkResolver.hasNativeFiles(projectRoot)) {
          val activeNdk = com.tom.rv2ide.ndk.NdkResolver.findActiveNdkDir(projectRoot)
          if (activeNdk == null) {
            com.tom.rv2ide.ndk.NdkResolver.showNdkNotInstalledDialog(activity)
          } else {
            com.tom.rv2ide.ndk.NdkResolver.ensureLocalProperties(projectRoot, activeNdk)
          }
        }
      }
    } catch (e: Exception) {
      log.warn("Failed to check NDK requirements or perform safe repair", e)
    }
  }

  /** Check if the project contains native files that require NDK */
  private fun hasNativeFiles(projectRoot: File): Boolean {
    return com.tom.rv2ide.ndk.NdkResolver.hasNativeFiles(projectRoot)
  }

  /** Check if NDK is installed */
  private fun isNdkInstalled(): Boolean {
    return com.tom.rv2ide.ndk.NdkResolver.isNdkInstalled()
  }

  /** Show dialog when NDK is not installed but required */
  private fun showNdkNotInstalledDialog(context: Context, onDismiss: () -> Unit = {}) {
    com.tom.rv2ide.ndk.NdkResolver.showNdkNotInstalledDialog(context, onDismiss)
  }

  private fun analyzeCurrentFile() {
    checkActivity("analyzeCurrentFile") ?: return

    val editorView = _activity?.getCurrentEditor()
    if (editorView != null) {
      val editor = editorView.editor
      editor?.analyze()
    }
  }

  private fun checkActivity(action: String): EditorHandlerActivity? {
    if (!enabled) return null

    return _activity.also {
      if (it == null) {
        log.warn("[{}] Activity reference has been destroyed!", action)
        enabled = false
      }
    }
  }
}
