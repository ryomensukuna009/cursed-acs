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

package com.tom.rv2ide.actions.build

import android.content.Context
import android.graphics.ColorFilter
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R.string
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.BaseBuildAction
import com.tom.rv2ide.actions.getContext
import com.tom.rv2ide.actions.markInvisible
import com.tom.rv2ide.actions.openApplicationModuleChooser
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.PreferenceManager
import com.tom.rv2ide.models.ApkMetadata
import com.tom.rv2ide.projects.android.AndroidModule
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult
import com.tom.rv2ide.tooling.api.models.BasicAndroidVariantMetadata
import com.tom.rv2ide.ui.InstallingDialog
import com.tom.rv2ide.utils.ApkInstaller
import com.tom.rv2ide.utils.InstallationResultHandler
import com.tom.rv2ide.utils.IntentUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.resolveAttr
import io.github.miyazkaori.silentinstaller.SilentInstaller
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import com.tom.rv2ide.builder.offline.OfflineBuildEngine
import com.tom.rv2ide.builder.offline.OfflineBuildProgressListener
import com.tom.rv2ide.builder.offline.OfflineBuildStage
import com.tom.rv2ide.builder.offline.OfflineStageResult
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.builder.BuildProgressListener
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.utils.flashInfo
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import kotlinx.coroutines.Job
const val INSTALL_VIA_SHIZUKU = "ide.build.run.installViaShizuku"

/**
 * The 'Quick Run' and 'Cancel build' action in the editor activity.
 *
 * If a build is in progress, executing this action cancels the build. Otherwise, the selected build
 * variant is built and installed to the device.
 *
 * @author Akash Yadav
 */
