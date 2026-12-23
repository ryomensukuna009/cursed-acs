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
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.auth.ProviderOAuthManager
import com.tom.rv2ide.artificial.auth.EmailMasker
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.quota.QuotaRingView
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
    private var backgroundCloningToggle: MaterialSwitch? = null
    private var backgroundCloningSummaryText: TextView? = null
    private lateinit var activityStyleSummaryText: TextView
    private lateinit var activityStyleSelectorBtn: MaterialButton
    private var backupModelSummaryText: TextView? = null
    private var backupModelSelectorBtn: MaterialButton? = null
    private var visionBridgeSummaryText: TextView? = null
    private var visionBridgeSelectorBtn: MaterialButton? = null
    private var alwaysVisionBridgeOpenCodeToggle: MaterialSwitch? = null
    private var alwaysVisionBridgeOpenCodeSummaryText: TextView? = null
    private var manageRulesBtn: MaterialButton? = null
    private var rulesSummaryText: TextView? = null
    private var secretGuardToggle: MaterialSwitch? = null
    private var secretGuardSummaryText: TextView? = null
    private var editAcsIgnoreBtn: MaterialButton? = null
    private var btnRunSelfDiagnostics: MaterialButton? = null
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
    private var catalogController: AiProvidersCatalogTabController? = null
    private var mcpSkillsController: AiMcpSkillsPluginsTabController? = null

    private var pendingRuleImportCallback: ((String, String) -> Unit)? = null

    private val openRuleDocumentLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: android.net.Uri? ->
        val cb = pendingRuleImportCallback
        pendingRuleImportCallback = null
        if (uri == null || cb == null) return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                var displayName = "imported_rules.md"
                ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            displayName = cursor.getString(idx)?.takeIf { it.isNotBlank() } ?: displayName
                        }
                    }
                }
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                Pair(text, displayName)
            } catch (_: Throwable) {
                null
            }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                if (result == null) {
                    showSnackbar("Failed to read selected rule file")
                } else {
                    cb.invoke(result.first, result.second)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_ai_preferences, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        com.tom.rv2ide.crash.CrashBreadcrumbs.add("Opened AI Settings")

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
        updateAccountsHubSubtitleCopy(containerAccountLogin)
        containerMcp = view.findViewById(R.id.containerMcp)
        containerSkills = view.findViewById(R.id.containerSkills)
        accountCardsContainer = view.findViewById(R.id.accountCardsContainer)
        mcpServersListContainer = view.findViewById(R.id.mcpServersListContainer)
        skillsListContainer = view.findViewById(R.id.skillsListContainer)
        btnAddMcpServer = view.findViewById(R.id.btnAddMcpServer)
        btnEditMcpConfigJson = view.findViewById(R.id.btnEditMcpConfigJson)
        btnAddSkill = view.findViewById(R.id.btnAddSkill)

        catalogController = AiProvidersCatalogTabController(
            registryManager = registryManager,
            aiAgent = aiAgent,
            onRefreshProviderDropdown = { setupProviderDropdown() },
            onProviderChanged = { pid, name -> handleProviderChange(pid, name) }
        )
        mcpSkillsController = AiMcpSkillsPluginsTabController(
            contextProvider = { context },
            lifecycleScopeProvider = { viewLifecycleOwner.lifecycleScope },
            isAddedProvider = { isAdded },
            resolveActiveProjectRoot = { resolveActiveProjectRoot() },
            showSnackbar = { msg -> showSnackbar(msg) },
            resolveThemeColor = { c, attr, def -> resolveThemeColor(c, attr, def) },
            onSetAddSkillVisible = { visible -> btnAddSkill.visibility = if (visible) View.VISIBLE else View.GONE },
            onOpenLiveTestInChat = { prompt ->
                val artFrag = (parentFragment as? ArtificialFragment)
                    ?: (parentFragmentManager.fragments.firstOrNull { it is ArtificialFragment } as? ArtificialFragment)
                artFrag?.showMainContent()
                com.tom.rv2ide.fragments.ChatFragment.requestAiFix(prompt)
            }
        ).also { it.bindContainers(mcpServersListContainer, skillsListContainer) }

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
        backgroundCloningToggle = view.findViewById(R.id.backgroundCloningToggle)
        backgroundCloningSummaryText = view.findViewById(R.id.backgroundCloningSummaryText)
        activityStyleSummaryText = view.findViewById(R.id.activityStyleSummaryText)
        activityStyleSelectorBtn = view.findViewById(R.id.activityStyleSelectorBtn)
        backupModelSummaryText = view.findViewById(R.id.backupModelSummaryText)
        backupModelSelectorBtn = view.findViewById(R.id.backupModelSelectorBtn)
        visionBridgeSummaryText = view.findViewById(R.id.visionBridgeSummaryText)
        visionBridgeSelectorBtn = view.findViewById(R.id.visionBridgeSelectorBtn)
        alwaysVisionBridgeOpenCodeToggle = view.findViewById(R.id.alwaysVisionBridgeOpenCodeToggle)
        alwaysVisionBridgeOpenCodeSummaryText = view.findViewById(R.id.alwaysVisionBridgeOpenCodeSummaryText)
        manageRulesBtn = view.findViewById(R.id.manageRulesBtn)
        rulesSummaryText = view.findViewById(R.id.rulesSummaryText)
        secretGuardToggle = view.findViewById(R.id.secretGuardToggle)
        secretGuardSummaryText = view.findViewById(R.id.secretGuardSummaryText)
        editAcsIgnoreBtn = view.findViewById(R.id.editAcsIgnoreBtn)
        btnRunSelfDiagnostics = view.findViewById(R.id.btnRunSelfDiagnostics)
        currentProviderText = view.findViewById(R.id.currentProviderText)
        currentModelText = view.findViewById(R.id.currentModelText)

        btnRunSelfDiagnostics?.setOnClickListener {
            com.tom.rv2ide.crash.CrashBreadcrumbs.add("Ran Self-Diagnostics Doctor")
            com.tom.rv2ide.artificial.diagnostics.SelfDiagnosticsDoctor.showDoctorModal(
                requireContext(),
                viewLifecycleOwner.lifecycleScope
            )
        }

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
        val starPrefix = if (registryManager.isFavoriteProvider(profile.id)) "★ " else ""
        return "$starPrefix$cleanName • $badge"
    }

    private var removeFailedCustomBtn: MaterialButton? = null

    private fun updateRemoveFailedCustomButton() {
        val ctx = context ?: return
        val failed = registryManager.getFailedCustomProfiles()
        if (failed.isEmpty()) {
            removeFailedCustomBtn?.visibility = View.GONE
            return
        }
        if (removeFailedCustomBtn == null) {
            val d = resources.displayMetrics.density
            val btn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                ctx,
                "Remove Failed Custom (${failed.size})",
                danger = true,
                heightDp = 32
            ) {
                val count = registryManager.removeFailedCustomProfiles()
                aiAgent.refreshRegisteredProfiles()
                setupProviderDropdown()
                updateModelDropdown()
                updateCurrentStatus()
                showSnackbar(if (count > 0) "Removed $count failed custom profile(s)" else "No failed custom profiles")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (32 * d).toInt()
                ).apply {
                    bottomMargin = (10 * d).toInt()
                }
            }
            val insertIdx = if (containerApiProviders.childCount >= 2) 2 else containerApiProviders.childCount
            containerApiProviders.addView(btn, insertIdx)
            removeFailedCustomBtn = btn
        }
        removeFailedCustomBtn?.text = "Remove Failed Custom (${failed.size})"
        removeFailedCustomBtn?.visibility = View.VISIBLE
    }

    private fun setupProviderDropdown() {
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val profiles = registryManager.getSortedProfilesWithFavoritesFirst()
            val labels = profiles.map { formatProviderLabel(it) }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                currentProfilesList = profiles
                val adapter = ArrayAdapter(requireContext(), R.layout.item_themed_dropdown, labels)
                providerDropdown.setAdapter(adapter)
                providerDropdown.setDropDownBackgroundResource(R.drawable.bg_themed_popup_menu)
                updateProviderDropdownSelection()
                updateRemoveFailedCustomButton()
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
            showProviderCatalogBrowserDialog()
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
                if (result.isSuccess && result.isLive && !result.usedFallback && result.models.isNotEmpty()) {
                    updateModelDropdown()
                    updateCurrentStatus()
                    modelDiscoveryStatusText.setTextColor(
                        androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_status_success)
                    )
                    modelDiscoveryStatusText.text = "✅ Fetched ${result.models.size} live models from ${profile.displayName}"
                    showSnackbar("Fetched ${result.models.size} live models")
                } else if (result.models.isNotEmpty()) {
                    val reason = result.fallbackReason ?: result.errorMessage ?: if (result.httpStatusCode > 0) "HTTP ${result.httpStatusCode}" else "unavailable"
                    modelDiscoveryStatusText.setTextColor(
                        androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_status_warning)
                    )
                    modelDiscoveryStatusText.text = "⚠️ Live fetch failed ($reason) · Showing ${result.models.size} fallback/cached"
                    showSnackbar("Live fetch failed ($reason) — showing fallback/cached models")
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

        val keyPoolCount = ProviderKeyPoolManager.getInstance(requireContext()).getKeys(currentProvider).size
        val keyPoolSuffix = if (keyPoolCount > 1) " • $keyPoolCount keys" else ""

        modelDiscoveryStatusText.setTextColor(
            androidx.core.content.ContextCompat.getColor(requireContext(), R.color.ai_text_secondary)
        )
        modelDiscoveryStatusText.text = buildString {
            append("$connBadge$keyPoolSuffix • $toolsLabel • $streamLabel • $groundingLabel")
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

        val bgCloneEnabled = com.tom.rv2ide.preferences.internal.GeneralPreferences.backgroundProjectCloning
        backgroundCloningToggle?.isChecked = bgCloneEnabled
        backgroundCloningSummaryText?.text = if (bgCloneEnabled) {
            "Git cloning runs safely in the background with status notification"
        } else {
            "Foreground-only cloning (zero silent background cloning)"
        }
        backgroundCloningToggle?.setOnCheckedChangeListener { _, isChecked ->
            com.tom.rv2ide.preferences.internal.GeneralPreferences.backgroundProjectCloning = isChecked
            backgroundCloningSummaryText?.text = if (isChecked) {
                "Git cloning runs safely in the background with status notification"
            } else {
                "Foreground-only cloning (zero silent background cloning)"
            }
            showSnackbar(if (isChecked) "Background Project Cloning enabled" else "Background Project Cloning disabled")
        }

        updateActivityStyleUi()
        activityStyleSelectorBtn.setOnClickListener {
            showActivityStylePickerDialog()
        }

        updateBackupModelUi()
        backupModelSelectorBtn?.setOnClickListener {
            showBackupModelPickerDialog()
        }

        updateVisionBridgeUi()
        visionBridgeSelectorBtn?.setOnClickListener {
            showVisionBridgePickerDialog()
        }

        val alwaysVbOpenCode = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isAlwaysVisionBridgeInOpenCode(requireContext())
        alwaysVisionBridgeOpenCodeToggle?.isChecked = alwaysVbOpenCode
        alwaysVisionBridgeOpenCodeSummaryText?.text = if (alwaysVbOpenCode) {
            "Extracts image text & UI details via Vision Bridge before sending to OpenCode (ON)"
        } else {
            "Only runs Vision Bridge for non-vision models; verified vision models receive native images"
        }
        alwaysVisionBridgeOpenCodeToggle?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setAlwaysVisionBridgeInOpenCode(c, isChecked)
            alwaysVisionBridgeOpenCodeSummaryText?.text = if (isChecked) {
                "Extracts image text & UI details via Vision Bridge before sending to OpenCode (ON)"
            } else {
                "Only runs Vision Bridge for non-vision models; verified vision models receive native images"
            }
            showSnackbar(
                if (isChecked) "Always use Vision Bridge in OpenCode enabled"
                else "Always use Vision Bridge in OpenCode disabled"
            )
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
                onRulesUpdated = { updateRulesSummaryUi() },
                onRequestImportFile = { onImported ->
                    pendingRuleImportCallback = onImported
                    try {
                        openRuleDocumentLauncher.launch(arrayOf("text/*", "text/markdown", "*/*"))
                    } catch (_: Throwable) {
                        pendingRuleImportCallback = null
                        showSnackbar("Unable to open system file picker")
                    }
                }
            )
        }

        val ctx = context
        if (ctx != null) {
            val guardEnabled = com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.isEnabled(ctx)
            secretGuardToggle?.isChecked = guardEnabled
            updateSecretGuardSummaryUi()
        }
        secretGuardToggle?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.setEnabled(c, isChecked)
            updateSecretGuardSummaryUi()
            showSnackbar(if (isChecked) "🛡️ Secret Guard & .acsignore enabled" else "⚠️ Secret Guard & .acsignore disabled")
        }
        editAcsIgnoreBtn?.setOnClickListener {
            showAcsIgnoreEditorDialog()
        }
    }

    private fun updateSecretGuardSummaryUi() {
        val c = context ?: return
        val enabled = com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.isEnabled(c)
        val proj = resolveActiveProjectRoot()
        val extraCount = com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.getUserPatternsCount(proj)
        secretGuardSummaryText?.text = if (!enabled) {
            "Disabled (API keys & .acsignore files are not guarded)"
        } else if (proj != null && com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.getIgnoreFile(proj).exists()) {
            "Active · Scrubbing secrets + $extraCount .acsignore rule(s)"
        } else {
            "Active · Scrubbing secrets + default excludes (local.properties, *.jks, .env)"
        }
    }

    private fun showAcsIgnoreEditorDialog() {
        val ctx = context ?: return
        val projectDir = resolveActiveProjectRoot()
        if (projectDir == null || !projectDir.exists()) {
            showSnackbar("Open a project first to create or edit .acsignore")
            return
        }
        val ignoreFile = com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.getIgnoreFile(projectDir)
        val initialText = if (ignoreFile.exists()) {
            runCatching { ignoreFile.readText(Charsets.UTF_8) }.getOrDefault("")
        } else {
            com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.getDefaultIgnoreTemplate()
        }
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Edit .acsignore",
                ignoreFile.absolutePath
            ) { dialog?.dismiss() }
        )
        val input = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "local.properties\n*.jks\n.env",
            initialText,
            minLines = 6,
            maxLines = 12
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        shell.addView(input)
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Cancel", primary = false
        ) { dialog?.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(8) }
        }
        val saveBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Save .acsignore", primary = true
        ) {
            runCatching {
                ignoreFile.writeText(input.text?.toString().orEmpty(), Charsets.UTF_8)
                updateSecretGuardSummaryUi()
                showSnackbar("Saved .acsignore (${projectDir.name})")
            }.onFailure {
                showSnackbar("Failed to save .acsignore: ${it.message}")
            }
            dialog?.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36))
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        shell.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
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

    private fun updateVisionBridgeUi() {
        val ctx = context ?: return
        val vb = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getVisionBridgeModel(ctx)
        if (vb == null) {
            val autoCand = com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx).findBestCandidate()
            visionBridgeSummaryText?.text = if (autoCand != null) {
                "Auto (${autoCand.profile.displayName} · ${autoCand.modelId})"
            } else {
                "Auto (No vision account/key configured)"
            }
            visionBridgeSelectorBtn?.text = "Auto"
        } else {
            val provName = registryManager.getProfile(vb.first)?.displayName ?: vb.first
            visionBridgeSummaryText?.text = "$provName · ${vb.second}"
            visionBridgeSelectorBtn?.text = "Change"
        }
    }

    private fun showVisionBridgePickerDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val currentVb = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getVisionBridgeModel(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Vision Bridge Model",
            "Used automatically for text-only models or when native OpenCode vision fails"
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

        val autoActive = currentVb == null
        val autoRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                ctx,
                if (autoActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                if (autoActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                8
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
            isClickable = true
            isFocusable = true
        }
        autoRow.addView(TextView(ctx).apply {
            text = "Auto (Recommended)"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (autoActive) {
            autoRow.addView(TextView(ctx).apply {
                text = "✓"
                textSize = 14f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
            })
        }
        autoRow.setOnClickListener {
            dialog?.dismiss()
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setVisionBridgeModel(ctx, null, null)
            updateVisionBridgeUi()
            showSnackbar("Vision Bridge set to Auto")
        }
        col.addView(autoRow)

        val profiles = registryManager.getAllProfiles().filter { it.enabled }
        for (p in profiles) {
            val isSelectedProv = currentVb?.first?.equals(p.id, ignoreCase = true) == true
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
                text = if (isSelectedProv) "Current: ${currentVb?.second}" else "Tap to choose vision model"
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
                    com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setVisionBridgeModel(ctx, p.id, chosenModel)
                    updateVisionBridgeUi()
                    showSnackbar("Vision Bridge: ${p.displayName} · $chosenModel")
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

    private fun updateAccountsHubSubtitleCopy(root: View) {
        if (root is TextView) {
            val txt = root.text?.toString().orEmpty()
            if (txt.contains("ChatGPT, Claude", ignoreCase = true) || txt.contains("Grok, or Kimi", ignoreCase = true)) {
                root.text = "Sign in with multiple Google Antigravity or OpenAI / ChatGPT accounts for automatic failover without losing context."
            }
            return
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                updateAccountsHubSubtitleCopy(root.getChildAt(i))
            }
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

        lateinit var refreshAllBtn: MaterialButton
        refreshAllBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx,
            "Refresh Quotas",
            indigo = true,
            heightDp = 32
        ) {
            refreshAllBtn.isEnabled = false
            refreshAllBtn.text = "Refreshing..."
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val allAccs = registry.getAllAccounts()
                registry.expireRateLimitCooldowns()
                // Explicit user tap only (zero background Antigravity polling): resets Antigravity ready state cleanly
                registry.resetAntigravityAccountsToReady()

                var probedCount = 0
                var failedCount = 0
                var lastErr: String? = null

                for (acc in allAccs) {
                    val canon = OAuthAccountRegistry.canonicalProvider(acc.provider)
                    if (canon == "antigravity") {
                        probedCount++
                        continue
                    }
                    try {
                        val refreshedAcc = ProviderOAuthManager.refreshOAuthTokenIfNeeded(ctx, acc) ?: acc
                        if (canon == "openai") {
                            val gpt = ProviderOAuthManager.fetchChatGptQuota(refreshedAcc.accessToken)
                            if (gpt.remainingFraction != null) {
                                val usedFrac = (1.0 - gpt.remainingFraction).toFloat().coerceIn(0f, 1f)
                                registry.updateAccountQuota(
                                    accountId = refreshedAcc.id,
                                    usedPercent = usedFrac,
                                    usageSummary = gpt.label,
                                    isExhausted = gpt.isExhausted,
                                    clearRateLimitCooldown = true
                                )
                            } else if (refreshedAcc.usageSummary.isBlank()) {
                                registry.updateAccountQuota(
                                    accountId = refreshedAcc.id,
                                    usedPercent = refreshedAcc.usedPercent,
                                    usageSummary = "Ready · Quota checked on request",
                                    isExhausted = refreshedAcc.isQuotaExhausted,
                                    clearRateLimitCooldown = true
                                )
                            }
                            probedCount++
                        } else {
                            if (refreshedAcc.usageSummary.isBlank()) {
                                registry.updateAccountQuota(
                                    accountId = refreshedAcc.id,
                                    usedPercent = refreshedAcc.usedPercent,
                                    usageSummary = "Ready · Quota checked on request",
                                    isExhausted = refreshedAcc.isQuotaExhausted,
                                    clearRateLimitCooldown = true
                                )
                            }
                            probedCount++
                        }
                    } catch (t: Throwable) {
                        failedCount++
                        lastErr = t.message
                    }
                }

                val keyPoolMgr = ProviderKeyPoolManager.getInstance(ctx)
                val openCodeKeyCount = keyPoolMgr.getKeys("opencode").size
                var clearedKeyCooldowns = 0
                for (prof in registryManager.getAllProfiles()) {
                    val poolEntries = keyPoolMgr.getKeys(prof.id)
                    if (poolEntries.isEmpty()) continue
                    for (entry in poolEntries) {
                        if (entry.status != com.tom.rv2ide.artificial.providers.KeyEntryStatus.RATE_LIMITED) continue
                        val plain = keyPoolMgr.getPlaintextKey(prof.id, entry.id) ?: continue
                        val snap = runCatching {
                            registryManager.fetchProviderQuota(
                                providerId = prof.id,
                                apiKeyOrToken = plain,
                                modelId = prof.selectedModelId,
                                force = true
                            )
                        }.getOrNull()
                        if (snap != null && !snap.isExhausted && !snap.isUnauthorized && !snap.isError) {
                            keyPoolMgr.updateKeyQuota(
                                providerId = prof.id,
                                keyId = entry.id,
                                usedAmount = snap.usedAmount,
                                limitAmount = snap.limitAmount,
                                remainingAmount = snap.remainingAmount,
                                usedPercent = snap.usedPercent,
                                quotaSummary = snap.headline,
                                isExhausted = false,
                                isInvalid = false,
                                resetAtMs = snap.resetAtMs,
                                forceClearRateLimitCooldown = true
                            )
                            clearedKeyCooldowns++
                        }
                    }
                }
                var openCodeCredCount = 0
                val ocMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx)
                if (ocMgr.isReady()) {
                    openCodeCredCount = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx)
                        .fetchCredentials().getOrNull()?.size ?: 0
                }

                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        refreshAllBtn.isEnabled = true
                        refreshAllBtn.text = "Refresh Quotas"
                        renderAccountCards()
                        val summaryMsg = buildString {
                            append("Refreshed $probedCount account(s)")
                            if (clearedKeyCooldowns > 0) {
                                append(" · Reset $clearedKeyCooldowns key cooldown(s)")
                            }
                            if (openCodeCredCount > 0 || openCodeKeyCount > 0) {
                                append(" · OpenCode: ${openCodeCredCount + openCodeKeyCount}")
                            }
                            if (failedCount > 0) {
                                append(" ($failedCount failed${lastErr?.let { ": ${it.take(40)}" }.orEmpty()})")
                            }
                        }
                        showSnackbar(summaryMsg)
                    }
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (32 * density).toInt()).apply {
                marginEnd = (6 * density).toInt()
            }
        }
        privacyRow.addView(refreshAllBtn)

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
            ProviderMeta("antigravity", "Google Antigravity", "⚡", "1-Tap Chrome OAuth • Multi-Account Pool"),
            ProviderMeta("openai", "OpenAI / ChatGPT", "🤖", "1-Tap Chrome OAuth • Multi-Account Pool"),
            ProviderMeta("opencode", "OpenCode / Zen", "⌘", "Built-in Free Models & OpenCode Account · Multi-Account")
        )

        for (p in providers) {
            val isOpenCodeHub = p.id == "opencode"
            val keyPoolMgr = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(ctx)
            val openCodeKeys = if (isOpenCodeHub) keyPoolMgr.getKeys("opencode") else emptyList()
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
                text = if (isOpenCodeHub) {
                    "+ Sign In"
                } else {
                    if (accounts.isEmpty()) "+ Add" else "+ Add Account"
                }
                textSize = 11.5f
                cornerRadius = (6 * density).toInt()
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

            // OpenCode / Zen Native Free Tier + Connected OpenCode OAuth Credentials + Optional Key Pool
            if (isOpenCodeHub) {
                fun openOpenCodeModelPicker() {
                    ProviderProfileDialogs.showSearchableModelPickerDialog(
                        context = ctx,
                        scope = viewLifecycleOwner.lifecycleScope,
                        providerId = "opencode"
                    ) { selectedModel ->
                        agents.setProvider("opencode")
                        agents.setAgent(selectedModel)
                        aiAgent.setProvider("opencode")
                        aiAgent.reinitializeWithSelectedModel()
                        registryManager.setActiveProviderAndModel("opencode", selectedModel)
                        showSnackbar("Selected model: $selectedModel on OpenCode / Zen")
                    }
                }

                val freeRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (10 * density).toInt(), 0, (4 * density).toInt())
                }
                freeRow.addView(QuotaRingView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams((22 * density).toInt(), (22 * density).toInt()).apply {
                        marginEnd = (10 * density).toInt()
                    }
                    bindFromUsage(usedPercent = 0f, isExhausted = false, isRateLimited = false, isHealthyUnknown = false)
                })
                freeRow.addView(TextView(ctx).apply {
                    val isOcReady = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx).isReady()
                    text = if (isOcReady) {
                        "OpenCode Built-in Free Models Active · No API key required. Tap '+ Sign In' to connect an OpenCode account."
                    } else {
                        "Install OpenCode in Chat engine bar or tap '+ Sign In' to connect your OpenCode account."
                    }
                    textSize = 12f
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                freeRow.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "Models"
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
                    setOnClickListener { openOpenCodeModelPicker() }
                })
                cardContent.addView(freeRow)

                val ocCredsHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                cardContent.addView(ocCredsHost)
                if (com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx).isReady()) {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val creds = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx)
                            .fetchCredentials().getOrNull().orEmpty()
                            .filter { it.integrationId.equals("opencode", ignoreCase = true) }
                        withContext(Dispatchers.Main) {
                            if (!isAdded || creds.isEmpty()) return@withContext
                            for (cred in creds) {
                                val cCard = MaterialCardView(ctx).apply {
                                    radius = 8 * density
                                    strokeWidth = (1 * density).toInt()
                                    strokeColor = if (cred.active) android.graphics.Color.parseColor("#1F4A2E") else android.graphics.Color.parseColor("#282E3A")
                                    setCardBackgroundColor(android.graphics.Color.parseColor("#0D0F12"))
                                    cardElevation = 0f
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                        topMargin = (6 * density).toInt()
                                        bottomMargin = (6 * density).toInt()
                                    }
                                }
                                val innerCred = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.VERTICAL
                                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                                }
                                val topCredRow = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                                }
                                topCredRow.addView(QuotaRingView(ctx).apply {
                                    layoutParams = LinearLayout.LayoutParams((24 * density).toInt(), (24 * density).toInt()).apply { marginEnd = (10 * density).toInt() }
                                    bindFromUsage(usedPercent = null, isExhausted = false, isRateLimited = false, isHealthyUnknown = true)
                                })
                                val credTitle = if (cred.email.isNotBlank()) {
                                    "${cred.integrationId} · ${EmailMasker.formatEmailForDisplay(ctx, cred.email)}"
                                } else {
                                    "${cred.integrationId} · ${cred.label}"
                                }
                                topCredRow.addView(TextView(ctx).apply {
                                    text = credTitle
                                    textSize = 13.5f
                                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
                                    maxLines = 1
                                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                topCredRow.addView(TextView(ctx).apply {
                                    text = "${cred.integrationId.uppercase()} ${cred.type.uppercase()}"
                                    textSize = 10f
                                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                                    setTextColor(android.graphics.Color.parseColor("#10B981"))
                                    setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
                                    setBackgroundResource(R.drawable.bg_code_tag)
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                        marginStart = (6 * density).toInt()
                                    }
                                })
                                innerCred.addView(topCredRow)

                                val bottomCredRow = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                        topMargin = (6 * density).toInt()
                                    }
                                }
                                bottomCredRow.addView(TextView(ctx).apply {
                                    text = if (cred.active) {
                                        "● Active · ${cred.label} · Ready"
                                    } else {
                                        "○ Standby · ${cred.label} · Ready"
                                    }
                                    textSize = 11.5f
                                    setTextColor(
                                        if (cred.active) android.graphics.Color.parseColor("#3FB950")
                                        else android.graphics.Color.parseColor("#9AA3B2")
                                    )
                                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                })

                                val credBtns = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                }
                                credBtns.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                                    text = "Models"
                                    textSize = 11f
                                    cornerRadius = (8 * density).toInt()
                                    insetTop = 0
                                    insetBottom = 0
                                    minWidth = 0
                                    minimumWidth = 0
                                    setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (30 * density).toInt())
                                    setOnClickListener { openOpenCodeModelPicker() }
                                })
                                if (!cred.active) {
                                    credBtns.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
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
                                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                                com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx).activateCredential(cred.id)
                                                withContext(Dispatchers.Main) {
                                                    if (isAdded) {
                                                        renderAccountCards()
                                                        showSnackbar("Active OpenCode account set to ${cred.label}")
                                                    }
                                                }
                                            }
                                        }
                                    })
                                }
                                credBtns.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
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
                                        var rmDlg: androidx.appcompat.app.AlertDialog? = null
                                        val rShell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
                                        rShell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                                            ctx,
                                            "Remove Account?",
                                            "Disconnect $credTitle from OpenCode"
                                        ) { rmDlg?.dismiss() })
                                        val rBtns = LinearLayout(ctx).apply {
                                            orientation = LinearLayout.HORIZONTAL
                                            gravity = Gravity.END
                                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                                topMargin = (14 * density).toInt()
                                            }
                                        }
                                        val rCancel = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") { rmDlg?.dismiss() }
                                        rCancel.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (38 * density).toInt()).apply {
                                            marginEnd = (8 * density).toInt()
                                        }
                                        val rOut = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Remove", danger = true) {
                                            rmDlg?.dismiss()
                                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                                com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx).removeCredential(cred.id)
                                                withContext(Dispatchers.Main) {
                                                    if (isAdded) {
                                                        renderAccountCards()
                                                        showSnackbar("Removed $credTitle from OpenCode")
                                                    }
                                                }
                                            }
                                        }
                                        rBtns.addView(rCancel)
                                        rBtns.addView(rOut)
                                        rShell.addView(rBtns)
                                        rmDlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, rShell, 0.88f)
                                    }
                                })
                                bottomCredRow.addView(credBtns)
                                innerCred.addView(bottomCredRow)
                                cCard.addView(innerCred)
                                ocCredsHost.addView(cCard)
                            }
                        }
                    }
                }

                if (openCodeKeys.isNotEmpty()) {
                    val nowMs = System.currentTimeMillis()
                    for ((idx, entry) in openCodeKeys.withIndex()) {
                        val isCooldown = entry.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.RATE_LIMITED && entry.cooldownUntilMs > nowMs
                        val isBad = entry.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.INVALID || entry.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.EXHAUSTED
                        val kCard = MaterialCardView(ctx).apply {
                            radius = 8 * density
                            strokeWidth = (1 * density).toInt()
                            strokeColor = if (entry.isActive) android.graphics.Color.parseColor("#1F4A2E") else android.graphics.Color.parseColor("#282E3A")
                            setCardBackgroundColor(android.graphics.Color.parseColor("#0D0F12"))
                            cardElevation = 0f
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = (6 * density).toInt()
                                bottomMargin = (4 * density).toInt()
                            }
                        }
                        val kCol = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                        }
                        val top = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(QuotaRingView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams((22 * density).toInt(), (22 * density).toInt()).apply { marginEnd = (10 * density).toInt() }
                            bindFromUsage(usedPercent = null, isExhausted = isBad, isRateLimited = isCooldown, isHealthyUnknown = !isBad && !isCooldown)
                        })
                        val labelCol = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        labelCol.addView(TextView(ctx).apply {
                            text = "Key ${idx + 1} · ${entry.maskedPreview}" + if (entry.isActive) " (Active)" else ""
                            textSize = 13f
                            typeface = android.graphics.Typeface.DEFAULT_BOLD
                            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
                        })
                        labelCol.addView(TextView(ctx).apply {
                            text = when {
                                isBad -> "Invalid / Exhausted"
                                isCooldown -> "HTTP 429 cooldown · ${keyPoolMgr.formatCooldownRemaining(entry.cooldownUntilMs)}"
                                else -> "Ready · Switches only on HTTP 429"
                            }
                            textSize = 11f
                            setTextColor(if (isBad || isCooldown) android.graphics.Color.parseColor("#F85149") else android.graphics.Color.parseColor("#3FB950"))
                        })
                        top.addView(labelCol)
                        kCol.addView(top)

                        val actions = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.END
                            setPadding(0, (6 * density).toInt(), 0, 0)
                        }
                        if (!entry.isActive) {
                            actions.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Set Active", heightDp = 28) {
                                keyPoolMgr.setActiveKey("opencode", entry.id)
                                renderAccountCards()
                            }.apply {
                                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (28 * density).toInt()).apply { marginEnd = (6 * density).toInt() }
                            })
                        }
                        actions.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Models", heightDp = 28) {
                            openOpenCodeModelPicker()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (28 * density).toInt()).apply { marginEnd = (6 * density).toInt() }
                        })
                        actions.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Remove", heightDp = 28) {
                            keyPoolMgr.removeKey("opencode", entry.id)
                            renderAccountCards()
                        })
                        kCol.addView(actions)
                        kCard.addView(kCol)
                        cardContent.addView(kCard)
                    }
                }

                val bottomActionRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }
                val selectOcModelsBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                    text = "Select ${p.name} Models"
                    textSize = 11.5f
                    setOnClickListener { openOpenCodeModelPicker() }
                }
                bottomActionRow.addView(selectOcModelsBtn)
                cardContent.addView(bottomActionRow)

                card.addView(cardContent)
                accountCardsContainer.addView(card)
                continue
            }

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

                    // Top Row: Red/Green QuotaRingView, Email, Plan Pill
                    val topRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    }

                    val isAntigravityProvider = (p.id == "antigravity" || p.id == "agy")
                    val nowMs = System.currentTimeMillis()
                    val isActiveCooldown = acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > nowMs

                    val ringView = QuotaRingView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams((24 * density).toInt(), (24 * density).toInt()).apply {
                            marginEnd = (10 * density).toInt()
                        }
                        if (isAntigravityProvider) {
                            bindFromUsage(
                                usedPercent = null,
                                isExhausted = acc.status == OAuthAccountStatus.EXPIRED,
                                isRateLimited = isActiveCooldown,
                                isHealthyUnknown = !isActiveCooldown && acc.status != OAuthAccountStatus.EXPIRED
                            )
                        } else {
                            bindFromUsage(
                                usedPercent = acc.usedPercent,
                                isExhausted = acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED || acc.status == OAuthAccountStatus.EXPIRED,
                                isRateLimited = acc.status == OAuthAccountStatus.RATE_LIMITED,
                                isHealthyUnknown = acc.usedPercent == null && !acc.isQuotaExhausted && acc.status == OAuthAccountStatus.HEALTHY
                            )
                        }
                    }
                    topRow.addView(ringView)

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
                        if (isAntigravityProvider) {
                            val remLabel = if (isActiveCooldown) {
                                val remSec = ((acc.cooldownUntilMs - nowMs) / 1000L).coerceAtLeast(1L)
                                when {
                                    remSec >= 3600L -> "${remSec / 3600L}h ${(remSec % 3600L) / 60L}m"
                                    remSec >= 60L -> "${remSec / 60L}m"
                                    else -> "${remSec}s"
                                }
                            } else ""
                            text = when {
                                acc.status == OAuthAccountStatus.EXPIRED -> "⚠️ Session Expired"
                                isActiveCooldown -> "⏳ Rate limited · Cooldown $remLabel"
                                acc.isActive -> "● Active · ${OAuthAccountRegistry.ANTIGRAVITY_READY_SUMMARY}"
                                else -> "○ Standby · ${OAuthAccountRegistry.ANTIGRAVITY_READY_SUMMARY}"
                            }
                            textSize = 11.5f
                            setTextColor(when {
                                acc.status == OAuthAccountStatus.EXPIRED -> android.graphics.Color.parseColor("#F85149")
                                isActiveCooldown -> android.graphics.Color.parseColor("#F85149")
                                acc.isActive -> android.graphics.Color.parseColor("#3FB950")
                                else -> android.graphics.Color.parseColor("#3FB950")
                            })
                        } else {
                            val quotaNote = acc.usageSummary.takeIf { it.isNotBlank() }
                                ?: acc.usedPercent?.let { "${((1f - it) * 100f).toInt().coerceIn(0, 100)}% Remaining" }
                            text = when {
                                acc.status == OAuthAccountStatus.EXPIRED -> "⚠️ Session Expired"
                                acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED ->
                                    if (quotaNote != null) "⚠️ $quotaNote" else "⚠️ Quota Exhausted"
                                acc.status == OAuthAccountStatus.RATE_LIMITED -> {
                                    val remSec = ((acc.cooldownUntilMs - nowMs) / 1000L).coerceAtLeast(1L)
                                    val remLabel = if (remSec >= 60L) "${remSec / 60L}m" else "${remSec}s"
                                    "⏳ 429 Cooldown $remLabel"
                                }
                                acc.status == OAuthAccountStatus.UNKNOWN ->
                                    quotaNote ?: "Quota unavailable · Tap Refresh"
                                acc.isActive -> if (quotaNote != null) "● Active · $quotaNote" else "● Active Session"
                                else -> if (quotaNote != null) "○ Standby · $quotaNote" else "○ Standby Account"
                            }
                            textSize = 11.5f
                            setTextColor(when {
                                acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED || acc.status == OAuthAccountStatus.EXPIRED ->
                                    android.graphics.Color.parseColor("#F85149")
                                acc.status == OAuthAccountStatus.RATE_LIMITED ->
                                    android.graphics.Color.parseColor("#D29922")
                                acc.status == OAuthAccountStatus.UNKNOWN ->
                                    android.graphics.Color.parseColor("#9AA3B2")
                                acc.isActive ->
                                    android.graphics.Color.parseColor("#3FB950")
                                else ->
                                    android.graphics.Color.parseColor("#9AA3B2")
                            })
                        }
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    if (isAntigravityProvider && isActiveCooldown) {
                        statusTv.isClickable = true
                        statusTv.setOnClickListener {
                            registry.unmarkQuotaExhausted(acc.id)
                            renderAccountCards()
                            showSnackbar("Reset Antigravity account to Ready")
                        }
                    }
                    statusTv.setOnLongClickListener {
                        val diagText = if (isAntigravityProvider) {
                            "Provider: ${p.name}\nStatus: ${if (isActiveCooldown) "RATE_LIMITED" else "HEALTHY (Ready)"}\nMode: Request-driven (switches only on HTTP 429; zero remote quota polling)"
                        } else {
                            "Provider: ${p.name}\nStatus: ${acc.status.name}\nSummary: ${acc.usageSummary.ifBlank { "Not probed yet — tap Refresh Quotas" }}"
                        }
                        androidx.appcompat.app.AlertDialog.Builder(ctx)
                            .setTitle("Account Status Diagnostics")
                            .setMessage(diagText)
                            .setPositiveButton("OK", null)
                            .show()
                        true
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
                                registryManager.setActiveProviderAndModel(p.id, selectedModel)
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
                            registryManager.setActiveProviderAndModel(p.id, selectedModel)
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

    private fun renderMcpServers() { mcpSkillsController?.renderMcpServers() }
    private fun showAddMcpServerDialog() { mcpSkillsController?.showAddMcpServerDialog() }
    private fun showEditMcpConfigJsonDialog() { mcpSkillsController?.showEditMcpConfigJsonDialog() }
    private fun renderSkills() { mcpSkillsController?.renderSkills() }
    private fun showAddSkillDialog() { mcpSkillsController?.showAddSkillDialog() }
    private fun showProviderCatalogBrowserDialog() {
        catalogController?.showProviderCatalogBrowserDialog(context ?: return, viewLifecycleOwner.lifecycleScope) { isAdded }
    }

    override fun onDestroyView() {
        catalogController?.release()
        catalogController = null
        mcpSkillsController?.release()
        mcpSkillsController = null
        removeFailedCustomBtn = null
        stopCompletionStateMonitoring()
        super.onDestroyView()
    }

    companion object {
        const val ARG_INITIAL_TAB = "initial_tab"
    }
}
