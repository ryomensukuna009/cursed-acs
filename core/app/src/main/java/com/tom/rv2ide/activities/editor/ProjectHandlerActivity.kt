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



package com.tom.rv2ide.activities.editor



import android.content.Intent

import android.os.Bundle

import android.view.Gravity

import android.view.ViewGroup.MarginLayoutParams

import android.widget.CheckBox

import androidx.activity.viewModels

import androidx.annotation.GravityInt

import androidx.appcompat.app.AlertDialog

import com.blankj.utilcode.util.SizeUtils

import com.blankj.utilcode.util.ThreadUtils

import com.tom.rv2ide.R

import com.tom.rv2ide.R.string

import com.tom.rv2ide.databinding.LayoutSearchProjectBinding

import com.tom.rv2ide.flashbar.Flashbar

import com.tom.rv2ide.fragments.sheets.ProgressSheet

import com.tom.rv2ide.handlers.EditorBuildEventListener

import com.tom.rv2ide.handlers.LspHandler.connectClient

import com.tom.rv2ide.handlers.LspHandler.destroyLanguageServers

import com.tom.rv2ide.lookup.Lookup

import com.tom.rv2ide.lsp.IDELanguageClientImpl

import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.lsp.java.utils.CancelChecker

import com.tom.rv2ide.preferences.internal.BuildPreferences

import com.tom.rv2ide.preferences.internal.GeneralPreferences

import com.tom.rv2ide.projects.GradleProject

import com.tom.rv2ide.projects.builder.BuildService

import com.tom.rv2ide.projects.internal.ProjectManagerImpl

import com.tom.rv2ide.services.builder.GradleBuildService

import com.tom.rv2ide.services.builder.GradleBuildServiceConnnection

import com.tom.rv2ide.services.builder.gradleDistributionParams

import com.tom.rv2ide.tasks.executeAsyncProvideError

import com.tom.rv2ide.tasks.executeWithProgress

import com.tom.rv2ide.tooling.api.messages.AndroidInitializationParams

import com.tom.rv2ide.tooling.api.messages.InitializeProjectParams

import com.tom.rv2ide.tooling.api.messages.result.InitializeResult

import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult

import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_DIRECTORY_INACCESSIBLE

import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_DIRECTORY

import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_FOUND

import com.tom.rv2ide.tooling.api.models.BuildVariantInfo

import com.tom.rv2ide.tooling.api.models.mapToSelectedVariants

import com.tom.rv2ide.utils.BuildLogErrorExtractor

import com.tom.rv2ide.utils.DURATION_INDEFINITE

import com.tom.rv2ide.utils.DialogUtils.newMaterialDialogBuilder

import com.tom.rv2ide.utils.RecursiveFileSearcher

import com.tom.rv2ide.utils.flashError

import com.tom.rv2ide.utils.flashbarBuilder

import com.tom.rv2ide.utils.resolveAttr

import com.tom.rv2ide.utils.showOnUiThread

import com.tom.rv2ide.utils.withIcon

import com.tom.rv2ide.viewmodel.BuildVariantsViewModel

import java.io.File

import java.util.concurrent.CompletableFuture

import java.util.concurrent.atomic.AtomicLong

import java.util.regex.Pattern

import java.util.stream.Collectors

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.Job

import kotlinx.coroutines.launch

import kotlinx.coroutines.withContext

import android.view.WindowManager

import com.google.android.material.bottomsheet.BottomSheetBehavior



/** @author Akash Yadav

 * Modifications by

 * Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null

 */

@Suppress("MemberVisibilityCanBePrivate")

abstract class ProjectHandlerActivity : BaseEditorActivity() {



  protected val buildVariantsViewModel by viewModels<BuildVariantsViewModel>()



  protected var mSearchingProgress: ProgressSheet? = null

  protected var mFindInProjectDialog: AlertDialog? = null

  protected var syncNotificationFlashbar: Flashbar? = null

  protected var initFailedFlashbar: Flashbar? = null

  protected var projectSetupFailedDialog: AlertDialog? = null

  protected var isFromSavedInstance = false

  protected var shouldInitialize = false

  protected val hasPromptedToolchainMismatch = java.util.concurrent.atomic.AtomicBoolean(false)

  protected val initGenerationId = AtomicLong(0L)

  protected var projectSetupJob: Job? = null

  protected var initializingFuture: CompletableFuture<out InitializeResult?>? = null



  val findInProjectDialog: AlertDialog

    get() {

      if (mFindInProjectDialog == null) {

        createFindInProjectDialog()

      }

      return mFindInProjectDialog!!

    }



  protected val mBuildEventListener = EditorBuildEventListener()



  private val buildServiceConnection = GradleBuildServiceConnnection()



  companion object {



    const val STATE_KEY_FROM_SAVED_INSTANACE = "ide.editor.isFromSavedInstance"

    const val STATE_KEY_SHOULD_INITIALIZE = "ide.editor.isInitializing"

    private const val BOTTOM_SHEET_HIDE_REASON_FIND_DIALOG = "find_in_project_dialog"

  }



  abstract override fun doCloseAll(runAfter: () -> Unit)



  abstract fun saveOpenedFiles()



  override fun doDismissSearchProgress() {

    if (mSearchingProgress?.isShowing == true) {

      mSearchingProgress!!.dismiss()

    }

  }



  override fun doConfirmProjectClose() {

    confirmProjectClose()

  }



  override fun onCreate(savedInstanceState: Bundle?) {

    super.onCreate(savedInstanceState)



    savedInstanceState?.let {

      this.shouldInitialize = it.getBoolean(STATE_KEY_SHOULD_INITIALIZE, true)

      this.isFromSavedInstance = it.getBoolean(STATE_KEY_FROM_SAVED_INSTANACE, false)

    }

        ?: run {

          this.shouldInitialize = true

          this.isFromSavedInstance = false

        }



    editorViewModel._isSyncNeeded.observe(this) { isSyncNeeded ->

      if (!isSyncNeeded) {

        // dismiss if already showing

        syncNotificationFlashbar?.dismiss()

        return@observe

      }



      if (syncNotificationFlashbar?.isShowing() == true) {

        // already shown

        return@observe

      }



      notifySyncNeeded()

    }



    startServices()

  }



  override fun onSaveInstanceState(outState: Bundle) {

    super.onSaveInstanceState(outState)

    outState.apply {

      putBoolean(STATE_KEY_SHOULD_INITIALIZE, !editorViewModel.isInitializing)

      putBoolean(STATE_KEY_FROM_SAVED_INSTANACE, true)

    }

  }



  override fun onPause() {

    super.onPause()

    if (isDestroying) {

      // reset these values here

      // sometimes, when the IDE closed and reopened instantly, these values prevent initialization

      // of the project

      ProjectManagerImpl.getInstance().destroy()



      editorViewModel.isInitializing = false

      editorViewModel.isBuildInProgress = false

    }

  }



