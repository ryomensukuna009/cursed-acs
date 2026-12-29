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

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.activities.editor.ProjectHandlerActivity
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.utils.BuildLogErrorExtractor
import com.tom.rv2ide.utils.ProjectPathSanitizer
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Interactive Auto-Configure, Download & Self-Healing Initialization Bottom Sheet
 * plus On-Open project prompt builder, styled strictly with [DesignTokens] & [CursedDialogHelper].
 */
class AutoFixConfigBottomSheet : BottomSheetDialogFragment() {

  private var tvModeBadge: TextView? = null
  private var tvCurrentStep: TextView? = null
  private var tvAttemptBadge: TextView? = null
  private var progressBar: LinearProgressIndicator? = null
  private var tvProgressDetail: TextView? = null
  private var tvChangelog: TextView? = null
  private var scrollChangelog: ScrollView? = null
  private var btnCancel: MaterialButton? = null
  private var btnRevert: MaterialButton? = null
  private var btnRenameFolder: MaterialButton? = null
  private var btnHandoff: MaterialButton? = null
  private var btnPrimaryDone: MaterialButton? = null

  private var autoStartRequested: Boolean = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    autoStartRequested = arguments?.getBoolean(ARG_AUTO_START, false) ?: false
  }

  override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
    val ctx = requireContext()
    val dialog = BottomSheetDialog(ctx)
    val root = buildSheetContent(ctx)
    dialog.setContentView(root)
    CursedDialogHelper.styleBottomSheetDialog(dialog, root)

    val projectRoot = resolveProjectRoot()
    if (autoStartRequested && projectRoot != null && !ProjectAutoFixOrchestrator.liveState.value.isRunning) {
      ProjectAutoFixOrchestrator.startAsync(ctx, projectRoot, allowDownloads = true, maxAttempts = 5)
    }

    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        ProjectAutoFixOrchestrator.liveState.collectLatest { state ->
          bindLiveState(state)
        }
      }
    }

    return dialog
  }

  private fun buildSheetContent(ctx: Context): View {
    val d = ctx.resources.displayMetrics.density
    fun dp(v: Int) = DesignTokens.dp(ctx, v)

    val root = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(18), dp(4), dp(18), dp(20))
      background = DesignTokens.topRoundedSheet(ctx)
      layoutParams = ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      )
    }

    root.addView(CursedDialogHelper.createDragHandle(ctx))

    val header = CursedDialogHelper.createHeader(
        ctx = ctx,
        title = "Auto-Configure & Initialize",
        subtitle = resolveProjectRoot()?.name ?: "Active Project",
        onClose = { dismissAllowingStateLoss() },
    )
    root.addView(header)

    // Mode + Attempt Pill Row
    val metaRow = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(12) }
    }

    val modeBadge = TextView(ctx).apply {
      text = "Detecting…"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = DesignTokens.figtreeSemibold(ctx)
      setTextColor(DesignTokens.accent(ctx))
      setPadding(dp(10), dp(4), dp(10), dp(4))
      background = DesignTokens.roundedSurface(
          ctx,
          fillColor = DesignTokens.accentTint(ctx),
          strokeColor = DesignTokens.accent(ctx),
          cornerDp = DesignTokens.RADIUS_TAG_DP,
          strokeDp = 1,
      )
    }
    tvModeBadge = modeBadge
    metaRow.addView(modeBadge)

    val attemptBadge = TextView(ctx).apply {
      text = ""
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = DesignTokens.jetbrainsMonoMedium(ctx)
      setTextColor(DesignTokens.textSecondary(ctx))
      setPadding(dp(10), dp(4), dp(10), dp(4))
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.WRAP_CONTENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { marginStart = dp(8) }
    }
    tvAttemptBadge = attemptBadge
    metaRow.addView(attemptBadge)
    root.addView(metaRow)

    // Status Card + Live Progress
    val statusCard = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(12), dp(14), dp(12))
      background = DesignTokens.roundedSurface(
          ctx,
          fillColor = DesignTokens.surfaceRaised(ctx),
          strokeColor = DesignTokens.border(ctx),
          cornerDp = DesignTokens.RADIUS_CARD_DP,
      )
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(12) }
    }

    val currentStepTv = TextView(ctx).apply {
      text = "Preparing…"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      typeface = DesignTokens.figtreeSemibold(ctx)
      setTextColor(DesignTokens.textPrimary(ctx))
    }
    tvCurrentStep = currentStepTv
    statusCard.addView(currentStepTv)

    val prog = LinearProgressIndicator(ctx).apply {
      max = 100
      progress = 0
      isIndeterminate = true
      trackCornerRadius = dp(4)
      trackThickness = dp(6)
      setIndicatorColor(DesignTokens.accent(ctx))
      trackColor = DesignTokens.border(ctx)
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(10) }
    }
    progressBar = prog
    statusCard.addView(prog)

    val progDetail = TextView(ctx).apply {
      text = ""
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = DesignTokens.jetbrainsMonoRegular(ctx)
      setTextColor(DesignTokens.textSecondary(ctx))
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(6) }
    }
    tvProgressDetail = progDetail
    statusCard.addView(progDetail)
    root.addView(statusCard)

    // Changelog / Live Activity Log
    root.addView(
        TextView(ctx).apply {
          text = "Configuration & Fix Log"
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          typeface = DesignTokens.figtreeMedium(ctx)
          setTextColor(DesignTokens.textSecondary(ctx))
          setPadding(0, dp(14), 0, dp(6))
        }
    )

    val logTv = TextView(ctx).apply {
      text = "Waiting to start…"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      typeface = DesignTokens.jetbrainsMonoRegular(ctx)
      setTextColor(DesignTokens.textPrimary(ctx))
      setPadding(dp(12), dp(10), dp(12), dp(10))
    }
    tvChangelog = logTv

    val scroll = ScrollView(ctx).apply {
      background = DesignTokens.roundedSurface(
          ctx,
          fillColor = DesignTokens.bg(ctx),
          strokeColor = DesignTokens.border(ctx),
          cornerDp = DesignTokens.RADIUS_CODE_DP,
      )
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          dp(210),
      )
      addView(logTv)
    }
    scrollChangelog = scroll
    root.addView(scroll)

    // Footer Actions Row
    val footerRow1 = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(14) }
    }

    val revertBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Revert Project Files",
        role = CursedDialogHelper.ButtonRole.OUTLINE,
        iconRes = R.drawable.ic_lucide_rotate_ccw,
        heightDp = 40,
    ) {
      val proj = resolveProjectRoot() ?: return@createPillButton
      lifecycleScope.launch {
        val res = ProjectAutoFixOrchestrator.revertLatestBackup(proj)
        if (!isAdded) return@launch
        if (res.success) {
          CursedToast.success(ctx, res.message)
          tvChangelog?.append("\n[Undo] ${res.message}")
        } else {
          CursedToast.warning(ctx, res.message)
        }
      }
    }.apply {
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
    }
    btnRevert = revertBtn
    footerRow1.addView(revertBtn)

    val cancelBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Cancel",
        role = CursedDialogHelper.ButtonRole.DANGER,
        heightDp = 40,
    ) {
      ProjectAutoFixOrchestrator.cancelActiveRun()
    }.apply {
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
        marginEnd = dp(8)
      }
    }
    btnCancel = cancelBtn
    footerRow1.addView(cancelBtn)

    val handoffBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Hand Off to AI Agent",
        role = CursedDialogHelper.ButtonRole.SECONDARY,
        iconRes = R.drawable.ic_lucide_bot,
        heightDp = 40,
    ) {
      val proj = resolveProjectRoot()
      val report = ProjectAutoFixOrchestrator.liveState.value.lastResult?.diagnosticReport
          ?: tvChangelog?.text?.toString().orEmpty()
      val rawErr = ProjectAutoFixOrchestrator.liveState.value.lastResult?.remainingError.orEmpty()
      lifecycleScope.launch {
        val logCtx = withContext(Dispatchers.IO) {
          BuildLogErrorExtractor.buildFixWithAiLogContext(proj)
        }
        if (!isAdded) return@launch
        val extracted = BuildLogErrorExtractor.extractErrors(rawErr.ifBlank { report }, maxErrorLines = 18, maxTailLines = 25)
        val prompt = buildString {
          appendLine("Project initialization / toolchain auto-configuration needs your help. Please analyze this diagnostic report and use `analyze_project_toolchain`, `install_ide_package`, `configure_project_toolchain`, or `auto_fix_and_init_project` to resolve it:")
          if (extracted.extractedErrors.isNotEmpty()) {
            appendLine()
            appendLine("Extracted Errors:")
            extracted.extractedErrors.forEach { appendLine(it) }
          }
          appendLine()
          appendLine(report)
          if (logCtx.isNotBlank()) {
            append(logCtx)
          } else {
            appendLine()
            appendLine("Full log saved at `${BuildLogErrorExtractor.BUILD_LOG_REL_PATH}` (and `${BuildLogErrorExtractor.INIT_LOG_REL_PATH}`).")
          }
        }
        dismissAllowingStateLoss()
        val act = activity as? BaseEditorActivity
        act?.handOffToAiAgent(prompt)
            ?: com.tom.rv2ide.fragments.ChatFragment.requestAiFix(prompt)
      }
    }.apply {
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
    }
    btnHandoff = handoffBtn
    footerRow1.addView(handoffBtn)

    val renameBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Auto-Rename Folder",
        role = CursedDialogHelper.ButtonRole.OUTLINE,
        heightDp = 40,
    ) {
      val proj = resolveProjectRoot() ?: return@createPillButton
      lifecycleScope.launch {
        val res = ProjectPathSanitizer.sanitizeAndRenameProjectFolder(ctx, proj)
        if (!isAdded) return@launch
        if (res.success) {
          CursedToast.success(ctx, res.message)
          tvChangelog?.append("\n[Rename] ${res.message}")
          ProjectAutoFixOrchestrator.startAsync(ctx, res.newDir, allowDownloads = true, maxAttempts = 5)
        } else {
          CursedToast.warning(ctx, res.message)
        }
      }
    }.apply {
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
    }
    btnRenameFolder = renameBtn
    footerRow1.addView(renameBtn)

    val primaryBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Auto-Configure & Fix",
        role = CursedDialogHelper.ButtonRole.PRIMARY,
        heightDp = 40,
    ) {
      val cur = ProjectAutoFixOrchestrator.liveState.value
      if (cur.isRunning) return@createPillButton
      val proj = resolveProjectRoot()
      if (proj != null) {
        ProjectAutoFixOrchestrator.startAsync(ctx, proj, allowDownloads = true, maxAttempts = 5)
      }
    }.apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
    }
    btnPrimaryDone = primaryBtn
    footerRow1.addView(primaryBtn)

    val closeBtn = CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = "Close",
        role = CursedDialogHelper.ButtonRole.SECONDARY,
        heightDp = 40,
    ) {
      dismissAllowingStateLoss()
    }.apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
        marginStart = dp(8)
      }
    }
    footerRow1.addView(closeBtn)

    root.addView(footerRow1)
    return root
  }

  private fun bindLiveState(state: AutoFixLiveState) {
    val ctx = context ?: return
    tvModeBadge?.text = state.detectedMode?.displayName ?: "Auto-Detecting"

    val statusColor =
        when (state.phase) {
          AutoFixPhase.READY -> DesignTokens.success(ctx)
          AutoFixPhase.FAILED -> DesignTokens.error(ctx)
          AutoFixPhase.CANCELLED -> DesignTokens.warning(ctx)
          else -> DesignTokens.textPrimary(ctx)
        }
    tvCurrentStep?.text = state.statusText
    tvCurrentStep?.setTextColor(statusColor)

    if (state.attempt > 0) {
      tvAttemptBadge?.visibility = View.VISIBLE
      tvAttemptBadge?.text = "Attempt ${state.attempt}/${state.maxAttempts}"
    } else {
      tvAttemptBadge?.visibility = View.GONE
    }

    val dl = state.downloadProgress
    if (state.isRunning) {
      progressBar?.visibility = View.VISIBLE
      if (dl != null && dl.percentage in 1..100) {
        progressBar?.isIndeterminate = false
        progressBar?.progress = dl.percentage
        tvProgressDetail?.visibility = View.VISIBLE
        tvProgressDetail?.text = ToolchainFormatters.formatProgressLine(dl)
      } else {
        progressBar?.isIndeterminate = true
        tvProgressDetail?.visibility = View.GONE
      }
    } else {
      progressBar?.visibility = View.GONE
      tvProgressDetail?.visibility = View.GONE
    }

    val projRoot = resolveProjectRoot()
    val inspectSummary = buildInspectStatusSummary(ctx, projRoot, state)
    if (!state.isRunning) {
      val statusTag = inspectSummary.statusLabel
      if (tvAttemptBadge?.text.isNullOrBlank() || state.phase == AutoFixPhase.IDLE) {
        tvAttemptBadge?.text = statusTag
      }
      if (state.phase == AutoFixPhase.IDLE && tvCurrentStep?.text.isNullOrBlank()) {
        tvCurrentStep?.text = "Toolchain Status · $statusTag"
      }
    }
    val logLines = buildString {
      appendLine(inspectSummary.detailHeader)
      if (state.changelog.isNotEmpty()) {
        appendLine()
        state.changelog.forEach { appendLine("• $it") }
      } else if (state.statusText.isNotBlank() && state.isRunning) {
        appendLine()
        appendLine(state.statusText)
      }
      val res = state.lastResult
      if (res != null && !state.isRunning) {
        if (res.modifiedFiles.isNotEmpty()) {
          appendLine("\nModified files: ${res.modifiedFiles.joinToString(", ")}")
        }
        if (!res.remainingError.isNullOrBlank()) {
          appendLine("\nLast Error:\n${res.remainingError.takeLast(1200)}")
        }
      }
    }.trim()

    tvChangelog?.text = logLines
    scrollChangelog?.post { scrollChangelog?.fullScroll(View.FOCUS_DOWN) }

    val hasBackup = !state.lastResult?.backupDir.isNullOrBlank()
    val showRenameBtn =
        !state.isRunning &&
            (state.lastResult?.suggestFolderRename == true ||
                (state.phase == AutoFixPhase.FAILED &&
                    ProjectPathSanitizer.hasPathOrRootNameRejectionError(state.lastResult?.remainingError.orEmpty())))
    btnCancel?.visibility = if (state.isRunning) View.VISIBLE else View.GONE
    btnCancel?.isEnabled = state.isRunning
    btnRevert?.visibility = if (!state.isRunning && hasBackup) View.VISIBLE else View.GONE
    btnRenameFolder?.visibility = if (showRenameBtn) View.VISIBLE else View.GONE
    btnHandoff?.visibility =
        if (!state.isRunning && (state.phase == AutoFixPhase.FAILED || state.lastResult?.canHandOffToAiAgent == true)) {
          View.VISIBLE
        } else {
          View.GONE
        }

    btnPrimaryDone?.isEnabled = !state.isRunning
    btnPrimaryDone?.alpha = if (state.isRunning) 0.5f else 1f
    btnPrimaryDone?.text =
        when {
          state.isRunning -> "Running…"
          inspectSummary.needsConfig -> "Start Auto-Fix"
          else -> "Auto-Configure & Fix"
        }

    // Ensure stale Project Setup Failed banners/dialogs are cleared when READY
    if (!state.isRunning && state.phase == AutoFixPhase.READY) {
      (activity as? ProjectHandlerActivity)?.let { act ->
        act.dismissProjectSetupErrorUi()
        val cached = ProjectManagerImpl.getInstance().cachedInitResult
        if (cached != null && !ProjectManagerImpl.getInstance().hasValidWorkspaceLoaded() && state.lastResult?.configuredBuildMode == "GRADLE") {
          act.onAutoConfigProjectInitialized(cached)
        }
      }
    }
  }

  private fun resolveProjectRoot(): File? {
    return SharedBuildOrchestrator.getActiveProjectDir()
        ?: runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull()
  }

  private data class InspectSummary(
      val statusLabel: String,
      val needsConfig: Boolean,
      val detailHeader: String,
  )

  private fun buildInspectStatusSummary(
      ctx: Context,
      projectRoot: File?,
      state: AutoFixLiveState,
  ): InspectSummary {
    val isOfflinePref = runCatching { com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild }.getOrDefault(false)
    val detectedModeLabel = state.detectedMode?.displayName
        ?: if (isOfflinePref) "Offline NDK" else "Gradle"
    val activeJdk = runCatching {
      com.tom.rv2ide.utils.Environment.JAVA_HOME?.name?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: "Auto / Unset"
    val activeGradle = runCatching {
      com.tom.rv2ide.utils.IBuildSystemUtils.getActiveGradleVersion()?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: "Wrapper / Auto"
    val activeNdk = runCatching {
      if (projectRoot != null) {
        val bm = if (isOfflinePref) com.tom.rv2ide.builder.BuildMode.OFFLINE_NDK else com.tom.rv2ide.builder.BuildMode.GRADLE
        com.tom.rv2ide.ndk.NdkResolver.findActiveNdkDir(projectRoot, bm)?.name
      } else null
    }.getOrNull() ?: "None"

    val hasValidWorkspace = runCatching {
      com.tom.rv2ide.projects.internal.ProjectManagerImpl.getInstance().hasValidWorkspaceLoaded()
    }.getOrDefault(false)
    val hasOfflineJni = isOfflinePref && projectRoot != null && File(projectRoot, "jni").isDirectory
    val statusLabel = when {
      state.isRunning -> "In Progress"
      state.phase == AutoFixPhase.READY || hasValidWorkspace || hasOfflineJni -> "Initialized"
      state.phase == AutoFixPhase.FAILED -> "Needs Configuration"
      else -> "Needs Configuration"
    }
    val needsConfig = statusLabel == "Needs Configuration"
    val detailHeader = buildString {
      appendLine("Mode: $detectedModeLabel · Status: $statusLabel")
      append("Toolchain: JDK=$activeJdk | Gradle=$activeGradle | NDK=$activeNdk")
    }
    return InspectSummary(
        statusLabel = statusLabel,
        needsConfig = needsConfig,
        detailHeader = detailHeader,
    )
  }

  companion object {
    const val TAG = "AutoFixConfigBottomSheet"
    private const val ARG_AUTO_START = "arg_auto_start"
    private val log = LoggerFactory.getLogger(AutoFixConfigBottomSheet::class.java)
    private val isOnOpenPromptShowing = AtomicBoolean(false)
    private var activeOnOpenDialogRef: WeakReference<AlertDialog>? = null
    private var deferredPromptJobRef: WeakReference<Job>? = null

    fun newInstance(autoStart: Boolean = false): AutoFixConfigBottomSheet {
      return AutoFixConfigBottomSheet().apply {
        arguments = Bundle().apply { putBoolean(ARG_AUTO_START, autoStart) }
      }
    }

    private fun isActivityWindowReady(activity: FragmentActivity): Boolean {
      return !activity.isFinishing &&
          !activity.isDestroyed &&
          activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
          !activity.supportFragmentManager.isStateSaved &&
          activity.window?.decorView?.windowToken != null
    }

    fun dismissOnOpenPromptDialog() {
      deferredPromptJobRef?.get()?.cancel()
      deferredPromptJobRef = null
      activeOnOpenDialogRef?.get()?.let { dlg ->
        runCatching { if (dlg.isShowing) dlg.dismiss() }
      }
      activeOnOpenDialogRef = null
      isOnOpenPromptShowing.set(false)
    }

    fun show(activity: FragmentActivity, autoStart: Boolean = false) {
      if (activity.isFinishing || activity.isDestroyed) return
      if (activity.window?.decorView?.windowToken == null) return
      val fm = activity.supportFragmentManager
      if (fm.isStateSaved) return
      if (fm.findFragmentByTag(TAG) != null) return
      runCatching {
        newInstance(autoStart).show(fm, TAG)
      }.onFailure { err ->
        log.warn("Failed to show AutoFixConfigBottomSheet: {}", err.message, err)
      }
    }

    /**
     * Shows the themed on-open prompt dialog using [CursedDialogHelper] & [DesignTokens] when a
     * newly opened project needs configuration, missing package downloads, or mode switching.
     *
     * Guards strictly on Activity lifecycle (RESUMED) and attached window token, defers one-shot
     * via [repeatOnLifecycle] if called before RESUMED, deduplicates single-instance displays, and
     * wraps inflation/show in [runCatching] so no project can crash on open.
     */
    fun showOnOpenPromptDialog(
        activity: FragmentActivity,
        plan: ProjectToolchainPlan,
        onAutoConfigure: () -> Unit,
        onManualSkip: (dontAskAgain: Boolean) -> Unit,
    ) {
      if (activity.isFinishing || activity.isDestroyed) return

      fun presentNow(): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return true
        if (!isActivityWindowReady(activity)) return false

        // Single-instance deduplication: dismiss any previous prompt before showing a new one.
        activeOnOpenDialogRef?.get()?.let { existing ->
          runCatching { if (existing.isShowing) existing.dismiss() }
        }
        activeOnOpenDialogRef = null
        isOnOpenPromptShowing.set(false)
        if (!isOnOpenPromptShowing.compareAndSet(false, true)) return true

        val ctx: Context = activity
        fun dp(v: Int) = DesignTokens.dp(ctx, v)

        return runCatching {
          val shell = CursedDialogHelper.createDialogShell(ctx, paddingDp = 20)
          var dialogRef: AlertDialog? = null
          val projectTitle = plan.projectRoot.name.ifBlank { "Project" }
          val modeLabel = plan.detectedMode.displayName.ifBlank { "Auto" }

          shell.addView(
              CursedDialogHelper.createHeader(
                  ctx = ctx,
                  title = "Configure Project Toolchain",
                  subtitle = "$projectTitle · Detected: $modeLabel",
                  onClose = {
                    runCatching { dialogRef?.dismiss() }
                    isOnOpenPromptShowing.set(false)
                    activeOnOpenDialogRef = null
                    onManualSkip(false)
                  },
              )
          )

          // Detected Mode & Summary pill
          val pillRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
          }
          pillRow.addView(
              TextView(ctx).apply {
                text = modeLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = DesignTokens.figtreeSemibold(ctx)
                setTextColor(DesignTokens.accent(ctx))
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = DesignTokens.roundedSurface(
                    ctx,
                    fillColor = DesignTokens.accentTint(ctx),
                    strokeColor = DesignTokens.accent(ctx),
                    cornerDp = DesignTokens.RADIUS_TAG_DP,
                )
              }
          )
          if (plan.totalEstimatedDownloadMb > 0) {
            pillRow.addView(
                TextView(ctx).apply {
                  text = "~${plan.totalEstimatedDownloadMb} MB download"
                  setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                  typeface = DesignTokens.figtreeMedium(ctx)
                  setTextColor(DesignTokens.warning(ctx))
                  setPadding(dp(10), dp(4), dp(10), dp(4))
                  background = DesignTokens.roundedSurface(
                      ctx,
                      fillColor = DesignTokens.warningTint(ctx),
                      strokeColor = DesignTokens.warning(ctx),
                      cornerDp = DesignTokens.RADIUS_TAG_DP,
                  )
                  layoutParams = LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  ).apply { marginStart = dp(8) }
                }
            )
          }
          shell.addView(pillRow)

          // Planned Actions List
          val actionsList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = DesignTokens.roundedSurface(
                ctx,
                fillColor = DesignTokens.surface(ctx),
                strokeColor = DesignTokens.border(ctx),
                cornerDp = DesignTokens.RADIUS_CARD_DP,
            )
          }

          fun addBullet(title: String, detail: String, color: Int) {
            if (title.isBlank()) return
            actionsList.addView(
                TextView(ctx).apply {
                  text = "• $title"
                  setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                  typeface = DesignTokens.figtreeSemibold(ctx)
                  setTextColor(color)
                  maxLines = 2
                  ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (detail.isNotBlank()) {
              actionsList.addView(
                  TextView(ctx).apply {
                    text = "  $detail"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = DesignTokens.figtreeRegular(ctx)
                    setTextColor(DesignTokens.textSecondary(ctx))
                    setPadding(0, dp(1), 0, dp(6))
                  }
              )
            }
          }

          val missingPkgs = plan.missingPackages.orEmpty()
          val cfgActions = plan.configActions.orEmpty()
          for (pkg in missingPkgs) {
            addBullet(
                "Download ${pkg.displayName.ifBlank { pkg.category }} (~${pkg.estimatedSizeMb} MB)",
                pkg.reason,
                DesignTokens.warning(ctx),
            )
          }
          for (act in cfgActions) {
            addBullet(act.title, act.detail, DesignTokens.textPrimary(ctx))
          }
          if (missingPkgs.isEmpty() && cfgActions.isEmpty()) {
            addBullet(
                "Verify & initialize $modeLabel",
                "Confirm toolchains, local.properties, and AAPT2 override before initializing.",
                DesignTokens.textPrimary(ctx),
            )
          }

          val maxScrollHeightPx = dp(240)
          val scroll = object : ScrollView(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
              val hSpec = View.MeasureSpec.makeMeasureSpec(maxScrollHeightPx, View.MeasureSpec.AT_MOST)
              super.onMeasure(widthMeasureSpec, hSpec)
            }
          }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
            addView(actionsList)
          }
          shell.addView(scroll)

          // Don't ask again checkbox
          val dontAskBox = MaterialCheckBox(ctx).apply {
            text = "Don't ask again for this project"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = DesignTokens.figtreeRegular(ctx)
            setTextColor(DesignTokens.textSecondary(ctx))
            buttonTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
          }
          shell.addView(dontAskBox)

          // Max 2 action buttons (Primary + Secondary)
          val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
          }

          val btnManual = CursedDialogHelper.createPillButton(
              ctx = ctx,
              label = "Manual (Skip)",
              role = CursedDialogHelper.ButtonRole.OUTLINE,
              heightDp = 42,
          ) {
            val checked = dontAskBox.isChecked
            runCatching { dialogRef?.dismiss() }
            isOnOpenPromptShowing.set(false)
            activeOnOpenDialogRef = null
            onManualSkip(checked)
          }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
              marginEnd = dp(8)
            }
          }
          btnRow.addView(btnManual)

          val btnAuto = CursedDialogHelper.createPillButton(
              ctx = ctx,
              label = "Auto-Configure & Initialize",
              role = CursedDialogHelper.ButtonRole.PRIMARY,
              iconRes = R.drawable.ic_lucide_sparkles,
              heightDp = 42,
          ) {
            runCatching { dialogRef?.dismiss() }
            isOnOpenPromptShowing.set(false)
            activeOnOpenDialogRef = null
            onAutoConfigure()
          }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
          }
          btnRow.addView(btnAuto)
          shell.addView(btnRow)

          if (!isActivityWindowReady(activity)) {
            isOnOpenPromptShowing.set(false)
            return@runCatching false
          }

          val createdDialog = CursedDialogHelper.showCustomDialog(
              ctx = ctx,
              contentView = shell,
              widthPercent = 0.92f,
              cancelable = true,
          )
          dialogRef = createdDialog
          activeOnOpenDialogRef = WeakReference(createdDialog)
          createdDialog.setOnDismissListener {
            isOnOpenPromptShowing.set(false)
            if (activeOnOpenDialogRef?.get() === createdDialog) {
              activeOnOpenDialogRef = null
            }
          }
          createdDialog.setOnCancelListener {
            isOnOpenPromptShowing.set(false)
            if (activeOnOpenDialogRef?.get() === createdDialog) {
              activeOnOpenDialogRef = null
            }
            onManualSkip(dontAskBox.isChecked)
          }
          true
        }.getOrElse { err ->
          isOnOpenPromptShowing.set(false)
          activeOnOpenDialogRef = null
          log.error("Failed to show Auto-Configure on-open prompt dialog: {}", err.message, err)
          if (!activity.isFinishing && !activity.isDestroyed) {
            runCatching { onManualSkip(false) }
          }
          true
        }
      }

      deferredPromptJobRef?.get()?.cancel()
      deferredPromptJobRef = null

      val shownImmediately =
          if (Looper.myLooper() == Looper.getMainLooper()) {
            presentNow()
          } else {
            false
          }
      if (shownImmediately) return

      val handled = AtomicBoolean(false)
      val job =
          activity.lifecycleScope.launch(Dispatchers.Main.immediate) {
            if (handled.get() || activity.isFinishing || activity.isDestroyed) return@launch
            if (presentNow()) {
              handled.set(true)
              return@launch
            }
            activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
              if (!handled.compareAndSet(false, true)) return@repeatOnLifecycle
              if (!presentNow() && !activity.isFinishing && !activity.isDestroyed) {
                log.warn("Auto-Configure prompt skipped: activity window not ready after RESUMED")
                runCatching { onManualSkip(false) }
              }
              deferredPromptJobRef?.get()?.cancel()
            }
          }
      deferredPromptJobRef = WeakReference(job)
    }
  }
}
