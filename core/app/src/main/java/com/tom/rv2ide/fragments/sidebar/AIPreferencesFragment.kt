package com.tom.rv2ide.fragments.sidebar

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import android.widget.TextView
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.dialogs.ProviderProfileDialogs
import com.tom.rv2ide.artificial.dialogs.ProviderSwitchDialog
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.ProviderConnectionStatus
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.artificial.providers.ModelCapabilities
import com.tom.rv2ide.artificial.tools.WebSearchManager
import com.tom.rv2ide.managers.CodeCompletionManager
import com.google.android.material.tabs.TabLayout
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccount
import com.tom.rv2ide.artificial.auth.ProviderOAuthManager
import com.tom.rv2ide.artificial.auth.EmailMasker
import android.widget.Toast
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.mcp.McpTransportType
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.skills.SkillRecord
import com.tom.rv2ide.artificial.skills.SkillScope
import com.tom.rv2ide.artificial.skills.InstalledPlugin
import com.tom.rv2ide.artificial.skills.MarketplacePluginItem
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.card.MaterialCardView
import android.widget.LinearLayout
import android.view.Gravity
import android.widget.EditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AIPreferencesFragment(
    private var aiAgentParam: AIAgentManager? = null,
    private var agentsParam: Agents? = null,
    private var codeCompletionManagerParam: CodeCompletionManager? = null
) : Fragment() {

    constructor() : this(null, null, null)

    private val aiAgent: AIAgentManager by lazy {
        aiAgentParam ?: AIAgentManager(requireContext())
    }
    private val agents: Agents by lazy {
        agentsParam ?: Agents(requireContext())
    }
    private val codeCompletionManager: CodeCompletionManager?
        get() = codeCompletionManagerParam

    private lateinit var providerDropdown: AutoCompleteTextView
    private lateinit var modelDropdown: AutoCompleteTextView
    private lateinit var editProviderBtn: MaterialButton
    private lateinit var addProviderBtn: MaterialButton
    private lateinit var testProviderBtn: MaterialButton
    private lateinit var fetchModelsBtn: MaterialButton
    private lateinit var searchModelsBtn: MaterialButton
    private lateinit var modelDiscoveryStatusText: MaterialTextView
    private var modelFetchProgress: com.google.android.material.progressindicator.CircularProgressIndicator? = null
    private lateinit var webSearchStatusText: MaterialTextView
    private lateinit var configureWebSearchBtn: MaterialButton
    private lateinit var autoSwitchToggle: MaterialSwitch
    private lateinit var codeCompletionToggle: MaterialSwitch
    private lateinit var activityStyleSummaryText: TextView
    private lateinit var activityStyleSelectorBtn: MaterialButton
    private var backupModelSummaryText: TextView? = null
    private var backupModelSelectorBtn: MaterialButton? = null
    private var manageRulesBtn: MaterialButton? = null
    private var rulesSummaryText: TextView? = null
    private lateinit var currentProviderText: MaterialTextView
    private lateinit var currentModelText: MaterialTextView

    private lateinit var preferencesTabLayout: TabLayout
    private lateinit var containerApiProviders: LinearLayout
    private lateinit var containerAccountLogin: LinearLayout
    private lateinit var containerMcp: LinearLayout
    private lateinit var containerSkills: LinearLayout
    private lateinit var accountCardsContainer: LinearLayout
    private lateinit var mcpServersListContainer: LinearLayout
    private lateinit var skillsListContainer: LinearLayout
    private lateinit var btnAddMcpServer: MaterialButton
    private var btnEditMcpConfigJson: MaterialButton? = null
    private lateinit var btnAddSkill: MaterialButton

    private val providerSwitchDialog by lazy { ProviderSwitchDialog(requireContext()) }
    private val registryManager by lazy { ProviderRegistryManager.getInstance(requireContext()) }
    private val webSearchManager by lazy { WebSearchManager(requireContext()) }

    private var currentProfilesList: List<ProviderProfile> = emptyList()
    private var completionStateMonitorJob: Job? = null
    private var isCompletionEnabled = true
    private var selectedSkillScope: SkillScope? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_ai_preferences, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        initializeViews(view)
        setupProviderDropdown()
        setupProviderActionButtons()
        setupModelDropdown()
        setupModelActionButtons()
        setupWebSearchSection()
        setupToggles()
        updateCurrentStatus()
        startCompletionStateMonitoring()
    }

    override fun onResume() {
        super.onResume()
        setupProviderDropdown()
        updateModelDropdown()
        updateCurrentStatus()
        updateWebSearchStatusDisplay()
        syncCodeCompletionToggle()
        updateActivityStyleUi()
    }

    override fun onPause() {
        super.onPause()
        stopCompletionStateMonitoring()
    }

    private fun initializeViews(view: View) {
        providerDropdown = view.findViewById(R.id.providerDropdown)
        modelDropdown = view.findViewById(R.id.modelDropdown)
        editProviderBtn = view.findViewById(R.id.editProviderBtn)
        addProviderBtn = view.findViewById(R.id.addProviderBtn)
        testProviderBtn = view.findViewById(R.id.testProviderBtn)
        fetchModelsBtn = view.findViewById(R.id.fetchModelsBtn)
        searchModelsBtn = view.findViewById(R.id.searchModelsBtn)
        modelDiscoveryStatusText = view.findViewById(R.id.modelDiscoveryStatusText)
        modelFetchProgress = view.findViewById(R.id.modelFetchProgress)
        webSearchStatusText = view.findViewById(R.id.webSearchStatusText)

        preferencesTabLayout = view.findViewById(R.id.preferencesTabLayout)
        containerApiProviders = view.findViewById(R.id.containerApiProviders)
        containerAccountLogin = view.findViewById(R.id.containerAccountLogin)
        containerMcp = view.findViewById(R.id.containerMcp)
        containerSkills = view.findViewById(R.id.containerSkills)
        accountCardsContainer = view.findViewById(R.id.accountCardsContainer)
        mcpServersListContainer = view.findViewById(R.id.mcpServersListContainer)
        skillsListContainer = view.findViewById(R.id.skillsListContainer)
        btnAddMcpServer = view.findViewById(R.id.btnAddMcpServer)
        btnEditMcpConfigJson = view.findViewById(R.id.btnEditMcpConfigJson)
        btnAddSkill = view.findViewById(R.id.btnAddSkill)

        setupPreferencesTabs()
        setupMcpAndSkillsButtons()
        val initialTab = arguments?.getInt(ARG_INITIAL_TAB, 0) ?: 0
        if (initialTab in 1..3) {
            preferencesTabLayout.post {
                preferencesTabLayout.getTabAt(initialTab)?.select()
            }
        }
        configureWebSearchBtn = view.findViewById(R.id.configureWebSearchBtn)
        autoSwitchToggle = view.findViewById(R.id.autoSwitchToggle)
        codeCompletionToggle = view.findViewById(R.id.codeCompletionToggle)
        activityStyleSummaryText = view.findViewById(R.id.activityStyleSummaryText)
        activityStyleSelectorBtn = view.findViewById(R.id.activityStyleSelectorBtn)
        backupModelSummaryText = view.findViewById(R.id.backupModelSummaryText)
        backupModelSelectorBtn = view.findViewById(R.id.backupModelSelectorBtn)
        manageRulesBtn = view.findViewById(R.id.manageRulesBtn)
        rulesSummaryText = view.findViewById(R.id.rulesSummaryText)
        currentProviderText = view.findViewById(R.id.currentProviderText)
        currentModelText = view.findViewById(R.id.currentModelText)

        view.findViewById<MaterialButton>(R.id.btnBackToAgent)?.setOnClickListener {
            val artFrag = (parentFragment as? ArtificialFragment)
                ?: (parentFragmentManager.fragments.firstOrNull { it is ArtificialFragment } as? ArtificialFragment)
            if (artFrag != null) {
                artFrag.showMainContent()
            } else if (parentFragmentManager.backStackEntryCount > 0) {
                parentFragmentManager.popBackStack()
            } else {
                activity?.onBackPressedDispatcher?.onBackPressed()
            }
        }
    }

    private fun formatProviderLabel(profile: ProviderProfile): String {
        val state = registryManager.getConnectionState(profile)
        val badge = when (state) {
            ProviderConnectionStatus.VERIFIED -> "● Verified"
            ProviderConnectionStatus.CONFIGURED_UNTESTED -> "○ Untested"
            ProviderConnectionStatus.TEST_FAILED -> "✕ Failed"
            ProviderConnectionStatus.KEY_REQUIRED -> "○ Key Needed"
        }
        val cleanName = profile.displayName.replace(" (Native + Grounding)", " (Grounding)")
        return "$cleanName • $badge"
    }

    private fun setupProviderDropdown() {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val profiles = registryManager.getAllProfiles()
            val labels = profiles.map { formatProviderLabel(it) }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                currentProfilesList = profiles
                val adapter = ArrayAdapter(requireContext(), R.layout.item_themed_dropdown, labels)
                providerDropdown.setAdapter(adapter)
                providerDropdown.setDropDownBackgroundResource(R.drawable.bg_themed_popup_menu)
                updateProviderDropdownSelection()
            }

            // Background auto-test for untested configured profiles
            var anyVerified = false
            profiles.filter {
                registryManager.getConnectionState(it) == ProviderConnectionStatus.CONFIGURED_UNTESTED
            }.forEach { prof ->
                try {
                    val testRes = registryManager.testProfileConnection(prof)
                    if (testRes.success) anyVerified = true
                } catch (_: Exception) {}
            }
            if (anyVerified && isAdded) {
                withContext(Dispatchers.Main) {
                    val updatedLabels = currentProfilesList.map { formatProviderLabel(it) }
                    val newAdapter = ArrayAdapter(requireContext(), R.layout.item_themed_dropdown, updatedLabels)
                    providerDropdown.setAdapter(newAdapter)
                    updateProviderDropdownSelection()
                    updateCurrentStatus()
                }
            }
        }

        providerDropdown.setOnItemClickListener { _, _, position, _ ->
            if (position in currentProfilesList.indices) {
                val chosen = currentProfilesList[position]
                handleProviderChange(chosen.id, chosen.displayName)
            }
        }
    }

    private fun setupProviderActionButtons() {
// Accounts now accessed via Accounts Tab
        editProviderBtn.setOnClickListener {
            val currentId = agents.getProvider()
            val profile = registryManager.getProfile(currentId) ?: currentProfilesList.firstOrNull() ?: return@setOnClickListener
            ProviderProfileDialogs.showEditProfileDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                profile = profile,
                isNew = false,
                onProfileSaved = { updated ->
                    aiAgent.refreshRegisteredProfiles()
                    setupProviderDropdown()
                    handleProviderChange(updated.id, updated.displayName)
                },
                onProfileDeleted = {
                    aiAgent.refreshRegisteredProfiles()
                    val fallback = registryManager.getAllProfiles().firstOrNull()
                    if (fallback != null) {
                        handleProviderChange(fallback.id, fallback.displayName)
                    }
                    setupProviderDropdown()
                }
            )
        }

        addProviderBtn.setOnClickListener {
            ProviderProfileDialogs.showAddFromTemplateDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope
            ) { created ->
                aiAgent.refreshRegisteredProfiles()
                setupProviderDropdown()
                handleProviderChange(created.id, created.displayName)
            }
        }

        testProviderBtn.setOnClickListener {
            val currentId = agents.getProvider()
            val profile = registryManager.getProfile(currentId) ?: return@setOnClickListener
            testProviderBtn.isEnabled = false
            modelDiscoveryStatusText.text = "Testing connection to ${profile.displayName}..."
            viewLifecycleOwner.lifecycleScope.launch {
                val res = registryManager.testProviderConnection(currentId)
                testProviderBtn.isEnabled = true
                if (res.success) {
                    updateModelDropdown()
                }
                setupProviderDropdown()
                updateCurrentStatus()
                modelDiscoveryStatusText.text = if (res.success) {
                    "✅ ${res.message}"
                } else {
                    "❌ ${res.message}"
                }
                showSnackbar(if (res.success) "Connection OK (${res.latencyMs}ms)" else "Connection test failed")
            }
        }
    }

    private fun setupModelActionButtons() {
        fetchModelsBtn.setOnClickListener {
            val currentId = agents.getProvider()
            val profile = registryManager.getProfile(currentId) ?: return@setOnClickListener
            fetchModelsBtn.isEnabled = false
            modelFetchProgress?.visibility = View.VISIBLE
            modelDiscoveryStatusText.setTextColor(
                androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_status_success)
            )
            modelDiscoveryStatusText.text = "Fetching models from ${profile.displayName}..."
            viewLifecycleOwner.lifecycleScope.launch {
                val result = registryManager.fetchAndCacheModels(currentId)
                if (!isAdded) return@launch
                fetchModelsBtn.isEnabled = true
                modelFetchProgress?.visibility = View.GONE
                if (result.models.isNotEmpty()) {
                    updateModelDropdown()
                    updateCurrentStatus()
                    modelDiscoveryStatusText.setTextColor(
                        androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_status_success)
                    )
                    modelDiscoveryStatusText.text = "✅ Discovered ${result.models.size} live models from ${profile.displayName}"
                    showSnackbar("Fetched ${result.models.size} models")
                } else {
                    val err = result.errorMessage ?: "No models returned by endpoint"
                    modelDiscoveryStatusText.setTextColor(
                        androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_status_warning)
                    )
                    modelDiscoveryStatusText.text = "⚠️ $err"
                    showSnackbar("Model fetch failed — you can still enter a manual Model ID")
                }
            }
        }

        searchModelsBtn.setOnClickListener {
            val currentId = agents.getProvider()
            ProviderProfileDialogs.showSearchableModelPickerDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                providerId = currentId
            ) { selectedModelId ->
                handleModelChange(selectedModelId)
                updateModelDropdown()
            }
        }
    }

    private fun setupWebSearchSection() {
        updateWebSearchStatusDisplay()
        configureWebSearchBtn.setOnClickListener {
            ProviderProfileDialogs.showWebSearchConfigDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope
            ) {
                updateWebSearchStatusDisplay()
                showSnackbar("Web search settings updated")
            }
        }
    }

    private fun updateWebSearchStatusDisplay() {
        val currentId = agents.getProvider()
        val profile = registryManager.getProfile(currentId)
        val geminiGrounding = profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableGeminiNativeGrounding
        val cfg = webSearchManager.getConfig()
        val status = webSearchManager.getSearchStatus(cfg, geminiGrounding)
        val extraInfo = if (cfg.enabled) {
            if (geminiGrounding) " • Gemini Native Grounding" else " • ${cfg.providerType.displayName} (max ${cfg.resultLimit})"
        } else {
            ""
        }
        webSearchStatusText.text = "${status.label}$extraInfo"
    }

    private fun updateProviderDropdownSelection() {
        val providerDropdownLayout = view?.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.providerDropdownLayout)
        val modelDropdownLayout = view?.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.modelDropdownLayout)
        val currentProviderId = agents.getProvider()
        val currentModelId = agents.getAgent()
        providerDropdownLayout?.apply {
            setStartIconTintList(null)
            startIconDrawable = com.tom.rv2ide.artificial.chat.ProviderIconHelper.getCachedDrawable(requireContext(), currentProviderId, null)
            setStartIconTintList(null)
        }
        modelDropdownLayout?.apply {
            setStartIconTintList(null)
            startIconDrawable = com.tom.rv2ide.artificial.chat.ProviderIconHelper.getCachedDrawable(requireContext(), currentProviderId, currentModelId)
            setStartIconTintList(null)
        }
        val index = currentProfilesList.indexOfFirst { it.id == currentProviderId }
        if (index >= 0) {
            val p = currentProfilesList[index]
            providerDropdown.setText(formatProviderLabel(p), false)
        } else {
            val profile = registryManager.getProfile(currentProviderId)
            providerDropdown.setText(profile?.let { formatProviderLabel(it) } ?: currentProviderId, false)
        }
    }

    private fun updateCurrentStatus() {
        val currentProvider = agents.getProvider()
        val currentModel = agents.getAgent()
        val profile = registryManager.getProfile(currentProvider)
        val providerDisplayName = profile?.displayName ?: currentProvider
        val cachedCount = registryManager.getCachedModels(currentProvider).size

        currentProviderText.text = providerDisplayName
        currentModelText.text = currentModel

        val connState = if (profile != null) registryManager.getConnectionState(profile) else ProviderConnectionStatus.CONFIGURED_UNTESTED
        val connBadge = when (connState) {
            ProviderConnectionStatus.VERIFIED -> "✅ Verified (${profile?.lastConnectionTestLatencyMs}ms)"
            ProviderConnectionStatus.CONFIGURED_UNTESTED -> "⚠ Configured (Untested)"
            ProviderConnectionStatus.TEST_FAILED -> "❌ Connection Failed"
            ProviderConnectionStatus.KEY_REQUIRED -> "🔑 API Key Required"
        }

        val effectiveCaps = if (profile != null) registryManager.getEffectiveModelCapabilities(currentProvider, currentModel) else ModelCapabilities()
        val toolsLabel = when (effectiveCaps.supportsToolCalling) {
            TriStateCapability.SUPPORTED -> "Tools: ✓"
            TriStateCapability.UNSUPPORTED -> "Tools: ✗"
            TriStateCapability.UNKNOWN -> "Tools: ?"
        }
        val streamLabel = if (profile?.streamingEnabled == true) "Stream: ✓" else "Stream: ✗"
        val groundingLabel = if (profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableGeminiNativeGrounding) "Grounding: ✓" else "Grounding: Off"

        modelDiscoveryStatusText.setTextColor(
            androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_text_secondary)
        )
        modelDiscoveryStatusText.text = buildString {
            append("$connBadge • $toolsLabel • $streamLabel • $groundingLabel")
            if (cachedCount > 0) {
                append(" • $cachedCount models cached")
            } else {
                append(" • Preset list")
            }
        }
    }

    private fun setupModelDropdown() {
        updateModelDropdown()

        modelDropdown.setOnItemClickListener { _, _, position, _ ->
            val currentProvider = agents.getProvider()
            val models = agents.getModelsForProvider(currentProvider)

            if (position < models.size) {
                val selectedModel = models[position]
                registryManager.setManualModelOverride(currentProvider, "")
                handleModelChange(selectedModel)
            }
        }
    }

    private fun updateModelDropdown() {
        val currentProvider = agents.getProvider()
        val models = agents.getModelsForProvider(currentProvider)

        val adapter = ArrayAdapter(requireContext(), R.layout.item_themed_dropdown, models.toList())
        modelDropdown.setAdapter(adapter)
        modelDropdown.setDropDownBackgroundResource(R.drawable.bg_themed_popup_menu)

        val currentModel = agents.getAgent()
        if (currentModel.isNotBlank()) {
            modelDropdown.setText(currentModel, false)
        } else if (models.isNotEmpty()) {
            modelDropdown.setText(models[0], false)
        }
    }

    private fun setupToggles() {
        autoSwitchToggle.isChecked = providerSwitchDialog.isAutoSwitchEnabled()
        autoSwitchToggle.setOnCheckedChangeListener { _, isChecked ->
            providerSwitchDialog.setAutoSwitch(isChecked)
            showSnackbar(if (isChecked) "Auto-switch enabled" else "Auto-switch disabled")
        }

        val savedState = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
            .getBoolean("code_completion_enabled", true)
        isCompletionEnabled = savedState
        codeCompletionToggle.isChecked = savedState

        codeCompletionToggle.setOnCheckedChangeListener { _, isChecked ->
            isCompletionEnabled = isChecked
            requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("code_completion_enabled", isChecked)
                .apply()

            lifecycleScope.launch {
                applyCompletionStateChange(isChecked)
            }

            showSnackbar(if (isChecked) "✅ Code completion enabled" else "❌ Code completion disabled")
        }

        updateActivityStyleUi()
        activityStyleSelectorBtn.setOnClickListener {
            showActivityStylePickerDialog()
        }

        updateBackupModelUi()
        backupModelSelectorBtn?.setOnClickListener {
            showBackupModelPickerDialog()
        }

        updateRulesSummaryUi()
        manageRulesBtn?.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            val projectDir = com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
            com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx).showObsidianRulesManagerDialog(
                context = ctx,
                projectDir = projectDir,
                onOpenFileInIde = { file ->
                    try {
                        val act = activity as? com.tom.rv2ide.activities.editor.EditorHandlerActivity
                        act?.openFile(file)
                    } catch (_: Throwable) {}
                },
                onRulesUpdated = { updateRulesSummaryUi() }
            )
        }
    }

    private fun updateRulesSummaryUi() {
        val ctx = context ?: return
        val projectDir = com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        val bundle = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx).buildCompositeRulesPrompt(projectDir)
        rulesSummaryText?.text = if (bundle.activeSources.isNotEmpty()) {
            "Active: ${bundle.activeSources.joinToString(" · ")}"
        } else {
            "Manage .acsrules, global & scoped rules"
        }
    }

    private fun updateBackupModelUi() {
        val ctx = context ?: return
        val backup = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getBackupModel(ctx)
        if (backup == null) {
            backupModelSummaryText?.text = "Disabled (None)"
            backupModelSelectorBtn?.text = "Select"
        } else {
            val provName = registryManager.getProfile(backup.first)?.displayName ?: backup.first
            backupModelSummaryText?.text = "$provName · ${backup.second}"
            backupModelSelectorBtn?.text = "Change"
        }
    }

    private fun showBackupModelPickerDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val currentBackup = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getBackupModel(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Backup Model (Failover)",
            "Offered on HTTP 429, quota exhaustion, or provider outage"
        ) { dialog?.dismiss() })

        val scroll = androidx.core.widget.NestedScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
            val maxH = (320 * d).toInt()
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.height > maxH) {
                    v.layoutParams = v.layoutParams.apply { height = maxH }
                }
            }
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // Option 0: Disabled (None)
        val disableActive = currentBackup == null
        val disableRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                ctx,
                if (disableActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                if (disableActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                8
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
            isClickable = true
            isFocusable = true
        }
        disableRow.addView(TextView(ctx).apply {
            text = "Disabled (None)"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (disableActive) {
            disableRow.addView(TextView(ctx).apply {
                text = "✓"
                textSize = 14f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
            })
        }
        disableRow.setOnClickListener {
            dialog?.dismiss()
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setBackupModel(ctx, null, null)
            updateBackupModelUi()
            showSnackbar("Backup failover disabled")
        }
        col.addView(disableRow)

        val profiles = registryManager.getAllProfiles().filter { it.enabled }
        for (p in profiles) {
            val isSelectedProv = currentBackup?.first?.equals(p.id, ignoreCase = true) == true
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    if (isSelectedProv) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    if (isSelectedProv) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(7)
                }
                isClickable = true
                isFocusable = true
            }
            val icon = android.widget.ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
            }
            com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(icon, p.id, null)
            row.addView(icon)

            val tCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            tCol.addView(TextView(ctx).apply {
                text = p.displayName
                textSize = 13.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            })
            tCol.addView(TextView(ctx).apply {
                text = if (isSelectedProv) "Current: ${currentBackup?.second}" else "Tap to choose backup model"
                textSize = 11.5f
                setTextColor(
                    if (isSelectedProv) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                )
            })
            row.addView(tCol)
            row.setOnClickListener {
                dialog?.dismiss()
                ProviderProfileDialogs.showSearchableModelPickerDialog(
                    context = ctx,
                    scope = viewLifecycleOwner.lifecycleScope,
                    providerId = p.id
                ) { chosenModel ->
                    com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setBackupModel(ctx, p.id, chosenModel)
                    updateBackupModelUi()
                    showSnackbar("Backup model: ${p.displayName} · $chosenModel")
                }
            }
            col.addView(row)
        }

        scroll.addView(col)
        shell.addView(scroll)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
    }

    private fun updateActivityStyleUi() {
        val ctx = context ?: return
        val isInline = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)
        activityStyleSelectorBtn.text = if (isInline) "Inline Stream" else "Compact Bar"
        activityStyleSummaryText.text = if (isInline) {
            "Inline Stream (Collapsible thinking & step guide)"
        } else {
            "Compact Bar (Single-line collapsed summary)"
        }
    }

    private fun showActivityStylePickerDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val isInline = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Activity Display Style",
            "Choose how thinking & tool steps appear in chat"
        ) { dialog?.dismiss() })

        val options = listOf(
            Triple(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_INLINE, "Inline Stream (Default)", "Collapsible thinking & step guide inline"),
            Triple(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_COMPACT, "Compact Bar", "Single-line collapsed progress summary")
        )
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            }
        }
        for ((styleKey, title, desc) in options) {
            val active = (styleKey == com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_INLINE) == isInline
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    if (active) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    if (active) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(8)
                }
                isClickable = true
                isFocusable = true
            }
            val tCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            tCol.addView(TextView(ctx).apply {
                text = title
                textSize = 13.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            })
            tCol.addView(TextView(ctx).apply {
                text = desc
                textSize = 11.5f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            })
            row.addView(tCol)
            if (active) {
                row.addView(TextView(ctx).apply {
                    text = "✓"
                    textSize = 14f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                })
            }
            row.setOnClickListener {
                dialog?.dismiss()
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setActivityDisplayStyle(ctx, styleKey)
                updateActivityStyleUi()
                com.tom.rv2ide.fragments.ChatFragment.activeInstance?.refreshActivityDisplayStyle()
                showSnackbar("Activity Style: $title")
            }
            col.addView(row)
        }
        shell.addView(col)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
    }

    private fun startCompletionStateMonitoring() {
        stopCompletionStateMonitoring()

        completionStateMonitorJob = lifecycleScope.launch {
            while (true) {
                delay(1000)
                val savedState = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
                    .getBoolean("code_completion_enabled", true)

                if (savedState != isCompletionEnabled) {
                    isCompletionEnabled = savedState
                    if (codeCompletionToggle.isChecked != savedState) {
                        codeCompletionToggle.isChecked = savedState
                    }
                    applyCompletionStateChange(savedState)
                }
            }
        }
    }

    private fun stopCompletionStateMonitoring() {
        completionStateMonitorJob?.cancel()
        completionStateMonitorJob = null
    }

    private suspend fun applyCompletionStateChange(enabled: Boolean) {
        if (enabled) {
            codeCompletionManager?.reattachToCurrentEditor()
        } else {
            codeCompletionManager?.cleanup()
        }
    }

    private fun syncCodeCompletionToggle() {
        val savedState = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
            .getBoolean("code_completion_enabled", true)
        isCompletionEnabled = savedState
        codeCompletionToggle.isChecked = savedState
    }

    private fun handleProviderChange(providerId: String, providerName: String) {
        agents.setProvider(providerId)
        val modelForProv = agents.getAgentForProvider(providerId)
        if (modelForProv.isNotBlank()) {
            agents.setAgent(modelForProv)
        }

        updateProviderDropdownSelection()
        updateModelDropdown()
        updateWebSearchStatusDisplay()

        if (aiAgent.setProvider(providerId)) {
            aiAgent.reinitializeWithSelectedModel()
            updateCurrentStatus()
            registryManager.notifyProviderOrModelChanged()

            lifecycleScope.launch {
                if (isCompletionEnabled) {
                    delay(500)
                    codeCompletionManager?.reattachToCurrentEditor()
                }
            }

            showSnackbar("Switched to $providerName")
        } else {
            updateCurrentStatus()
            registryManager.notifyProviderOrModelChanged()
            showSnackbar("⚠️ Configure API key for $providerName (tap 'Configure / Key')")
        }
    }

    private fun handleModelChange(modelName: String) {
        agents.setAgent(modelName)
        aiAgent.reinitializeWithSelectedModel()
        updateCurrentStatus()
        registryManager.notifyProviderOrModelChanged()

        lifecycleScope.launch {
            if (isCompletionEnabled) {
                delay(500)
                codeCompletionManager?.reattachToCurrentEditor()
            }
        }

        showSnackbar("Model switched to: $modelName")
    }

    private fun showSnackbar(message: String) {
        view?.let {
            Snackbar.make(it, message, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun resolveThemeColor(ctx: Context, attr: Int, defaultColor: Int): Int {
        val typedValue = android.util.TypedValue()
        return if (ctx.theme.resolveAttribute(attr, typedValue, true)) {
            typedValue.data
        } else {
            defaultColor
        }
    }

    private fun setupPreferencesTabs() {
        preferencesTabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                when (tab?.position) {
                    0 -> {
                        containerApiProviders.visibility = View.VISIBLE
                        containerAccountLogin.visibility = View.GONE
                        containerMcp.visibility = View.GONE
                        containerSkills.visibility = View.GONE
                    }
                    1 -> {
                        containerApiProviders.visibility = View.GONE
                        containerAccountLogin.visibility = View.VISIBLE
                        containerMcp.visibility = View.GONE
                        containerSkills.visibility = View.GONE
                        renderAccountCards()
                    }
                    2 -> {
                        containerApiProviders.visibility = View.GONE
                        containerAccountLogin.visibility = View.GONE
                        containerMcp.visibility = View.VISIBLE
                        containerSkills.visibility = View.GONE
                        renderMcpServers()
                    }
                    3 -> {
                        containerApiProviders.visibility = View.GONE
                        containerAccountLogin.visibility = View.GONE
                        containerMcp.visibility = View.GONE
                        containerSkills.visibility = View.VISIBLE
                        renderSkills()
                    }
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun setupMcpAndSkillsButtons() {
        btnAddMcpServer.setOnClickListener {
            showAddMcpServerDialog()
        }
        btnEditMcpConfigJson?.setOnClickListener {
            showEditMcpConfigJsonDialog()
        }
        btnAddSkill.setOnClickListener {
            showAddSkillDialog()
        }
    }

    private fun renderAccountCards() {
        val ctx = context ?: return
        accountCardsContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val registry = OAuthAccountRegistry.getInstance(ctx)

        val isHidden = EmailMasker.isEmailHidden(ctx)
        val privacyRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (12 * density).toInt()
            }
        }

        val hubTitle = TextView(ctx).apply {
            text = "Connected Accounts Hub"
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        privacyRow.addView(hubTitle)

        val privacyBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = if (isHidden) "🔒 Show Email" else "👁️ Hide Email"
            textSize = 11.5f
            cornerRadius = (8 * density).toInt()
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (32 * density).toInt())
            strokeColor = android.content.res.ColorStateList.valueOf(
                if (isHidden) android.graphics.Color.parseColor("#10B981")
                else resolveThemeColor(ctx, com.google.android.material.R.attr.colorOutline, android.graphics.Color.GRAY)
            )
            setTextColor(
                if (isHidden) android.graphics.Color.parseColor("#10B981")
                else resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE)
            )
            setOnClickListener {
                EmailMasker.setEmailHidden(ctx, !isHidden)
                renderAccountCards()
                Toast.makeText(ctx, if (!isHidden) "Emails masked with •••" else "Emails unmasked", Toast.LENGTH_SHORT).show()
            }
        }
        privacyRow.addView(privacyBtn)
        accountCardsContainer.addView(privacyRow)

        data class ProviderMeta(val id: String, val name: String, val icon: String, val subtitle: String)
        val providers = listOf(
            ProviderMeta("antigravity", "Google Antigravity", "⚡", "Antigravity Session • Zero Quota Drain"),
            ProviderMeta("openai", "ChatGPT", "🤖", "Codex Stream • Multiple Accounts"),
            ProviderMeta("claude", "Claude", "🧠", "Anthropic Messages • PKCE"),
            ProviderMeta("grok", "Grok", "⚡", "xAI Responses • Device Flow"),
            ProviderMeta("kimi", "Kimi Code", "🌙", "Kimi AI • Coding API")
        )

        for (p in providers) {
            val accounts = registry.getAccounts(p.id)

            val card = MaterialCardView(ctx).apply {
                radius = 8 * density
                strokeWidth = (1 * density).toInt()
                strokeColor = android.graphics.Color.parseColor("#282E3A")
                setCardBackgroundColor(android.graphics.Color.parseColor("#16191F"))
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * density).toInt()
                }
            }

            val cardContent = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * density).toInt(), (14 * density).toInt(), (14 * density).toInt(), (14 * density).toInt())
            }

            // Header row
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }

        val providerLogoView = android.widget.ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams((22 * density).toInt(), (22 * density).toInt()).apply {
                marginEnd = (10 * density).toInt()
            }
            com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, p.id, null)
        }
        headerRow.addView(providerLogoView)

            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val titleTv = TextView(ctx).apply {
                text = p.name
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
            }
            val subTv = TextView(ctx).apply {
                text = p.subtitle
                textSize = 11.5f
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
            }
            titleCol.addView(titleTv)
            titleCol.addView(subTv)
            headerRow.addView(titleCol)

            val addBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "+ Add"
                textSize = 11.5f
                cornerRadius = (8 * density).toInt()
                insetTop = 0
                insetBottom = 0
                setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                setOnClickListener {
                    ProviderOAuthManager.showAccountLoginDialog(ctx, lifecycleScope, p.id) { connected ->
                        aiAgent.refreshRegisteredProfiles()
                        renderAccountCards()
                        showSnackbar("Account connected: $connected")
                    }
                }
            }
            headerRow.addView(addBtn)
            cardContent.addView(headerRow)

            // Accounts list inside card
            if (accounts.isEmpty()) {
                val emptyTv = TextView(ctx).apply {
                    text = "No accounts connected yet. Tap '+ Add' to sign in."
                    textSize = 12f
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                    setPadding(0, (10 * density).toInt(), 0, (4 * density).toInt())
                }
                cardContent.addView(emptyTv)
            } else {
                for (acc in accounts) {
                    val accCard = MaterialCardView(ctx).apply {
                        radius = 8 * density
                        strokeWidth = (1 * density).toInt()
                        strokeColor = if (acc.isActive) {
                            android.graphics.Color.parseColor("#1F4A2E")
                        } else {
                            android.graphics.Color.parseColor("#282E3A")
                        }
                        setCardBackgroundColor(android.graphics.Color.parseColor("#0D0F12"))
                        cardElevation = 0f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = (6 * density).toInt()
                            bottomMargin = (6 * density).toInt()
                        }
                    }

                    val innerContent = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                    }

                    // Top Row: Email (takes 100% space), Plan Pill, and Remove '✕'
                    val topRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    }

                    val accEmailTv = TextView(ctx).apply {
                        val rawEmail = acc.email.ifBlank { "Account ID: ${acc.id.take(8)}" }
                        text = EmailMasker.formatEmailForDisplay(ctx, rawEmail)
                        textSize = 13.5f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    topRow.addView(accEmailTv)

                    if (acc.plan.isNotBlank()) {
                        val planPill = TextView(ctx).apply {
                            text = acc.plan.uppercase()
                            textSize = 10f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setTextColor(android.graphics.Color.parseColor("#10B981"))
                            setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
                            setBackgroundResource(R.drawable.bg_code_tag)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                marginStart = (6 * density).toInt()
                            }
                        }
                        topRow.addView(planPill)
                    }
                    innerContent.addView(topRow)

                    // Bottom Row: Status Indicator on Left, Action Pills on Right
                    val bottomRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = (6 * density).toInt()
                        }
                    }

                    val statusTv = TextView(ctx).apply {
                        text = when {
                            acc.isQuotaExhausted -> "⚠️ Quota Exhausted"
                            acc.isActive -> "● Active Session"
                            else -> "○ Standby Account"
                        }
                        textSize = 11.5f
                        setTextColor(if (acc.isQuotaExhausted) android.graphics.Color.parseColor("#EF4444") else if (acc.isActive) android.graphics.Color.parseColor("#10B981") else android.graphics.Color.GRAY)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    if (acc.isQuotaExhausted && (p.id == "antigravity" || p.id == "agy")) {
                        statusTv.isClickable = true
                        statusTv.setOnClickListener {
                            statusTv.text = "Checking..."
                            viewLifecycleOwner.lifecycleScope.launch {
                                val coordinator = com.tom.rv2ide.artificial.quota.AntigravityQuotaCoordinator.instance
                                val projId = com.tom.rv2ide.artificial.auth.AntigravityManager.getOrResolveProjectIdSync(acc.accessToken)
                                val ok = coordinator.refresh(
                                    token = acc.accessToken,
                                    projectId = projId,
                                    force = true,
                                    accountKey = acc.id
                                )
                                val snap = coordinator.getUiModelSnapshot()
                                if (ok && (snap.gemini5h.progress > 0 || snap.geminiWeekly.progress > 0)) {
                                    registry.unmarkQuotaExhausted(acc.id)
                                    renderAccountCards()
                                    showSnackbar("Quota restored: ${snap.gemini5h.valueText}")
                                } else {
                                    val errHint = snap.diagnosticHint?.takeIf { it.isNotBlank() }
                                        ?: snap.gemini5h.freshnessText.takeIf { !ok && it.isNotBlank() }
                                        ?: "No active quota"
                                    statusTv.text = "⚠️ Quota Exhausted"
                                    showSnackbar("Quota check: $errHint")
                                }
                            }
                        }
                    }
                    bottomRow.addView(statusTv)

                    val btnRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }

                    val modelsBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = "Models"
                        textSize = 11f
                        cornerRadius = (8 * density).toInt()
                        insetTop = 0
                        insetBottom = 0
                        minWidth = 0
                        minimumWidth = 0
                        setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (30 * density).toInt())
                        setOnClickListener {
                            ProviderProfileDialogs.showSearchableModelPickerDialog(
                                context = ctx,
                                scope = viewLifecycleOwner.lifecycleScope,
                                providerId = p.id
                            ) { selectedModel ->
                                agents.setProvider(p.id)
                                agents.setAgent(selectedModel)
                                aiAgent.setProvider(p.id)
                                aiAgent.reinitializeWithSelectedModel()
                                showSnackbar("Selected model: $selectedModel on ${p.name}")
                            }
                        }
                    }
                    btnRow.addView(modelsBtn)

                    if (!acc.isActive) {
                        val makeActiveBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                            text = "Set Active"
                            textSize = 11f
                            cornerRadius = (8 * density).toInt()
                            insetTop = 0
                            insetBottom = 0
                            minWidth = 0
                            minimumWidth = 0
                            setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (30 * density).toInt()).apply {
                                marginStart = (6 * density).toInt()
                            }
                            setOnClickListener {
                                registry.setActiveAccount(p.id, acc.id)
                                agents.setProvider(p.id)
                                aiAgent.setProvider(p.id)
                                aiAgent.reinitializeWithSelectedModel()
                                renderAccountCards()
                                val displayEmail = EmailMasker.formatEmailForDisplay(ctx, acc.email.ifBlank { acc.id.take(8) })
                                showSnackbar("Active account set to $displayEmail")
                            }
                        }
                        btnRow.addView(makeActiveBtn)
                    }

                    val removeBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                        text = "✕"
                        textSize = 11f
                        cornerRadius = (8 * density).toInt()
                        insetTop = 0
                        insetBottom = 0
                        minWidth = 0
                        minimumWidth = 0
                        setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
                        strokeColor = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#44EF4444"))
                        setTextColor(android.graphics.Color.parseColor("#EF4444"))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (30 * density).toInt()).apply {
                            marginStart = (6 * density).toInt()
                        }
                        setOnClickListener {
                            val displayEmail = EmailMasker.formatEmailForDisplay(ctx, acc.email.ifBlank { acc.id.take(8) })
                            var logoutDlg: androidx.appcompat.app.AlertDialog? = null
                            val lShell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
                            lShell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                                ctx,
                                "Remove Account?",
                                "Sign out $displayEmail from ${p.name}"
                            ) { logoutDlg?.dismiss() })
                            val lBtns = LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.END
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                    topMargin = (14 * density).toInt()
                                }
                            }
                            val lCancel = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") { logoutDlg?.dismiss() }
                            lCancel.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (38 * density).toInt()).apply {
                                marginEnd = (8 * density).toInt()
                            }
                            val lOut = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Log Out", danger = true) {
                                logoutDlg?.dismiss()
                                registry.removeAccount(acc.id)
                                renderAccountCards()
                                showSnackbar("Removed account from ${p.name}")
                            }
                            lBtns.addView(lCancel)
                            lBtns.addView(lOut)
                            lShell.addView(lBtns)
                            logoutDlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, lShell, 0.88f)
                        }
                    }
                    btnRow.addView(removeBtn)

                    bottomRow.addView(btnRow)
                    innerContent.addView(bottomRow)
                    accCard.addView(innerContent)
                    cardContent.addView(accCard)
                }

                val bottomActionRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }

                val selectModelsBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                    text = "Select ${p.name} Models"
                    textSize = 11.5f
                    setOnClickListener {
                        ProviderProfileDialogs.showSearchableModelPickerDialog(
                            context = ctx,
                            scope = viewLifecycleOwner.lifecycleScope,
                            providerId = p.id
                        ) { selectedModel ->
                            agents.setProvider(p.id)
                            agents.setAgent(selectedModel)
                            aiAgent.setProvider(p.id)
                            aiAgent.reinitializeWithSelectedModel()
                            showSnackbar("Selected model: $selectedModel on ${p.name}")
                        }
                    }
                }
                bottomActionRow.addView(selectModelsBtn)
                cardContent.addView(bottomActionRow)
            }

            card.addView(cardContent)
            accountCardsContainer.addView(card)
        }
    }

    private fun resolveActiveProjectRoot(): java.io.File? {
        return try {
            com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory }
        } catch (_: Throwable) {
            null
        }
    }

    private fun renderMcpServers() {
        val ctx = context ?: return
        mcpServersListContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val projectRoot = resolveActiveProjectRoot()
        val mcpManager = McpClientManager.getInstance(ctx)
        mcpManager.setActiveProjectRoot(projectRoot)
        val servers = mcpManager.getServers(projectRoot)

        val cfgPathTv = TextView(ctx).apply {
            text = "Config: ${mcpManager.getMcpConfigFile().absolutePath}"
            textSize = 10.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        mcpServersListContainer.addView(cfgPathTv)

        val sec1Header = TextView(ctx).apply {
            text = "⚡ Configured MCP Servers (${servers.size})"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            setPadding(0, (2 * density).toInt(), 0, (8 * density).toInt())
        }
        mcpServersListContainer.addView(sec1Header)

        if (servers.isEmpty()) {
            val emptyTv = TextView(ctx).apply {
                text = "No MCP servers configured yet. Tap '+ Add Server', edit mcp_config.json, or install from presets below."
                textSize = 12f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            mcpServersListContainer.addView(emptyTv)
        } else {
            for (srv in servers) {
                val state = mcpManager.getServerState(srv.id)
                val tools = mcpManager.getToolsForServer(srv.id)

                val card = MaterialCardView(ctx).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = android.graphics.Color.parseColor("#282E3A")
                    setCardBackgroundColor(android.graphics.Color.parseColor("#16191F"))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                }

                val outerCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }

                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleLine = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val statusDot = View(ctx).apply {
                    val dotColor = when (state.status) {
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_WARNING
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.DISABLED,
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.DISCONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                    }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 6 * density
                        setColor(dotColor)
                    }
                    layoutParams = LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                        marginEnd = (6 * density).toInt()
                    }
                }
                titleLine.addView(statusDot)

                val titleTv = TextView(ctx).apply {
                    text = srv.name + if (srv.isProjectScoped) " (Project)" else ""
                    textSize = 13.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                titleLine.addView(titleTv)
                infoCol.addView(titleLine)

                val detail = if (srv.transportType == McpTransportType.STDIO) {
                    "STDIO: ${srv.command} ${srv.args.joinToString(" ")}".trim()
                } else {
                    "HTTP/SSE: ${srv.endpointUrl}"
                }
                val subTv = TextView(ctx).apply {
                    text = detail
                    textSize = 11f
                    typeface = android.graphics.Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                }
                infoCol.addView(subTv)

                val statusTextStr = when (state.status) {
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> "Connected · ${state.toolCount} tool${if (state.toolCount == 1) "" else "s"}"
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> "Connecting..."
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> "Error: ${state.lastError ?: "Connection failed"}"
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.DISABLED -> "Disabled"
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.DISCONNECTED -> "Disconnected · tap Test to connect"
                }
                val statusColor = when (state.status) {
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_WARNING
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                }
                val statusTv = TextView(ctx).apply {
                    text = statusTextStr
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(statusColor)
                }
                infoCol.addView(statusTv)
                topRow.addView(infoCol)

                val toggle = com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = srv.enabled
                    isEnabled = !srv.isProjectScoped
                    setOnCheckedChangeListener { _, isChecked ->
                        mcpManager.saveServer(srv.copy(enabled = isChecked))
                        renderMcpServers()
                        showSnackbar("MCP server ${srv.name} ${if (isChecked) "enabled" else "disabled"}")
                    }
                }
                topRow.addView(toggle)
                outerCol.addView(topRow)

                // Action Row: Test/Connect, Tools drawer, Edit, Delete
                val actionsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }

                val testBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                    ctx,
                    if (state.status == com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED) "Reconnect" else "Test / Connect",
                    indigo = true,
                    heightDp = 30
                ) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        showSnackbar("Connecting to ${srv.name}...")
                        val res = mcpManager.testAndConnectServer(srv.id, projectRoot)
                        if (!isAdded) return@launch
                        renderMcpServers()
                        if (res.success) {
                            showSnackbar("✅ ${srv.name}: ${res.tools.size} tool(s) (${res.latencyMs}ms)")
                        } else {
                            showSnackbar("❌ ${srv.name}: ${res.errorMessage}")
                        }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (30 * density).toInt()
                    ).apply { marginEnd = (6 * density).toInt() }
                }
                actionsRow.addView(testBtn)

                val toolsBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                    ctx,
                    "Tools (${tools.size})",
                    heightDp = 30
                ) {
                    showMcpServerToolsDrawer(srv, tools, state)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (30 * density).toInt()
                    ).apply { marginEnd = (6 * density).toInt() }
                }
                actionsRow.addView(toolsBtn)

                if (!srv.isProjectScoped) {
                    val editBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                        ctx,
                        "Edit",
                        heightDp = 30
                    ) {
                        showManualMcpServerDialog(existing = srv)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (30 * density).toInt()
                        ).apply { marginEnd = (6 * density).toInt() }
                    }
                    actionsRow.addView(editBtn)

                    val delBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                        ctx,
                        "Delete",
                        danger = true,
                        heightDp = 30
                    ) {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Remove MCP Server")
                            .setMessage("Remove '${srv.name}' from mcp_config.json?")
                            .setPositiveButton("Remove") { _, _ ->
                                mcpManager.deleteServer(srv.id)
                                renderMcpServers()
                                showSnackbar("Removed server ${srv.name}")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    actionsRow.addView(delBtn)
                }

                outerCol.addView(actionsRow)
                card.addView(outerCol)
                mcpServersListContainer.addView(card)
            }
        }

        // Section 2: Recommended Curated MCP Servers (1-Click Install)
        val sec2Header = TextView(ctx).apply {
            text = "⭐ Recommended MCP Tool Servers (1-Click Install)"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, android.R.attr.colorPrimary, android.graphics.Color.WHITE))
            setPadding(0, (14 * density).toInt(), 0, (8 * density).toInt())
        }
        mcpServersListContainer.addView(sec2Header)

        data class RecommendedMcp(
            val id: String,
            val name: String,
            val description: String,
            val transportType: McpTransportType,
            val command: String,
            val endpointUrl: String,
            val icon: String
        )

        val recommended = listOf(
            RecommendedMcp(
                "rec-filesystem",
                "Filesystem MCP",
                "Fast local directory scanning, reading, and line-level diff code edits.",
                McpTransportType.STDIO,
                "mcp-server-filesystem",
                "",
                "📁"
            ),
            RecommendedMcp(
                "rec-android-tools",
                "Android Tools & ADB",
                "Execute ADB shell commands, capture logcat traces, inspect view hierarchy.",
                McpTransportType.STDIO,
                "android-tools-mcp",
                "",
                "🤖"
            ),
            RecommendedMcp(
                "rec-web-fetch",
                "Web Fetch & Search",
                "Crawl web pages, fetch documentation markdown, and perform deep research.",
                McpTransportType.SSE_HTTP,
                "",
                "http://127.0.0.1:3000/sse",
                "🌐"
            ),
            RecommendedMcp(
                "rec-sqlite",
                "SQLite & Room Database",
                "Direct database inspection, live SQL queries, and schema migration debug.",
                McpTransportType.STDIO,
                "sqlite-mcp",
                "",
                "🗄️"
            ),
            RecommendedMcp(
                "rec-memory",
                "Memory & Knowledge Base",
                "Persistent cross-session knowledge graph for architecture and project notes.",
                McpTransportType.STDIO,
                "memory-mcp",
                "",
                "🧠"
            )
        )

        for (rec in recommended) {
            val isInstalled = servers.any { it.name.equals(rec.name, ignoreCase = true) || it.id == rec.id }

            val card = MaterialCardView(ctx).apply {
                radius = 8 * density
                strokeWidth = (1 * density).toInt()
                strokeColor = android.graphics.Color.parseColor("#282E3A")
                setCardBackgroundColor(android.graphics.Color.parseColor("#16191F"))
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
            }

            val cardContent = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            }

            val iconTv = TextView(ctx).apply {
                text = rec.icon
                textSize = 20f
                setPadding(0, 0, (10 * density).toInt(), 0)
            }
            cardContent.addView(iconTv)

            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(ctx).apply {
                text = rec.name
                textSize = 13.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
            }

            val descTv = TextView(ctx).apply {
                text = rec.description
                textSize = 11f
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
            }

            infoCol.addView(titleTv)
            infoCol.addView(descTv)
            cardContent.addView(infoCol)

            if (isInstalled) {
                val installedBadge = TextView(ctx).apply {
                    text = "✓ Installed"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.parseColor("#10B981"))
                    setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                }
                cardContent.addView(installedBadge)
            } else {
                val installBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                    text = "📥 Install"
                    textSize = 11.5f
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (8 * density).toInt()
                    setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                    setOnClickListener {
                        val cfg = McpServerConfig(
                            id = rec.id,
                            name = rec.name,
                            transportType = rec.transportType,
                            command = rec.command,
                            endpointUrl = rec.endpointUrl,
                            enabled = true
                        )
                        mcpManager.saveServer(cfg)
                        renderMcpServers()
                        showSnackbar("✅ Installed MCP server: ${rec.name}")
                    }
                }
                cardContent.addView(installBtn)
            }

            card.addView(cardContent)
            mcpServersListContainer.addView(card)
        }
    }

    private fun showMcpServerToolsDrawer(
        server: McpServerConfig,
        tools: List<com.tom.rv2ide.artificial.mcp.McpDiscoveredTool>,
        state: com.tom.rv2ide.artificial.mcp.McpServerRuntimeState
    ) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "${server.name} · Tools (${tools.size})",
                state.serverNameInfo ?: if (server.transportType == McpTransportType.STDIO) server.command else server.endpointUrl,
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(320)
            ).apply { topMargin = px(10) }
        }
        val listCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (tools.isEmpty()) {
            listCol.addView(TextView(ctx).apply {
                text = if (!state.lastError.isNullOrBlank()) {
                    "Last error:\n${state.lastError}" +
                        if (state.stderrLog.isNotBlank()) "\n\nStderr:\n${state.stderrLog}" else ""
                } else {
                    "No tools discovered yet. Tap 'Test / Connect' first."
                }
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            })
        } else {
            for (t in tools) {
                val exposed = com.tom.rv2ide.artificial.tools.AgentToolRegistry.getExposedNameForMcpTool(server.id, t.name)
                    ?: com.tom.rv2ide.artificial.tools.AgentToolRegistry.sanitizeMcpToolName(server.id, server.name, t.name)
                val itemBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(10), px(8), px(10), px(8))
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(ctx)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                }
                val headRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(TextView(ctx).apply {
                    text = t.name
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (t.readOnlyHint) {
                    headRow.addView(TextView(ctx).apply {
                        text = "READ-ONLY"
                        textSize = 9.5f
                        setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS)
                        setPadding(px(6), px(2), px(6), px(2))
                        background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                            ctx,
                            android.graphics.Color.parseColor("#112419"),
                            android.graphics.Color.parseColor("#1F4A2E"),
                            4
                        )
                    })
                }
                itemBox.addView(headRow)
                itemBox.addView(TextView(ctx).apply {
                    text = "ID: $exposed"
                    textSize = 10.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                })
                if (t.description.isNotBlank()) {
                    itemBox.addView(TextView(ctx).apply {
                        text = t.description
                        textSize = 11.5f
                        setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                        setPadding(0, px(3), 0, 0)
                    })
                }
                listCol.addView(itemBox)
            }
        }
        scroll.addView(listCol)
        root.addView(scroll)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root)
    }

    private fun showEditMcpConfigJsonDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val mgr = McpClientManager.getInstance(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Edit mcp_config.json",
                mgr.getMcpConfigFile().absolutePath,
                onClose = { dialog?.dismiss() }
            )
        )

        val editor = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "{\n  \"mcpServers\": {}\n}",
            mgr.readRawMcpConfigJson(),
            minLines = 10,
            maxLines = 16
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        root.addView(editor)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save JSON", primary = true) {
                val raw = editor.text.toString().trim()
                try {
                    val saved = mgr.writeRawMcpConfigJson(raw)
                    dialog?.dismiss()
                    renderMcpServers()
                    showSnackbar("✅ Saved ${saved.size} MCP server(s) to mcp_config.json")
                } catch (e: Exception) {
                    showSnackbar("❌ Invalid JSON: ${e.message}")
                }
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    private fun showAddMcpServerDialog() {
        val ctx = context ?: return
        val options = arrayOf(
            "⚙️ Configure Manually (Remote HTTP/SSE or Local Stdio)",
            "📋 Import JSON (mcpServers format)",
            "📝 Edit Raw mcp_config.json"
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Add MCP Tool Server")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showManualMcpServerDialog(existing = null)
                    1 -> showImportMcpJsonDialog()
                    2 -> showEditMcpConfigJsonDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualMcpServerDialog(existing: McpServerConfig? = null) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                if (existing != null) "Edit MCP Server" else "Add MCP Server",
                "Local Termux Stdio or Remote Streamable-HTTP / SSE",
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val nameInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Server Name (e.g. filesystem, context7)",
            existing?.name.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(nameInput)

        val typeSpinner = android.widget.Spinner(ctx).apply {
            adapter = android.widget.ArrayAdapter(
                ctx,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Local STDIO Process (Termux/PREFIX)", "Remote HTTP / SSE Endpoint")
            )
            setSelection(if (existing?.transportType == McpTransportType.SSE_HTTP) 1 else 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(typeSpinner)

        val cmdInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Command (e.g. npx, node, python3)",
            existing?.command.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(cmdInput)

        val argsInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Arguments (space-separated, e.g. -y @modelcontextprotocol/server-filesystem /path)",
            existing?.args?.joinToString(" ").orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(argsInput)

        val envInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Environment Variables (KEY=VALUE, one per line)",
            existing?.env?.entries?.joinToString("\n") { "${it.key}=${it.value}" }.orEmpty(),
            minLines = 2,
            maxLines = 4
        )
        form.addView(envInput)

        val urlInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Endpoint URL (https://... or http://127.0.0.1:3000/sse)",
            existing?.endpointUrl.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(urlInput)

        val headersInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Custom Headers (Authorization: Bearer ..., one per line)",
            existing?.headers?.entries?.joinToString("\n") { "${it.key}: ${it.value}" }.orEmpty(),
            minLines = 2,
            maxLines = 4
        )
        form.addView(headersInput)

        fun syncTransportVisibility(isStdio: Boolean) {
            cmdInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            argsInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            envInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            urlInput.visibility = if (isStdio) View.GONE else View.VISIBLE
            headersInput.visibility = if (isStdio) View.GONE else View.VISIBLE
        }
        syncTransportVisibility(typeSpinner.selectedItemPosition == 0)

        typeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p0: android.widget.AdapterView<*>?, p1: View?, position: Int, p3: Long) {
                syncTransportVisibility(position == 0)
            }
            override fun onNothingSelected(p0: android.widget.AdapterView<*>?) {}
        }

        scroll.addView(form)
        root.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save Server", primary = true) {
                val name = nameInput.text.toString().trim()
                if (name.isBlank()) {
                    showSnackbar("Server name cannot be blank")
                    return@createButton
                }
                val isStdio = typeSpinner.selectedItemPosition == 0
                val cmd = cmdInput.text.toString().trim()
                val argsRaw = argsInput.text.toString().trim()
                val argsList = if (argsRaw.isNotEmpty()) argsRaw.split(Regex("\\s+")).filter { it.isNotBlank() } else emptyList()
                val url = urlInput.text.toString().trim()

                val envMap = mutableMapOf<String, String>()
                envInput.text.toString().lines().forEach { line ->
                    if (line.contains("=")) {
                        val k = line.substringBefore("=").trim()
                        val v = line.substringAfter("=").trim()
                        if (k.isNotEmpty()) envMap[k] = v
                    }
                }

                val headersMap = mutableMapOf<String, String>()
                headersInput.text.toString().lines().forEach { line ->
                    if (line.contains(":")) {
                        val k = line.substringBefore(":").trim()
                        val v = line.substringAfter(":").trim()
                        if (k.isNotEmpty()) headersMap[k] = v
                    }
                }

                val cfg = McpServerConfig(
                    id = existing?.id ?: McpServerConfig.stableIdForName(name),
                    name = name,
                    transportType = if (isStdio) McpTransportType.STDIO else McpTransportType.SSE_HTTP,
                    command = if (isStdio) cmd else "",
                    args = if (isStdio) argsList else emptyList(),
                    env = if (isStdio) envMap else emptyMap(),
                    headers = if (!isStdio) headersMap else emptyMap(),
                    endpointUrl = if (!isStdio) url else "",
                    enabled = existing?.enabled ?: true
                )
                McpClientManager.getInstance(ctx).saveServer(cfg)
                dialog?.dismiss()
                renderMcpServers()
                showSnackbar("✅ Saved MCP server: $name")
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    private fun showImportMcpJsonDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val hintTv = TextView(ctx).apply {
            text = "Paste standard MCP configuration JSON (Claude Desktop, Cursor, or Kelivo format):\n"
            textSize = 12f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(hintTv)

        val jsonInput = EditText(ctx).apply {
            hint = "{\n  \"mcpServers\": {\n    \"sqlite\": {\n      \"command\": \"npx\",\n      \"args\": [\"-y\", \"@modelcontextprotocol/server-sqlite\"]\n    }\n  }\n}"
            minLines = 6
            maxLines = 12
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11.5f
        }
        root.addView(jsonInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste from Clipboard"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    jsonInput.setText(text)
                    showSnackbar("Pasted configuration from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import MCP Configuration JSON")
            .setView(root)
            .setPositiveButton("Import") { _, _ ->
                val raw = jsonInput.text.toString().trim()
                if (raw.isBlank()) return@setPositiveButton
                try {
                    val parsed = com.tom.rv2ide.artificial.mcp.McpConfigImporter.parseMcpConfig(raw)
                    if (parsed.isEmpty()) {
                        showSnackbar("⚠️ No valid MCP servers found in JSON")
                        return@setPositiveButton
                    }
                    val mgr = McpClientManager.getInstance(ctx)
                    for (srv in parsed) {
                        mgr.saveServer(srv)
                    }
                    renderMcpServers()
                    showSnackbar("✅ Successfully imported ${parsed.size} MCP server(s)!")
                } catch (e: Exception) {
                    showSnackbar("❌ JSON parse error: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderSkills() {
        val ctx = context ?: return
        skillsListContainer.removeAllViews()
        val density = resources.displayMetrics.density
        val projectRoot = resolveActiveProjectRoot()
        val skillManager = SkillManager.getInstance(ctx)
        val allSkills = skillManager.discoverSkills(projectRoot)
        val installedPlugins = skillManager.getInstalledPlugins()
        val marketplaceItems = skillManager.getMarketplaceCatalog()

        val dirHintTv = TextView(ctx).apply {
            text = "Global: ${skillManager.getGlobalSkillsDir().absolutePath}" +
                (projectRoot?.let { "\nProject: ${java.io.File(it, ".acs/skills").absolutePath}" } ?: "")
            textSize = 10.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        skillsListContainer.addView(dirHintTv)

        // -------------------------------------------------------------
        // Header & Scope Filter Chips (All, Global, Workspace, Builtin)
        // -------------------------------------------------------------
        val filterScrollView = android.widget.HorizontalScrollView(ctx).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
        }

        val filterRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (2 * density).toInt(), 0, (4 * density).toInt())
        }

        val globalCount = allSkills.count { it.scope == SkillScope.GLOBAL }
        val workspaceCount = allSkills.count { it.scope == SkillScope.WORKSPACE }
        val builtinCount = allSkills.count { it.scope == SkillScope.BUILTIN }

        val filterOptions = listOf(
            Triple<SkillScope?, String, Int>(null, "All", allSkills.size),
            Triple<SkillScope?, String, Int>(SkillScope.GLOBAL, "Global", globalCount),
            Triple<SkillScope?, String, Int>(SkillScope.WORKSPACE, "Workspace", workspaceCount),
            Triple<SkillScope?, String, Int>(SkillScope.BUILTIN, "Built-in", builtinCount)
        )

        for ((scope, label, count) in filterOptions) {
            val isSelected = selectedSkillScope == scope
            val chip = TextView(ctx).apply {
                text = "$label ($count)"
                textSize = 12f
                typeface = if (isSelected) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                setTextColor(if (isSelected) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#94A3B8"))
                val bgDrawable = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 6 * density
                    if (isSelected) {
                        setColor(android.graphics.Color.parseColor("#1A2238"))
                        setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#3A4D8F"))
                    } else {
                        setColor(android.graphics.Color.parseColor("#1D212A"))
                        setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#282E3A"))
                    }
                }
                background = bgDrawable
                setPadding((12 * density).toInt(), (6 * density).toInt(), (12 * density).toInt(), (6 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = (8 * density).toInt()
                }
                setOnClickListener {
                    selectedSkillScope = scope
                    renderSkills()
                }
            }
            filterRow.addView(chip)
        }
        filterScrollView.addView(filterRow)
        skillsListContainer.addView(filterScrollView)

        // -------------------------------------------------------------
        // Section 1: Active Skills
        // -------------------------------------------------------------
        val filteredSkills = if (selectedSkillScope == null) {
            allSkills
        } else {
            allSkills.filter { it.scope == selectedSkillScope }
        }

        val sec1Header = TextView(ctx).apply {
            text = "🛠️ Agent Skills (${filteredSkills.size})"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, android.R.attr.colorPrimary, android.graphics.Color.WHITE))
            setPadding(0, (4 * density).toInt(), 0, (8 * density).toInt())
        }
        skillsListContainer.addView(sec1Header)

        if (filteredSkills.isEmpty()) {
            val emptyTv = TextView(ctx).apply {
                text = "No skills found under this scope. Install developer plugins below or tap '+ Add Skill'."
                textSize = 12f
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            skillsListContainer.addView(emptyTv)
        } else {
            for (sk in filteredSkills) {
                val card = MaterialCardView(ctx).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = android.graphics.Color.parseColor("#282E3A")
                    setCardBackgroundColor(android.graphics.Color.parseColor("#16191F"))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (8 * density).toInt()
                    }
                }

                val cardContent = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((12 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                }

                val iconTv = TextView(ctx).apply {
                    text = sk.icon
                    textSize = 17f
                    setPadding(0, 0, (8 * density).toInt(), 0)
                }
                cardContent.addView(iconTv)

                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleTv = TextView(ctx).apply {
                    text = sk.name
                    textSize = 13f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
                }
                infoCol.addView(titleTv)

                // Scope & Plugin badge row
                val badgeRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (2 * density).toInt(), 0, (2 * density).toInt())
                }

                val (scopeText, scopeBg, scopeFg) = when (sk.scope) {
                    SkillScope.BUILTIN -> Triple("⚡ BUILTIN", "#0369A1", "#BAE6FD")
                    SkillScope.WORKSPACE -> Triple("📁 WORKSPACE", "#047857", "#A7F3D0")
                    SkillScope.GLOBAL -> Triple("🌐 GLOBAL", "#4338CA", "#E0E7FF")
                }
                val scopeBadge = TextView(ctx).apply {
                    text = scopeText
                    textSize = 8.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.parseColor(scopeFg))
                    val bd = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * density
                        setColor(android.graphics.Color.parseColor(scopeBg))
                    }
                    background = bd
                    setPadding((5 * density).toInt(), (1 * density).toInt(), (5 * density).toInt(), (1 * density).toInt())
                }
                badgeRow.addView(scopeBadge)

                if (!sk.pluginName.isNullOrBlank()) {
                    val pBadge = TextView(ctx).apply {
                        text = "📦 ${sk.pluginName}"
                        textSize = 8.5f
                        setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
                        val bd = android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 4 * density
                            setColor(android.graphics.Color.parseColor("#334155"))
                        }
                        background = bd
                        setPadding((5 * density).toInt(), (1 * density).toInt(), (5 * density).toInt(), (1 * density).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            leftMargin = (4 * density).toInt()
                        }
                    }
                    badgeRow.addView(pBadge)
                }
                infoCol.addView(badgeRow)

                val subTv = TextView(ctx).apply {
                    text = sk.description.ifBlank { "Custom Agent Workflow Skill" }
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                    setPadding(0, (1 * density).toInt(), 0, 0)
                }
                infoCol.addView(subTv)
                cardContent.addView(infoCol)

                val toggle = com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = sk.enabled
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        leftMargin = (6 * density).toInt()
                    }
                    setOnCheckedChangeListener { _, isChecked ->
                        skillManager.setSkillEnabled(sk.id, isChecked)
                        showSnackbar("Skill /${sk.id} ${if (isChecked) "enabled" else "disabled"}")
                    }
                }
                cardContent.addView(toggle)

                val outerSkillCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                }
                outerSkillCol.addView(cardContent)

                val skillBtnRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding((12 * density).toInt(), 0, (12 * density).toInt(), (8 * density).toInt())
                }
                skillBtnRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Edit SKILL.md", heightDp = 28) {
                        showSkillEditorDialog(existing = sk)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (28 * density).toInt()
                        ).apply { marginEnd = (6 * density).toInt() }
                    }
                )
                skillBtnRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Delete", danger = true, heightDp = 28) {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Delete Skill")
                            .setMessage("Delete '/${sk.id}' (${sk.skillMdPath})?")
                            .setPositiveButton("Delete") { _, _ ->
                                skillManager.deleteSkill(sk)
                                renderSkills()
                                showSnackbar("Deleted skill /${sk.id}")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                )
                outerSkillCol.addView(skillBtnRow)

                card.addView(outerSkillCol)
                skillsListContainer.addView(card)
            }
        }

        // -------------------------------------------------------------
        // Section 2: Installed Plugins (ANTIGEM Architecture)
        // -------------------------------------------------------------
        val sec2Header = TextView(ctx).apply {
            text = "📦 Installed Plugins (${installedPlugins.size})"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, android.R.attr.colorPrimary, android.graphics.Color.WHITE))
            setPadding(0, (14 * density).toInt(), 0, (8 * density).toInt())
        }
        skillsListContainer.addView(sec2Header)

        if (installedPlugins.isEmpty()) {
            val emptyPluginsTv = TextView(ctx).apply {
                text = "No plugins installed yet. Explore and install developer plugins from the marketplace below."
                textSize = 12f
                setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            skillsListContainer.addView(emptyPluginsTv)
        } else {
            for (plugin in installedPlugins) {
                val card = MaterialCardView(ctx).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = android.graphics.Color.parseColor("#282E3A")
                    setCardBackgroundColor(android.graphics.Color.parseColor("#16191F"))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (10 * density).toInt()
                    }
                }

                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
                }

                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val iconTv = TextView(ctx).apply {
                    text = plugin.icon
                    textSize = 18f
                    setPadding(0, 0, (8 * density).toInt(), 0)
                }
                topRow.addView(iconTv)

                val nameCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val nameTv = TextView(ctx).apply {
                    text = plugin.displayName
                    textSize = 13.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.WHITE)
                }
                titleRow.addView(nameTv)

                val verBadge = TextView(ctx).apply {
                    text = "v${plugin.version}"
                    textSize = 9.5f
                    setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                    val bd = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * density
                        setColor(android.graphics.Color.parseColor("#1E293B"))
                    }
                    background = bd
                    setPadding((5 * density).toInt(), (2 * density).toInt(), (5 * density).toInt(), (2 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        leftMargin = (6 * density).toInt()
                    }
                }
                titleRow.addView(verBadge)
                nameCol.addView(titleRow)

                val authorTv = TextView(ctx).apply {
                    text = "By ${plugin.author}"
                    textSize = 10.5f
                    setTextColor(android.graphics.Color.parseColor("#64748B"))
                }
                nameCol.addView(authorTv)

                topRow.addView(nameCol)

                val toggle = com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = plugin.enabled
                    setOnCheckedChangeListener { _, isChecked ->
                        skillManager.setPluginEnabled(plugin.id, isChecked)
                        renderSkills()
                        renderMcpServers()
                        showSnackbar("Plugin ${plugin.displayName} ${if (isChecked) "enabled" else "disabled"}")
                    }
                }
                topRow.addView(toggle)
                col.addView(topRow)

                val descTv = TextView(ctx).apply {
                    text = plugin.description
                    textSize = 11.5f
                    setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
                    setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                }
                col.addView(descTv)

                val bottomRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val tagsCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val skillsTag = TextView(ctx).apply {
                    text = "⚡ ${plugin.skills.size} Skill${if (plugin.skills.size != 1) "s" else ""}"
                    textSize = 10f
                    setTextColor(android.graphics.Color.parseColor("#818CF8"))
                    setPadding(0, 0, (10 * density).toInt(), 0)
                }
                tagsCol.addView(skillsTag)

                val mcpTag = TextView(ctx).apply {
                    text = "🔌 ${plugin.mcpServers.size} MCP Server${if (plugin.mcpServers.size != 1) "s" else ""}"
                    textSize = 10f
                    setTextColor(android.graphics.Color.parseColor("#34D399"))
                }
                tagsCol.addView(mcpTag)

                bottomRow.addView(tagsCol)

                val uninstallBtn = TextView(ctx).apply {
                    text = "🗑️ Uninstall"
                    textSize = 11f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.parseColor("#F87171"))
                    val bd = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 6 * density
                        setColor(android.graphics.Color.parseColor("#2D1515"))
                        setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#7F1D1D"))
                    }
                    background = bd
                    setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                    setOnClickListener {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Uninstall Plugin")
                            .setMessage("Are you sure you want to uninstall '${plugin.displayName}' and its associated skills and MCP tools?")
                            .setPositiveButton("Uninstall") { _, _ ->
                                skillManager.uninstallPlugin(plugin.id)
                                renderSkills()
                                renderMcpServers()
                                showSnackbar("🗑️ Uninstalled plugin: ${plugin.displayName}")
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
                bottomRow.addView(uninstallBtn)

                col.addView(bottomRow)
                card.addView(col)
                skillsListContainer.addView(card)
            }
        }

        // -------------------------------------------------------------
        // Section 3: Curated Developer Marketplace Plugins & MCPs
        // -------------------------------------------------------------
        val sec3Header = TextView(ctx).apply {
            text = "🛒 Explore Developer Plugins & MCPs (Marketplace)"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, android.R.attr.colorPrimary, android.graphics.Color.WHITE))
            setPadding(0, (14 * density).toInt(), 0, (8 * density).toInt())
        }
        skillsListContainer.addView(sec3Header)

        for (item in marketplaceItems) {
            val isInstalled = installedPlugins.any { it.id == item.id } ||
                    allSkills.any { it.id == item.id || it.name.equals(item.defaultSkillName, ignoreCase = true) }

            val card = MaterialCardView(ctx).apply {
                radius = 8 * density
                strokeWidth = (1 * density).toInt()
                strokeColor = android.graphics.Color.parseColor(if (isInstalled) "#1F4A2E" else "#282E3A")
                setCardBackgroundColor(android.graphics.Color.parseColor(if (isInstalled) "#112419" else "#16191F"))
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * density).toInt()
                }
            }

            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val iconTv = TextView(ctx).apply {
                text = item.icon
                textSize = 20f
                setPadding(0, 0, (10 * density).toInt(), 0)
            }
            topRow.addView(iconTv)

            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleLine = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val nameTv = TextView(ctx).apply {
                text = item.displayName
                textSize = 13.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(android.graphics.Color.WHITE)
            }
            titleLine.addView(nameTv)

            val trustBadge = TextView(ctx).apply {
                text = "✓ ${item.trustLevel}"
                textSize = 9.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(android.graphics.Color.parseColor("#34D399"))
                val bd = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 4 * density
                    setColor(android.graphics.Color.parseColor("#064E3B"))
                }
                background = bd
                setPadding((5 * density).toInt(), (2 * density).toInt(), (5 * density).toInt(), (2 * density).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = (6 * density).toInt()
                }
            }
            titleLine.addView(trustBadge)
            titleCol.addView(titleLine)

            val authorTv = TextView(ctx).apply {
                text = "${item.category} • By ${item.author}"
                textSize = 10.5f
                setTextColor(android.graphics.Color.parseColor("#64748B"))
            }
            titleCol.addView(authorTv)

            topRow.addView(titleCol)
            col.addView(topRow)

            val descTv = TextView(ctx).apply {
                text = item.description
                textSize = 11.5f
                setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                setPadding(0, (6 * density).toInt(), 0, (8 * density).toInt())
            }
            col.addView(descTv)

            val actionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val metaCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val skillLabel = TextView(ctx).apply {
                text = "⚡ Skill: ${item.defaultSkillName}"
                textSize = 10.5f
                setTextColor(android.graphics.Color.parseColor("#818CF8"))
            }
            val mcpLabel = TextView(ctx).apply {
                text = "🔌 MCP: ${item.defaultMcpConfig?.name ?: "Tool Bridge"}"
                textSize = 10.5f
                setTextColor(android.graphics.Color.parseColor("#34D399"))
            }
            metaCol.addView(skillLabel)
            metaCol.addView(mcpLabel)
            actionRow.addView(metaCol)

            if (isInstalled) {
                val installedBadge = TextView(ctx).apply {
                    text = "✓ Installed"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.parseColor("#10B981"))
                    val bd = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 6 * density
                        setColor(android.graphics.Color.parseColor("#064E3B"))
                        setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#059669"))
                    }
                    background = bd
                    setPadding((10 * density).toInt(), (6 * density).toInt(), (10 * density).toInt(), (6 * density).toInt())
                }
                actionRow.addView(installedBadge)
            } else {
                val installBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                    text = "📥 Install Plugin"
                    textSize = 11.5f
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (8 * density).toInt()
                    setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                    setOnClickListener {
                        skillManager.installMarketplacePlugin(item)
                        renderSkills()
                        renderMcpServers()
                        showSnackbar("✅ Installed plugin: ${item.displayName}")
                    }
                }
                actionRow.addView(installBtn)
            }

            col.addView(actionRow)
            card.addView(col)
            skillsListContainer.addView(card)
        }
    }

    private fun showAddSkillDialog() {
        val ctx = context ?: return
        val options = arrayOf(
            "✨ Create New Skill (SKILL.md Editor)",
            "📋 Paste Markdown (SKILL.md)",
            "📁 Import from File (.md or .zip)",
            "🐙 Import from GitHub (Repository or Raw URL)"
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Add / Import Agent Skill")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showSkillEditorDialog(existing = null)
                    1 -> showPasteMarkdownSkillDialog()
                    2 -> showImportSkillFromFileDialog()
                    3 -> showImportSkillFromGitHubDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSkillEditorDialog(existing: SkillRecord? = null) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val skillMgr = SkillManager.getInstance(ctx)
        val projectRoot = resolveActiveProjectRoot()

        val existingFm = existing?.let {
            com.tom.rv2ide.artificial.skills.SkillFrontmatter.parse(skillMgr.readSkillMarkdown(it))
        }

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                if (existing != null) "Edit /${existing.id}" else "Create New Skill",
                "Saved as SKILL.md for /slash invocation",
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val idInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Slash Name (e.g. api-audit)",
            existing?.id.orEmpty()
        ).apply {
            setSingleLine()
            isEnabled = existing == null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(idInput)

        val descInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "1-line description (shown in / popup & catalog)",
            existing?.description.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(descInput)

        val scopeSpinner = android.widget.Spinner(ctx).apply {
            val scopes = if (projectRoot != null) {
                listOf("Global (\$HOME/.acs/skills)", "Project (.acs/skills)")
            } else {
                listOf("Global (\$HOME/.acs/skills)")
            }
            adapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, scopes)
            if (existing?.scope == SkillScope.WORKSPACE && projectRoot != null) {
                setSelection(1)
            }
            isEnabled = existing == null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(scopeSpinner)

        val bodyInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "# Skill Instructions\n\n1. Inspect relevant files...\n2. Execute checks...",
            existingFm?.body?.trim().orEmpty(),
            minLines = 8,
            maxLines = 14
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        form.addView(bodyInput)

        scroll.addView(form)
        root.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save SKILL.md", primary = true) {
                val rawId = idInput.text.toString().trim()
                val desc = descInput.text.toString().trim()
                val body = bodyInput.text.toString().trim()
                if (rawId.isBlank() || body.isBlank()) {
                    showSnackbar("Skill name and instructions cannot be empty")
                    return@createButton
                }
                val chosenScope = if (scopeSpinner.selectedItemPosition == 1 && projectRoot != null) {
                    SkillScope.WORKSPACE
                } else {
                    SkillScope.GLOBAL
                }
                val saved = skillMgr.saveSkill(
                    id = existing?.id ?: rawId,
                    name = existing?.name ?: rawId,
                    description = desc.ifBlank { "Custom skill $rawId" },
                    body = body,
                    scope = existing?.scope ?: chosenScope,
                    projectRoot = projectRoot,
                    aliases = existing?.aliases ?: emptyList(),
                    allowedTools = existing?.allowedTools ?: emptyList(),
                    enabled = existing?.enabled ?: true
                )
                dialog?.dismiss()
                renderSkills()
                showSnackbar("✅ Saved /${saved.id}")
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    private fun showPasteMarkdownSkillDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val nameInput = EditText(ctx).apply {
            hint = "Skill Name (optional, detected from markdown)"
            setSingleLine()
        }
        root.addView(nameInput)

        val mdInput = EditText(ctx).apply {
            hint = "---\nname: my-skill\ndescription: Instructions for coding task\n---\n# My Skill\n\nFollow these guidelines..."
            minLines = 8
            maxLines = 14
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        root.addView(mdInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste from Clipboard"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    mdInput.setText(text)
                    showSnackbar("Pasted markdown from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Paste Skill Markdown")
            .setView(root)
            .setPositiveButton("Install") { _, _ ->
                val md = mdInput.text.toString().trim()
                if (md.isBlank()) {
                    showSnackbar("Skill markdown cannot be empty")
                    return@setPositiveButton
                }
                val overrideName = nameInput.text.toString().trim()
                try {
                    val skill = SkillManager.getInstance(ctx).importFromMarkdown(md, overrideName)
                    renderSkills()
                    showSnackbar("✅ Installed skill: ${skill.name}")
                } catch (e: Exception) {
                    showSnackbar("❌ Failed to install skill: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showImportSkillFromFileDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val infoTv = TextView(ctx).apply {
            text = "Enter local path to a skill .md or .zip archive (e.g. /sdcard/Download/my-skill.zip):"
            textSize = 12f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(infoTv)

        val pathInput = EditText(ctx).apply {
            hint = "/sdcard/Download/skill.zip or /path/to/SKILL.md"
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        root.addView(pathInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste Path"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    pathInput.setText(text)
                    showSnackbar("Pasted path from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import Skill from File")
            .setView(root)
            .setPositiveButton("Import") { _, _ ->
                val path = pathInput.text.toString().trim().trim('"', '\'')
                if (path.isBlank()) return@setPositiveButton
                val file = java.io.File(path)
                if (!file.exists()) {
                    showSnackbar("❌ File does not exist: $path")
                    return@setPositiveButton
                }
                try {
                    val skill = SkillManager.getInstance(ctx).importFromFile(file)
                    if (skill != null) {
                        renderSkills()
                        showSnackbar("✅ Imported skill: ${skill.name}")
                    } else {
                        showSnackbar("❌ Unsupported file or SKILL.md not found in archive")
                    }
                } catch (e: Exception) {
                    showSnackbar("❌ Import error: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showImportSkillFromGitHubDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val infoTv = TextView(ctx).apply {
            text = "Enter GitHub repository or skill URL:\n• https://github.com/owner/repo\n• https://github.com/owner/repo/tree/main/skills/subpath\n• https://raw.githubusercontent.com/.../SKILL.md"
            textSize = 11.5f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(infoTv)

        val urlInput = EditText(ctx).apply {
            hint = "https://github.com/owner/repo"
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        root.addView(urlInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste URL"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    urlInput.setText(text)
                    showSnackbar("Pasted URL from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        val progressTv = TextView(ctx).apply {
            text = ""
            textSize = 11.5f
            setTextColor(android.graphics.Color.parseColor("#3B82F6"))
            visibility = View.GONE
            setPadding(0, (6 * density).toInt(), 0, 0)
        }
        root.addView(progressTv)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import Skill from GitHub")
            .setView(root)
            .setPositiveButton("Download & Install") { _, _ ->
                val url = urlInput.text.toString().trim()
                if (url.isBlank()) return@setPositiveButton
                showSnackbar("⏳ Downloading skill from GitHub...")
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val skill = SkillManager.getInstance(ctx).importFromGitHub(url) { status ->
                            progressTv.visibility = View.VISIBLE
                            progressTv.text = status
                        }
                        if (skill != null) {
                            renderSkills()
                            showSnackbar("✅ Successfully installed skill: ${skill.name}")
                        } else {
                            showSnackbar("❌ Could not locate SKILL.md in repository archive")
                        }
                    } catch (e: Exception) {
                        showSnackbar("❌ Download error: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroyView() {
        stopCompletionStateMonitoring()
        super.onDestroyView()
    }

    companion object {
        const val ARG_INITIAL_TAB = "initial_tab"
    }
}