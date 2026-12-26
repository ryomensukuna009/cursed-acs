/*
 *  This file is part of AndroidCodeStudio.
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

package com.tom.rv2ide.activities

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.IdeConfigurations.net.isOnline
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.app.EdgeToEdgeIDEActivity
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.databinding.ActivityMainCrashBinding
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.PreferenceManager
import com.tom.rv2ide.ndk.NdkArchiveImporter
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.NdkSmokeTester
import com.tom.rv2ide.ndk.SafeNdkDeleteResult
import com.tom.rv2ide.ndk.SafeNdkDeleter
import com.tom.rv2ide.ndk.ToolchainDoctor
import com.tom.rv2ide.ndk.ToolchainStatus
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.toolchain.ActiveDownloadState
import com.tom.rv2ide.toolchain.DownloadCategory
import com.tom.rv2ide.toolchain.DownloadCompletionEvent
import com.tom.rv2ide.toolchain.DownloadProgress
import com.tom.rv2ide.toolchain.InstalledToolchainVersion
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.toolchain.PackageDownloadManager
import com.tom.rv2ide.toolchain.ToolchainActionResult
import com.tom.rv2ide.toolchain.ToolchainDownloadClient
import com.tom.rv2ide.toolchain.ToolchainFormatters
import com.tom.rv2ide.toolchain.ToolchainKind
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashInfo
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.viewmodel.MainViewModel
import com.tom.rv2ide.viewmodel.MainViewModel.Companion.SCREEN_MAIN
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Obsidian Multi-Version Toolchain Manager & Packages Configurations.
 */
class IDEConfigurations : EdgeToEdgeIDEActivity() {

  companion object {
    const val EXTRA_TARGET_TOOLCHAIN_KIND = "extra.target_toolchain_kind"
    const val EXTRA_TARGET_TOOLCHAIN_VERSION = "extra.target_toolchain_version"
    const val EXTRA_AUTO_START_DOWNLOAD = "extra.auto_start_download"
    const val EXTRA_TARGET_TAB = "extra.target_tab"
    const val EXTRA_OPEN_TASK_KEY = "extra.open_task_key"
  }

  private val viewModel by viewModels<MainViewModel>()
  private var _binding: ActivityMainCrashBinding? = null
  private val binding: ActivityMainCrashBinding
    get() = checkNotNull(_binding)

  private val prefManager: PreferenceManager
    get() = BaseApplication.getBaseInstance().prefManager

  private var networkMonitorJob: Job? = null
  private var refreshToolchainsJob: Job? = null
  private var refreshSdkJob: Job? = null
  private var refreshOfflineNdkJob: Job? = null
  private var refreshMiscJob: Job? = null
  private var lastActiveDownloadKeys: Set<String> = emptySet()

  private var remoteOnlineNdkVersions: List<String> = emptyList()
  private var remoteCmakeVersions: List<String> = emptyList()
  private var remoteBuildToolsUrls: Map<String, String> = emptyMap()
  private var pendingAutoDownloadConsumed = false

  private var activeTabIndex: Int = 0
  private var tabHostParent: LinearLayout? = null
  private var tabViews: Array<View> = emptyArray()
  private val tabInitialized = BooleanArray(4)
  private var hermesHasFilesCached: Boolean = false
  private var hermesHasCacheCached: Boolean = false

  private val cardHolders = mutableMapOf<ToolchainKind, ToolchainCardHolder>()
  private var btnDeleteGit: MaterialButton? = null
  private var btnDeleteOpenssh: MaterialButton? = null
  private var hermesStatusTv: android.widget.TextView? = null
  private var hermesProgressBar: android.widget.ProgressBar? = null
  private var hermesProgressLabel: android.widget.TextView? = null
  private var hermesInstallBtn: MaterialButton? = null
  private var hermesTestBtn: MaterialButton? = null
  private var hermesCleanCacheBtn: MaterialButton? = null
  private var hermesUninstallBtn: MaterialButton? = null
  private var openCodeStatusTv: android.widget.TextView? = null
  private var openCodeProgressBar: android.widget.ProgressBar? = null
  private var openCodeProgressLabel: android.widget.TextView? = null
  private var openCodeInstallBtn: MaterialButton? = null
  private var openCodeTestBtn: MaterialButton? = null
  private var openCodeUninstallBtn: MaterialButton? = null
  private var openCodeHasFilesCached: Boolean = false
  private var rgStatusTv: android.widget.TextView? = null
  private var rgInstallBtn: MaterialButton? = null
  private var rgDeleteBtn: MaterialButton? = null
  private var rishStatusTv: android.widget.TextView? = null
  private var rishInstallBtn: MaterialButton? = null
  private var rishTestBtn: MaterialButton? = null
  private var pendingRishBytes: ByteArray? = null
  private var pendingDexBytes: ByteArray? = null
  private var skillPackagesDialog: AlertDialog? = null
  private var skillPackagesDialogJob: Job? = null
  private var skillPackagesDismissedToBackground: Boolean = false