  override fun preDestroy() {



    syncNotificationFlashbar?.dismiss()

    syncNotificationFlashbar = null

    initFailedFlashbar?.dismiss()

    initFailedFlashbar = null

    runCatching { projectSetupFailedDialog?.dismiss() }
    projectSetupFailedDialog = null
    runCatching { com.tom.rv2ide.toolchain.AutoFixConfigBottomSheet.dismissOnOpenPromptDialog() }

    if (isDestroying) {

      releaseServerListener()

      initGenerationId.incrementAndGet()

      this.projectSetupJob?.cancel()

      this.projectSetupJob = null

      this.initializingFuture?.cancel(true)

      this.initializingFuture = null

      if (!isFinishing && !isDestroyed) {
        closeProject(false)
      }

    }



    if (IDELanguageClientImpl.isInitialized()) {

      IDELanguageClientImpl.shutdown()

    }



    super.preDestroy()



    if (isDestroying) {



      try {

        stopLanguageServers()

      } catch (err: Exception) {

        log.error("Failed to stop editor services.")

      }



      try {

        unbindService(buildServiceConnection)

        buildServiceConnection.onConnected = {}

      } catch (err: Throwable) {

        log.error("Unable to unbind service")

      } finally {

        Lookup.getDefault().apply {

          (lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService?)?.setEventListener(null)



          unregister(BuildService.KEY_BUILD_SERVICE)

        }



        mBuildEventListener.release()

        editorViewModel.isBoundToBuildSerice = false

      }

    }

  }



  fun setStatus(status: CharSequence) {

    setStatus(status, Gravity.CENTER)

  }



  fun setStatus(status: CharSequence, @GravityInt gravity: Int) {

    doSetStatus(status, gravity)

  }



  fun appendBuildOutput(str: String) {

    content.bottomSheet.appendBuildOut(str)

  }



  fun dismissProjectSetupErrorUi() {
    runOnUiThread {
      runCatching { projectSetupFailedDialog?.dismiss() }
      projectSetupFailedDialog = null
      runCatching { initFailedFlashbar?.dismiss() }
      initFailedFlashbar = null
      runCatching { syncNotificationFlashbar?.dismiss() }
      syncNotificationFlashbar = null
    }
  }

  fun cancelInFlightDefaultInitAndAdvanceGeneration(): Long {
    val nextGen = initGenerationId.incrementAndGet()
    runCatching { initializingFuture?.cancel(true) }
    initializingFuture = null
    runCatching { projectSetupJob?.cancel() }
    projectSetupJob = null
    editorViewModel.isInitializing = false
    dismissProjectSetupErrorUi()
    return nextGen
  }

  override fun openAutoFixConfigSheet(autoStart: Boolean) {
    if (autoStart) {
      cancelInFlightDefaultInitAndAdvanceGeneration()
    }
    super.openAutoFixConfigSheet(autoStart)
  }

  fun notifySyncNeeded() {

    notifySyncNeeded { initializeProject() }

  }



  private fun notifySyncNeeded(onConfirm: () -> Unit) {

    val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)

    if (buildService == null || editorViewModel.isInitializing || buildService.isBuildInProgress)

        return



    this.syncNotificationFlashbar?.dismiss()



    this.syncNotificationFlashbar =

        flashbarBuilder(

                duration = DURATION_INDEFINITE,

                backgroundColor = resolveAttr(R.attr.colorSecondaryContainer),

                messageColor = resolveAttr(R.attr.colorOnSecondaryContainer),

            )

            .withIcon(

                R.drawable.ic_sync,

                colorFilter = resolveAttr(R.attr.colorOnSecondaryContainer),

            )

            .message(string.msg_sync_needed)

            .positiveActionText(string.btn_sync)

            .positiveActionTapListener {

              onConfirm()

              it.dismiss()

            }

            .negativeActionText(string.btn_ignore_changes)

            .negativeActionTapListener(Flashbar::dismiss)

            .build()