class QuickRunWithCancellationAction(context: Context, override val order: Int) :
    BaseBuildAction() {

  private val prefManager: PreferenceManager
    get() = BaseApplication.getBaseInstance().prefManager

  private var isOfflineBuildRunning = false
  private var offlineBuildJob: Job? = null
  private var currentGradleBuildJob: Job? = null
  @Volatile private var isCancelRequested: Boolean = false

  companion object {

    private val log = LoggerFactory.getLogger(QuickRunWithCancellationAction::class.java)
    @Volatile var isCancellationRequested: Boolean = false

    fun resetCancellation() {
      isCancellationRequested = false
    }
  }

  init {
    label = context.getString(R.string.quick_run_debug)
    icon = ContextCompat.getDrawable(context, R.drawable.ic_run_outline)
    enabled = false
  }

  override val id: String = "ide.editor.build.quickRun"

  // Execute on UI thread as this action might try to show dialogs to the user
  override var requiresUIThread: Boolean = true

  override fun prepare(data: ActionData) {
    super.prepare(data)
    val context =
        data.getActivity()
            ?: run {
              markInvisible()
              return
            }

    if (data.isBuildInProgress()) {
      label = context.getString(R.string.title_cancel_build)
      icon = ContextCompat.getDrawable(context, R.drawable.ic_stop_daemons)
    } else {
      label = context.getString(R.string.quick_run_debug)
      icon = ContextCompat.getDrawable(context, R.drawable.ic_run_outline)
    }

    visible = true
    enabled = true
  }

  override fun createColorFilter(data: ActionData): ColorFilter? {
    return data.getContext()?.let {
      PorterDuffColorFilter(
          it.resolveAttr(if (data.isBuildInProgress()) R.attr.colorError else R.attr.colorSuccess),
          PorterDuff.Mode.SRC_ATOP,
      )
    }
  }

  override suspend fun execAction(data: ActionData): Boolean {
    if (data.isBuildInProgress()) {
      return cancelBuild(data)
    }

    if (!BuildPreferences.isOfflineNdkBuild) {
      val activity = data.getActivity()
      val projectDir = try {
        IProjectManager.getInstance().projectDir
      } catch (_: Throwable) {
        null
      }
      if (activity != null && projectDir != null && projectDir.exists()) {
        val mismatches = withContext(Dispatchers.IO) {
          com.tom.rv2ide.toolchain.ProjectToolchainResolver.findMismatches(projectDir)
        }
        if (mismatches.isNotEmpty()) {
          withContext(Dispatchers.Main) {
            if (!activity.isFinishing && !activity.isDestroyed) {
              com.tom.rv2ide.toolchain.ProjectToolchainPromptDialog.show(
                  context = activity,
                  projectDir = projectDir,
                  mismatches = mismatches,
                  onUseActiveProceed = { quickRun(data) },
              )
            }
          }
          return true
        }
      }
    }

    return quickRun(data)
  }

  private fun quickRun(data: ActionData): Boolean {
    isCancelRequested = false
    isCancellationRequested = false
    if (BuildPreferences.isOfflineNdkBuild) {
      return runOfflineBuild(data)
    }

    val workspaceApps = try {
      IProjectManager.getInstance()
          .getWorkspace()
          ?.androidProjects()
          ?.filter(AndroidModule::isApplication)
          ?.toList() ?: emptyList()
    } catch (_: Throwable) {
      emptyList()
    }

    if (workspaceApps.isNotEmpty()) {
      openApplicationModuleChooser(data) { module ->
        val activity = data.requireActivity()

        val variant =
            module.getSelectedVariant()
                ?: run {
                  activity.flashError(activity.getString(R.string.err_selected_variant_not_found))
                  return@openApplicationModuleChooser
                }

        val taskName = "${module.path}:${variant.mainArtifact.assembleTaskName}"
        log.info(
            "Running task '$taskName' to assemble variant '${variant.name}' of project '${module.path}'"
        )

        onModuleSelected(data, module, variant, taskName)
      }
      return true
    }

    return runDirectFallbackGradleBuild(data)
  }

  private fun runDirectFallbackGradleBuild(data: ActionData): Boolean {
    val activity = data.getActivity() ?: run {
      flashError("Cannot run build. Activity instance is not available.")
      return false
    }

    val projectDir = try {
      IProjectManager.getInstance().projectDir
    } catch (_: Throwable) {
      null
    } ?: run {
      activity.flashError("No project directory found.")
      return false
    }

    val appModules = discoverApplicationModules(projectDir)
    when {
      appModules.size == 1 -> {
        val m = appModules.first()
        val taskName = if (m.isEmpty()) "assembleDebug" else "${m}:assembleDebug"
        executeFallbackBuild(data, activity, projectDir, taskName)
      }
      appModules.size > 1 -> {
        val choices = appModules.map { if (it.isEmpty()) "root project" else it }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle(activity.getString(R.string.title_choose_application))
            .setItems(choices) { _, which ->
              val chosen = appModules[which]
              val taskName = if (chosen.isEmpty()) "assembleDebug" else "${chosen}:assembleDebug"
              executeFallbackBuild(data, activity, projectDir, taskName)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
      }
      else -> {
        log.info("No com.android.application module found. Running root assembleDebug.")
        activity.flashInfo("No application module detected. Executing 'assembleDebug'...")
        executeFallbackBuild(data, activity, projectDir, "assembleDebug")
      }
    }
    return true
  }

  private fun discoverApplicationModules(projectDir: File): List<String> {
    val results = mutableListOf<String>()

    // 1. Inspect settings.gradle / settings.gradle.kts
    val settingsFiles = listOf(File(projectDir, "settings.gradle"), File(projectDir, "settings.gradle.kts"))
    val includedModulePaths = mutableListOf<String>()

    for (sFile in settingsFiles) {
      if (sFile.exists() && sFile.isFile) {
        try {
          val content = sFile.readText()
          val includeRegex = Regex("""include\s*\(?([^)\r\n]+)\)?""")
          for (match in includeRegex.findAll(content)) {
            val rawList = match.groupValues[1]
            val moduleRegex = Regex("""['"](:?[^'"]+)['"]""")
            for (mMatch in moduleRegex.findAll(rawList)) {
              val mPath = mMatch.groupValues[1].trim()
              if (mPath.isNotEmpty() && !includedModulePaths.contains(mPath)) {
                includedModulePaths.add(mPath)
              }
            }
          }
        } catch (_: Throwable) {}
      }
    }

    for (mPath in includedModulePaths) {
      val relPath = mPath.removePrefix(":").replace(':', File.separatorChar)
      val modDir = File(projectDir, relPath)
      if (isAndroidApplicationModule(modDir)) {
        val formatted = if (mPath.startsWith(":")) mPath else ":$mPath"
        if (!results.contains(formatted)) results.add(formatted)
      }
    }

    if (results.isNotEmpty()) {
      return results
    }

    // 2. Direct checks for common application directories
    val commonPaths = listOf("app", "core/app", "mobile", "client", "android", "demo", "sample")
    for (cp in commonPaths) {
      val d = File(projectDir, cp)
      if (isAndroidApplicationModule(d)) {
        val gradlePath = ":" + cp.replace('/', ':')
        if (!results.contains(gradlePath)) {
          results.add(gradlePath)
        }
      }
    }

    // 3. Fallback: root project check
    if (results.isEmpty() && isAndroidApplicationModule(projectDir)) {
      results.add("")
    }

    return results
  }

  private fun isAndroidApplicationModule(dir: File): Boolean {
    if (!dir.exists() || !dir.isDirectory) return false
    val buildFiles = listOf(File(dir, "build.gradle"), File(dir, "build.gradle.kts"))
    for (bf in buildFiles) {
      if (bf.exists() && bf.isFile) {
        try {
          val text = bf.readText()
          if (text.contains("com.android.application") ||
              text.contains("apply plugin: 'android'") ||
              text.contains("apply plugin: \"android\"") ||
              text.contains("plugins.android.application")) {
            return true
          }
        } catch (_: Throwable) {}
      }
    }
    return false
  }

  private fun executeFallbackBuild(
      data: ActionData,
      activity: EditorHandlerActivity,
      projectDir: File,
      taskName: String
  ) {
    log.info("Running direct fallback Gradle build with task: '{}'", taskName)
    activity.editorViewModel.isBuildInProgress = true
    activity.invalidateOptionsMenu()

    activity.runOnUiThread {
      activity.showBuildOutput()
      activity.content.bottomSheet.clearBuildOutput()
      activity.setStatus("Gradle Build: Starting $taskName...")
      activity.appendBuildOutput(
          "======================================================================\n" +
          "Direct Gradle Build: ${projectDir.name} (task: $taskName)\n" +
          "======================================================================\n"
      )
    }

    isCancelRequested = false
    isCancellationRequested = false
    currentGradleBuildJob = actionScope.launch(Dispatchers.Default) {
      SharedBuildOrchestrator.registerActiveJob(currentGradleBuildJob)
      try {
        activity.saveAllResult()

        val result = SharedBuildOrchestrator.executeBuild(
            projectDir = projectDir,
            requestedMode = BuildMode.GRADLE,
            gradleTasks = listOf(taskName),
            listener = object : BuildProgressListener {
                override fun onStageStarted(stage: String, description: String) {
                    activity.runOnUiThread { activity.setStatus("$stage: $description") }
                }
                override fun onStageLog(stage: String, line: String) {}
                override fun onStageCompleted(stage: String, success: Boolean, durationMs: Long, message: String?) {}
            }
        )

        if (isCancelRequested) return@launch

        withContext(Dispatchers.Main) {
          if (result.state == com.tom.rv2ide.builder.BuildState.CANCELLED || isCancelRequested) {
            activity.setStatus("BUILD CANCELLED")
            activity.appendBuildOutput("\nBuild cancelled by user.\n")
            activity.flashInfo("Build cancelled by user.")
          } else if (result.isSuccess) {
            activity.setStatus("BUILD SUCCESSFUL")
            activity.flashSuccess("Build succeeded!")
            val apk = result.apkFile ?: findGeneratedApk(projectDir)
            if (apk != null && apk.exists()) {
              install(data, apk)
            } else {
              log.info("Build succeeded but APK file not found automatically in project output.")
            }
          } else {
            activity.setStatus("BUILD FAILED")
            activity.flashError("Build failed: ${result.errorMessage ?: "See output"}")
          }
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        log.info("Build cancelled by user.")
        withContext(Dispatchers.Main) {
          activity.setStatus("BUILD CANCELLED")
          activity.flashInfo("Build cancelled.")
        }
      } catch (e: Exception) {
        log.error("Direct build error", e)
        withContext(Dispatchers.Main) {
          activity.setStatus("BUILD ERROR")
          activity.flashError("Build error: ${e.message}")
        }
      } finally {
        withContext(Dispatchers.Main) {
          activity.editorViewModel.isBuildInProgress = false
          activity.editorViewModel.isInitializing = false
          activity.hideProgressIndicator()
          activity.invalidateOptionsMenu()
        }
      }
    }
  }

  private fun findGeneratedApk(projectDir: File): File? {
    return try {
      projectDir.walkTopDown()
          .filter { it.isFile && it.extension.equals("apk", ignoreCase = true) && !it.name.contains("unaligned", ignoreCase = true) }
          .maxByOrNull { it.lastModified() }
    } catch (_: Throwable) {
      null
    }
  }

  private fun onModuleSelected(
      data: ActionData,
      module: AndroidModule,
      variant: BasicAndroidVariantMetadata,
      taskName: String,
  ) {

    val buildService =
        this.buildService
            ?: run {
              log.error("Cannot execute task '{}'. BuildService not found.", taskName)
              return
            }

    if (!buildService.isToolingServerStarted()) {
      flashError(string.msg_tooling_server_unavailable)
      return
    }

    val activity =
        data.getActivity()
            ?: run {
              log.error(
                  "Cannot execute task '{}'. Activity instance not provided in ActionData.",
                  taskName,
              )
              return
            }

    isCancelRequested = false
    isCancellationRequested = false
    activity.editorViewModel.isBuildInProgress = true
    activity.invalidateOptionsMenu()
    currentGradleBuildJob = actionScope
        .launch(Dispatchers.Default) {
          try {
            activity.saveAllResult()

            val result = withContext(Dispatchers.IO) { buildService.executeTasks(taskName).get() }

            if (isCancelRequested || isCancellationRequested) {
              return@launch
            }

            log.debug("Task execution result: {}", result)

            if (result?.isSuccessful != true) {
              log.error("Tasks failed to execute: '{}'", taskName)
              return@launch
            }

            handleResult(data, result, module, variant)
          } catch (e: kotlinx.coroutines.CancellationException) {
            log.info("Build cancelled by user.")
          } catch (e: Exception) {
            log.error("Error executing build task '{}'", taskName, e)
          } finally {
            withContext(Dispatchers.Main) {
              activity.editorViewModel.isBuildInProgress = false
              activity.editorViewModel.isInitializing = false
              activity.hideProgressIndicator()
              activity.invalidateOptionsMenu()
              if (isCancelRequested || isCancellationRequested) {
                com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
                    com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
                    "Build cancelled"
                )
              }
            }
          }
        }
        .apply {
          invokeOnCompletion { error ->
            currentGradleBuildJob = null
            if (error != null && !isCancelRequested && !isCancellationRequested) {
              log.error("Failed to run '{}'", taskName, error)
            }
          }
        }
  }

  private fun cancelBuild(data: ActionData): Boolean {
    val activity = data.getActivity()

    try {
      log.info("Cancelling current build execution...")
      isCancelRequested = true
      isCancellationRequested = true
      try {
        currentGradleBuildJob?.cancel()
      } catch (_: Throwable) {}
      currentGradleBuildJob = null
      try {
        SharedBuildOrchestrator.cancelCurrentBuild()
      } catch (t: Throwable) {
        log.warn("SharedBuildOrchestrator cancellation failed: {}", t.message)
      }
      try {
        com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
            com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
            "Build cancelled by user"
        )
      } catch (_: Throwable) {}
      try {
        offlineBuildJob?.cancel()
      } catch (_: Throwable) {}
      offlineBuildJob = null
      isOfflineBuildRunning = false

      try {
        val builder = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
        if (builder?.isToolingServerStarted() == true) {
          builder.cancelCurrentBuild().whenComplete { result, error ->
            if (error != null) {
              log.error("Failed to send build cancellation request", error)
            } else if (!result.wasEnqueued) {
              log.warn(
                  "Unable to enqueue cancellation request reason={} reason.message={}",
                  result.failureReason,
                  result.failureReason?.message,
              )
            } else {
              log.info("Build cancellation request was successfully enqueued...")
            }
          }
        }
      } catch (t: Throwable) {
        log.warn("Gradle cancellation dispatch failed: {}", t.message)
      }

      activity?.runOnUiThread {
        try {
          activity.editorViewModel.isBuildInProgress = false
          activity.editorViewModel.isInitializing = false
          activity.hideProgressIndicator()
          activity.setStatus("Build cancelled by user")
          activity.appendBuildOutput("\nBuild cancelled by user.\n")
          activity.invalidateOptionsMenu()
        } catch (_: Throwable) {}
      }

      flashInfo("Build cancelled by user.")
    } catch (t: Throwable) {
      log.warn("Unexpected error in cancelBuild: {}", t.message)
    }
    return true
  }

  private fun handleResult(
      data: ActionData,
      result: TaskExecutionResult?,
      module: AndroidModule,
      variant: BasicAndroidVariantMetadata,
  ) {
    if (result == null || !result.isSuccessful) {
      log.debug("Cannot install APK. Task execution failed.")
      return
    }

    log.debug("Installing APK(s) for project: '{}' variant: '{}'", module.path, variant.name)

    val main = variant.mainArtifact
    val outputListingFile = main.assembleTaskOutputListingFile
    if (outputListingFile == null) {
      log.error("No output listing file provided with project model")
      return
    }

    log.trace("Parsing metadata")
    val apkFile = ApkMetadata.findApkFile(outputListingFile)
    if (apkFile == null) {
      log.error("No apk file specified in output listing file: {}", outputListingFile)
      return
    }

    if (!apkFile.exists()) {
      log.error("APK file specified in output listing file does not exist! {}", apkFile)
      return
    }

    install(data, apkFile)
  }

  private fun install(data: ActionData, apk: File) {
    val activity =
        data.getActivity()
            ?: run {
              log.error("Cannot install APK. Unable to get activity instance.")
              return
            }

    if (!apk.exists()) {
      log.error("APK file does not exist!")
      return
    }

    log.debug("Installing APK: {}", apk)

    if (prefManager.getBoolean(INSTALL_VIA_SHIZUKU, false)) {
      var installingDialog: InstallingDialog? = null
      activity.runOnUiThread {
        installingDialog = InstallingDialog.create(activity, "Installing…")
        installingDialog?.show()
      }

      log.info("Installing APK via shizuku: {}", apk)
      SilentInstaller.install(
          apk,
          object : SilentInstaller.InstallCallback {
            override fun onPermissionDenied() {
              activity.runOnUiThread {
                installingDialog?.dismiss()
                flashError("Permission denied")
                // fallback
                activity.runOnUiThread {
                  ApkInstaller.installApk(
                      activity,
                      InstallationResultHandler.createEditorActivitySender(activity),
                      apk,
                      activity.installationSessionCallback(),
                  )
                }
              }
            }

            override fun onSuccess(status: Int, message: String) {
              activity.runOnUiThread { installingDialog?.dismiss() }
              if (BuildPreferences.isOfflineNdkBuild) {
                val pkg = try {
                  OfflineBuildEngine().inspectProject(IProjectManager.getInstance().projectDir)?.packageName
                } catch (e: Exception) {
                  null
                }
                if (pkg != null) {
                  log.info("Launching offline application via Shizuku: {}", pkg)
                  IntentUtils.launchApp(data.requireActivity(), pkg, logError = false)
                  return
                }
              }
              openApplicationModuleChooser(data) { app ->
                val variant = app.getSelectedVariant()

                log.debug("Selected variant: {}", variant?.name)

                if (variant == null) {
                  activity.runOnUiThread { flashError("Selected build variant not found") }
                  return@openApplicationModuleChooser
                }

                val applicationId = variant.mainArtifact.applicationId
                if (applicationId == null) {
                  log.error(
                      "Unable to launch application. variant.mainArtifact.applicationId is null"
                  )
                  activity.runOnUiThread {
                    flashError("Cannot run application. Unable to determine package name.")
                  }
                  return@openApplicationModuleChooser
                }

                log.info("Launching application: {}", applicationId)

                IntentUtils.launchApp(data.requireActivity(), applicationId, logError = false)
              }
            }

            override fun onFailure(status: Int, message: String, tr: Throwable?) {
              activity.runOnUiThread {
                installingDialog?.dismiss()
                flashError("Install failure: $message")
              }
              log.error(message)
            }
          },
      )

      return
    }

    activity.runOnUiThread {
      ApkInstaller.installApk(
          activity,
          InstallationResultHandler.createEditorActivitySender(activity),
          apk,
          activity.installationSessionCallback(),
      )
    }
  }

  private fun runOfflineBuild(data: ActionData): Boolean {
    val activity = data.getActivity()
        ?: run {
          flashError("Cannot run build. Activity instance is not available.")
          return false
        }

    val projectDir = try {
      IProjectManager.getInstance().projectDir
    } catch (e: Exception) {
      null
    }

    if (projectDir == null || !projectDir.exists()) {
      activity.flashError("Cannot start offline build. No active project directory found.")
      return false
    }

    isCancelRequested = false
    isCancellationRequested = false
    isOfflineBuildRunning = true
    activity.editorViewModel.isBuildInProgress = true
    activity.invalidateOptionsMenu()

    activity.runOnUiThread {
      activity.showBuildOutput()
      activity.content.bottomSheet.clearBuildOutput()
      activity.setStatus("Offline Build: Starting...")
      activity.appendBuildOutput(
          "======================================================================\n" +
          "Offline NDK Builder: ${projectDir.name}\n" +
          "======================================================================\n"
      )
    }

    offlineBuildJob = actionScope.launch(Dispatchers.Default) {
      SharedBuildOrchestrator.registerActiveJob(offlineBuildJob)
      try {
        activity.saveAllResult()

        val customTmp = File(activity.cacheDir, "offline_build_tmp")
        try {
          com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setProjectRoot(projectDir)
          com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().onBuildStarted()
        } catch (_: Throwable) {}
        val result = SharedBuildOrchestrator.executeBuild(
            projectDir = projectDir,
            customTmpDir = customTmp,
            requestedMode = BuildMode.OFFLINE_NDK,
            listener = object : BuildProgressListener {
              override fun onStageStarted(stage: String, description: String) {
                log.info("[OfflineBuild] [Stage Started: {}] {}", stage, description)
                activity.runOnUiThread {
                  activity.setStatus("Building: $stage")
                  activity.appendBuildOutput("\n> Task :${stage.lowercase()}\n$description\n")
                }
              }

              override fun onStageLog(stage: String, line: String) {
                log.debug("[OfflineBuild] [{}] {}", stage, line)
                activity.runOnUiThread {
                  activity.appendBuildOutput("$line\n")
                }
              }

              override fun onStageCompleted(stage: String, success: Boolean, durationMs: Long, message: String?) {
                log.info(
                    "[OfflineBuild] [Stage Done: {}] Success={} in {}ms",
                    stage,
                    success,
                    durationMs,
                )
                activity.runOnUiThread {
                  if (success) {
                    activity.appendBuildOutput(
                        "[SUCCESS] $stage completed in ${durationMs}ms\n"
                    )
                  } else {
                    activity.appendBuildOutput(
                        "[FAILED] $stage: ${message ?: "failed"}\n"
                    )
                  }
                }
              }
            }
        )

        try {
          val rawLog = SharedBuildOrchestrator.getRawLog(result.runId, 2000)
          com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().recordBuildOutput(rawLog, projectDir, "OFFLINE_NDK")
        } catch (_: Throwable) {}

        withContext(Dispatchers.Main) {
          if (result.state == com.tom.rv2ide.builder.BuildState.CANCELLED || isCancelRequested || isCancellationRequested) {
            activity.setStatus("BUILD CANCELLED")
            activity.appendBuildOutput("\nBuild cancelled by user.\n")
            activity.flashInfo("Build cancelled by user.")
          } else if (result.isSuccess && result.apkFile != null) {
            activity.setStatus("BUILD SUCCESSFUL")
            activity.appendBuildOutput(
                "\n======================================================================\n" +
                "BUILD SUCCESSFUL in ${result.durationMs}ms\n" +
                "Output APK: ${result.apkFile.absolutePath}\n" +
                "Size: ${result.apkSizeBytes} bytes\n" +
                "======================================================================\n"
            )
            activity.flashSuccess(
                "Offline Build Succeeded! APK: ${result.apkFile.name} (${result.apkSizeBytes} bytes)"
            )
            install(data, result.apkFile)
          } else {
            val err = result.errorMessage ?: "Build failed without details."
            log.error("Offline build failed: {}", err)
            activity.setStatus("BUILD FAILED")
            activity.appendBuildOutput(
                "\n======================================================================\n" +
                "BUILD FAILED in ${result.durationMs}ms\n" +
                "Stage: ${result.failedStage ?: "Unknown"}\n" +
                "Error: $err\n" +
                "======================================================================\n"
            )
            activity.flashError("Offline build failed: $err")
            com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle("Offline Build Failed")
                .setMessage("Stage: ${result.failedStage ?: "Unknown"}\n\n$err")
                .setPositiveButton(android.R.string.ok) { d, _ -> d.dismiss() }
                .show()
          }
        }
      } catch (e: kotlinx.coroutines.CancellationException) {
        log.info("Offline build was cancelled by user.")
        withContext(Dispatchers.Main) {
          activity.setStatus("BUILD CANCELLED")
          activity.appendBuildOutput("\nBUILD CANCELLED by user.\n")
          activity.flashInfo("Offline build cancelled.")
        }
      } catch (e: Exception) {
        log.error("Offline build execution error", e)
        withContext(Dispatchers.Main) {
          activity.setStatus("BUILD ERROR")
          activity.appendBuildOutput("\nBUILD ERROR: ${e.message}\n")
          activity.flashError("Offline build error: ${e.message}")
        }
      } finally {
        isOfflineBuildRunning = false
        withContext(Dispatchers.Main) {
          activity.editorViewModel.isBuildInProgress = false
          activity.editorViewModel.isInitializing = false
          activity.hideProgressIndicator()
          activity.invalidateOptionsMenu()
        }
      }
    }

    return true
  }

  private fun ActionData.isBuildInProgress(): Boolean {
    if (isCancelRequested || isCancellationRequested) {
      return false
    }
    if (isOfflineBuildRunning || SharedBuildOrchestrator.isBuildRunning()) {
      return true
    }
    if (BuildPreferences.isOfflineNdkBuild) {
      return isOfflineBuildRunning
    }
    val context = getActivity()
    val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
    return context?.editorViewModel?.let { it.isInitializing || it.isBuildInProgress } == true ||
        buildService?.isBuildInProgress == true ||
        SharedBuildOrchestrator.isBuildRunning()
  }
}