  val importNdkLauncher =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          importOfflineNdkArchive(uri)
        }
      }

  val importRishLauncher =
      registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
          importRishFilesFromUris(uris)
        }
      }

  override fun bindLayout(): View {
    _binding = ActivityMainCrashBinding.inflate(layoutInflater)
    return binding.root
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    com.tom.rv2ide.crash.CrashBreadcrumbs.add("Opened Packages Configurations")
    viewModel.setScreen(SCREEN_MAIN)

    binding.toolbar.setNavigationOnClickListener { finish() }

    setupTabs()
    observePackageDownloads()
    monitorNetworkConnection()
    fetchRemoteManifestsAndRefresh()
    maybeReopenSkillPackagesDialogFromIntent(intent)
  }

  override fun onStart() {
    super.onStart()
    PackageDownloadManager.isConfigUiVisible = true
  }

  override fun onStop() {
    PackageDownloadManager.isConfigUiVisible = false
    super.onStop()
  }

  override fun onNewIntent(intent: android.content.Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    pendingAutoDownloadConsumed = false
    handlePendingAutoDownloadIfNeeded()
    maybeReopenSkillPackagesDialogFromIntent(intent)
  }

  override fun onResume() {
    super.onResume()
    refreshActiveTab(includeSizes = true)
    applyActiveDownloadsToUi(PackageDownloadManager.activeDownloads.value)
    handlePendingAutoDownloadIfNeeded()
    maybeReopenSkillPackagesDialogIfActive()
  }

  override fun onDestroy() {
    super.onDestroy()
    skillPackagesDialogJob?.cancel()
    skillPackagesDialog?.dismiss()
    skillPackagesDialog = null
    refreshToolchainsJob?.cancel()
    refreshSdkJob?.cancel()
    refreshOfflineNdkJob?.cancel()
    refreshMiscJob?.cancel()
    hermesCleanCacheBtn = null
    networkMonitorJob?.cancel()
    btnDeleteGit = null
    btnDeleteOpenssh = null
    _binding = null
  }

  // ---------------------------------------------------------------------------
  // Tabs & Navigation
  // ---------------------------------------------------------------------------

  private fun setupTabs() {
    val tabLayout: TabLayout = binding.packagesTabLayout
    tabViews = arrayOf(
        binding.tabContentToolchains,
        binding.tabContentSdk,
        binding.tabContentOfflineNdk,
        binding.tabContentMisc
    )
    tabHostParent = binding.tabContentToolchains.parent as? LinearLayout

    fun cancelTabJob(position: Int) {
      when (position) {
        0 -> { refreshToolchainsJob?.cancel(); refreshToolchainsJob = null }
        1 -> { refreshSdkJob?.cancel(); refreshSdkJob = null }
        2 -> { refreshOfflineNdkJob?.cancel(); refreshOfflineNdkJob = null }
        3 -> { refreshMiscJob?.cancel(); refreshMiscJob = null }
      }
    }

    fun unloadTab(position: Int) {
      cancelTabJob(position)
      when (position) {
        0 -> {
          cardHolders[ToolchainKind.JDK]?.clearDynamicViews()
          cardHolders[ToolchainKind.GRADLE]?.clearDynamicViews()
          cardHolders[ToolchainKind.ONLINE_NDK]?.clearDynamicViews()
        }
        1 -> {
          cardHolders[ToolchainKind.SDK_PLATFORM]?.clearDynamicViews()
          cardHolders[ToolchainKind.SDK_BUILD_TOOLS]?.clearDynamicViews()
          cardHolders[ToolchainKind.CMAKE]?.clearDynamicViews()
        }
        2 -> {
          binding.containerOfflineNdkVersions.removeAllViews()
        }
        3 -> {
          // Keep static views wired; dynamic status re-scans on re-entry
        }
      }
      tabViews.getOrNull(position)?.let { v ->
        v.visibility = View.GONE
        tabHostParent?.removeView(v)
      }
    }

    fun ensureTabInitialized(position: Int) {
      if (position !in 0..3 || tabInitialized[position]) return
      tabInitialized[position] = true
      when (position) {
        0 -> {
          setupPolicyCard()
          setupToolchainCardsForTab(0)
          setupTerminalUtilities()
        }
        1 -> {
          setupToolchainCardsForTab(1)
        }
        2 -> {
          setupOfflineNdkTab()
        }
        3 -> {
          setupMiscTab()
        }
      }
    }

    fun switchTab(position: Int, forceAttach: Boolean = false) {
      val prev = activeTabIndex
      if (!forceAttach && prev == position && tabViews.getOrNull(position)?.parent != null) {
        return
      }
      if (forceAttach) {
        tabViews.forEachIndexed { idx, v ->
          if (idx != position) {
            cancelTabJob(idx)
            v.visibility = View.GONE
            tabHostParent?.removeView(v)
          }
        }
      } else {
        unloadTab(prev)
      }
      activeTabIndex = position
      binding.packagesScrollView.scrollTo(0, 0)
      tabViews.getOrNull(position)?.let { targetView ->
        targetView.visibility = View.VISIBLE
        if (targetView.parent == null) {
          tabHostParent?.addView(targetView)
        }
      }
      ensureTabInitialized(position)
      applyActiveDownloadsToUi(PackageDownloadManager.activeDownloads.value)
      if (position == 3) {
        maybeReopenSkillPackagesDialogIfActive()
      }
    }

    val targetKind = intent.getStringExtra(EXTRA_TARGET_TOOLCHAIN_KIND)?.let { name ->
      runCatching { ToolchainKind.valueOf(name) }.getOrNull()
    }

    val requestedTab = intent.getIntExtra(EXTRA_TARGET_TAB, -1)
    val initialTab =
        when {
          requestedTab in 0..3 -> requestedTab
          targetKind == ToolchainKind.SDK_PLATFORM ||
              targetKind == ToolchainKind.SDK_BUILD_TOOLS ||
              targetKind == ToolchainKind.CMAKE -> 1
          targetKind != null -> 0
          BuildPreferences.isOfflineNdkBuild -> 2
          else -> 0
        }

    tabLayout.getTabAt(initialTab)?.select()
    switchTab(initialTab, forceAttach = true)

    tabLayout.addOnTabSelectedListener(
        object : TabLayout.OnTabSelectedListener {
          override fun onTabSelected(tab: TabLayout.Tab?) {
            tab?.let {
              switchTab(it.position)
              refreshActiveTab(includeSizes = true)
            }
          }

          override fun onTabUnselected(tab: TabLayout.Tab?) {}

          override fun onTabReselected(tab: TabLayout.Tab?) {}
        }
    )
  }

  // ---------------------------------------------------------------------------
  // Policy & Doctor Card
  // ---------------------------------------------------------------------------

  private fun setupPolicyCard() {
    val switchAutoMatch: MaterialSwitch = binding.switchAutoMatchProject
    switchAutoMatch.isChecked = BuildPreferences.projectToolchainAutoMatch
    updatePolicySummary(switchAutoMatch.isChecked)

    switchAutoMatch.setOnCheckedChangeListener { _, isChecked ->
      BuildPreferences.projectToolchainAutoMatch = isChecked
      updatePolicySummary(isChecked)
      flashInfo(
          if (isChecked) "Project version auto-match enabled"
          else "Builds will always force Global Active toolchains"
      )
    }

    binding.btnRunToolchainDoctor.setOnClickListener { showToolchainDoctorDialog() }
    binding.btnRepairPackageDb.setOnClickListener { showRepairPackageDatabaseDialog() }
  }

  private fun updatePolicySummary(autoMatch: Boolean) {
    binding.tvPolicySummary.text =
        if (autoMatch) {
          "Auto-match installed project-required Gradle, JDK & Online NDK without overwriting global active defaults."
        } else {
          "Always force Global Active Gradle, JDK & Online NDK for every project."
        }
  }

  // ---------------------------------------------------------------------------
  // Uniform Obsidian Toolchain Card Setup
  // ---------------------------------------------------------------------------

  private fun setupToolchainCardsForTab(tabIndex: Int) {
    if (tabIndex == 0) {
      if (!cardHolders.containsKey(ToolchainKind.JDK)) {
        cardHolders[ToolchainKind.JDK] =
            ToolchainCardHolder(
                kind = ToolchainKind.JDK,
                root = binding.cardToolchainJdk.root,
                title = "Java Development Kit (JDK)",
                subtitle = MultiVersionToolchainManager.getJvmBaseDir().absolutePath,
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_code_2,
                pickerHint = "Select OpenJDK version",
                customActionLabel = "Custom",
                onCustomAction = { showCustomJdkDownloadDialog() },
                secondaryActionLabel = "Restart Daemon",
                onSecondaryAction = { restartGradleDaemonForJdk() },
            )
      }
      if (!cardHolders.containsKey(ToolchainKind.GRADLE)) {
        cardHolders[ToolchainKind.GRADLE] =
            ToolchainCardHolder(
                kind = ToolchainKind.GRADLE,
                root = binding.cardToolchainGradle.root,
                title = "Gradle Distributions",
                subtitle = MultiVersionToolchainManager.getManagedGradleBaseDir().absolutePath,
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_hammer,
                pickerHint = "Select Gradle version",
                customActionLabel = "Custom",
                onCustomAction = { showCustomGradleDownloadDialog() },
            )
      }
      if (!cardHolders.containsKey(ToolchainKind.ONLINE_NDK)) {
        cardHolders[ToolchainKind.ONLINE_NDK] =
            ToolchainCardHolder(
                kind = ToolchainKind.ONLINE_NDK,
                root = binding.cardToolchainOnlineNdk.root,
                title = "Online Gradle NDK",
                subtitle = "${NdkResolver.getOnlineSdkNdkBaseDir().absolutePath} (Gradle mode only)",
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_wrench,
                pickerHint = "Select Online NDK version",
                customActionLabel = "Custom",
                onCustomAction = { showCustomNdkDownloadDialog() },
            )
      }
    } else if (tabIndex == 1) {
      if (!cardHolders.containsKey(ToolchainKind.SDK_PLATFORM)) {
        cardHolders[ToolchainKind.SDK_PLATFORM] =
            ToolchainCardHolder(
                kind = ToolchainKind.SDK_PLATFORM,
                root = binding.cardSdkPlatforms.root,
                title = "Android SDK Platforms",
                subtitle = MultiVersionToolchainManager.getSdkPlatformsDir().absolutePath,
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_layers,
                pickerHint = "Select Android API level",
            )
      }
      if (!cardHolders.containsKey(ToolchainKind.SDK_BUILD_TOOLS)) {
        cardHolders[ToolchainKind.SDK_BUILD_TOOLS] =
            ToolchainCardHolder(
                kind = ToolchainKind.SDK_BUILD_TOOLS,
                root = binding.cardSdkBuildTools.root,
                title = "Android SDK Build-Tools",
                subtitle = MultiVersionToolchainManager.getSdkBuildToolsDir().absolutePath,
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_sliders_horizontal,
                pickerHint = "Select Build-Tools version",
            )
      }
      if (!cardHolders.containsKey(ToolchainKind.CMAKE)) {
        cardHolders[ToolchainKind.CMAKE] =
            ToolchainCardHolder(
                kind = ToolchainKind.CMAKE,
                root = binding.cardSdkCmake.root,
                title = "CMake Native Build",
                subtitle = MultiVersionToolchainManager.getSdkCmakeDir().absolutePath,
                iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_cpu,
                pickerHint = "Select CMake version",
            )
      }
    }
  }

  private inner class ToolchainCardHolder(
      val kind: ToolchainKind,
      root: View,
      title: String,
      subtitle: String,
      iconRes: Int,
      pickerHint: String,
      customActionLabel: String? = null,
      onCustomAction: (() -> Unit)? = null,
      secondaryActionLabel: String? = null,
      onSecondaryAction: (() -> Unit)? = null,
  ) {
    val ivIcon: ImageView = root.findViewById(R.id.ivCardIcon)
    val tvTitle: TextView = root.findViewById(R.id.tvCardTitle)
    val tvSubtitle: TextView = root.findViewById(R.id.tvCardSubtitle)
    val tvStatsBadge: TextView = root.findViewById(R.id.tvCardStatsBadge)
    val layoutActiveStatus: View = root.findViewById(R.id.layoutActiveStatus)
    val viewActiveDot: View = root.findViewById(R.id.viewActiveDot)
    val tvActiveSummary: TextView = root.findViewById(R.id.tvActiveSummary)
    val btnCustom: MaterialButton = root.findViewById(R.id.btnCardCustomAction)
    val btnSecondary: MaterialButton = root.findViewById(R.id.btnCardSecondaryAction)
    val tilPicker: TextInputLayout = root.findViewById(R.id.tilVersionPicker)
    val actvPicker: AutoCompleteTextView = root.findViewById(R.id.actvVersionPicker)
    val btnDownload: MaterialButton = root.findViewById(R.id.btnCardDownload)
    val layoutProgress: View = root.findViewById(R.id.layoutDownloadProgress)
    val progressBar: LinearProgressIndicator = root.findViewById(R.id.progressDownload)
    val tvProgress: TextView = root.findViewById(R.id.tvDownloadProgress)
    val btnCancel: MaterialButton = root.findViewById(R.id.btnCancelDownload)
    val containerInstalled: LinearLayout = root.findViewById(R.id.containerInstalledVersions)
    val tvEmptyInstalled: TextView = root.findViewById(R.id.tvEmptyInstalled)

    private var pickerValues: List<String> = emptyList()
    private var selectedVersion: String? = null
    private val hasCustomAction = customActionLabel != null && onCustomAction != null

    init {
      ivIcon.setImageResource(iconRes)
      tvTitle.text = title
      tvSubtitle.text = subtitle
      tilPicker.hint = pickerHint

      if (kind.supportsActiveSelection) {
        layoutActiveStatus.visibility = View.VISIBLE
      } else {
        layoutActiveStatus.visibility = View.GONE
      }

      if (hasCustomAction) {
        btnCustom.visibility = View.VISIBLE
        btnCustom.text = customActionLabel
        btnCustom.setOnClickListener { onCustomAction?.invoke() }
      } else {
        btnCustom.visibility = View.GONE
      }

      if (secondaryActionLabel != null && onSecondaryAction != null) {
        btnSecondary.visibility = View.VISIBLE
        btnSecondary.text = secondaryActionLabel
        btnSecondary.setOnClickListener { onSecondaryAction() }
      } else {
        btnSecondary.visibility = View.GONE
      }

      btnDownload.setOnClickListener {
        val ver = selectedVersion ?: extractRawVersion(actvPicker.text?.toString())
        if (ver.isNullOrBlank()) {
          flashError("Select a ${kind.displayName} version first")
          return@setOnClickListener
        }
        startToolchainDownload(kind, ver)
      }

      btnCancel.setOnClickListener {
        PackageDownloadManager.cancel(kind)
        tvProgress.text = "Cancelling..."
        btnCancel.isEnabled = false
      }
    }

    fun bindState(
        installed: List<InstalledToolchainVersion>,
        availableVersions: List<String>,
        activeLabel: String?,
        showSecondaryAction: Boolean = btnSecondary.visibility == View.VISIBLE,
        preferredPickerSelection: String? = null,
    ) {
      val totalBytes = installed.sumOf { it.sizeBytes }
      val sizeSuffix = if (totalBytes > 0L) " · ${ToolchainFormatters.formatBytes(totalBytes)}" else ""
      tvStatsBadge.text = "${installed.size} installed$sizeSuffix"

      if (kind.supportsActiveSelection) {
        layoutActiveStatus.visibility = View.VISIBLE
        val hasActive = !activeLabel.isNullOrBlank()
        tvActiveSummary.text = if (hasActive) "Active: $activeLabel" else "Active: None installed"
        viewActiveDot.backgroundTintList =
            ColorStateList.valueOf(
                if (hasActive) DesignTokens.success(this@IDEConfigurations)
                else DesignTokens.warning(this@IDEConfigurations)
            )
        btnCustom.visibility = if (hasCustomAction) View.VISIBLE else View.GONE
        btnSecondary.visibility = if (showSecondaryAction) View.VISIBLE else View.GONE
      }

      // Build picker options excluding already installed versions first, or showing all with markers
      val installedKeys = installed.map { normalizeVersionKey(kind, it.version) }.toSet()
      val notInstalled = availableVersions.filter { normalizeVersionKey(kind, it) !in installedKeys }
      val displayOptions =
          if (notInstalled.isNotEmpty()) {
            notInstalled.map { formatPickerOption(kind, it, isInstalled = false) }
          } else if (availableVersions.isNotEmpty()) {
            availableVersions.map { formatPickerOption(kind, it, isInstalled = true) }
          } else {
            emptyList()
          }
      val rawOptions = if (notInstalled.isNotEmpty()) notInstalled else availableVersions
      pickerValues = rawOptions

      val activeState = PackageDownloadManager.getState(kind)
      val isActiveDownload = activeState != null
      if (isActiveDownload) {
        setDownloading(true, activeState)
      } else {
        setDownloading(false)
        if (displayOptions.isEmpty()) {
          actvPicker.setAdapter(null)
          actvPicker.setText("Loading or offline", false)
          btnDownload.isEnabled = false
          btnDownload.alpha = 0.45f
        } else {
          val adapter =
              ArrayAdapter(this@IDEConfigurations, R.layout.item_obsidian_dropdown, displayOptions)
          actvPicker.setAdapter(adapter)

          val targetRaw =
              when {
                preferredPickerSelection != null && rawOptions.contains(preferredPickerSelection) ->
                    preferredPickerSelection
                selectedVersion != null && rawOptions.contains(selectedVersion) -> selectedVersion
                else -> rawOptions.first()
              }
          val idx = rawOptions.indexOf(targetRaw).coerceAtLeast(0)
          selectedVersion = rawOptions[idx]
          actvPicker.setText(displayOptions[idx], false)

          val isAlreadyInstalled = normalizeVersionKey(kind, selectedVersion!!) in installedKeys
          btnDownload.isEnabled = !isAlreadyInstalled
          btnDownload.alpha = if (isAlreadyInstalled) 0.45f else 1.0f

          actvPicker.setOnItemClickListener { _, _, position, _ ->
            val pickedRaw = pickerValues.getOrNull(position) ?: return@setOnItemClickListener
            selectedVersion = pickedRaw
            val installedAlready = normalizeVersionKey(kind, pickedRaw) in installedKeys
            val downloadingNow = PackageDownloadManager.isDownloading(kind)
            btnDownload.isEnabled = !installedAlready && !downloadingNow
            btnDownload.alpha = if (installedAlready || downloadingNow) 0.45f else 1.0f
          }
        }
      }

      renderInstalledList(installed)
    }

    private fun renderInstalledList(installed: List<InstalledToolchainVersion>) {
      containerInstalled.removeAllViews()
      if (installed.isEmpty()) {
        tvEmptyInstalled.visibility = View.VISIBLE
        return
      }
      tvEmptyInstalled.visibility = View.GONE

      val inflater = LayoutInflater.from(this@IDEConfigurations)
      installed.forEachIndexed { index, item ->
        val row = inflater.inflate(R.layout.item_obsidian_toolchain_version, containerInstalled, false)
        val tvName = row.findViewById<TextView>(R.id.tvVersionName)
        val tvMeta = row.findViewById<TextView>(R.id.tvVersionMeta)
        val tvActiveBadge = row.findViewById<TextView>(R.id.tvActiveBadge)
        val btnUse = row.findViewById<MaterialButton>(R.id.btnUseVersion)
        val btnDelete = row.findViewById<MaterialButton>(R.id.btnDeleteVersion)

        tvName.text = formatInstalledTitle(item)
        val sizeStr =
            if (item.sizeBytes > 0L) ToolchainFormatters.formatBytes(item.sizeBytes) else "Calculating..."
        val detailSuffix = item.detail?.let { " · $it" }.orEmpty()
        tvMeta.text = "$sizeStr$detailSuffix"

        if (kind.supportsActiveSelection) {
          if (item.isActive) {
            tvActiveBadge.visibility = View.VISIBLE
            btnUse.visibility = View.GONE
          } else {
            tvActiveBadge.visibility = View.GONE
            btnUse.visibility = View.VISIBLE
            btnUse.setOnClickListener { activateInstalledVersion(item) }
          }
        } else {
          tvActiveBadge.visibility = View.GONE
          btnUse.visibility = View.GONE
        }

        btnDelete.setOnClickListener { confirmAndDeleteInstalled(item) }

        containerInstalled.addView(row)
        if (index < installed.lastIndex) {
          containerInstalled.addView(createHairlineDivider())
        }
      }
    }

    fun clearDynamicViews() {
      containerInstalled.removeAllViews()
      actvPicker.setAdapter(null)
    }

    fun setDownloading(active: Boolean, state: ActiveDownloadState? = null) {
      layoutProgress.visibility = if (active) View.VISIBLE else View.GONE
      btnDownload.isEnabled = !active
      btnDownload.alpha = if (active) 0.45f else 1.0f
      actvPicker.isEnabled = !active
      btnCustom.isEnabled = !active
      btnCustom.alpha = if (active) 0.45f else 1.0f
      if (active && state != null) {
        btnCancel.isEnabled = !state.isCancelling
        if (state.totalBytes > 0L && state.percentage > 0) {
          progressBar.isIndeterminate = false
          progressBar.progress = state.percentage
        } else {
          progressBar.isIndeterminate = true
        }
        tvProgress.text = state.formattedProgressText()
      } else if (active) {
        btnCancel.isEnabled = true
        progressBar.isIndeterminate = true
        tvProgress.text = "Preparing download..."
      }
    }
  }

  private fun formatPickerOption(kind: ToolchainKind, version: String, isInstalled: Boolean): String {
    val base =
        when (kind) {
          ToolchainKind.JDK -> "OpenJDK $version"
          ToolchainKind.GRADLE -> "Gradle $version"
          ToolchainKind.ONLINE_NDK -> "NDK $version"
          ToolchainKind.SDK_PLATFORM -> "API $version (android-$version)"
          ToolchainKind.SDK_BUILD_TOOLS -> "Build-Tools $version"
          ToolchainKind.CMAKE -> "CMake $version"
        }
    return if (isInstalled) "$base (Installed)" else base
  }

  private fun formatInstalledTitle(item: InstalledToolchainVersion): String =
      when (item.kind) {
        ToolchainKind.JDK -> "OpenJDK ${item.version}"
        ToolchainKind.GRADLE -> "gradle-${item.version}"
        ToolchainKind.ONLINE_NDK -> "NDK ${item.version}"
        ToolchainKind.SDK_PLATFORM -> item.version
        ToolchainKind.SDK_BUILD_TOOLS -> "build-tools ${item.version}"
        ToolchainKind.CMAKE -> "cmake ${item.version}"
      }

  private fun normalizeVersionKey(kind: ToolchainKind, raw: String): String {
    return when (kind) {
      ToolchainKind.SDK_PLATFORM -> raw.removePrefix("android-")
      ToolchainKind.JDK -> MultiVersionToolchainManager.extractMajorJavaVersion(raw)
      else -> raw
    }
  }

  private fun extractRawVersion(text: String?): String? {
    if (text.isNullOrBlank()) return null
    val cleaned = text.removeSuffix(" (Installed)").trim()
    return when {
      cleaned.startsWith("OpenJDK ") -> cleaned.removePrefix("OpenJDK ").trim()
      cleaned.startsWith("Gradle ") -> cleaned.removePrefix("Gradle ").trim()
      cleaned.startsWith("NDK ") -> cleaned.removePrefix("NDK ").trim()
      cleaned.startsWith("API ") -> cleaned.substringAfter("API ").substringBefore(" ").trim()
      cleaned.startsWith("Build-Tools ") -> cleaned.removePrefix("Build-Tools ").trim()
      cleaned.startsWith("CMake ") -> cleaned.removePrefix("CMake ").trim()
      else -> cleaned
    }
  }

  // ---------------------------------------------------------------------------
  // Refresh Logic (Fast Preliminary Render -> Async Size Calculation)
  // ---------------------------------------------------------------------------

  private fun fetchRemoteManifestsAndRefresh() {
    refreshActiveTab(includeSizes = false)
    // Start auto-requested "Download & Use" immediately without waiting on remote SDK manifests
    handlePendingAutoDownloadIfNeeded()

    lifecycleScope.launch(Dispatchers.IO) {
      val ndkVers = MultiVersionToolchainManager.fetchAvailableOnlineNdkVersions()
      val cmakeVers = MultiVersionToolchainManager.fetchAvailableCmakeVersions()
      val btMap = MultiVersionToolchainManager.fetchAvailableBuildToolsVersions()

      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        remoteOnlineNdkVersions = ndkVers
        remoteCmakeVersions = cmakeVers
        remoteBuildToolsUrls = btMap
        if (activeTabIndex == 0 || activeTabIndex == 1) {
          refreshActiveTab(includeSizes = true)
        }
      }
    }
  }

  private fun handlePendingAutoDownloadIfNeeded() {
    if (pendingAutoDownloadConsumed) return
    pendingAutoDownloadConsumed = true

    val kindName = intent.getStringExtra(EXTRA_TARGET_TOOLCHAIN_KIND) ?: return
    val version = intent.getStringExtra(EXTRA_TARGET_TOOLCHAIN_VERSION) ?: return
    val autoStart = intent.getBooleanExtra(EXTRA_AUTO_START_DOWNLOAD, false)
    val kind = runCatching { ToolchainKind.valueOf(kindName) }.getOrNull() ?: return

    if (autoStart) {
      startToolchainDownload(kind, version)
    }
  }

  private fun refreshActiveTab(includeSizes: Boolean) {
    when (activeTabIndex) {
      0 -> refreshToolchainsTab(includeSizes)
      1 -> refreshSdkTab(includeSizes)
      2 -> refreshOfflineNdkTab(includeSizes)
      3 -> refreshMiscTab()
    }
  }

  private fun refreshAllTabs(includeSizes: Boolean) {
    refreshActiveTab(includeSizes)
  }

  private fun refreshToolchainsTab(includeSizes: Boolean) {
    if (activeTabIndex != 0) return
    refreshToolchainsJob?.cancel()
    refreshToolchainsJob =
        lifecycleScope.launch(Dispatchers.IO) {
          val jdksFast = MultiVersionToolchainManager.listInstalledJdks(includeSizes = false)
          val gradlesFast = MultiVersionToolchainManager.listInstalledGradle(includeSizes = false)
          val ndksFast = MultiVersionToolchainManager.listInstalledOnlineNdks(includeSizes = false)
          val hasGit = File(Environment.BIN_DIR, "git").exists()
          val hasSsh = File(Environment.BIN_DIR, "ssh").exists()
          val daemonNeedsRestart = isDaemonRestartRecommended()

          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed || activeTabIndex != 0) return@withContext
            bindToolchainsUi(jdksFast, gradlesFast, ndksFast, hasGit, hasSsh, daemonNeedsRestart)
          }

          if (includeSizes && isActive && activeTabIndex == 0) {
            val jdksFull = MultiVersionToolchainManager.listInstalledJdks(includeSizes = true)
            val gradlesFull = MultiVersionToolchainManager.listInstalledGradle(includeSizes = true)
            val ndksFull = MultiVersionToolchainManager.listInstalledOnlineNdks(includeSizes = true)
            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed || activeTabIndex != 0) return@withContext
              bindToolchainsUi(jdksFull, gradlesFull, ndksFull, hasGit, hasSsh, daemonNeedsRestart)
            }
          }
        }
  }

  private fun bindToolchainsUi(
      jdks: List<InstalledToolchainVersion>,
      gradles: List<InstalledToolchainVersion>,
      onlineNdks: List<InstalledToolchainVersion>,
      hasGit: Boolean,
      hasSsh: Boolean,
      daemonNeedsRestart: Boolean,
  ) {
    val activeJdk = jdks.firstOrNull { it.isActive }
    val activeJdkLabel =
        activeJdk?.let {
          val suffix = if (daemonNeedsRestart) " (Daemon restart needed)" else ""
          "JDK ${MultiVersionToolchainManager.extractMajorJavaVersion(it.version)} (${it.version})$suffix"
        }
    cardHolders[ToolchainKind.JDK]?.bindState(
        installed = jdks,
        availableVersions = MultiVersionToolchainManager.CURATED_JDK_VERSIONS,
        activeLabel = activeJdkLabel,
        showSecondaryAction = daemonNeedsRestart || jdks.isNotEmpty(),
    )

    val activeGradle = gradles.firstOrNull { it.isActive }
    cardHolders[ToolchainKind.GRADLE]?.bindState(
        installed = gradles,
        availableVersions = MultiVersionToolchainManager.CURATED_GRADLE_VERSIONS,
        activeLabel = activeGradle?.let { "Gradle ${it.version}" },
        showSecondaryAction = true,
    )

    val activeOnlineNdk = onlineNdks.firstOrNull { it.isActive }
    val ndkAvail =
        if (remoteOnlineNdkVersions.isNotEmpty()) remoteOnlineNdkVersions
        else listOf("27.2.12479018", "26.3.11579264", "25.2.9519653")
    cardHolders[ToolchainKind.ONLINE_NDK]?.bindState(
        installed = onlineNdks,
        availableVersions = ndkAvail,
        activeLabel = activeOnlineNdk?.version,
        showSecondaryAction = false,
    )

    binding.tvGitRow.text = if (hasGit) "Installed & Ready" else "Not Installed"
    binding.tvGitRow.setTextColor(if (hasGit) DesignTokens.success(this) else DesignTokens.textSecondary(this))
    binding.btnInstallGit.text = if (hasGit) "Reinstall" else "Install"
    btnDeleteGit?.visibility = if (hasGit) View.VISIBLE else View.GONE

    binding.tvOpensshRow.text = if (hasSsh) "Installed & Ready" else "Not Installed"
    binding.tvOpensshRow.setTextColor(if (hasSsh) DesignTokens.success(this) else DesignTokens.textSecondary(this))
    binding.btnInstallOpenssh.text = if (hasSsh) "Reinstall" else "Install"
    btnDeleteOpenssh?.visibility = if (hasSsh) View.VISIBLE else View.GONE
    applyActiveDownloadsToUi(PackageDownloadManager.activeDownloads.value)
  }

  private fun refreshSdkTab(includeSizes: Boolean) {
    if (activeTabIndex != 1) return
    refreshSdkJob?.cancel()
    refreshSdkJob =
        lifecycleScope.launch(Dispatchers.IO) {
          val platformsFast = MultiVersionToolchainManager.listInstalledSdkPlatforms(includeSizes = false)
          val btFast = MultiVersionToolchainManager.listInstalledBuildTools(includeSizes = false)
          val cmakeFast = MultiVersionToolchainManager.listInstalledCmake(includeSizes = false)

          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed || activeTabIndex != 1) return@withContext
            bindSdkUi(platformsFast, btFast, cmakeFast)
          }

          if (includeSizes && isActive && activeTabIndex == 1) {
            val platformsFull = MultiVersionToolchainManager.listInstalledSdkPlatforms(includeSizes = true)
            val btFull = MultiVersionToolchainManager.listInstalledBuildTools(includeSizes = true)
            val cmakeFull = MultiVersionToolchainManager.listInstalledCmake(includeSizes = true)
            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed || activeTabIndex != 1) return@withContext
              bindSdkUi(platformsFull, btFull, cmakeFull)
            }
          }
        }
  }

  private fun bindSdkUi(
      platforms: List<InstalledToolchainVersion>,
      buildTools: List<InstalledToolchainVersion>,
      cmakes: List<InstalledToolchainVersion>,
  ) {
    cardHolders[ToolchainKind.SDK_PLATFORM]?.bindState(
        installed = platforms,
        availableVersions = MultiVersionToolchainManager.CURATED_SDK_PLATFORMS,
        activeLabel = null,
        showSecondaryAction = false,
    )

    val btAvail =
        if (remoteBuildToolsUrls.isNotEmpty()) remoteBuildToolsUrls.keys.toList()
        else listOf("34.0.4")
    cardHolders[ToolchainKind.SDK_BUILD_TOOLS]?.bindState(
        installed = buildTools,
        availableVersions = btAvail,
        activeLabel = null,
        showSecondaryAction = false,
    )

    val cmakeAvail =
        if (remoteCmakeVersions.isNotEmpty()) remoteCmakeVersions
        else listOf("3.31.6", "3.22.1")
    cardHolders[ToolchainKind.CMAKE]?.bindState(
        installed = cmakes,
        availableVersions = cmakeAvail,
        activeLabel = null,
        showSecondaryAction = false,
    )
    applyActiveDownloadsToUi(PackageDownloadManager.activeDownloads.value)
  }

  // ---------------------------------------------------------------------------
  // Persistent Download Observation & UI Re-binding
  // ---------------------------------------------------------------------------

  private fun observePackageDownloads() {
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        launch {
          PackageDownloadManager.activeDownloads.collectLatest { activeMap ->
            applyActiveDownloadsToUi(activeMap)
          }
        }
        launch {
          PackageDownloadManager.completionEvents.collect { event ->
            handleDownloadCompletion(event)
          }
        }
      }
    }
  }

  private fun applyActiveDownloadsToUi(activeMap: Map<String, ActiveDownloadState>) {
    if (_binding == null || isFinishing || isDestroyed) return
    val currentKeys = activeMap.keys
    val clearedKeys = lastActiveDownloadKeys - currentKeys
    lastActiveDownloadKeys = currentKeys

    // 1. Toolchain & SDK cards
    for (kind in ToolchainKind.entries) {
      val key = PackageDownloadManager.toolchainKey(kind)
      val state = activeMap[key]
      val holder = cardHolders[kind]
      if (state != null) {
        holder?.setDownloading(true, state)
      } else if (key in clearedKeys) {
        holder?.setDownloading(false)
      }
    }

    // 2. Git & OpenSSH utilities
    val gitState = activeMap[PackageDownloadManager.TASK_UTILITY_GIT]
    if (gitState != null) {
      binding.btnInstallGit.isEnabled = !gitState.isCancelling
      binding.btnInstallGit.text = if (gitState.isCancelling) "Cancelling..." else "Cancel"
      binding.tvGitRow.text = gitState.formattedProgressText()
      binding.tvGitRow.setTextColor(DesignTokens.accent(this))
    } else if (PackageDownloadManager.TASK_UTILITY_GIT in clearedKeys) {
      val hasGit = File(Environment.BIN_DIR, "git").exists()
      binding.btnInstallGit.isEnabled = true
      binding.btnInstallGit.text = if (hasGit) "Reinstall" else "Install"
      binding.tvGitRow.text = if (hasGit) "Installed & Ready" else "Not Installed"
      binding.tvGitRow.setTextColor(if (hasGit) DesignTokens.success(this) else DesignTokens.textSecondary(this))
    }

    val sshState = activeMap[PackageDownloadManager.TASK_UTILITY_OPENSSH]
    if (sshState != null) {
      binding.btnInstallOpenssh.isEnabled = !sshState.isCancelling
      binding.btnInstallOpenssh.text = if (sshState.isCancelling) "Cancelling..." else "Cancel"
      binding.tvOpensshRow.text = sshState.formattedProgressText()
      binding.tvOpensshRow.setTextColor(DesignTokens.accent(this))
    } else if (PackageDownloadManager.TASK_UTILITY_OPENSSH in clearedKeys) {
      val hasSsh = File(Environment.BIN_DIR, "ssh").exists()
      binding.btnInstallOpenssh.isEnabled = true
      binding.btnInstallOpenssh.text = if (hasSsh) "Reinstall" else "Install"
      binding.tvOpensshRow.text = if (hasSsh) "Installed & Ready" else "Not Installed"
      binding.tvOpensshRow.setTextColor(if (hasSsh) DesignTokens.success(this) else DesignTokens.textSecondary(this))
    }

    // 3. Offline NDK import
    val offlineState = activeMap[PackageDownloadManager.TASK_OFFLINE_NDK]
    if (offlineState != null) {
      binding.ndkExtractProgress.visibility = View.VISIBLE
      binding.tvNdkExtractStatus.visibility = View.VISIBLE
      binding.tvNdkExtractStatus.text = offlineState.formattedProgressText()
    } else if (PackageDownloadManager.TASK_OFFLINE_NDK in clearedKeys) {
      binding.ndkExtractProgress.visibility = View.GONE
      binding.tvNdkExtractStatus.visibility = View.GONE
    }

    // 4. Misc tab: Hermes, OpenCode, ripgrep, PRoot, Kotlin/Clang LSP
    val hermesState = activeMap[PackageDownloadManager.TASK_HERMES]
    if (hermesState != null) {
      hermesProgressBar?.visibility = View.VISIBLE
      hermesProgressBar?.isIndeterminate = hermesState.percentage <= 0
      if (hermesState.percentage > 0) hermesProgressBar?.progress = hermesState.percentage
      hermesProgressLabel?.visibility = View.VISIBLE
      hermesProgressLabel?.text = hermesState.formattedProgressText()
      hermesInstallBtn?.isEnabled = !hermesState.isCancelling
      hermesInstallBtn?.text = if (hermesState.isCancelling) "Cancelling..." else "Cancel"
      hermesStatusTv?.text = hermesState.formattedProgressText()
      hermesStatusTv?.setTextColor(DesignTokens.warning(this))
    } else if (PackageDownloadManager.TASK_HERMES in clearedKeys) {
      hermesProgressBar?.visibility = View.GONE
      hermesProgressLabel?.visibility = View.GONE
      hermesInstallBtn?.isEnabled = true
      refreshAgentEnginesStatus()
    }

    val ocState = activeMap[PackageDownloadManager.TASK_OPENCODE]
    if (ocState != null) {
      openCodeProgressBar?.visibility = View.VISIBLE
      openCodeProgressBar?.isIndeterminate = ocState.percentage <= 0
      if (ocState.percentage > 0) openCodeProgressBar?.progress = ocState.percentage
      openCodeProgressLabel?.visibility = View.VISIBLE
      openCodeProgressLabel?.text = ocState.formattedProgressText()
      openCodeInstallBtn?.isEnabled = !ocState.isCancelling
      openCodeInstallBtn?.text = if (ocState.isCancelling) "Cancelling..." else "Cancel"
      openCodeStatusTv?.text = ocState.formattedProgressText()
      openCodeStatusTv?.setTextColor(DesignTokens.warning(this))
    } else if (PackageDownloadManager.TASK_OPENCODE in clearedKeys) {
      openCodeProgressBar?.visibility = View.GONE
      openCodeProgressLabel?.visibility = View.GONE
      openCodeInstallBtn?.isEnabled = true
      refreshOpenCodeStatus()
    }

    val rgState = activeMap[PackageDownloadManager.TASK_RIPGREP]
    if (rgState != null) {
      rgInstallBtn?.isEnabled = !rgState.isCancelling
      rgInstallBtn?.text = if (rgState.isCancelling) "Cancelling..." else "Cancel"
      rgStatusTv?.text = rgState.formattedProgressText()
      rgStatusTv?.setTextColor(DesignTokens.warning(this))
      rgDeleteBtn?.isEnabled = false
      rgDeleteBtn?.alpha = 0.45f
    } else if (PackageDownloadManager.TASK_RIPGREP in clearedKeys) {
      rgInstallBtn?.isEnabled = true
      refreshRipgrepFastSearchStatus()
    }

    val prootState = activeMap[PackageDownloadManager.TASK_PROOT]
    if (prootState != null) {
      binding.btnPkgProot.isEnabled = false
      binding.btnPkgProot.text = "proot..."
    } else if (PackageDownloadManager.TASK_PROOT in clearedKeys) {
      binding.btnPkgProot.isEnabled = true
    }

    val kotlinLspState = activeMap[PackageDownloadManager.TASK_LSP_KOTLIN]
    if (kotlinLspState != null) {
      binding.btnDownloadKotlinLsp.isEnabled = false
      binding.btnDownloadKotlinLsp.text = "Installing..."
    } else if (PackageDownloadManager.TASK_LSP_KOTLIN in clearedKeys) {
      binding.btnDownloadKotlinLsp.isEnabled = true
    }

    val clangLspState = activeMap[PackageDownloadManager.TASK_LSP_CLANG]
    if (clangLspState != null) {
      binding.btnDownloadClangdLsp.isEnabled = false
      binding.btnDownloadClangdLsp.text = "Installing..."
    } else if (PackageDownloadManager.TASK_LSP_CLANG in clearedKeys) {
      binding.btnDownloadClangdLsp.isEnabled = true
    }

    val skillState = activeMap[PackageDownloadManager.TASK_SKILL_PACKAGES]
    val skillBusy = skillState != null
    if (skillState != null) {
      binding.tvSkillsPackagesStatus.text = skillState.formattedProgressText()
      binding.tvSkillsPackagesStatus.setTextColor(DesignTokens.warning(this))
      binding.btnInstallAllSkillsPackages.text =
          if (skillState.isCancelling) "Cancelling..." else "View Progress"
    } else if (PackageDownloadManager.TASK_SKILL_PACKAGES in clearedKeys) {
      binding.btnInstallAllSkillsPackages.text = "Install All"
      refreshMiscTab()
    }
    listOf(
            binding.btnPkgJadx,
            binding.btnPkgApktool,
            binding.btnPkgPython,
            binding.btnPkgNodejs,
            binding.btnPkgRipgrep,
            binding.btnPkgJdk21,
            binding.btnPkgProot,
            binding.btnPkgAndroidTools,
        )
        .forEach { btn ->
          btn.isEnabled = !skillBusy
          btn.alpha = if (skillBusy) 0.55f else 1f
        }
  }

  private fun handleDownloadCompletion(event: DownloadCompletionEvent) {
    if (_binding == null || isFinishing || isDestroyed) return
    when {
      event.success -> {
        flashSuccess(event.message)
        if (event.kind == ToolchainKind.GRADLE) {
          syncToolchainAfterGradleActivation()
          setResult(RESULT_OK)
        }
      }
      event.cancelled -> flashInfo(event.message)
      else -> {
        flashError(event.message)
        when (event.category) {
          DownloadCategory.TOOLCHAIN -> {
            val kind = event.kind
            val retry = event.retrySpec
            if (kind == ToolchainKind.JDK && retry != null) {
              showObsidianDialog(
                  title = "JDK ${event.version} Installation Failed",
                  body = event.message,
                  titleColor = DesignTokens.error(this@IDEConfigurations),
                  positiveLabel = "Repair & Retry",
                  positiveFillColor = DesignTokens.accent(this@IDEConfigurations),
                  positiveTextColor = DesignTokens.onAccent(this@IDEConfigurations),
                  negativeLabel = "Close",
              ) { dialog ->
                dialog.dismiss()
                showRepairPackageDatabaseDialog {
                  startCustomToolchainDownload(
                      kind = ToolchainKind.JDK,
                      versionOrUrl = retry.versionOrUrl,
                      customName = retry.customName,
                      isCustom = retry.isCustom,
                  )
                }
              }
            } else if (kind != null && retry != null) {
              showObsidianDialog(
                  title = "${kind.displayName} ${event.version} Download Failed",
                  body = "${event.message}\n\nPartial files were removed safely. Retry download?",
                  titleColor = DesignTokens.error(this@IDEConfigurations),
                  positiveLabel = "Retry",
                  positiveFillColor = DesignTokens.accent(this@IDEConfigurations),
                  positiveTextColor = DesignTokens.onAccent(this@IDEConfigurations),
                  negativeLabel = "Close",
              ) { dialog ->
                dialog.dismiss()
                startCustomToolchainDownload(
                    kind = kind,
                    versionOrUrl = retry.versionOrUrl,
                    customName = retry.customName,
                    isCustom = retry.isCustom,
                )
              }
            }
          }
          DownloadCategory.UTILITY_GIT,
          DownloadCategory.UTILITY_OPENSSH -> {
            val isGit = event.category == DownloadCategory.UTILITY_GIT
            showObsidianDialog(
                title = "${event.title} Installation Failed",
                body = event.message,
                titleColor = DesignTokens.error(this@IDEConfigurations),
                positiveLabel = "Repair & Retry",
                positiveFillColor = DesignTokens.accent(this@IDEConfigurations),
                positiveTextColor = DesignTokens.onAccent(this@IDEConfigurations),
                negativeLabel = "Close",
            ) { dialog ->
              dialog.dismiss()
              showRepairPackageDatabaseDialog {
                PackageDownloadManager.startTerminalUtilityInstall(this, isGit = isGit)
              }
            }
          }
          else -> Unit
        }
      }
    }

    refreshToolchainsTab(includeSizes = true)
    refreshSdkTab(includeSizes = true)
    refreshOfflineNdkTab(includeSizes = true)
    refreshMiscTab()
  }

  // ---------------------------------------------------------------------------
  // Downloads, Activation, Deletion
  // ---------------------------------------------------------------------------

  private fun startToolchainDownload(kind: ToolchainKind, version: String) {
    startCustomToolchainDownload(kind = kind, versionOrUrl = version, customName = null, isCustom = false)
  }

  private fun startCustomToolchainDownload(
      kind: ToolchainKind,
      versionOrUrl: String,
      customName: String?,
      isCustom: Boolean,
  ) {
    if (!isOnline(this)) {
      flashError(getString(R.string.no_internet))
      return
    }

    if (PackageDownloadManager.isDownloading(kind)) {
      flashInfo("${kind.displayName} download already in progress")
      return
    }

    val urlOverride = if (kind == ToolchainKind.SDK_BUILD_TOOLS && !isCustom) remoteBuildToolsUrls[versionOrUrl] else null
    PackageDownloadManager.startToolchainDownload(
        context = this,
        kind = kind,
        versionOrUrl = versionOrUrl,
        urlOverride = urlOverride,
        customName = customName,
        isCustom = isCustom,
    )
  }

  private fun showCustomGradleDownloadDialog() {
    val input = createObsidianDialogEditText("e.g. 8.12 or https://.../gradle-8.12-bin.zip")

    showObsidianDialog(
        title = "Download Custom Gradle Version",
        body = "Enter an exact Gradle version (e.g. 8.12, 8.8, 9.0.0) or paste a direct Gradle .zip archive URL.",
        extraContent = input,
        positiveLabel = "Download",
        negativeLabel = "Cancel",
    ) { dialog ->
      dialog.dismiss()
      val verOrUrl = input.text?.toString()?.trim().orEmpty()
      if (verOrUrl.isNotEmpty()) {
        startCustomToolchainDownload(ToolchainKind.GRADLE, verOrUrl, customName = null, isCustom = true)
      }
    }
  }

  private fun showCustomJdkDownloadDialog() {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    val versionOrUrlInput = createObsidianDialogEditText("e.g. 21, 17, or https://.../jdk.tar.gz")
    val customNameInput = createObsidianDialogEditText("Optional folder name (for URL)")
    customNameInput.layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(8) }

    container.addView(versionOrUrlInput)
    container.addView(customNameInput)

    showObsidianDialog(
        title = "Download Custom JDK",
        body = "Enter an OpenJDK major version (e.g. 17, 21) to install via APT, or paste a direct Android ARM64 JDK archive URL (.tar.gz / .tar.xz / .zip).",
        extraContent = container,
        positiveLabel = "Download",
        negativeLabel = "Cancel",
    ) { dialog ->
      dialog.dismiss()
      val verOrUrl = versionOrUrlInput.text?.toString()?.trim().orEmpty()
      val folderName = customNameInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
      if (verOrUrl.isNotEmpty()) {
        startCustomToolchainDownload(ToolchainKind.JDK, verOrUrl, customName = folderName, isCustom = true)
      }
    }
  }

  private fun showCustomNdkDownloadDialog() {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    val container = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
    }
    val versionOrUrlInput = createObsidianDialogEditText("e.g. 27.2.12479018 or https://.../ndk.zip")
    val customNameInput = createObsidianDialogEditText("Optional folder name (for URL)")
    customNameInput.layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(8) }

    container.addView(versionOrUrlInput)
    container.addView(customNameInput)

    showObsidianDialog(
        title = "Download Custom NDK",
        body = "Enter an ACS Online NDK version (e.g. 27.2.12479018) or paste a direct Android NDK archive URL (.zip / .tar.gz / .tar.xz).",
        extraContent = container,
        positiveLabel = "Download",
        negativeLabel = "Cancel",
    ) { dialog ->
      dialog.dismiss()
      val verOrUrl = versionOrUrlInput.text?.toString()?.trim().orEmpty()
      val folderName = customNameInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
      if (verOrUrl.isNotEmpty()) {
        startCustomToolchainDownload(ToolchainKind.ONLINE_NDK, verOrUrl, customName = folderName, isCustom = true)
      }
    }
  }

  private fun createObsidianDialogEditText(hintText: String): EditText {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()
    return EditText(this).apply {
      hint = hintText
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      setHintTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(dp(12), dp(10), dp(12), dp(10))
      background = DesignTokens.roundedSurface(
          this@IDEConfigurations,
          fillColor = DesignTokens.surfaceRaised(this@IDEConfigurations),
          strokeColor = DesignTokens.border(this@IDEConfigurations),
          cornerDp = DesignTokens.RADIUS_INPUT_DP,
      )
      setSingleLine(true)
    }
  }

  private fun activateInstalledVersion(item: InstalledToolchainVersion) {
    lifecycleScope.launch(Dispatchers.IO) {
      val ok =
          when (item.kind) {
            ToolchainKind.GRADLE -> MultiVersionToolchainManager.setActiveGradle(item.version)
            ToolchainKind.JDK -> MultiVersionToolchainManager.setActiveJdk(item.installDir)
            ToolchainKind.ONLINE_NDK -> MultiVersionToolchainManager.setActiveOnlineNdk(item.version)
            else -> false
          }

      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        if (ok) {
          if (item.kind == ToolchainKind.JDK && isDaemonRestartRecommended()) {
            flashSuccess("Active JDK switched to ${item.version}. Tap 'Restart Daemon' to apply to running Tooling Server.")
          } else {
            flashSuccess("Active ${item.kind.displayName} set to ${item.version}")
          }
          refreshToolchainsTab(includeSizes = false)
        } else {
          flashError("Failed to activate ${item.kind.displayName} ${item.version}")
        }
      }
    }
  }

  private fun syncToolchainAfterGradleActivation() {
    lifecycleScope.launch(Dispatchers.IO) {
      val activeJdk = MultiVersionToolchainManager.getActiveJdkHome()
      if (activeJdk == null) {
        MultiVersionToolchainManager.resolveJdkForMajorVersion(17)?.let { jdk17 ->
          MultiVersionToolchainManager.setActiveJdk(jdk17)
        }
      }
      val buildService =
          try {
            Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
          } catch (_: Throwable) {
            null
          }
      if (buildService != null && buildService.isToolingServerStarted() && !buildService.isBuildInProgress) {
        withContext(Dispatchers.Main) {
          if (!isFinishing && !isDestroyed) {
            buildService.restartToolingServer()
          }
        }
      }
    }
  }

  private fun isDaemonRestartRecommended(): Boolean {
    val buildService =
        try {
          Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
        } catch (_: Throwable) {
          null
        } ?: return false
    if (!buildService.isToolingServerStarted()) return false
    val runningJava = buildService.getRunningToolingServerJavaHome() ?: return false
    val selectedJava = MultiVersionToolchainManager.getActiveJdkHome() ?: return false
    return try {
      runningJava.canonicalPath != selectedJava.canonicalPath
    } catch (_: Throwable) {
      runningJava.absolutePath != selectedJava.absolutePath
    }
  }

  private fun restartGradleDaemonForJdk() {
    val buildService =
        try {
          Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
        } catch (_: Throwable) {
          null
        }

    if (buildService == null || !buildService.isToolingServerStarted()) {
      val activeJdk = MultiVersionToolchainManager.getActiveJdkHome()
      if (activeJdk != null) {
        Environment.updateJavaHome(activeJdk)
        flashSuccess("Active JDK applied (${activeJdk.name}). Next build will launch on it.")
      } else {
        flashInfo("No running Gradle daemon found; active JDK will be used on next build.")
      }
      return
    }

    if (buildService.isBuildInProgress) {
      flashError("Cannot restart daemon while a build is in progress.")
      return
    }

    flashInfo("Restarting Gradle Tooling Server on active JDK...")
    lifecycleScope.launch(Dispatchers.IO) {
      buildService.restartToolingServer { _ ->
        runOnUiThread {
          if (!isFinishing && !isDestroyed) {
            flashSuccess("Gradle Tooling Server restarted with ${Environment.JAVA_HOME?.name ?: "active JDK"}")
            refreshToolchainsTab(includeSizes = false)
          }
        }
      }
    }
  }

  private fun confirmAndDeleteInstalled(item: InstalledToolchainVersion) {
    lifecycleScope.launch(Dispatchers.IO) {
      val resolvedBytes =
          if (item.sizeBytes > 0L) item.sizeBytes
          else ToolchainDownloadClient.calculateDirectorySize(item.installDir)
      val sizeStr = ToolchainFormatters.formatBytes(resolvedBytes)
      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        val activeNote =
            if (item.isActive) {
              "\n\nThis is currently the Active ${item.kind.displayName}. If another version is installed, it will become Active automatically."
            } else ""

        showObsidianDeleteDialog(
            title = "Delete ${formatInstalledTitle(item)}?",
            body = "Path: ${item.installDir.absolutePath}\nDisk space freed: $sizeStr$activeNote",
            onConfirm = {
              lifecycleScope.launch(Dispatchers.IO) {
                val res =
                    when (item.kind) {
                      ToolchainKind.GRADLE -> MultiVersionToolchainManager.deleteGradle(item)
                      ToolchainKind.JDK -> MultiVersionToolchainManager.deleteJdk(item)
                      ToolchainKind.ONLINE_NDK -> {
                        when (val r = MultiVersionToolchainManager.deleteOnlineNdk(item.version)) {
                          is SafeNdkDeleteResult.Success ->
                              ToolchainActionResult(true, item.version, message = "Removed Online NDK ${item.version}")
                          is SafeNdkDeleteResult.Rejected ->
                              ToolchainActionResult(false, item.version, message = r.reason)
                          is SafeNdkDeleteResult.Error ->
                              ToolchainActionResult(false, item.version, message = r.message)
                          else -> ToolchainActionResult(false, item.version, message = "Unknown delete result")
                        }
                      }
                      ToolchainKind.SDK_PLATFORM -> MultiVersionToolchainManager.deleteSdkPlatform(item)
                      ToolchainKind.SDK_BUILD_TOOLS -> MultiVersionToolchainManager.deleteBuildTools(item)
                      ToolchainKind.CMAKE -> MultiVersionToolchainManager.deleteCmake(item)
                    }

                withContext(Dispatchers.Main) {
                  if (isFinishing || isDestroyed) return@withContext
                  if (res.success) flashSuccess(res.message) else flashError(res.message)
                  refreshActiveTab(includeSizes = true)
                }
              }
            },
        )
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Terminal Utilities (Git & OpenSSH)
  // ---------------------------------------------------------------------------

  private fun setupTerminalUtilities() {
    val gitDeleteBtn = createTerminalDeleteButton("Delete Git Version Control")
    (binding.btnInstallGit.parent as? ViewGroup)?.addView(gitDeleteBtn)
    btnDeleteGit = gitDeleteBtn

    val sshDeleteBtn = createTerminalDeleteButton("Delete OpenSSH Client")
    (binding.btnInstallOpenssh.parent as? ViewGroup)?.addView(sshDeleteBtn)
    btnDeleteOpenssh = sshDeleteBtn

    binding.btnInstallGit.setOnClickListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_UTILITY_GIT)) {
        PackageDownloadManager.cancel(PackageDownloadManager.TASK_UTILITY_GIT)
        return@setOnClickListener
      }
      if (!isOnline(this)) {
        flashError(getString(R.string.no_internet))
        return@setOnClickListener
      }
      PackageDownloadManager.startTerminalUtilityInstall(this, isGit = true)
    }

    gitDeleteBtn.setOnClickListener {
      confirmAndUninstallTerminalUtility(
          title = "Delete Git Version Control?",
          body = "Removes the git package and CLI binaries from ${Environment.BIN_DIR.absolutePath} without touching core runtime libraries.",
          uninstallAction = { MultiVersionToolchainManager.uninstallGit() },
      )
    }

    binding.btnInstallOpenssh.setOnClickListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_UTILITY_OPENSSH)) {
        PackageDownloadManager.cancel(PackageDownloadManager.TASK_UTILITY_OPENSSH)
        return@setOnClickListener
      }
      if (!isOnline(this)) {
        flashError(getString(R.string.no_internet))
        return@setOnClickListener
      }
      PackageDownloadManager.startTerminalUtilityInstall(this, isGit = false)
    }

    sshDeleteBtn.setOnClickListener {
      confirmAndUninstallTerminalUtility(
          title = "Delete OpenSSH Client?",
          body = "Removes the openssh package and SSH binaries from ${Environment.BIN_DIR.absolutePath} while preserving your ~/.ssh keys and core runtime libraries.",
          uninstallAction = { MultiVersionToolchainManager.uninstallOpenSsh() },
      )
    }
  }

  private fun createTerminalDeleteButton(contentDesc: String): MaterialButton {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()
    return MaterialButton(this).apply {
      contentDescription = contentDesc
      text = ""
      insetTop = 0
      insetBottom = 0
      minimumWidth = 0
      minWidth = 0
      minimumHeight = 0
      minHeight = 0
      setPadding(0, 0, 0, 0)
      backgroundTintList = ColorStateList.valueOf(DesignTokens.errorTint(this@IDEConfigurations))
      strokeColor = ColorStateList.valueOf(DesignTokens.error(this@IDEConfigurations))
      strokeWidth = dp(1)
      cornerRadius = dp(8)
      setIconResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_trash_2)
      iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
      iconPadding = 0
      iconSize = dp(16)
      iconTint = ColorStateList.valueOf(DesignTokens.error(this@IDEConfigurations))
      visibility = View.GONE
      layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
        marginStart = dp(8)
      }
    }
  }

  private fun confirmAndUninstallTerminalUtility(
      title: String,
      body: String,
      uninstallAction: () -> ToolchainActionResult,
  ) {
    showObsidianDeleteDialog(
        title = title,
        body = body,
        onConfirm = {
          lifecycleScope.launch(Dispatchers.IO) {
            val res = uninstallAction()
            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed) return@withContext
              if (res.success) flashSuccess(res.message) else flashError(res.message)
              refreshToolchainsTab(includeSizes = false)
            }
          }
        },
    )
  }

  private fun launchTerminalIdesetup(args: Array<String>) {
    if (!isOnline(this)) {
      flashError(getString(R.string.no_internet))
      return
    }
    try {
      val intent = Intent(this, TerminalActivity::class.java).apply {
        putExtra(TerminalActivity.EXTRA_ONBOARDING_RUN_IDESETUP, true)
        putExtra(TerminalActivity.EXTRA_ONBOARDING_RUN_IDESETUP_ARGS, args)
      }
      startActivity(intent)
    } catch (e: Exception) {
      flashError("Could not launch terminal setup: ${e.message}")
    }
  }

  // ---------------------------------------------------------------------------
  // Offline NDK Tab ($HOME/offline-ndk ONLY, 100% isolated from Online NDK)
  // ---------------------------------------------------------------------------

  private fun setupOfflineNdkTab() {
    binding.btnBrowseOfflineNdk.setOnClickListener {
      val mimeTypes =
          arrayOf(
              "application/zip",
              "application/x-zip-compressed",
              "application/gzip",
              "application/x-gzip",
              "application/x-tar",
              "application/x-xz",
              "application/octet-stream",
              "*/*",
          )
      importNdkLauncher.launch(mimeTypes)
    }

    binding.btnImportOfflineNdkAction.setOnClickListener {
      val rawPath = binding.etOfflineNdkPath.text?.toString()?.trim()
      if (rawPath.isNullOrEmpty()) {
        flashError("Please enter a path or tap 'Browse File'")
        return@setOnClickListener
      }
      val archiveFile = File(rawPath)
      if (!archiveFile.exists() || !archiveFile.isFile) {
        flashError("File not found: $rawPath")
        return@setOnClickListener
      }
      importOfflineNdkArchive(Uri.fromFile(archiveFile))
    }

    binding.btnSmokeTestOfflineNdk.setOnClickListener {
      val offlineBase = NdkResolver.getOfflineNdkBaseDir()
      val deleter = SafeNdkDeleter(baseNdkDir = offlineBase, prefManager = prefManager)
      val versions = deleter.getInstalledVersions()
      val target = deleter.getActiveNdkVersion() ?: versions.firstOrNull()
      if (target == null) {
        flashError("No Offline NDK installed in $offlineBase")
      } else {
        runOfflineNdkSmokeTest(target)
      }
    }

    binding.btnRunDoctorOfflineNdk.setOnClickListener { showToolchainDoctorDialog() }
  }

  private fun importOfflineNdkArchive(uri: Uri) {
    if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_OFFLINE_NDK)) {
      flashInfo("Offline NDK import already in progress")
      return
    }
    PackageDownloadManager.startOfflineNdkImport(this, uri)
  }

  private fun refreshOfflineNdkTab(includeSizes: Boolean) {
    if (activeTabIndex != 2) return
    refreshOfflineNdkJob?.cancel()
    refreshOfflineNdkJob =
        lifecycleScope.launch(Dispatchers.IO) {
          val offlineBase = NdkResolver.getOfflineNdkBaseDir()
          val deleter = SafeNdkDeleter(baseNdkDir = offlineBase, prefManager = prefManager)
          val versions = deleter.getInstalledVersions()
          val active = deleter.getActiveNdkVersion()

          val rowsFast = versions.map { ver ->
            val dir = File(offlineBase, ver)
            val cached = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: 0L
            Triple(ver, dir, cached)
          }

          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed || activeTabIndex != 2) return@withContext
            bindOfflineNdkUi(rowsFast, active)
          }

          if (includeSizes && isActive && activeTabIndex == 2 && rowsFast.any { it.third <= 0L }) {
            val rowsFull =
                versions.map { ver ->
                  val dir = File(offlineBase, ver)
                  val size = deleter.calculateDirectorySize(dir)
                  Triple(ver, dir, size)
                }

            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed || activeTabIndex != 2) return@withContext
              bindOfflineNdkUi(rowsFull, active)
            }
          }
        }
  }

  private fun bindOfflineNdkUi(
      rows: List<Triple<String, File, Long>>,
      activeVersion: String?,
  ) {
    val totalBytes = rows.sumOf { it.third }
    val sizeSuffix = if (totalBytes > 0L) " · ${ToolchainFormatters.formatBytes(totalBytes)}" else ""
    binding.tvOfflineNdkStatsBadge.text = "${rows.size} installed$sizeSuffix"

    if (rows.isEmpty()) {
      binding.tvActiveOfflineNdkSummary.text = "No Offline NDK installed"
      binding.viewOfflineNdkDot.backgroundTintList = ColorStateList.valueOf(DesignTokens.warning(this))
      binding.tvEmptyOfflineNdk.visibility = View.VISIBLE
      binding.containerOfflineNdkVersions.removeAllViews()
      return
    }

    binding.tvActiveOfflineNdkSummary.text = "Active: ${activeVersion ?: rows.first().first}"
    binding.viewOfflineNdkDot.backgroundTintList = ColorStateList.valueOf(DesignTokens.success(this))
    binding.tvEmptyOfflineNdk.visibility = View.GONE

    binding.containerOfflineNdkVersions.removeAllViews()
    val inflater = LayoutInflater.from(this)
    rows.forEachIndexed { index, (ver, dir, sizeBytes) ->
      val row = inflater.inflate(R.layout.item_obsidian_toolchain_version, binding.containerOfflineNdkVersions, false)
      val tvName = row.findViewById<TextView>(R.id.tvVersionName)
      val tvMeta = row.findViewById<TextView>(R.id.tvVersionMeta)
      val tvActive = row.findViewById<TextView>(R.id.tvActiveBadge)
      val btnUse = row.findViewById<MaterialButton>(R.id.btnUseVersion)
      val btnSmoke = row.findViewById<MaterialButton>(R.id.btnSmokeTestVersion)
      val btnDelete = row.findViewById<MaterialButton>(R.id.btnDeleteVersion)

      val isActive = ver.equals(activeVersion, ignoreCase = true)
      tvName.text = ver
      val sizeStr = if (sizeBytes > 0L) ToolchainFormatters.formatBytes(sizeBytes) else "Calculating..."
      tvMeta.text = "$sizeStr · ${dir.absolutePath}"

      tvActive.visibility = if (isActive) View.VISIBLE else View.GONE
      btnUse.visibility = if (isActive) View.GONE else View.VISIBLE
      btnSmoke.visibility = View.VISIBLE

      btnUse.setOnClickListener {
        IBuildSystemUtils.setNdkVersion(ver)
        prefManager.putString("bs_native_kit_version", ver)
        prefManager.putString("pref_active_offline_ndk_version", ver)
        prefManager.putBoolean("ndk_installed", true)
        flashSuccess("Active Offline NDK set to $ver")
        refreshOfflineNdkTab(includeSizes = false)
      }

      btnSmoke.setOnClickListener { runOfflineNdkSmokeTest(ver) }

      btnDelete.setOnClickListener {
        val deleter = SafeNdkDeleter(baseNdkDir = NdkResolver.getOfflineNdkBaseDir(), prefManager = prefManager)
        lifecycleScope.launch(Dispatchers.IO) {
          val inspection = deleter.inspectNdkForDeletion(ver)
          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            when (inspection) {
              is SafeNdkDeleteResult.ValidationSummary -> {
                showObsidianDeleteDialog(
                    title = "Delete Offline NDK ${inspection.version}?",
                    body =
                        "Path: ${inspection.targetPath}\nDisk space freed: ${inspection.formattedSize}" +
                            if (inspection.isLastNdk) "\n\nThis is your last Offline NDK. OFFLINE_NDK builds will be disabled until re-imported."
                            else if (inspection.isActive) "\n\nActive Offline NDK will switch automatically."
                            else "",
                    onConfirm = {
                      lifecycleScope.launch(Dispatchers.IO) {
                        val res = deleter.deleteNdkSafely(
                            version = inspection.version,
                            forceDeleteActive = inspection.isActive,
                            allowDeleteLast = inspection.isLastNdk,
                        )
                        withContext(Dispatchers.Main) {
                          if (isFinishing || isDestroyed) return@withContext
                          when (res) {
                            is SafeNdkDeleteResult.Success ->
                                flashSuccess("Removed Offline NDK ${res.version} (${SafeNdkDeleter.formatBytes(res.freedBytes)})")
                            is SafeNdkDeleteResult.Rejected -> flashError(res.reason)
                            is SafeNdkDeleteResult.Error -> flashError(res.message)
                            else -> Unit
                          }
                          refreshOfflineNdkTab(includeSizes = true)
                        }
                      }
                    },
                )
              }
              is SafeNdkDeleteResult.Rejected -> flashError(inspection.reason)
              is SafeNdkDeleteResult.Error -> flashError(inspection.message)
              else -> Unit
            }
          }
        }
      }

      binding.containerOfflineNdkVersions.addView(row)
      if (index < rows.lastIndex) {
        binding.containerOfflineNdkVersions.addView(createHairlineDivider())
      }
    }
  }

  private fun runOfflineNdkSmokeTest(version: String) {
    val targetNdk = File(NdkResolver.getOfflineNdkBaseDir(), version)
    flashInfo("Running Smoke Test on $version...")
    lifecycleScope.launch(Dispatchers.IO) {
      val result = NdkSmokeTester(this@IDEConfigurations).runSmokeTest(targetNdk)
      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        val details = buildString {
          appendLine("NDK Version: $version")
          appendLine("Status: ${if (result.success) "PASSED" else "FAILED"}")
          appendLine("Exit Code: ${result.exitCode} (${result.durationMs} ms)")
          appendLine("ELF Valid: ${result.isElfValid}")
          if (!result.errorMessage.isNullOrBlank()) appendLine("\n${result.errorMessage}")
        }
        showObsidianInfoDialog(
            title = if (result.success) "Smoke Test Passed" else "Smoke Test Failed",
            body = details.trim(),
        )
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Miscellaneous Tab (LSPs & AI Skills / REA Packages)
  // ---------------------------------------------------------------------------

  private fun setupMiscTab() {
    setupAgentEnginesCard()

    binding.btnDownloadKotlinLsp.setOnClickListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_LSP_KOTLIN)) {
        flashInfo("Kotlin Language Server installation already in progress")
        return@setOnClickListener
      }
      PackageDownloadManager.startLspInstall(this, isKotlin = true)
    }

    binding.btnDeleteKotlinLsp.setOnClickListener {
      showObsidianDeleteDialog(
          title = "Delete Kotlin Language Server?",
          body = "Removes Kotlin LSP binaries and libraries from ${Environment.SERVERS_KOTLIN_DIR.absolutePath}.",
          onConfirm = {
            lifecycleScope.launch(Dispatchers.IO) {
              File(Environment.HOME, "acs/servers/kotlin").deleteRecursively()
              File(Environment.SERVERS_KOTLIN_DIR, "bin").deleteRecursively()
              File(Environment.SERVERS_KOTLIN_DIR, "lib").deleteRecursively()
              withContext(Dispatchers.Main) {
                flashSuccess("Kotlin Language Server removed.")
                refreshMiscTab()
              }
            }
          },
      )
    }

    binding.btnDownloadClangdLsp.setOnClickListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_LSP_CLANG)) {
        flashInfo("Clang Language Server installation already in progress")
        return@setOnClickListener
      }
      PackageDownloadManager.startLspInstall(this, isKotlin = false)
    }

    binding.btnDeleteClangdLsp.setOnClickListener {
      showObsidianDeleteDialog(
          title = "Delete Clang Language Server?",
          body = "Removes Clang and Clangd binaries from ${Environment.BIN_DIR.absolutePath}.",
          onConfirm = {
            lifecycleScope.launch(Dispatchers.IO) {
              File(Environment.BIN_DIR, "clang").delete()
              File(Environment.BIN_DIR, "clangd").delete()
              File(Environment.HOME, "acs/servers/c_cpp").deleteRecursively()
              withContext(Dispatchers.Main) {
                flashSuccess("Clang Language Server removed.")
                refreshMiscTab()
              }
            }
          },
      )
    }

    binding.btnDownloadJavaLsp.setOnClickListener {
      val javaDir = File(Environment.HOME, "acs/servers/java").apply { mkdirs() }
      File(javaDir, "jdt-ls.marker").writeText("eclipse-jdt-ls-ready")
      prefManager.putBoolean("pref_java_lsp_installed", true)
      flashSuccess("Eclipse JDT Java Language Server ready.")
      refreshMiscTab()
    }

    binding.btnDeleteJavaLsp.setOnClickListener {
      showObsidianDeleteDialog(
          title = "Delete Java Language Server?",
          body = "Removes Java language server cache in acs/servers/java.",
          onConfirm = {
            lifecycleScope.launch(Dispatchers.IO) {
              File(Environment.HOME, "acs/servers/java").deleteRecursively()
              prefManager.putBoolean("pref_java_lsp_installed", false)
              withContext(Dispatchers.Main) {
                flashSuccess("Java Language Server removed.")
                refreshMiscTab()
              }
            }
          },
      )
    }

    binding.btnInstallAllSkillsPackages.setOnClickListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES)) {
        skillPackagesDismissedToBackground = false
        showSkillPackagesProgressDialog()
        return@setOnClickListener
      }
      runSkillPackagesInstaller(
          title = "Install All Skill Packages",
          packages = listOf(
              com.tom.rv2ide.artificial.skills.SkillPackageId.RIPGREP,
              com.tom.rv2ide.artificial.skills.SkillPackageId.PROOT_DISTRO,
              com.tom.rv2ide.artificial.skills.SkillPackageId.OPENJDK_21,
              com.tom.rv2ide.artificial.skills.SkillPackageId.JADX,
              com.tom.rv2ide.artificial.skills.SkillPackageId.APKTOOL,
              com.tom.rv2ide.artificial.skills.SkillPackageId.NODEJS,
              com.tom.rv2ide.artificial.skills.SkillPackageId.PYTHON,
              com.tom.rv2ide.artificial.skills.SkillPackageId.ANDROID_TOOLS,
          ),
      )
    }
    binding.btnCheckSkillsPackages.setOnClickListener {
      refreshMiscTab()
      flashSuccess("Skill packages status refreshed.")
    }
    binding.btnPkgJadx.setOnClickListener {
      runSkillPackagesInstaller("Install JADX", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.JADX))
    }
    binding.btnPkgApktool.setOnClickListener {
      runSkillPackagesInstaller("Install Apktool", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.APKTOOL))
    }
    binding.btnPkgPython.setOnClickListener {
      runSkillPackagesInstaller("Install Python 3", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.PYTHON))
    }
    binding.btnPkgNodejs.setOnClickListener {
      runSkillPackagesInstaller("Install Node.js LTS", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.NODEJS))
    }
    binding.btnPkgRipgrep.setOnClickListener {
      runSkillPackagesInstaller("Install ripgrep (rg)", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.RIPGREP))
    }
    binding.btnPkgJdk21.setOnClickListener {
      runSkillPackagesInstaller("Install OpenJDK 21", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.OPENJDK_21))
    }
    binding.btnPkgProot.setOnClickListener {
      runSkillPackagesInstaller("Install proot & proot-distro", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.PROOT_DISTRO))
    }
    binding.btnPkgAndroidTools.setOnClickListener {
      runSkillPackagesInstaller("Install android-tools (adb/aapt2)", listOf(com.tom.rv2ide.artificial.skills.SkillPackageId.ANDROID_TOOLS))
    }
    binding.btnRepairPackageDbMisc.setOnClickListener { showRepairPackageDatabaseDialog() }
  }

  private fun setupAgentEnginesCard() {
    if (hermesStatusTv != null) return
    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val hermesMgr = com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(this)

    val card = com.google.android.material.card.MaterialCardView(this).apply {
      radius = DesignTokens.RADIUS_CARD_DP * d
      strokeWidth = px(1)
      strokeColor = DesignTokens.border(this@IDEConfigurations)
      setCardBackgroundColor(DesignTokens.surface(this@IDEConfigurations))
      cardElevation = 0f
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(12) }
    }

    val col = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      setPadding(px(16), px(16), px(16), px(16))
    }

    col.addView(android.widget.TextView(this).apply {
      text = "Agent Engines · Hermes Agent (ACP)"
      textSize = 15f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    })

    val statusTv = android.widget.TextView(this).apply {
      text = "Checking Hermes status..."
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, px(4), 0, px(6))
    }
    hermesStatusTv = statusTv
    col.addView(statusTv)

    col.addView(android.widget.TextView(this).apply {
      text = "Zero-APK-bloat on-demand setup into ~/.acs/engines/hermes/. Uses CURSED ACS's local proxy so ALL API keys, OAuth accounts, Rules, Skills, Plugins & MCP servers work automatically."
      textSize = 12f
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, 0, 0, px(10))
    })

    val progBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
      max = 100
      progress = 0
      progressTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      visibility = View.GONE
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(4) }
    }
    hermesProgressBar = progBar
    col.addView(progBar)

    val progLabel = android.widget.TextView(this).apply {
      textSize = 11f
      typeface = DesignTokens.jetbrainsMonoRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.accent(this@IDEConfigurations))
      visibility = View.GONE
      setPadding(0, 0, 0, px(8))
    }
    hermesProgressLabel = progLabel
    col.addView(progLabel)

    val btnRow1 = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(8) }
    }

    val installBtn = MaterialButton(this).apply {
      text = "Download & Setup"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0
      insetBottom = 0
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(38), 1f).apply { marginEnd = px(6) }
      setOnClickListener {
        if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_HERMES) || hermesMgr.isInstalling) {
          PackageDownloadManager.cancel(PackageDownloadManager.TASK_HERMES)
          flashInfo("Cancelling Hermes installation...")
          return@setOnClickListener
        }
        if (!isOnline(this@IDEConfigurations)) {
          flashError(getString(R.string.no_internet))
          return@setOnClickListener
        }
        val isUpdate = hermesMgr.getStatus() == com.tom.rv2ide.artificial.hermes.HermesInstallStatus.INSTALLED_READY
        PackageDownloadManager.startHermesInstall(this@IDEConfigurations, isUpdate = isUpdate)
      }
    }
    hermesInstallBtn = installBtn
    btnRow1.addView(installBtn)

    val testBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Test ACP"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0
      insetBottom = 0
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(38), 1f)
      setOnClickListener {
        flashInfo("Testing Hermes ACP handshake...")
        lifecycleScope.launch {
          val proj = runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
          val res = hermesMgr.testHermesAcp(proj)
          if (!isFinishing && !isDestroyed) {
            showObsidianInfoDialog(
                if (res.success) "Hermes ACP Ready (${res.latencyMs}ms)" else "Hermes ACP Test Failed",
                res.message
            )
          }
        }
      }
    }
    hermesTestBtn = testBtn
    btnRow1.addView(testBtn)
    col.addView(btnRow1)

    val btnRow2 = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(8) }
    }

    val cleanCacheBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Clean Cache"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0
      insetBottom = 0
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(38), 1f).apply { marginEnd = px(6) }
      setOnClickListener {
        isEnabled = false
        flashInfo("Cleaning Hermes temporary caches...")
        lifecycleScope.launch {
          val res = hermesMgr.cleanInstallCaches()
          if (!isFinishing && !isDestroyed) {
            val reclaimedMb = res.reclaimedBytes / (1024.0 * 1024.0)
            if (res.reclaimedBytes > 0L) {
              flashSuccess(String.format(java.util.Locale.US, "Reclaimed %.1f MB (Hermes: %.1f MB)", reclaimedMb, res.remainingSizeMb))
            } else {
              flashInfo(String.format(java.util.Locale.US, "Hermes cache already clean (%.1f MB)", res.remainingSizeMb))
            }
            refreshAgentEnginesStatus()
          }
        }
      }
    }
    hermesCleanCacheBtn = cleanCacheBtn
    btnRow2.addView(cleanCacheBtn)

    val uninstallBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Uninstall"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0
      insetBottom = 0
      setTextColor(DesignTokens.error(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.errorTint(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.error(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(38), 1f)
      setOnClickListener {
        showObsidianDeleteDialog(
            title = "Uninstall Hermes Agent?",
            body = "Removes downloaded rootfs and Python venv from ${hermesMgr.getEngineRootDir().absolutePath} to free disk space.",
            onConfirm = {
              lifecycleScope.launch(Dispatchers.IO) {
                hermesMgr.uninstall()
                withContext(Dispatchers.Main) {
                  if (!isFinishing && !isDestroyed) {
                    flashSuccess("Hermes Agent uninstalled.")
                    refreshAgentEnginesStatus()
                  }
                }
              }
            }
        )
      }
    }
    hermesUninstallBtn = uninstallBtn
    btnRow2.addView(uninstallBtn)
    col.addView(btnRow2)

    // Custom / Remote ACP Command Toggle + Input
    val customToggle = com.google.android.material.materialswitch.MaterialSwitch(this).apply {
      text = "Use Custom / Termux ACP Command"
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      isChecked = hermesMgr.isCustomCommandEnabled()
    }
    val customCmdInput = android.widget.EditText(this).apply {
      hint = "e.g. hermes acp"
      setText(hermesMgr.getCustomAcpCommand())
      textSize = 12f
      typeface = DesignTokens.jetbrainsMonoRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      setHintTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      visibility = if (customToggle.isChecked) View.VISIBLE else View.GONE
      setPadding(px(12), px(9), px(12), px(9))
      background = DesignTokens.roundedSurface(
          this@IDEConfigurations,
          fillColor = DesignTokens.surfaceRaised(this@IDEConfigurations),
          strokeColor = DesignTokens.border(this@IDEConfigurations),
          cornerDp = DesignTokens.RADIUS_INPUT_DP,
      )
    }
    val saveCustomBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Save Custom ACP Command"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      visibility = if (customToggle.isChecked) View.VISIBLE else View.GONE
      setOnClickListener {
        hermesMgr.setCustomAcpCommand(customCmdInput.text?.toString().orEmpty())
        flashSuccess("Saved custom ACP command: ${hermesMgr.getCustomAcpCommand()}")
        refreshAgentEnginesStatus()
      }
    }
    customToggle.setOnCheckedChangeListener { _, checked ->
      hermesMgr.setCustomCommandEnabled(checked)
      customCmdInput.visibility = if (checked) View.VISIBLE else View.GONE
      saveCustomBtn.visibility = if (checked) View.VISIBLE else View.GONE
      refreshAgentEnginesStatus()
    }
    col.addView(customToggle)
    col.addView(customCmdInput)
    col.addView(saveCustomBtn)

    card.addView(col)
    binding.tabContentMisc.addView(card, 0)
    // Add OpenCode Agent (Native Option A) card right below Hermes
    setupOpenCodeEngineCard()
    // Show instant placeholder/cached status without blocking main thread
    val cachedMb = hermesMgr.getCachedInstallSizeMb()
    refreshAgentEnginesStatus(sizeMb = cachedMb, hasFiles = hermesHasFilesCached, hasCache = hermesHasCacheCached)
  }

  private fun setupOpenCodeEngineCard() {
    if (openCodeStatusTv != null) return
    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val ocMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(this)

    val card = com.google.android.material.card.MaterialCardView(this).apply {
      radius = DesignTokens.RADIUS_CARD_DP * d
      strokeWidth = px(1)
      strokeColor = DesignTokens.border(this@IDEConfigurations)
      setCardBackgroundColor(DesignTokens.surface(this@IDEConfigurations))
      cardElevation = 0f
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(12) }
    }
    val col = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      setPadding(px(16), px(16), px(16), px(16))
    }
    col.addView(android.widget.TextView(this).apply {
      text = "Agent Engines · OpenCode Agent (Native)"
      textSize = 15f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    })
    val statusTv = android.widget.TextView(this).apply {
      text = "Checking OpenCode status..."
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, px(4), 0, px(6))
    }
    openCodeStatusTv = statusTv
    col.addView(statusTv)
    col.addView(android.widget.TextView(this).apply {
      text = "Option A Native On-Demand (0 MB APK bloat, NO 2.5 GB Ubuntu PRoot). Installs into ~/.acs/engines/opencode/ and routes through CURSED ACS's 127.0.0.1 proxy + /mcp bridge."
      textSize = 12f
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, 0, 0, px(10))
    })
    val progBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
      max = 100
      progress = 0
      progressTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      visibility = View.GONE
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(4) }
    }
    openCodeProgressBar = progBar
    col.addView(progBar)
    val progLabel = android.widget.TextView(this).apply {
      textSize = 11f
      typeface = DesignTokens.jetbrainsMonoRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.accent(this@IDEConfigurations))
      visibility = View.GONE
      setPadding(0, 0, 0, px(8))
    }
    openCodeProgressLabel = progLabel
    col.addView(progLabel)

    val row = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
    val installBtn = MaterialButton(this).apply {
      text = "Download & Setup"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 1.3f).apply { marginEnd = px(6) }
      setOnClickListener {
        if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_OPENCODE) || ocMgr.isInstalling) {
          PackageDownloadManager.cancel(PackageDownloadManager.TASK_OPENCODE)
          flashInfo("Cancelling OpenCode installation...")
          return@setOnClickListener
        }
        if (!isOnline(this@IDEConfigurations)) {
          flashError(getString(R.string.no_internet))
          return@setOnClickListener
        }
        val isUpdate = ocMgr.isReady()
        PackageDownloadManager.startOpenCodeInstall(this@IDEConfigurations, isUpdate = isUpdate)
      }
    }
    openCodeInstallBtn = installBtn
    row.addView(installBtn)

    val testBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Test"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 0.7f).apply { marginEnd = px(6) }
      setOnClickListener {
        flashInfo("Testing OpenCode serve...")
        lifecycleScope.launch {
          val proj = runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
          val res = ocMgr.testServer(proj)
          if (!isFinishing && !isDestroyed) {
            showObsidianInfoDialog(
                if (res.success) "OpenCode Ready (${res.latencyMs}ms)" else "OpenCode Test Failed",
                res.message
            )
          }
        }
      }
    }
    openCodeTestBtn = testBtn
    row.addView(testBtn)

    val uninstallBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Uninstall"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.error(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.errorTint(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.error(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 0.9f)
      setOnClickListener {
        lifecycleScope.launch {
          val res = ocMgr.uninstall()
          if (!isFinishing && !isDestroyed) {
            flashSuccess(res.message)
            openCodeHasFilesCached = false
            refreshOpenCodeStatus(sizeMb = 0.0)
          }
        }
      }
    }
    openCodeUninstallBtn = uninstallBtn
    row.addView(uninstallBtn)

    col.addView(row)
    card.addView(col)
    binding.tabContentMisc.addView(card, 1)
    refreshOpenCodeStatus(sizeMb = ocMgr.getCachedInstallSizeMb())
    setupRipgrepFastSearchCard()
  }

  private fun setupRipgrepFastSearchCard() {
    if (rgStatusTv != null) return
    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val rgMgr = com.tom.rv2ide.artificial.tools.RipgrepBinaryManager.getInstance(this)

    val card = com.google.android.material.card.MaterialCardView(this).apply {
      radius = DesignTokens.RADIUS_CARD_DP * d
      strokeWidth = px(1)
      strokeColor = DesignTokens.border(this@IDEConfigurations)
      setCardBackgroundColor(DesignTokens.surface(this@IDEConfigurations))
      cardElevation = 0f
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(12) }
    }
    val row = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(px(16), px(14), px(16), px(14))
    }
    val textCol = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginEnd = px(10)
      }
    }
    textCol.addView(android.widget.TextView(this).apply {
      text = "ripgrep (rg) Fast Search"
      textSize = 14.5f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    })
    val statusTv = android.widget.TextView(this).apply {
      text = "Checking..."
      textSize = 11.5f
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, px(2), 0, 0)
    }
    rgStatusTv = statusTv
    textCol.addView(statusTv)
    row.addView(textCol)

    val installBtn = MaterialButton(this).apply {
      text = "Install"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
          px(34)
      ).apply { marginEnd = px(6) }
      setOnClickListener {
        if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_RIPGREP) || rgMgr.isInstalling) {
          PackageDownloadManager.cancel(PackageDownloadManager.TASK_RIPGREP)
          flashInfo("Cancelling ripgrep install...")
          return@setOnClickListener
        }
        if (!isOnline(this@IDEConfigurations)) {
          flashError(getString(R.string.no_internet))
          return@setOnClickListener
        }
        PackageDownloadManager.startRipgrepInstall(this@IDEConfigurations)
      }
    }
    rgInstallBtn = installBtn
    row.addView(installBtn)

    val deleteBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Delete"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.error(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.errorTint(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.error(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
          px(34)
      )
      setOnClickListener {
        rgMgr.uninstall()
        flashSuccess("Removed ~/.acs/bin/rg")
        refreshRipgrepFastSearchStatus()
      }
    }
    rgDeleteBtn = deleteBtn
    row.addView(deleteBtn)

    card.addView(row)
    binding.tabContentMisc.addView(card, 2)
    refreshRipgrepFastSearchStatus()
    setupShizukuRishCard()
  }

  private fun setupShizukuRishCard() {
    if (rishStatusTv != null) return
    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    val card = com.google.android.material.card.MaterialCardView(this).apply {
      radius = DesignTokens.RADIUS_CARD_DP * d
      strokeWidth = px(1)
      strokeColor = DesignTokens.border(this@IDEConfigurations)
      setCardBackgroundColor(DesignTokens.surface(this@IDEConfigurations))
      cardElevation = 0f
      layoutParams = android.widget.LinearLayout.LayoutParams(
          android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
          android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
      ).apply { bottomMargin = px(12) }
    }
    val col = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      setPadding(px(16), px(16), px(16), px(16))
    }
    col.addView(android.widget.TextView(this).apply {
      text = "Shizuku (rish) Privileged Shell Bridge"
      textSize = 15f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    })
    val statusTv = android.widget.TextView(this).apply {
      text = "Checking Shizuku rish..."
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, px(4), 0, px(6))
    }
    rishStatusTv = statusTv
    col.addView(statusTv)
    col.addView(android.widget.TextView(this).apply {
      text = "Installs rish & rish_shizuku.dex into /data/user/0/com.tom.rv2ide/files/usr/bin/ (chmod 755 / 400 for Android 14/15) so CURSED, Hermes & OpenCode get UID 2000 logcat & am shell access."
      textSize = 12f
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(0, 0, 0, px(10))
    })

    val row = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.HORIZONTAL
    }
    val installBtn = MaterialButton(this).apply {
      text = "1-Tap Install / Import"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 1.4f).apply { marginEnd = px(6) }
      setOnClickListener { oneTapInstallOrImportRish() }
    }
    rishInstallBtn = installBtn
    row.addView(installBtn)

    val browseBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Browse"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 0.75f).apply { marginEnd = px(6) }
      setOnClickListener {
        flashInfo("Select rish and rish_shizuku.dex...")
        importRishLauncher.launch(arrayOf("*/*"))
      }
    }
    row.addView(browseBtn)

    val testBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Test"
      isAllCaps = false
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = px(10)
      insetTop = 0; insetBottom = 0
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
      backgroundTintList = android.content.res.ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
      strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
      strokeWidth = px(1)
      layoutParams = android.widget.LinearLayout.LayoutParams(0, px(36), 0.65f)
      setOnClickListener {
        flashInfo("Testing rish -c id...")
        lifecycleScope.launch(Dispatchers.IO) {
          val st = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.testShizukuRishStatus(this@IDEConfigurations)
          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            applyRishStatusUi(st)
            val body = buildString {
              appendLine("Status: ${st.detail}")
              appendLine("rish: ${st.rishPath}")
              appendLine("dex: ${st.dexPath}")
              if (st.installed && !st.active) {
                appendLine()
                appendLine("Tip: Start Shizuku in the Shizuku app and grant CURSED Android Code Studio permission, then tap Test again.")
              }
            }.trim()
            showObsidianInfoDialog(
                if (st.active) "Shizuku (rish) Active" else "Shizuku (rish) Status",
                body
            )
          }
        }
      }
    }
    rishTestBtn = testBtn
    row.addView(testBtn)

    col.addView(row)
    card.addView(col)
    binding.tabContentMisc.addView(card, 3)
    refreshShizukuRishStatus()
  }

  private fun refreshShizukuRishStatus() {
    lifecycleScope.launch(Dispatchers.IO) {
      val st = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.testShizukuRishStatus(this@IDEConfigurations)
      withContext(Dispatchers.Main) {
        if (!isFinishing && !isDestroyed) {
          applyRishStatusUi(st)
        }
      }
    }
  }

  private fun applyRishStatusUi(st: com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.RishBridgeStatus) {
    val green = DesignTokens.success(this)
    val amber = DesignTokens.warning(this)
    val muted = DesignTokens.textSecondary(this)
    when {
      st.active -> {
        rishStatusTv?.text = "● Active · UID 2000 Ready"
        rishStatusTv?.setTextColor(green)
        rishInstallBtn?.text = "Re-install / Import"
      }
      st.installed -> {
        rishStatusTv?.text = "Installed · Waiting for Shizuku service"
        rishStatusTv?.setTextColor(amber)
        rishInstallBtn?.text = "Re-install / Import"
      }
      else -> {
        rishStatusTv?.text = "Not Installed"
        rishStatusTv?.setTextColor(muted)
        rishInstallBtn?.text = "1-Tap Install / Import"
      }
    }
    rishTestBtn?.isEnabled = st.installed
    rishTestBtn?.alpha = if (st.installed) 1f else 0.45f
  }

  private fun oneTapInstallOrImportRish() {
    flashInfo("Scanning Downloads for rish & rish_shizuku.dex...")
    lifecycleScope.launch(Dispatchers.IO) {
      val scanDirs = listOf(
          File("/sdcard/Download/rish"),
          File("/sdcard/Download"),
          File("/storage/emulated/0/Download/rish"),
          File("/storage/emulated/0/Download")
      ).filter { it.exists() && it.isDirectory }
          .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

      var foundRish: File? = null
      var foundDex: File? = null
      for (dir in scanDirs) {
        runCatching {
          dir.walkTopDown().maxDepth(2).forEach { f ->
            if (!f.isFile || f.length() <= 0L || f.length() > 10_000_000L) return@forEach
            val n = f.name.lowercase(java.util.Locale.ROOT)
            if (foundDex == null && (n == "rish_shizuku.dex" || (n.contains("rish") && n.endsWith(".dex")))) {
              foundDex = f
            } else if (foundRish == null && (n == "rish" || n == "rish.sh")) {
              foundRish = f
            }
          }
        }
      }

      if (foundRish != null && foundDex != null) {
        val rishBytes = runCatching { foundRish!!.readBytes() }.getOrNull()
        val dexBytes = runCatching { foundDex!!.readBytes() }.getOrNull()
        if (rishBytes != null && dexBytes != null) {
          val st = installRishPairSync(rishBytes, dexBytes)
          withContext(Dispatchers.Main) {
            if (!isFinishing && !isDestroyed) {
              applyRishStatusUi(st)
              if (st.active) {
                flashSuccess("Shizuku rish installed & verified (${st.detail})")
              } else {
                flashInfo("Installed rish into usr/bin: ${st.detail}")
              }
            }
          }
          return@launch
        }
      }

      if (foundRish != null) pendingRishBytes = runCatching { foundRish!!.readBytes() }.getOrNull()
      if (foundDex != null) pendingDexBytes = runCatching { foundDex!!.readBytes() }.getOrNull()
      withContext(Dispatchers.Main) {
        if (!isFinishing && !isDestroyed) {
          flashInfo("Pick rish and rish_shizuku.dex exported from Shizuku app...")
          importRishLauncher.launch(arrayOf("*/*"))
        }
      }
    }
  }

  private fun importRishFilesFromUris(uris: List<Uri>) {
    lifecycleScope.launch(Dispatchers.IO) {
      var rishBytes = pendingRishBytes
      var dexBytes = pendingDexBytes

      for (uri in uris) {
        val displayName = runCatching {
          contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
          }
        }.getOrNull().orEmpty().lowercase(java.util.Locale.ROOT)
        val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull() ?: continue
        val isDexMagic = bytes.size >= 8 &&
            bytes[0] == 'd'.code.toByte() &&
            bytes[1] == 'e'.code.toByte() &&
            bytes[2] == 'x'.code.toByte() &&
            bytes[3] == '\n'.code.toByte()
        if (isDexMagic || displayName.endsWith(".dex")) {
          dexBytes = bytes
        } else {
          val asText = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
          if (displayName.startsWith("rish") ||
              asText.contains("ShizukuShellLoader") ||
              asText.contains("RISH_APPLICATION_ID")
          ) {
            rishBytes = bytes
          }
        }
      }

      val usrBin = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.resolveUsrBinDir(this@IDEConfigurations)
      if (rishBytes == null && File(usrBin, "rish").isFile) {
        rishBytes = runCatching { File(usrBin, "rish").readBytes() }.getOrNull()
      }
      if (dexBytes == null && File(usrBin, "rish_shizuku.dex").isFile) {
        dexBytes = runCatching { File(usrBin, "rish_shizuku.dex").readBytes() }.getOrNull()
      }

      if (rishBytes != null && dexBytes != null) {
        pendingRishBytes = null
        pendingDexBytes = null
        val st = installRishPairSync(rishBytes, dexBytes)
        withContext(Dispatchers.Main) {
          if (!isFinishing && !isDestroyed) {
            applyRishStatusUi(st)
            if (st.active) {
              flashSuccess("Shizuku rish installed & verified (${st.detail})")
            } else {
              flashInfo("Installed rish into usr/bin: ${st.detail}")
            }
          }
        }
      } else {
        pendingRishBytes = rishBytes
        pendingDexBytes = dexBytes
        val missing = when {
          rishBytes == null && dexBytes == null -> "rish and rish_shizuku.dex"
          rishBytes == null -> "rish"
          else -> "rish_shizuku.dex"
        }
        withContext(Dispatchers.Main) {
          if (!isFinishing && !isDestroyed) {
            flashError("Still missing $missing — please select it via Browse.")
          }
        }
      }
    }
  }

  private fun installRishPairSync(
      rawRishBytes: ByteArray,
      dexBytes: ByteArray
  ): com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.RishBridgeStatus {
    val usrBin = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.resolveUsrBinDir(this)
    if (!usrBin.exists()) usrBin.mkdirs()

    val rishFile = File(usrBin, "rish")
    val dexFile = File(usrBin, "rish_shizuku.dex")

    // Remove or unlock prior files before writing (0400 dex is read-only on Android 14/15)
    if (rishFile.exists()) {
      runCatching { android.system.Os.chmod(rishFile.absolutePath, 0b110_000_000) }
      runCatching { rishFile.delete() }
    }
    if (dexFile.exists()) {
      runCatching { android.system.Os.chmod(dexFile.absolutePath, 0b110_000_000) }
      runCatching { dexFile.delete() }
    }

    val normalizedScript = String(rawRishBytes, Charsets.UTF_8)
        .replace("\r\n", "\n")
        .replace("PKG", "com.tom.rv2ide")
    rishFile.writeText(normalizedScript, Charsets.UTF_8)
    dexFile.writeBytes(dexBytes)

    // chmod 755 rish and chmod 400 rish_shizuku.dex (required by Android 14/15 safer dynamic code loading)
    runCatching { android.system.Os.chmod(rishFile.absolutePath, 0b111_101_101) }
    runCatching { android.system.Os.chmod(dexFile.absolutePath, 0b100_000_000) }
    runCatching { ProcessBuilder("/system/bin/chmod", "755", rishFile.absolutePath).start().waitFor() }
    runCatching { ProcessBuilder("/system/bin/chmod", "400", dexFile.absolutePath).start().waitFor() }

    return com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.testShizukuRishStatus(this)
  }

  private fun refreshRipgrepFastSearchStatus() {
    val rgMgr = com.tom.rv2ide.artificial.tools.RipgrepBinaryManager.getInstance(this)
    val managed = rgMgr.isManagedInstalled()
    val anyReady = rgMgr.isReady()
    val green = DesignTokens.success(this)
    val amber = DesignTokens.warning(this)
    val muted = DesignTokens.textSecondary(this)
    when {
      rgMgr.isInstalling -> {
        rgStatusTv?.text = "Installing static ripgrep..."
        rgStatusTv?.setTextColor(amber)
        rgInstallBtn?.text = "Cancel"
      }
      managed -> {
        val ver = rgMgr.getInstalledVersion().ifBlank { "ready" }
        val mb = String.format(java.util.Locale.US, "%.2f MB", rgMgr.getBinarySizeMb())
        rgStatusTv?.text = "● Installed · $ver · $mb (~/.acs/bin/rg)"
        rgStatusTv?.setTextColor(green)
        rgInstallBtn?.text = "Reinstall"
      }
      anyReady -> {
        rgStatusTv?.text = "● Ready via \$PREFIX/bin/rg"
        rgStatusTv?.setTextColor(green)
        rgInstallBtn?.text = "Install"
      }
      else -> {
        rgStatusTv?.text = "Not installed (~2 MB on-demand · <30ms search)"
        rgStatusTv?.setTextColor(muted)
        rgInstallBtn?.text = "Install"
      }
    }
    rgDeleteBtn?.isEnabled = managed && !rgMgr.isInstalling
    rgDeleteBtn?.alpha = if (managed && !rgMgr.isInstalling) 1f else 0.45f
  }

  private fun refreshOpenCodeStatus(sizeMb: Double? = null) {
    val ocMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(this)
    val st = ocMgr.getStatus()
    val ver = ocMgr.getInstalledVersion()
    val variant = ocMgr.getInstalledVariant()
    val green = DesignTokens.success(this)
    val amber = DesignTokens.warning(this)
    val muted = DesignTokens.textSecondary(this)
    when (st) {
      com.tom.rv2ide.artificial.opencode.OpenCodeInstallStatus.DOWNLOADING -> {
        openCodeStatusTv?.text = "Downloading / Installing..."
        openCodeStatusTv?.setTextColor(amber)
        openCodeInstallBtn?.text = "Cancel"
      }
      com.tom.rv2ide.artificial.opencode.OpenCodeInstallStatus.INSTALLED_READY -> {
        val verSuffix = if (ver.isNotBlank()) " · v$ver ($variant)" else ""
        val sizeSuffix = when {
          sizeMb != null && sizeMb > 0.1 -> String.format(java.util.Locale.US, " · %.1f MB", sizeMb)
          sizeMb == null -> " · Checking..."
          else -> ""
        }
        openCodeStatusTv?.text = "● Installed & Ready$verSuffix$sizeSuffix"
        openCodeStatusTv?.setTextColor(green)
        openCodeInstallBtn?.text = "Update"
      }
      com.tom.rv2ide.artificial.opencode.OpenCodeInstallStatus.NOT_INSTALLED -> {
        openCodeStatusTv?.text = "Not Installed (0 MB in APK · No PRoot needed)"
        openCodeStatusTv?.setTextColor(muted)
        openCodeInstallBtn?.text = "Download & Setup"
      }
    }
    openCodeTestBtn?.isEnabled = ocMgr.isReady()
    openCodeTestBtn?.alpha = if (ocMgr.isReady()) 1f else 0.45f
    openCodeUninstallBtn?.isEnabled = openCodeHasFilesCached && !ocMgr.isInstalling
    openCodeUninstallBtn?.alpha = if (openCodeHasFilesCached && !ocMgr.isInstalling) 1f else 0.45f
  }

  private fun refreshAgentEnginesStatus(
      sizeMb: Double? = null,
      hasFiles: Boolean = hermesHasFilesCached,
      hasCache: Boolean = hermesHasCacheCached,
  ) {
    val hermesMgr = com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(this)
    val st = hermesMgr.getStatus()
    val ver = hermesMgr.getInstalledVersion()
    val green = DesignTokens.success(this)
    val amber = DesignTokens.warning(this)
    val muted = DesignTokens.textSecondary(this)

    when (st) {
      com.tom.rv2ide.artificial.hermes.HermesInstallStatus.DOWNLOADING -> {
        hermesStatusTv?.text = "Downloading / Installing..."
        hermesStatusTv?.setTextColor(amber)
        hermesInstallBtn?.text = "Cancel"
      }
      com.tom.rv2ide.artificial.hermes.HermesInstallStatus.INSTALLED_READY -> {
        val verSuffix = if (ver.isNotBlank()) " · $ver" else ""
        val sizeSuffix = when {
          sizeMb != null && sizeMb > 0.1 -> String.format(java.util.Locale.US, " · %.1f MB", sizeMb)
          sizeMb == null -> " · Checking..."
          else -> ""
        }
        hermesStatusTv?.text = "● Installed & Ready$verSuffix$sizeSuffix"
        hermesStatusTv?.setTextColor(green)
        hermesInstallBtn?.text = "Update / Repair"
      }
      com.tom.rv2ide.artificial.hermes.HermesInstallStatus.CUSTOM_COMMAND -> {
        hermesStatusTv?.text = "● Custom ACP (${hermesMgr.getCustomAcpCommand()})"
        hermesStatusTv?.setTextColor(green)
        hermesInstallBtn?.text = "Download Local"
      }
      com.tom.rv2ide.artificial.hermes.HermesInstallStatus.NOT_INSTALLED -> {
        hermesStatusTv?.text = "Not Installed (0 MB in APK)"
        hermesStatusTv?.setTextColor(muted)
        hermesInstallBtn?.text = "Download & Setup"
      }
    }
    hermesTestBtn?.isEnabled = hermesMgr.isReady()
    hermesTestBtn?.alpha = if (hermesMgr.isReady()) 1f else 0.45f
    hermesCleanCacheBtn?.isEnabled = hasCache && !hermesMgr.isInstalling
    hermesCleanCacheBtn?.alpha = if (hasCache && !hermesMgr.isInstalling) 1f else 0.45f
    hermesUninstallBtn?.isEnabled = hasFiles && !hermesMgr.isInstalling
    hermesUninstallBtn?.alpha = if (hasFiles && !hermesMgr.isInstalling) 1f else 0.45f
  }

  private fun refreshMiscTab() {
    if (activeTabIndex != 3) return
    refreshMiscJob?.cancel()
    refreshMiscJob =
        lifecycleScope.launch(Dispatchers.IO) {
          val hermesMgr = com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(this@IDEConfigurations)
          val hermesHasFiles = hermesMgr.getRootfsDir().exists()
          val hermesHasCache = hermesHasFiles || (hermesMgr.getCacheDir().listFiles()?.isNotEmpty() == true)
          val hermesCachedMb = hermesMgr.getCachedInstallSizeMb()

          val isKotlinInstalled =
              (File(Environment.SERVERS_KOTLIN_DIR, "bin/kotlin-language-server").exists() ||
                  File(Environment.HOME, "acs/servers/kotlin/bin/kotlin-language-server").exists()) &&
                  ((File(Environment.SERVERS_KOTLIN_DIR, "lib").listFiles()?.any { it.name.endsWith(".jar") } == true) ||
                      (File(Environment.HOME, "acs/servers/kotlin/lib").listFiles()?.any { it.name.endsWith(".jar") } == true))

          val clangBin = File(Environment.BIN_DIR, "clang")
          val isClangdInstalled =
              clangBin.exists() && File(Environment.BIN_DIR, "clangd").exists() && clangBin.length() > 0L

          val isJavaLspInstalled =
              prefManager.getBoolean("pref_java_lsp_installed", false) &&
                  (File(Environment.HOME, "acs/servers/java").listFiles()?.isNotEmpty() == true)

          val binDir = Environment.BIN_DIR
          val pkgMgr = com.tom.rv2ide.artificial.skills.SkillPackageManager.getInstance(this@IDEConfigurations)
          val isJadx = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.JADX) || File(binDir, "jadx").exists()
          val isApktool = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.APKTOOL) || File(binDir, "apktool").exists()
          val isPython = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.PYTHON) || File(binDir, "python").exists() || File(binDir, "python3").exists()
          val isNode = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.NODEJS) || File(binDir, "node").exists()
          val isRg = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.RIPGREP) || File(binDir, "rg").exists()
          val isJdk21 = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.OPENJDK_21) || File(Environment.PREFIX, "lib/jvm/java-21-openjdk").exists() || File(binDir, "javac").exists()
          val isProot = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.PROOT_DISTRO) ||
              File(Environment.HOME, ".acs/engines/hermes/bin/proot").exists() ||
              File(binDir, "proot-distro").exists() ||
              File(binDir, "proot").exists()
          val isAdb = pkgMgr.isPackageInstalled(com.tom.rv2ide.artificial.skills.SkillPackageId.ANDROID_TOOLS) || File(binDir, "adb").exists()

          withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed || activeTabIndex != 3) return@withContext
            hermesHasFilesCached = hermesHasFiles
            hermesHasCacheCached = hermesHasCache
            refreshAgentEnginesStatus(sizeMb = hermesCachedMb, hasFiles = hermesHasFiles, hasCache = hermesHasCache)
            refreshRipgrepFastSearchStatus()
            refreshShizukuRishStatus()
            val green = DesignTokens.success(this@IDEConfigurations)
            val muted = DesignTokens.textSecondary(this@IDEConfigurations)

            binding.tvKotlinLspStatus.text = if (isKotlinInstalled) "Installed & Ready" else "Not Installed"
            binding.tvKotlinLspStatus.setTextColor(if (isKotlinInstalled) green else muted)
            binding.btnDeleteKotlinLsp.isEnabled = isKotlinInstalled
            binding.btnDeleteKotlinLsp.alpha = if (isKotlinInstalled) 1f else 0.45f
            binding.btnDownloadKotlinLsp.text = if (isKotlinInstalled) "Re-download" else "Download"

            binding.tvClangdLspStatus.text = if (isClangdInstalled) "Installed & Ready" else "Not Installed"
            binding.tvClangdLspStatus.setTextColor(if (isClangdInstalled) green else muted)
            binding.btnDeleteClangdLsp.isEnabled = isClangdInstalled
            binding.btnDeleteClangdLsp.alpha = if (isClangdInstalled) 1f else 0.45f
            binding.btnDownloadClangdLsp.text = if (isClangdInstalled) "Re-download" else "Download"

            binding.tvJavaLspStatus.text = if (isJavaLspInstalled) "Installed & Ready" else "Not Installed"
            binding.tvJavaLspStatus.setTextColor(if (isJavaLspInstalled) green else muted)
            binding.btnDeleteJavaLsp.isEnabled = isJavaLspInstalled
            binding.btnDeleteJavaLsp.alpha = if (isJavaLspInstalled) 1f else 0.45f
            binding.btnDownloadJavaLsp.text = if (isJavaLspInstalled) "Re-download" else "Download"

            val flags = listOf(isJadx, isApktool, isPython, isNode, isRg, isJdk21, isProot, isAdb)
            val count = flags.count { it }
            binding.tvSkillsPackagesStatus.text = "$count of 8 skill tools installed"
            binding.tvSkillsPackagesStatus.setTextColor(
                when {
                  count == 8 -> green
                  count > 0 -> DesignTokens.warning(this@IDEConfigurations)
                  else -> muted
                }
            )
            binding.btnPkgJadx.text = if (isJadx) "✓ jadx" else "jadx"
            binding.btnPkgApktool.text = if (isApktool) "✓ apktool" else "apktool"
            binding.btnPkgPython.text = if (isPython) "✓ python" else "python"
            binding.btnPkgNodejs.text = if (isNode) "✓ nodejs-lts" else "nodejs-lts"
            binding.btnPkgRipgrep.text = if (isRg) "✓ ripgrep" else "ripgrep"
            binding.btnPkgJdk21.text = if (isJdk21) "✓ openjdk-21" else "openjdk-21"
            binding.btnPkgProot.text = if (isProot) "✓ proot" else "proot"
            binding.btnPkgAndroidTools.text = if (isAdb) "✓ android-tools" else "android-tools"
            applyActiveDownloadsToUi(PackageDownloadManager.activeDownloads.value)
          }

          // Compute exact Hermes & OpenCode directory sizes asynchronously via cached du -sk (never blocks UI thread)
          if (hermesHasFiles && isActive && activeTabIndex == 3) {
            val sizeMb = hermesMgr.getInstallSizeMb()
            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed || activeTabIndex != 3) return@withContext
              refreshAgentEnginesStatus(sizeMb = sizeMb, hasFiles = hermesHasFiles, hasCache = hermesHasCache)
            }
          }
          val ocMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(this@IDEConfigurations)
          val ocHasFiles = ocMgr.hasFiles()
          val ocSizeMb = if (ocHasFiles) ocMgr.getInstallSizeMb() else 0.0
          if (isActive && activeTabIndex == 3) {
            withContext(Dispatchers.Main) {
              if (isFinishing || isDestroyed || activeTabIndex != 3) return@withContext
              openCodeHasFilesCached = ocHasFiles
              refreshOpenCodeStatus(sizeMb = ocSizeMb)
            }
          }
        }
  }

  private fun maybeReopenSkillPackagesDialogFromIntent(intent: android.content.Intent?) {
    val openKey = intent?.getStringExtra(EXTRA_OPEN_TASK_KEY)
    if (openKey == PackageDownloadManager.TASK_SKILL_PACKAGES) {
      skillPackagesDismissedToBackground = false
      if (activeTabIndex != 3) {
        binding.packagesTabLayout.getTabAt(3)?.select()
      }
      if (PackageDownloadManager.skillPackageSnapshot.value != null) {
        showSkillPackagesProgressDialog()
      }
    }
  }

  private fun maybeReopenSkillPackagesDialogIfActive() {
    if (activeTabIndex == 3 &&
        !skillPackagesDismissedToBackground &&
        PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES) &&
        skillPackagesDialog?.isShowing != true
    ) {
      showSkillPackagesProgressDialog()
    }
  }

  private fun runSkillPackagesInstaller(
      title: String,
      packages: List<com.tom.rv2ide.artificial.skills.SkillPackageId>,
  ) {
    if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES)) {
      skillPackagesDismissedToBackground = false
      showSkillPackagesProgressDialog()
      return
    }
    if (!isOnline(this)) {
      flashError(getString(R.string.no_internet))
      return
    }
    skillPackagesDismissedToBackground = false
    PackageDownloadManager.startSkillPackagesInstall(this, title, packages)
    showSkillPackagesProgressDialog()
  }

  private fun showSkillPackagesProgressDialog() {
    if (isFinishing || isDestroyed) return
    if (skillPackagesDialog?.isShowing == true) return
    val initialSnapshot = PackageDownloadManager.skillPackageSnapshot.value ?: return

    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(18), dp(20), dp(16))
      background = obsidianDialogBg()
    }
    val titleTv = TextView(this).apply {
      text = initialSnapshot.title
      textSize = 15.5f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    }
    root.addView(titleTv)

    val statusTv = TextView(this).apply {
      text = initialSnapshot.statusText
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.warning(this@IDEConfigurations))
      setPadding(0, dp(4), 0, dp(8))
    }
    root.addView(statusTv)

    val scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          dp(260),
      )
      background = DesignTokens.roundedSurface(
          this@IDEConfigurations,
          fillColor = DesignTokens.bg(this@IDEConfigurations),
          strokeColor = DesignTokens.border(this@IDEConfigurations),
          cornerDp = DesignTokens.RADIUS_CODE_DP,
      )
    }
    val logTv = TextView(this).apply {
      textSize = 11f
      typeface = DesignTokens.jetbrainsMonoRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(dp(10), dp(10), dp(10), dp(10))
      text = initialSnapshot.logText
    }
    scroll.addView(logTv)
    root.addView(scroll)

    val btnRow = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.MATCH_PARENT,
          LinearLayout.LayoutParams.WRAP_CONTENT,
      ).apply { topMargin = dp(12) }
    }
    val backgroundBtn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
      text = "Background"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
      cornerRadius = dp(10)
      insetTop = 0
      insetBottom = 0
      minHeight = dp(38)
      setTextColor(DesignTokens.accent(this@IDEConfigurations))
      backgroundTintList = ColorStateList.valueOf(DesignTokens.accentTint(this@IDEConfigurations))
      strokeColor = ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      strokeWidth = dp(1)
      layoutParams = LinearLayout.LayoutParams(
          LinearLayout.LayoutParams.WRAP_CONTENT,
          dp(38),
      ).apply { marginEnd = dp(8) }
    }
    val actionBtn = MaterialButton(this).apply {
      text = "Cancel"
      isAllCaps = false
      textSize = 12f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      cornerRadius = dp(10)
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      insetTop = 0
      insetBottom = 0
      minHeight = dp(38)
    }
    btnRow.addView(backgroundBtn)
    btnRow.addView(actionBtn)
    root.addView(btnRow)

    val dlg = AlertDialog.Builder(this)
        .setView(root)
        .setCancelable(true)
        .create()
    dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    skillPackagesDialog = dlg

    dlg.setOnCancelListener {
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES)) {
        skillPackagesDismissedToBackground = true
        flashInfo("Skill packages continuing in background")
      }
    }
    dlg.setOnDismissListener {
      skillPackagesDialogJob?.cancel()
      skillPackagesDialogJob = null
      if (skillPackagesDialog === dlg) {
        skillPackagesDialog = null
      }
      if (!PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES)) {
        PackageDownloadManager.clearSkillPackageSnapshotIfFinished()
      }
    }

    backgroundBtn.setOnClickListener {
      skillPackagesDismissedToBackground = true
      dlg.dismiss()
      if (PackageDownloadManager.isDownloading(PackageDownloadManager.TASK_SKILL_PACKAGES)) {
        flashInfo("Downloading skill packages in background (see notification)")
      }
    }

    var isFinished = initialSnapshot.isFinished
    actionBtn.setOnClickListener {
      if (isFinished) {
        dlg.dismiss()
      } else {
        PackageDownloadManager.cancel(PackageDownloadManager.TASK_SKILL_PACKAGES)
        actionBtn.isEnabled = false
        actionBtn.text = "Cancelling..."
        statusTv.text = "Cancelling installation..."
      }
    }

    dlg.show()
    if (initialSnapshot.logText.isNotEmpty()) {
      scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    var lastRenderedLogLen = initialSnapshot.logText.length
    skillPackagesDialogJob?.cancel()
    skillPackagesDialogJob = lifecycleScope.launch {
      PackageDownloadManager.skillPackageSnapshot.collectLatest { snap ->
        if (snap == null || !dlg.isShowing || isFinishing || isDestroyed) return@collectLatest
        titleTv.text = snap.title
        statusTv.text = snap.statusText
        statusTv.setTextColor(
            when (snap.statusTone) {
              "OK" -> DesignTokens.success(this@IDEConfigurations)
              "FAIL" -> DesignTokens.error(this@IDEConfigurations)
              else -> DesignTokens.warning(this@IDEConfigurations)
            }
        )
        if (snap.logText.length != lastRenderedLogLen || logTv.text.isNullOrEmpty() && snap.logText.isNotEmpty()) {
          lastRenderedLogLen = snap.logText.length
          logTv.text = snap.logText
          scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
        isFinished = snap.isFinished
        if (snap.isFinished) {
          backgroundBtn.visibility = View.GONE
          actionBtn.isEnabled = true
          actionBtn.text = "Close"
          refreshMiscTab()
        } else {
          val cancelling = PackageDownloadManager.getState(PackageDownloadManager.TASK_SKILL_PACKAGES)?.isCancelling == true
          backgroundBtn.visibility = View.VISIBLE
          actionBtn.isEnabled = !cancelling
          actionBtn.text = if (cancelling) "Cancelling..." else "Cancel"
        }
      }
    }
  }

  private fun launchTerminalCommand(command: String, sessionName: String) {
    if (!isOnline(this)) {
      flashError(getString(R.string.no_internet))
      return
    }
    try {
      val intent = Intent(this, TerminalActivity::class.java).apply {
        putExtra(TerminalActivity.EXTRA_RUN_COMMAND, command)
        putExtra(TerminalActivity.EXTRA_RUN_COMMAND_SESSION_NAME, sessionName)
      }
      startActivity(intent)
    } catch (e: Exception) {
      flashError("Could not launch terminal: ${e.message}")
    }
  }

  // ---------------------------------------------------------------------------
  // Diagnostics & Obsidian Dialog Helpers
  // ---------------------------------------------------------------------------

  private fun showToolchainDoctorDialog() {
    flashInfo("Running Toolchain Doctor...")
    lifecycleScope.launch(Dispatchers.IO) {
      val report = ToolchainDoctor.runDiagnostics(this@IDEConfigurations)
      val details = buildString {
        append(report.summary)
        append("\n\n--- Components ---\n")
        report.components.forEach { comp ->
          val icon =
              when (comp.status) {
                ToolchainStatus.INSTALLED_READY -> "✓"
                ToolchainStatus.NOT_REQUIRED -> "-"
                ToolchainStatus.DEGRADED -> "⚠"
                ToolchainStatus.MISSING -> "✗"
              }
          append("[$icon] ${comp.name}: ${comp.status.label}")
          if (comp.detectedVersion != null) append(" (${comp.detectedVersion})")
          if (comp.installPath != null) append("\n    ${comp.installPath}")
          if (comp.reasonNotReady != null &&
              comp.status != ToolchainStatus.INSTALLED_READY &&
              comp.status != ToolchainStatus.NOT_REQUIRED) {
            append("\n    Issue: ${comp.reasonNotReady}")
          }
          append("\n\n")
        }
      }

      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        showObsidianDialog(
            title = "Toolchain Doctor",
            body = details.trim(),
            positiveLabel = "Safe Repair",
            negativeLabel = "Close",
        ) { dlg ->
          dlg.dismiss()
          lifecycleScope.launch(Dispatchers.IO) {
            val repair = ToolchainDoctor.performSafeRepair(this@IDEConfigurations)
            withContext(Dispatchers.Main) {
              if (!isFinishing && !isDestroyed) {
                showObsidianInfoDialog(
                    if (repair.success) "Safe Repair Complete" else "Safe Repair Status",
                    repair.message,
                )
              }
            }
          }
        }
      }
    }
  }

  private fun showObsidianDeleteDialog(title: String, body: String, onConfirm: () -> Unit) {
    showObsidianDialog(
        title = title,
        body = body,
        titleColor = DesignTokens.error(this),
        positiveLabel = "Delete",
        positiveFillColor = DesignTokens.errorTint(this),
        positiveTextColor = DesignTokens.error(this),
        positiveStrokeColor = DesignTokens.error(this),
        negativeLabel = "Cancel",
    ) { dialog ->
      dialog.dismiss()
      onConfirm()
    }
  }

  private fun showRepairPackageDatabaseDialog(onHealedAndContinue: (() -> Unit)? = null) {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(18), dp(20), dp(16))
      background = obsidianDialogBg()
    }

    val titleView = TextView(this).apply {
      text = "Repairing Package Database (APT/DPKG)..."
      textSize = 15.5f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(DesignTokens.textPrimary(this@IDEConfigurations))
    }
    root.addView(titleView)

    val statusText = TextView(this).apply {
      text = "Running non-interactive dpkg/apt self-heal..."
      textSize = 12f
      typeface = DesignTokens.jetbrainsMonoRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
      setPadding(dp(10), dp(10), dp(10), dp(10))
      background = DesignTokens.roundedSurface(
          this@IDEConfigurations,
          fillColor = DesignTokens.bg(this@IDEConfigurations),
          strokeColor = DesignTokens.border(this@IDEConfigurations),
          cornerDp = DesignTokens.RADIUS_CODE_DP,
      )
    }

    val scroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          dp(220),
      ).apply {
        topMargin = dp(12)
      }
      addView(statusText)
    }
    root.addView(scroll)

    val footer = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply {
        topMargin = dp(14)
      }
    }

    val dialog = AlertDialog.Builder(this)
        .setView(root)
        .setCancelable(false)
        .create()

    val btnAction = MaterialButton(this).apply {
      text = "Working..."
      isEnabled = false
      isAllCaps = false
      textSize = 13f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      setTextColor(DesignTokens.onAccent(this@IDEConfigurations))
      backgroundTintList = ColorStateList.valueOf(DesignTokens.accent(this@IDEConfigurations))
      cornerRadius = dp(10)
      insetTop = 0
      insetBottom = 0
      minHeight = dp(38)
      setOnClickListener { dialog.dismiss() }
    }
    footer.addView(btnAction)
    root.addView(footer)

    dialog.window?.apply {
      setBackgroundDrawableResource(android.R.color.transparent)
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(0.72f)
    }
    dialog.show()

    val logLines = StringBuilder()
    lifecycleScope.launch(Dispatchers.IO) {
      val (ok, summary, fullLog) =
          MultiVersionToolchainManager.repairPackageDatabaseDetailed { line ->
            logLines.appendLine(line)
            runOnUiThread {
              if (!isFinishing && !isDestroyed && dialog.isShowing) {
                statusText.text = logLines.toString().trim()
                scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
              }
            }
          }
      withContext(Dispatchers.Main) {
        if (isFinishing || isDestroyed) return@withContext
        dialog.setCancelable(true)
        titleView.text = if (ok) "Package Database Repaired" else "Package Repair Warning"
        titleView.setTextColor(
            if (ok) DesignTokens.success(this@IDEConfigurations)
            else DesignTokens.error(this@IDEConfigurations)
        )
        statusText.text = (if (fullLog.isNotBlank()) fullLog else summary).trim()
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        btnAction.isEnabled = true
        btnAction.text = if (ok && onHealedAndContinue != null) "Continue" else "Done"
        btnAction.setOnClickListener {
          dialog.dismiss()
          if (ok) onHealedAndContinue?.invoke()
        }
        if (ok) {
          flashSuccess(summary)
        } else {
          flashError(summary)
        }
        refreshToolchainsTab(includeSizes = false)
        refreshMiscTab()
        if (ok && onHealedAndContinue != null) {
          dialog.dismiss()
          onHealedAndContinue.invoke()
        }
      }
    }
  }

  private fun showObsidianInfoDialog(title: String, body: String) {
    showObsidianDialog(
        title = title,
        body = body,
        positiveLabel = "OK",
    ) { dialog ->
      dialog.dismiss()
    }
  }

  private fun showObsidianDialog(
      title: String,
      body: String,
      titleColor: Int = DesignTokens.textPrimary(this),
      extraContent: View? = null,
      positiveLabel: String,
      positiveFillColor: Int = DesignTokens.accent(this),
      positiveTextColor: Int = DesignTokens.onAccent(this),
      positiveStrokeColor: Int? = null,
      negativeLabel: String? = null,
      onPositive: (AlertDialog) -> Unit,
  ) {
    val density = resources.displayMetrics.density
    fun dp(v: Int) = (v * density).toInt()

    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(20), dp(18), dp(20), dp(16))
      background = obsidianDialogBg()
    }

    root.addView(TextView(this).apply {
      text = title
      textSize = 15.5f
      typeface = DesignTokens.soraMedium(this@IDEConfigurations)
      setTextColor(titleColor)
    })

    val bodyScroll = ScrollView(this).apply {
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
          1f,
      ).apply {
        topMargin = dp(8)
      }
    }
    bodyScroll.addView(TextView(this).apply {
      text = body
      textSize = 12.5f
      typeface = DesignTokens.figtreeRegular(this@IDEConfigurations)
      setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
    })
    root.addView(bodyScroll)

    if (extraContent != null) {
      val contentLp = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply {
        topMargin = dp(12)
      }
      extraContent.layoutParams = contentLp
      root.addView(extraContent)
    }

    val footer = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply {
        topMargin = dp(16)
      }
    }

    val dialog = AlertDialog.Builder(this)
        .setView(root)
        .setCancelable(true)
        .create()

    if (negativeLabel != null) {
      val btnNeg = MaterialButton(this).apply {
        text = negativeLabel
        isAllCaps = false
        textSize = 13f
        typeface = DesignTokens.figtreeMedium(this@IDEConfigurations)
        setTextColor(DesignTokens.textSecondary(this@IDEConfigurations))
        backgroundTintList = ColorStateList.valueOf(DesignTokens.surfaceRaised(this@IDEConfigurations))
        strokeColor = ColorStateList.valueOf(DesignTokens.border(this@IDEConfigurations))
        strokeWidth = dp(1)
        cornerRadius = dp(10)
        insetTop = 0
        insetBottom = 0
        minHeight = dp(38)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(38),
        ).apply {
          marginEnd = dp(8)
        }
        setOnClickListener { dialog.dismiss() }
      }
      footer.addView(btnNeg)
    }

    val btnPos = MaterialButton(this).apply {
      text = positiveLabel
      isAllCaps = false
      textSize = 13f
      typeface = DesignTokens.figtreeSemibold(this@IDEConfigurations)
      setTextColor(positiveTextColor)
      backgroundTintList = ColorStateList.valueOf(positiveFillColor)
      if (positiveStrokeColor != null) {
        strokeColor = ColorStateList.valueOf(positiveStrokeColor)
        strokeWidth = dp(1)
      }
      cornerRadius = dp(10)
      insetTop = 0
      insetBottom = 0
      minHeight = dp(38)
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.WRAP_CONTENT,
          dp(38),
      )
      setOnClickListener { onPositive(dialog) }
    }
    footer.addView(btnPos)
    root.addView(footer)

    dialog.window?.apply {
      setBackgroundDrawableResource(android.R.color.transparent)
      addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      setDimAmount(0.55f)
    }
    dialog.show()
  }

  private fun obsidianDialogBg(): GradientDrawable {
    return DesignTokens.roundedSurface(
        this,
        fillColor = DesignTokens.surface(this),
        strokeColor = DesignTokens.border(this),
        cornerDp = DesignTokens.RADIUS_DIALOG_DP,
    )
  }

  private fun createHairlineDivider(): View {
    val density = resources.displayMetrics.density
    return View(this).apply {
      layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1f * density).toInt().coerceAtLeast(1))
      setBackgroundColor(DesignTokens.border(this@IDEConfigurations))
    }
  }

  private fun monitorNetworkConnection() {
    networkMonitorJob?.cancel()
    networkMonitorJob =
        lifecycleScope.launch {
          repeatOnLifecycle(Lifecycle.State.STARTED) {
            withContext(Dispatchers.IO) {
              var errorShown = false
              while (isActive) {
                val connected = isOnline(this@IDEConfigurations)
                if (!connected && !errorShown) {
                  withContext(Dispatchers.Main) { flashError(getString(R.string.no_internet)) }
                  errorShown = true
                } else if (connected && errorShown) {
                  errorShown = false
                }
                delay(1500)
              }
            }
          }
        }
  }
}