    this.syncNotificationFlashbar?.showOnUiThread()

  }



  fun startServices() {

    initLspClient()

    val projectDir = runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull()
    val orchestratorBusy =
        com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.liveState.value.isRunning
    if (!orchestratorBusy &&
        !isFromSavedInstance &&
        projectDir != null &&
        projectDir.isDirectory &&
        hasPromptedToolchainMismatch.compareAndSet(false, true)
    ) {
      editorActivityScope.launch(Dispatchers.IO) {
        val plan = runCatching {
          com.tom.rv2ide.toolchain.ProjectAutoConfigAnalyzer.analyze(
              this@ProjectHandlerActivity,
              projectDir,
          )
        }.onFailure { err ->
          log.warn("ProjectAutoConfigAnalyzer failed in startServices: {}", err.message, err)
        }.getOrNull()
        if (plan != null) {
          runCatching {
            com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.updateBadgeAttention(
                projectDir,
                plan.needsConfigurationOrFix,
                plan.detectedMode,
            )
          }
        }
        withContext(Dispatchers.Main.immediate) {
          if (isFinishing || isDestroyed) return@withContext
          if (plan != null && plan.shouldPromptOnOpen) {
            com.tom.rv2ide.toolchain.AutoFixConfigBottomSheet.showOnOpenPromptDialog(
                activity = this@ProjectHandlerActivity,
                plan = plan,
                onAutoConfigure = {
                  openAutoFixConfigSheet(autoStart = true)
                },
                onManualSkip = { dontAskAgain ->
                  if (dontAskAgain) {
                    editorActivityScope.launch(Dispatchers.IO) {
                      runCatching {
                        com.tom.rv2ide.toolchain.ProjectAutoConfigAnalyzer.saveState(
                            projectRoot = projectDir,
                            plan = plan,
                            configuredBuildMode = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE",
                            jdkVersion = plan.inventory.activeJdkMajor?.toString(),
                            gradleVersion = plan.inventory.activeGradleVersion,
                            ndkVersion = plan.inventory.activeOnlineNdk,
                            dontAskAgain = true,
                        )
                      }
                    }
                  }
                  continueStartServicesAfterPrompt()
                },
            )
          } else {
            continueStartServicesAfterPrompt()
          }
        }
      }
      return
    }

    continueStartServicesAfterPrompt()
  }

  private fun continueStartServicesAfterPrompt() {
    if (isFinishing || isDestroyed) return

    if (BuildPreferences.isOfflineNdkBuild) {
      log.info("Offline NDK Mode active: keeping GradleBuildService, ToolingServer, and Gradle daemons asleep.")
      com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.enforceBuildModeIsolation(
          this,
          editorViewModel.getOpenedFiles(),
      )
      ThreadUtils.runOnUiThread {
        preProjectInit()
        postProjectInit(true, null)
        setStatus("Offline NDK Mode: Ready")
      }
      return
    }

    val service = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as GradleBuildService?

    if (editorViewModel.isBoundToBuildSerice && service != null) {

      log.info("Reusing already started Gradle build service")

      onGradleBuildServiceConnected(service)

      return

    } else {

      log.info("Binding to Gradle build service...")

    }



    buildServiceConnection.onConnected = this::onGradleBuildServiceConnected



    if (

        bindService(

            Intent(this, GradleBuildService::class.java),

            buildServiceConnection,

            BIND_AUTO_CREATE or BIND_IMPORTANT,

        )

    ) {

      log.info("Bind request for Gradle build service was successful...")

    } else {

      log.error("Gradle build service doesn't exist or the IDE is not allowed to access it.")

    }

  }



  /**

   * Initialize (sync) the project.

   *

   * @param buildVariantsProvider A function which returns the map of project paths to the selected

   *   build variants. This function is called asynchronously.

   */

  fun initializeProject(buildVariantsProvider: () -> Map<String, String>) {

    executeWithProgress { progress ->

      executeAsyncProvideError(buildVariantsProvider::invoke) { result, error ->

        com.tom.rv2ide.tasks.runOnUiThread { progress.dismiss() }



        if (result == null || error != null) {

          val msg = getString(string.msg_build_variants_fetch_failed)

          flashError(msg)

          log.error(msg, error)

          return@executeAsyncProvideError

        }



        com.tom.rv2ide.tasks.runOnUiThread { initializeProject(result) }

      }

    }

  }



  fun initializeProject() {

    val currentVariants = buildVariantsViewModel._buildVariants.value



    // no information about the build variants is available

    // use the default variant selections

    if (currentVariants == null) {

      log.debug(

          "No variant selection information available. Default build variants will be selected."

      )

      initializeProject(emptyMap())

      return

    }



    // variant selection information is available

    // but there are updated & unsaved variant selections

    // use the updated variant selections to initialize the project

    if (buildVariantsViewModel.updatedBuildVariants.isNotEmpty()) {

      val newSelections = currentVariants.toMutableMap()

      newSelections.putAll(buildVariantsViewModel.updatedBuildVariants)

      initializeProject {

        newSelections.mapToSelectedVariants().also {

          log.debug("Initializing project with new build variant selections: {}", it)

        }

      }

      return

    }



    // variant selection information is available but no variant selections have been updated

    // the user might be trying to sync the project from options menu

    // initialize the project with the existing selected variants

    initializeProject {

      log.debug("Re-initializing project with existing build variant selections")

      currentVariants.mapToSelectedVariants()

    }

  }



  /**

   * Initialize (sync) the project.

   *

   * @param buildVariants A map of project paths to the selected build variants.

   */

  private fun cleanStaleGradleLocks() {
    Thread({
      try {
        val homeDir = Environment.HOME
        val gradleUserHome: File? = Environment.GRADLE_USER_HOME ?: (if (homeDir != null) File(homeDir, ".gradle") else null)
        if (gradleUserHome != null && gradleUserHome.exists()) {
          val targets: List<File> = listOf(
              File(gradleUserHome, "caches/journal-1"),
              File(gradleUserHome, "caches/modules-2"),
              File(gradleUserHome, "caches/transforms-3"),
              File(gradleUserHome, "wrapper/dists")
          )
          for (dir in targets) {
            if (!dir.exists()) continue
            dir.walkTopDown().maxDepth(5).forEach { f ->
              if (f.isFile && (f.name.endsWith(".lck") || f.name.endsWith(".lock") || f.name.endsWith(".part"))) {
                f.delete()
              }
            }
          }
        }
      } catch (_: Throwable) {}
    }, "gradle-lock-cleaner").apply {
      isDaemon = true
      start()
    }
  }

  fun initializeProject(buildVariants: Map<String, String>) {
    com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.resetCancellation()
    com.tom.rv2ide.builder.SharedBuildOrchestrator.resetCancellation()
    cleanStaleGradleLocks()

    val manager = ProjectManagerImpl.getInstance()
    val projectDir = manager.projectDir

    if (!projectDir.exists()) {
      log.error("GradleProject directory does not exist. Cannot initialize project")
      return
    }

    if (com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.liveState.value.isRunning) {
      log.info("Auto-Configure & Initialize is running; skipping competing default initialization.")
      return
    }

    if (editorViewModel.isInitializing) {
      if (this.initializingFuture?.isDone == false && !this.initializingFuture!!.isCancelled) {
        log.warn("Project initialization already in progress. Skipping duplicate request.")
        return
      } else {
        editorViewModel.isInitializing = false
      }
    }



    if (editorViewModel.isBuildInProgress) {

      log.warn("Build is already in progress. Cannot initialize project now.")

      return

    }



    if (BuildPreferences.isOfflineNdkBuild) {

      log.info("Offline NDK build mode is active. Setting up offline project environment...")

      cancelInFlightDefaultInitAndAdvanceGeneration()

      ThreadUtils.runOnUiThread {

        preProjectInit()

        postProjectInit(true, null)

        setStatus("Offline NDK Mode: Ready")

      }

      return

    }



    val initialized = manager.projectInitialized && manager.cachedInitResult != null

    log.debug("Is project initialized: {}", initialized)



    if (isFromSavedInstance && initialized && !shouldInitialize) {

      log.debug("Skipping init process because initialized && !wasInitializing")
      com.tom.rv2ide.projectdata.state.Initialization.setInitializing(false)
      return

    }



    ThreadUtils.runOnUiThread { preProjectInit() }



    val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)

    if (buildService == null) {

      log.error("No build service found. Cannot initialize project.")

      ThreadUtils.runOnUiThread { postProjectInit(false, null) }
      return

    }



    if (!buildService.isToolingServerStarted()) {

      flashError(string.msg_tooling_server_unavailable)

      ThreadUtils.runOnUiThread { postProjectInit(false, null) }
      return

    }



    if ((shouldInitialize || (!isFromSavedInstance && !initialized)) &&
        hasPromptedToolchainMismatch.compareAndSet(false, true)
    ) {
      editorActivityScope.launch(Dispatchers.IO) {
        val plan = runCatching {
          com.tom.rv2ide.toolchain.ProjectAutoConfigAnalyzer.analyze(
              this@ProjectHandlerActivity,
              projectDir,
          )
        }.onFailure { err ->
          log.warn("ProjectAutoConfigAnalyzer failed in initializeProject: {}", err.message, err)
        }.getOrNull()
        if (plan != null) {
          runCatching {
            com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.updateBadgeAttention(
                projectDir,
                plan.needsConfigurationOrFix,
                plan.detectedMode,
            )
          }
        }
        withContext(Dispatchers.Main.immediate) {
          if (isFinishing || isDestroyed) return@withContext
          if (plan != null && plan.shouldPromptOnOpen) {
            stopAndHideProgressIndicator()
            editorViewModel.isInitializing = false
            com.tom.rv2ide.projectdata.state.Initialization.setInitializing(false)
            setStatus("Waiting for project configuration...")
            com.tom.rv2ide.toolchain.AutoFixConfigBottomSheet.showOnOpenPromptDialog(
                activity = this@ProjectHandlerActivity,
                plan = plan,
                onAutoConfigure = { openAutoFixConfigSheet(autoStart = true) },
                onManualSkip = { dontAskAgain ->
                  if (dontAskAgain) {
                    editorActivityScope.launch(Dispatchers.IO) {
                      runCatching {
                        com.tom.rv2ide.toolchain.ProjectAutoConfigAnalyzer.saveState(
                            projectRoot = projectDir,
                            plan = plan,
                            configuredBuildMode = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE",
                            jdkVersion = plan.inventory.activeJdkMajor?.toString(),
                            gradleVersion = plan.inventory.activeGradleVersion,
                            ndkVersion = plan.inventory.activeOnlineNdk,
                            dontAskAgain = true,
                        )
                      }
                    }
                  }
                  initializeProject(buildVariants)
                },
            )
          } else {
            initializeProject(buildVariants)
          }
        }
      }
      return
    }

    val myGen = cancelInFlightDefaultInitAndAdvanceGeneration()
    editorViewModel.isInitializing = true
    val gradleSvc = buildService as? GradleBuildService
    gradleSvc?.clearRecentLogBuffers()

    this.initializingFuture =

        if (shouldInitialize || (!isFromSavedInstance && !initialized)) {

          log.debug("Sending init request to tooling server (gen={})..", myGen)

          buildService.initializeProject(createProjectInitParams(projectDir, buildVariants))

        } else {

          log.debug("Using cached initialize result as the project is already initialized")

          CompletableFuture.supplyAsync {

            log.warn("GradleProject has already been initialized. Skipping initialization process.")

            manager.cachedInitResult

          }

        }



    this.initializingFuture!!.whenCompleteAsync { result, error ->

      releaseServerListener()

      if (myGen != initGenerationId.get()) {
        log.debug("Ignoring stale Gradle initialization callback (gen={}, current={})", myGen, initGenerationId.get())
        return@whenCompleteAsync
      }

      if (result == null || !result.isSuccessful || error != null) {

        if (!CancelChecker.isCancelled(error)) {

          log.error("An error occurred initializing the project with Tooling API", error)

        }

        val fullInitLog = buildString {
          gradleSvc?.getRecentFullOutputAndStderr()?.takeIf { it.isNotBlank() }?.let {
            appendLine(it)
            appendLine()
          }
          if (result?.failure != null) {
            appendLine("Failure enum: ${result.failure}")
          }
          if (error != null) {
            appendLine("Exception: ${error.javaClass.name}: ${error.message}")
            appendLine(error.stackTraceToString())
          }
        }.trim()

        BuildLogErrorExtractor.writeInitLogAsync(
            projectRoot = projectDir,
            rawLog = fullInitLog.ifBlank { "Tooling API initialization failed (${result?.failure?.name ?: "UNKNOWN"})." },
            headerMeta = "Operation: DEFAULT_PROJECT_INIT | Status: FAILED | Gen: $myGen",
        )

        val extracted = BuildLogErrorExtractor.extractErrors(fullInitLog)
        val detailMsg = extracted.summary.takeIf { it.isNotBlank() }
            ?: error?.message
            ?: result?.failure?.name?.let { "Tooling API failed: $it" }

        ThreadUtils.runOnUiThread {
          if (myGen != initGenerationId.get()) return@runOnUiThread
          postProjectInit(false, result?.failure, detailMsg, fullInitLog)
        }

        return@whenCompleteAsync

      }



      onProjectInitialized(result, myGen)

    }

  }



  private fun createProjectInitParams(

      projectDir: File,

      buildVariants: Map<String, String>,

  ): InitializeProjectParams {

    return InitializeProjectParams(

        projectDir.absolutePath,

        gradleDistributionParams,

        createAndroidParams(buildVariants),

    )

  }



  private fun createAndroidParams(buildVariants: Map<String, String>): AndroidInitializationParams {

    if (buildVariants.isEmpty()) {

      return AndroidInitializationParams.DEFAULT

    }



    return AndroidInitializationParams(buildVariants)

  }



  private fun releaseServerListener() {

    // Release reference to server listener in order to prevent memory leak

    (Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService?)

        ?.setServerListener(null)

  }



  fun stopLanguageServers() {

    try {

      destroyLanguageServers(isChangingConfigurations)

    } catch (err: Throwable) {

      log.error("Unable to stop editor services. Please report this issue.", err)

    }

  }



  protected fun onGradleBuildServiceConnected(service: GradleBuildService) {

    log.info("Connected to Gradle build service")



    log.info("👋✨", "")

    log.info("    _    ____ ____      ")

    log.info("   / \\  / ___/ ___|   ")

    log.info("  / _ \\| |   \\___ \\  ")

    log.info(" / ___ \\ |___ ___) |   ")

    log.info("/_/   \\_\\____|____/   ")

    log.info("                        ")

    log.info("ACS Tooling API Revision 1.0            ")



    buildServiceConnection.onConnected = null

    editorViewModel.isBoundToBuildSerice = true

    Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, service)

    service.setEventListener(mBuildEventListener)
    service.addBuildStateListener { inProg ->
      runOnUiThread {
        if (!isFinishing && !isDestroyed) {
          editorViewModel.isBuildInProgress =
              inProg || com.tom.rv2ide.builder.SharedBuildOrchestrator.isBuildRunning()
        }
      }
    }
    editorViewModel.isBuildInProgress =
        service.isBuildInProgress || com.tom.rv2ide.builder.SharedBuildOrchestrator.isBuildRunning()

    if (BuildPreferences.isOfflineNdkBuild) {
      service.stopToolingServerForIdle()
      com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.enforceBuildModeIsolation(
          this,
          editorViewModel.getOpenedFiles(),
      )
      initializeProject()
      return
    }

    if (com.tom.rv2ide.toolchain.ProjectAutoFixOrchestrator.liveState.value.isRunning) {
      if (!service.isToolingServerStarted()) {
        service.startToolingServer {}
      }
      return
    }

    if (!service.isToolingServerStarted()) {

      service.startToolingServer { pid ->

        try {

          memoryUsageWatcher.watchProcess(pid, PROC_GRADLE_TOOLING)

          resetMemUsageChart()

        } catch (e: Exception) {

          log.warn("Failed to watch tooling server process: ${e.message}")

        }



        service.metadata().whenComplete { metadata, err ->

          if (metadata == null || err != null) {

            log.error("Failed to get tooling server metadata")

            return@whenComplete

          }



          if (pid != metadata.pid) {

            log.warn(

                "Tooling server pid mismatch. Expected: {}, Actual: {}. Replacing memory watcher...",

                pid,

                metadata.pid,

            )

            try {

              memoryUsageWatcher.watchProcess(metadata.pid, PROC_GRADLE_TOOLING)

              resetMemUsageChart()

            } catch (e: Exception) {

              log.warn("Failed to watch tooling server process (metadata): ${e.message}")

            }

          }

        }



        initializeProject()

      }

    } else {

      initializeProject()

    }

  }



  internal fun onAutoConfigProjectInitialized(result: InitializeResult) {
    val gen = cancelInFlightDefaultInitAndAdvanceGeneration()
    onProjectInitialized(result, gen)
  }

  /**
   * Executes [ProjectManagerImpl.setupProject] + full workspace verification on [Dispatchers.IO]
   * and only reports success if BOTH Tooling API and workspace loading succeeded cleanly.
   * Clears any stale error banners/dialogs and sets the top banner to `Project initialized` on success.
   */
  internal suspend fun applyAutoConfigProjectInitializedAndVerify(
      result: InitializeResult,
      capturedToolingLog: String = "",
      projectRoot: File? = null,
  ): Pair<Boolean, String?> =
      withContext(Dispatchers.IO) {
        val gen = cancelInFlightDefaultInitAndAdvanceGeneration()
        val manager = ProjectManagerImpl.getInstance()
        if (projectRoot != null) {
          val curDir = runCatching { manager.projectDir.canonicalFile }.getOrNull()
          val targetCanon = runCatching { projectRoot.canonicalFile }.getOrDefault(projectRoot)
          if (curDir == null || curDir != targetCanon) {
            manager.openProject(targetCanon)
          }
        }
        manager.cachedInitResult = result
        val projDir = projectRoot ?: runCatching { manager.projectDir }.getOrNull()
        val gradleSvc =
            Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService

        try {
          var proxy = Lookup.getDefault().lookup(BuildService.KEY_PROJECT_PROXY)
          if (proxy == null) {
            val waitStart = System.currentTimeMillis()
            while (proxy == null && System.currentTimeMillis() - waitStart < 3_000L) {
              kotlinx.coroutines.delay(150L)
              proxy = Lookup.getDefault().lookup(BuildService.KEY_PROJECT_PROXY)
            }
          }
          if (proxy == null) {
            val errMsg = "Tooling API project proxy (KEY_PROJECT_PROXY) is unavailable after Gradle initialization."
            BuildLogErrorExtractor.writeInitLogAtomically(
                projectRoot = projDir,
                rawLog = "$errMsg\n\n$capturedToolingLog".trim(),
                headerMeta = "Operation: AUTOCONFIG_WORKSPACE_VERIFY | Status: PROXY_NULL | Gen: $gen",
            )
            return@withContext false to errMsg
          }

          manager.setupProject(proxy)
          val workspace = manager.getWorkspace()
          if (workspace == null || manager.lastSetupError != null) {
            val realErr = buildInitFailureDiagnostic(
                manager = manager,
                result = result,
                exception = null,
                extraToolingLog = capturedToolingLog.ifBlank { gradleSvc?.getRecentFullOutputAndStderr().orEmpty() },
            )
            BuildLogErrorExtractor.writeInitLogAtomically(
                projectRoot = projDir,
                rawLog = realErr,
                headerMeta = "Operation: AUTOCONFIG_WORKSPACE_VERIFY | Status: FAILED | Gen: $gen",
            )
            return@withContext false to realErr
          }

          manager.projectInitialized = true
          manager.notifyProjectUpdate()
          updateBuildVariants(workspace.getAndroidVariantSelections())

          BuildLogErrorExtractor.writeInitLogAtomically(
              projectRoot = projDir,
              rawLog = buildString {
                if (capturedToolingLog.isNotBlank()) appendLine(capturedToolingLog.trimEnd())
                appendLine()
                appendLine("Workspace verified: rootProject=${workspace.getRootProject().name}, modules=${workspace.getSubProjects().size}")
              },
              headerMeta = "Operation: AUTOCONFIG_WORKSPACE_VERIFY | Status: SUCCESS | Gen: $gen",
          )

          withContext(Dispatchers.Main) {
            if (gen == initGenerationId.get() && !isFinishing && !isDestroyed) {
              dismissProjectSetupErrorUi()
              postProjectInit(true, null)
            }
          }
          true to null
        } catch (e: Exception) {
          log.error("Auto-config workspace verification failed", e)
          val realErr = buildInitFailureDiagnostic(
              manager = manager,
              result = result,
              exception = e,
              extraToolingLog = capturedToolingLog.ifBlank { gradleSvc?.getRecentFullOutputAndStderr().orEmpty() },
          )
          BuildLogErrorExtractor.writeInitLogAtomically(
              projectRoot = projDir,
              rawLog = realErr,
              headerMeta = "Operation: AUTOCONFIG_WORKSPACE_VERIFY | Status: EXCEPTION | Gen: $gen",
          )
          false to realErr
        }
      }

  internal fun notifyAutoConfigOfflineReady() {
    cancelInFlightDefaultInitAndAdvanceGeneration()
    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.enforceBuildModeIsolation(
        this,
        editorViewModel.getOpenedFiles(),
    )
    preProjectInit()
    postProjectInit(true, null)
    setStatus("Offline NDK Mode: Ready")
  }

  private fun buildInitFailureDiagnostic(
      manager: ProjectManagerImpl,
      result: InitializeResult?,
      exception: Exception?,
      extraToolingLog: String = "",
  ): String {
    val gradleSvc =
        Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
    val toolingTail =
        extraToolingLog.ifBlank { gradleSvc?.getRecentFullOutputAndStderr().orEmpty() }
    return buildString {
      val setupErr = manager.lastSetupError?.trim()
      if (!setupErr.isNullOrBlank()) {
        val lines = setupErr.lines()
        val firstLine = lines.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        appendLine("Workspace Setup Error: $firstLine")
        lines.drop(1).filter { it.isNotBlank() }.forEach { appendLine(it) }
        appendLine()
      }
      if (exception != null) {
        appendLine("Exception: ${exception.javaClass.name}: ${exception.message ?: exception.javaClass.simpleName}")
        appendLine(exception.stackTraceToString().lineSequence().take(18).joinToString("\n"))
        var cause = exception.cause
        var depth = 1
        while (cause != null && depth < 5) {
          appendLine("Caused by ($depth): ${cause.javaClass.name}: ${cause.message}")
          appendLine(cause.stackTraceToString().lineSequence().take(10).joinToString("\n"))
          cause = cause.cause
          depth++
        }
      }
      val stack = manager.lastSetupStackTrace
      if (!stack.isNullOrBlank() && exception == null) {
        appendLine("Setup Stack Trace:")
        appendLine(stack.lineSequence().take(16).joinToString("\n"))
        appendLine()
      }
      if (result?.failure != null) {
        appendLine("Tooling API Failure: ${result.failure}")
      }
      if (toolingTail.isNotBlank() && setupErr.isNullOrBlank() && exception == null) {
        appendLine("=== Gradle Tooling Output / stderr (last 60 lines) ===")
        appendLine(toolingTail.lines().filter { it.isNotBlank() }.takeLast(60).joinToString("\n"))
      } else if (toolingTail.isNotBlank()) {
        val hasRealGradleError = BuildLogErrorExtractor.containsBuildFailureMarker(toolingTail) ||
            BuildLogErrorExtractor.extractErrors(toolingTail, maxErrorLines = 10, maxTailLines = 10).extractedErrors.isNotEmpty()
        if (hasRealGradleError) {
          appendLine("=== Gradle Tooling Output / stderr (last 60 lines) ===")
          appendLine(toolingTail.lines().filter { it.isNotBlank() }.takeLast(60).joinToString("\n"))
        }
      }
    }.trim().ifBlank { "Workspace initialization failed (no output captured from Gradle Tooling API)." }
  }

  protected open fun onProjectInitialized(
      result: InitializeResult,
      generationId: Long = initGenerationId.get(),
  ) {

    if (generationId != initGenerationId.get()) {
      log.debug("Ignoring stale onProjectInitialized (gen={}, current={})", generationId, initGenerationId.get())
      return
    }

    val manager = ProjectManagerImpl.getInstance()

    if (isFromSavedInstance && manager.hasValidWorkspaceLoaded() && result == manager.cachedInitResult) {

      log.debug("Not setting up project as this a configuration change")
      com.tom.rv2ide.tasks.runOnUiThread {
        if (generationId == initGenerationId.get()) {
          dismissProjectSetupErrorUi()
          postProjectInit(true, null)
        }
      }
      return

    }



    manager.cachedInitResult = result

    projectSetupJob?.cancel()
    projectSetupJob =
        editorActivityScope.launch(Dispatchers.IO) {

          val projDir = runCatching { manager.projectDir }.getOrNull()
          val gradleSvc =
              Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService

          try {

            manager.setupProject()

            if (generationId != initGenerationId.get()) {
              log.debug("Discarding stale setupProject completion (gen={}, current={})", generationId, initGenerationId.get())
              return@launch
            }

            val workspace = manager.getWorkspace()



            if (workspace == null || manager.lastSetupError != null) {

              val fullDiagnostic = buildInitFailureDiagnostic(
                  manager = manager,
                  result = result,
                  exception = null,
                  extraToolingLog = gradleSvc?.getRecentFullOutputAndStderr().orEmpty(),
              )
              BuildLogErrorExtractor.writeInitLogAtomically(
                  projectRoot = projDir,
                  rawLog = fullDiagnostic,
                  headerMeta = "Operation: PROJECT_WORKSPACE_SETUP | Status: FAILED | Gen: $generationId",
              )
              val extracted = BuildLogErrorExtractor.extractErrors(fullDiagnostic)
              val concise =
                  extracted.summary.takeIf { it.isNotBlank() }
                      ?: manager.lastSetupError
                      ?: "Workspace initialization failed: Gradle returned an empty/invalid project model."

              com.tom.rv2ide.tasks.runOnUiThread {

                if (generationId != initGenerationId.get()) return@runOnUiThread

                showProjectSetupFailedDialog(
                    errorMessage = concise,
                    exception = null,
                    rawDiagnosticTail = fullDiagnostic,
                )

                postProjectInit(false, null, concise, fullDiagnostic)

              }

              return@launch

            }



            manager.notifyProjectUpdate()

            updateBuildVariants(workspace.getAndroidVariantSelections())

            BuildLogErrorExtractor.writeInitLogAtomically(
                projectRoot = projDir,
                rawLog = buildString {
                  val tail = gradleSvc?.getRecentFullOutputAndStderr().orEmpty()
                  if (tail.isNotBlank()) appendLine(tail)
                  appendLine("Workspace verified: rootProject=${workspace.getRootProject().name}, modules=${workspace.getSubProjects().size}")
                },
                headerMeta = "Operation: PROJECT_WORKSPACE_SETUP | Status: SUCCESS | Gen: $generationId",
            )



            com.tom.rv2ide.tasks.runOnUiThread {
              if (generationId != initGenerationId.get()) return@runOnUiThread
              dismissProjectSetupErrorUi()
              postProjectInit(true, null)
            }

          } catch (e: Exception) {

            if (generationId != initGenerationId.get()) return@launch

            log.error("Project setup failed", e)

            val fullDiagnostic = buildInitFailureDiagnostic(
                manager = manager,
                result = result,
                exception = e,
                extraToolingLog = gradleSvc?.getRecentFullOutputAndStderr().orEmpty(),
            )
            BuildLogErrorExtractor.writeInitLogAtomically(
                projectRoot = projDir,
                rawLog = fullDiagnostic,
                headerMeta = "Operation: PROJECT_WORKSPACE_SETUP | Status: EXCEPTION | Gen: $generationId",
            )

            com.tom.rv2ide.tasks.runOnUiThread {

              if (generationId != initGenerationId.get()) return@runOnUiThread

              val errorMessage =

                  when {

                    e.message?.contains("workspace", ignoreCase = true) == true ->

                        "Failed to configure workspace: ${e.message}"

                    e.message?.contains("build", ignoreCase = true) == true ->

                        "Failed to build project model: ${e.message}"

                    else -> "Project setup failed: ${e.message ?: "Unknown error occurred"}"

                  }

              showProjectSetupFailedDialog(errorMessage, e, fullDiagnostic)

              postProjectInit(false, null, errorMessage, fullDiagnostic)

            }

          }

        }

  }



  private fun showProjectSetupFailedDialog(
      errorMessage: String,
      exception: Exception?,
      rawDiagnosticTail: String = "",
  ) {

      if (isFinishing || isDestroyed) {

          log.warn("Activity is finishing/destroyed. Cannot show error dialog.")

          return

      }

      runCatching { projectSetupFailedDialog?.dismiss() }
      projectSetupFailedDialog = null

      val gradleSvc =
          Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
      val extraLog = rawDiagnosticTail.ifBlank { gradleSvc?.getRecentFullOutputAndStderr().orEmpty() }

      val fullErrorDetails = buildString {

        appendLine("Error Message:")

        appendLine(errorMessage)

        appendLine()



        if (exception != null) {

          appendLine("Exception Details:")

          appendLine("Type: ${exception.javaClass.name}")

          appendLine("Message: ${exception.message}")

          appendLine()

          appendLine("Stack Trace:")

          appendLine(exception.stackTraceToString())



          var cause = exception.cause

          var depth = 1

          while (cause != null && depth < 5) {

            appendLine()

            appendLine("Caused by ($depth):")

            appendLine("Type: ${cause.javaClass.name}")

            appendLine("Message: ${cause.message}")

            appendLine(cause.stackTraceToString())

            cause = cause.cause

            depth++

          }

        }

        if (extraLog.isNotBlank() && !toString().contains(extraLog.take(80))) {
          appendLine()
          appendLine("Gradle Tooling Output / stderr (last 60 lines):")
          appendLine(extraLog.lines().filter { it.isNotBlank() }.takeLast(60).joinToString("\n"))
        }

        appendLine()
        appendLine("Full log saved at `${BuildLogErrorExtractor.INIT_LOG_REL_PATH}` (and `${BuildLogErrorExtractor.BUILD_LOG_REL_PATH}`).")

      }



      try {

        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager

        val clip = android.content.ClipData.newPlainText("Project Setup Error", fullErrorDetails)

        clipboard.setPrimaryClip(clip)

        log.info("Error details copied to clipboard")

      } catch (e: Exception) {

        log.error("Failed to copy error to clipboard", e)

      }



      if (isFinishing || isDestroyed) {

          log.warn("Activity finished before showing dialog.")

          return

      }

      val extracted = BuildLogErrorExtractor.extractErrors(fullErrorDetails, maxErrorLines = 15, maxTailLines = 25)
      val fixWithAiPrompt = buildString {
        appendLine("Project initialization / setup failed. Please diagnose and fix the issue:")
        appendLine()
        if (extracted.extractedErrors.isNotEmpty()) {
          appendLine("Extracted Errors:")
          extracted.extractedErrors.forEach { appendLine(it) }
        } else {
          appendLine(errorMessage)
        }
        appendLine()
        appendLine(
            "Full log saved at `${BuildLogErrorExtractor.BUILD_LOG_REL_PATH}` (and `${BuildLogErrorExtractor.INIT_LOG_REL_PATH}`). " +
                "Inspect `${BuildLogErrorExtractor.INIT_LOG_REL_PATH}` first and use `analyze_project_toolchain`, `configure_project_toolchain`, `install_ide_package`, or `auto_fix_and_init_project` if toolchain/config changes are needed."
        )
      }

      val builder = newMaterialDialogBuilder(this)

      builder.setTitle("Project Setup Failed")

      builder.setMessage(

          "The project could not be initialized properly.\n\n${errorMessage.take(600)}\n\nFull error details have been copied to clipboard.\nFull log: ${BuildLogErrorExtractor.INIT_LOG_REL_PATH}\n\nYou can try:\n• Auto-Fix to repair toolchain/config automatically\n• Fix with AI to analyze logs and fix code/config\n• Syncing or retrying project initialization"

      )

      builder.setIcon(R.drawable.ic_error)

      builder.setCancelable(false)



      builder.setPositiveButton("Auto-Fix") { dialog, _ ->

        dialog.dismiss()

        projectSetupFailedDialog = null

        if (!isFinishing && !isDestroyed) {

          openAutoFixConfigSheet(autoStart = true)

        }

      }



      builder.setNegativeButton("Fix with AI") { dialog, _ ->

        dialog.dismiss()

        projectSetupFailedDialog = null

        if (!isFinishing && !isDestroyed) {

          handOffToAiAgent(fixWithAiPrompt)

        }

      }



      builder.setNeutralButton("Retry / Close") { dialog, _ ->

        dialog.dismiss()

        projectSetupFailedDialog = null

        if (!isFinishing && !isDestroyed) {

          val subBuilder = newMaterialDialogBuilder(this)
          subBuilder.setTitle("Project Setup Options")
          subBuilder.setItems(arrayOf("Retry Initialization", "Close Project")) { subDlg, which ->
            subDlg.dismiss()
            if (which == 0) initializeProject() else confirmProjectClose()
          }
          subBuilder.setNegativeButton(android.R.string.cancel, null)
          subBuilder.show()

        }

      }



      try {

          if (!isFinishing && !isDestroyed) {

              projectSetupFailedDialog = builder.show()

          }

      } catch (e: WindowManager.BadTokenException) {

          log.error("Failed to show dialog - activity token invalid", e)

      }

  }



  protected open fun preProjectInit() {
    dismissProjectSetupErrorUi()
    com.tom.rv2ide.actions.build.QuickRunWithCancellationAction.resetCancellation()
    com.tom.rv2ide.builder.SharedBuildOrchestrator.resetCancellation()
    com.tom.rv2ide.projectdata.state.Initialization.setInitializing(true)
    com.tom.rv2ide.projectdata.state.lsp.Index.setIsIndexing(false)
    com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
        com.tom.rv2ide.fragments.sidebar.BuildState.BUILDING,
        "Initializing project..."
    )
    setStatus(getString(string.msg_initializing_project))
    editorViewModel.isInitializing = true
    showProgressIndicator()
    content.bottomSheet.clearBuildOutput()
    showBuildOutput()
    content.bottomSheet.appendBuildOut("[Project Initialization Started]")
  }

  protected open fun postProjectInit(
      isSuccessful: Boolean,
      failure: TaskExecutionResult.Failure?,
      detailMessage: String? = null,
      fullLogDetail: String? = null,
  ) {
    val manager = ProjectManagerImpl.getInstance()
    try {
      stopAndHideProgressIndicator()

      if (!isSuccessful) {
        val initFailed = getString(string.msg_project_initialization_failed)
        setStatus(initFailed)
        com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
            com.tom.rv2ide.fragments.sidebar.BuildState.BUILD_FAILED,
            detailMessage?.lines()?.firstOrNull()?.take(160) ?: "Project Initialization Failed"
        )

        val msg =
            when (failure) {
              PROJECT_DIRECTORY_INACCESSIBLE -> string.msg_project_dir_inaccessible
              PROJECT_NOT_DIRECTORY -> string.msg_file_is_not_dir
              PROJECT_NOT_FOUND -> string.msg_project_dir_doesnt_exist
              else -> null
            }?.let { "$initFailed: ${getString(it)}" }

        val errBannerMsg =
            detailMessage?.lines()?.firstOrNull { it.isNotBlank() }?.take(140)
                ?: msg
                ?: initFailed
        runCatching {
          initFailedFlashbar?.dismiss()
          val bar =
              flashbarBuilder(duration = 5000L)
                  .withIcon(
                      R.drawable.ic_lucide_x_circle,
                      colorFilter = com.tom.rv2ide.utils.COLOR_ERROR,
                  )
                  .title(initFailed)
                  .message(errBannerMsg)
                  .positiveActionText("Auto-Fix")
                  .positiveActionTapListener { b ->
                    b.dismiss()
                    if (!isFinishing && !isDestroyed) {
                      openAutoFixConfigSheet(autoStart = true)
                    }
                  }
                  .negativeActionText("Fix with AI")
                  .negativeActionTapListener { b ->
                    b.dismiss()
                    if (!isFinishing && !isDestroyed) {
                      val aiPrompt = buildString {
                        appendLine("Project initialization failed: ${detailMessage ?: errBannerMsg}")
                        if (!fullLogDetail.isNullOrBlank()) {
                          val ext = BuildLogErrorExtractor.extractErrors(fullLogDetail, maxErrorLines = 15, maxTailLines = 30)
                          if (ext.extractedErrors.isNotEmpty()) {
                            appendLine()
                            appendLine("Extracted Errors:")
                            ext.extractedErrors.forEach { appendLine(it) }
                          }
                        }
                        appendLine()
                        appendLine("Full log saved at `${BuildLogErrorExtractor.BUILD_LOG_REL_PATH}` (and `${BuildLogErrorExtractor.INIT_LOG_REL_PATH}`).")
                      }
                      handOffToAiAgent(aiPrompt)
                    }
                  }
                  .build()
          initFailedFlashbar = bar
          bar.show()
        }.onFailure {
          flashError(errBannerMsg)
        }

        editorViewModel.isInitializing = false
        manager.projectInitialized = false
        return
      }

      dismissProjectSetupErrorUi()
      initialSetup()
      setStatus(getString(string.msg_project_initialized))
      com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
          com.tom.rv2ide.fragments.sidebar.BuildState.IDLE,
          "Project Ready"
      )
      editorViewModel.isInitializing = false
      manager.projectInitialized = true

      if (mFindInProjectDialog?.isShowing == true) {
        mFindInProjectDialog!!.dismiss()
      }

      mFindInProjectDialog = null // Create the dialog again if needed
    } finally {
      editorViewModel.isInitializing = false
      com.tom.rv2ide.projectdata.state.Initialization.setInitializing(false)
      if (!isSuccessful || BuildPreferences.isOfflineNdkBuild) {
        com.tom.rv2ide.projectdata.state.lsp.Index.setIsIndexing(false)
      }
    }
  }



  private fun updateBuildVariants(buildVariants: Map<String, BuildVariantInfo>) {

    // avoid using the 'runOnUiThread' method defined in the activity

    com.tom.rv2ide.tasks.runOnUiThread {

      buildVariantsViewModel.buildVariants = buildVariants

      buildVariantsViewModel.resetUpdatedSelections()

    }

  }



  protected open fun createFindInProjectDialog(): AlertDialog? {

    val manager = ProjectManagerImpl.getInstance()

    if (manager.getWorkspace() == null) {

      log.warn("No root project model found. Is the project initialized?")

      flashError(getString(string.msg_project_not_initialized))

      return null

    }



    val moduleDirs =

        try {

          manager

              .getWorkspace()!!

              .getSubProjects()

              .stream()

              .map(GradleProject::projectDir)

              .collect(Collectors.toList())

        } catch (e: Throwable) {

          flashError(getString(string.msg_no_modules))

          emptyList()

        }



    return createFindInProjectDialog(moduleDirs)

  }



  protected open fun createFindInProjectDialog(moduleDirs: List<File>): AlertDialog? {

    val srcDirs = mutableListOf<File>()

    val binding = LayoutSearchProjectBinding.inflate(layoutInflater)

    binding.modulesContainer.removeAllViews()



    for (i in moduleDirs.indices) {

      val module = moduleDirs[i]

      val src = File(module, "src")



      if (!module.exists() || !module.isDirectory || !src.exists() || !src.isDirectory) {

        continue

      }



      val check = CheckBox(this)

      check.text = module.name

      check.isChecked = true



      val params = MarginLayoutParams(-2, -2)

      params.bottomMargin = SizeUtils.dp2px(4f)

      binding.modulesContainer.addView(check, params)

      srcDirs.add(src)

    }



    val builder = newMaterialDialogBuilder(this)

    builder.setTitle(string.menu_find_project)

    builder.setView(binding.root)

    builder.setCancelable(false)

    

    builder.setPositiveButton(string.menu_find) { dialog, _ ->

      val text = binding.input.editText!!.text.toString().trim()

      if (text.isEmpty()) {

        flashError(string.msg_empty_search_query)

        return@setPositiveButton

      }



      val searchDirs = mutableListOf<File>()

      for (i in 0 until binding.modulesContainer.childCount) {

        val check = binding.modulesContainer.getChildAt(i) as CheckBox

        if (check.isChecked) {

          searchDirs.add(srcDirs[i])

        }

      }



      val extensions = binding.filter.editText!!.text.toString().trim()

      val extensionList = mutableListOf<String>()

      if (extensions.isNotEmpty()) {

        if (extensions.contains("|")) {

          for (str in

              extensions

                  .split(Pattern.quote("|").toRegex())

                  .dropLastWhile { it.isEmpty() }

                  .toTypedArray()) {

            if (str.trim().isEmpty()) {

              continue

            }

            extensionList.add(str)

          }

        } else {

          extensionList.add(extensions)

        }

      }



      if (searchDirs.isEmpty()) {

        flashError(string.msg_select_search_modules)

      } else {

        dialog.dismiss()



        getProgressSheet(string.msg_searching_project)?.apply {

          show(supportFragmentManager, "search_in_project_progress")

        }



        RecursiveFileSearcher.searchRecursiveAsync(text, extensionList, searchDirs) { results ->

          handleSearchResults(results)

        }

      }

    }



    builder.setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.dismiss() }

    

    mFindInProjectDialog = builder.create()



    mFindInProjectDialog?.setOnShowListener {

      requestBottomSheetHeaderHide(BOTTOM_SHEET_HIDE_REASON_FIND_DIALOG)

    }



    mFindInProjectDialog?.setOnDismissListener {

      releaseBottomSheetHeaderHide(BOTTOM_SHEET_HIDE_REASON_FIND_DIALOG)

    }



    return mFindInProjectDialog

  }



  private fun initialSetup() {

    val manager = ProjectManagerImpl.getInstance()

    GeneralPreferences.lastOpenedProject = manager.projectDirPath

    try {

      val workspace = manager.getWorkspace()

      if (workspace == null) {

        log.warn("GradleProject not initialized. Skipping initial setup...")

        return

      }



      var projectName = workspace.getRootProject().name

      if (projectName.isEmpty()) {

        projectName = manager.projectDir.name

      }



      // supportActionBar!!.subtitle = projectName

      // supportActionBar!!.setTitle("AndroidCS")

    } catch (th: Throwable) {

      // ignored

    }

  }



  private fun closeProject(manualFinish: Boolean) {

    if (manualFinish) {

      // if the user is manually closing the project,

      // save the opened files cache

      // this is needed because in this case, the opened files cache will be empty

      // when onPause will be called.

      saveOpenedFiles()



      // reset the lastOpenedProject if the user explicitly chose to close the project

      GeneralPreferences.lastOpenedProject = GeneralPreferences.NO_OPENED_PROJECT

    }



    // Make sure we close files

    // This will make sure that file contents are not erased.

    doCloseAll {

      if (manualFinish) {

        finish()

      }

    }

  }



  private fun confirmProjectClose() {

    val builder = newMaterialDialogBuilder(this)

    builder.setTitle(string.title_confirm_project_close)

    builder.setMessage(string.msg_confirm_project_close)

    builder.setNegativeButton(string.no, null)

    builder.setPositiveButton(string.yes) { dialog, _ ->

      dialog.dismiss()

      closeProject(true)

    }

    builder.show()

  }



  private fun initLspClient() {

    if (!IDELanguageClientImpl.isInitialized()) {

      IDELanguageClientImpl.initialize(this as EditorHandlerActivity)

    }

    connectClient(IDELanguageClientImpl.getInstance())

  }



  open fun getProgressSheet(msg: Int): ProgressSheet? {

    doDismissSearchProgress()



    mSearchingProgress =

        ProgressSheet().also {

          it.isCancelable = false

          it.setMessage(getString(msg))

          it.setSubMessageEnabled(false)

        }



    return mSearchingProgress

  }

}

