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
import com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import android.content.res.ColorStateList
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
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.ui.design.ShimmerPlaceholderView
import com.tom.rv2ide.ui.design.ThemePreferenceManager
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.eventbus.events.preferences.PreferenceChangeEvent
import org.greenrobot.eventbus.EventBus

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
    private var predictionPrefsController: com.tom.rv2ide.artificial.completion.AICodePredictionPrefsController? = null
    private var savedEditBtnBgTint: ColorStateList? = null
    private var savedEditBtnTextColors: ColorStateList? = null
    private var savedAddBtnBgTint: ColorStateList? = null
    private var savedAddBtnTextColors: ColorStateList? = null
    private var savedAddBtnIconTint: ColorStateList? = null
    private var savedTestBtnBgTint: ColorStateList? = null
    private var savedTestBtnTextColors: ColorStateList? = null
    private var backgroundCloningToggle: MaterialSwitch? = null
    private var backgroundCloningSummaryText: TextView? = null
    private lateinit var activityStyleSummaryText: TextView
    private lateinit var activityStyleSelectorBtn: MaterialButton
    private var backupModelSummaryText: TextView? = null
    private var backupModelSelectorBtn: MaterialButton? = null
    private var masterVisionBridgeToggle: MaterialSwitch? = null
    private var masterVisionBridgeSummaryText: TextView? = null
    private var visionBridgeSubOptionsContainer: LinearLayout? = null
    private var visionBridgeSummaryText: TextView? = null
    private var visionBridgeSelectorBtn: MaterialButton? = null
    private var autoVisionBridgeToggle: MaterialSwitch? = null
    private var autoVisionBridgeSummaryText: TextView? = null
    private var forceVisionBridgeToggle: MaterialSwitch? = null
    private var forceVisionBridgeSummaryText: TextView? = null
    private var manageRulesBtn: MaterialButton? = null
    private var rulesSummaryText: TextView? = null
    private var secretGuardToggle: MaterialSwitch? = null
    private var secretGuardSummaryText: TextView? = null
    private var editAcsIgnoreBtn: MaterialButton? = null
    private var btnRunSelfDiagnostics: MaterialButton? = null
    private var isRefreshingAccounts = false
    private lateinit var currentProviderText: MaterialTextView
    private lateinit var currentModelText: MaterialTextView

    private lateinit var preferencesTabLayout: TabLayout
    private lateinit var containerApiProviders: LinearLayout
    private var cardApiProvidersContent: LinearLayout? = null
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
        updateProviderActionButtonsState()
        updateCurrentStatus()
        updateWebSearchStatusDisplay()
        syncCodeCompletionToggle()
        updateActivityStyleUi()
        predictionPrefsController?.syncCopyButtonVisibility()
        syncMaxAiSuggestionsControl?.invoke()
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
        cardApiProvidersContent = view.findViewById(R.id.cardApiProvidersContent)
        containerAccountLogin = view.findViewById(R.id.containerAccountLogin)

        val codePredHeader = view.findViewById<View>(R.id.codePredictionHeader)
        val codePredBody = view.findViewById<View>(R.id.codePredictionCardBody)
        val codePredChevron = view.findViewById<android.widget.ImageView>(R.id.ivCodePredictionChevron)
        codePredHeader?.setOnClickListener {
            val body = codePredBody ?: return@setOnClickListener
            val expand = body.visibility != View.VISIBLE
            body.visibility = if (expand) View.VISIBLE else View.GONE
            codePredChevron?.animate()?.rotation(if (expand) 90f else 0f)?.setDuration(140L)?.start()
        }

        predictionPrefsController = com.tom.rv2ide.artificial.completion.AICodePredictionPrefsController(
            context = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            rootView = view,
            notifyUser = ::showSnackbar,
        ).also { it.bind() }
        setupMaxAiSuggestionsControl(view)

        val advHeader = view.findViewById<View>(R.id.advancedSettingsHeader)
        val advBody = view.findViewById<View>(R.id.advancedSettingsBody)
        val advChevron = view.findViewById<android.widget.ImageView>(R.id.ivAdvancedSettingsChevron)
        advHeader?.setOnClickListener {
            val body = advBody ?: return@setOnClickListener
            val expand = body.visibility != View.VISIBLE
            body.visibility = if (expand) View.VISIBLE else View.GONE
            advChevron?.animate()?.rotation(if (expand) 90f else 0f)?.setDuration(140L)?.start()
        }
        setupSectionResetButtons(view)
        updateAccountsHubSubtitleCopy(containerAccountLogin)
        installProviderKeyLookup(requireContext())
        val devHeader = view.findViewById<View>(R.id.developerOptionsHeader)
        val devBody = view.findViewById<View>(R.id.developerOptionsBody)
        val devChevron = view.findViewById<android.widget.ImageView>(R.id.ivDeveloperOptionsChevron)
        devHeader?.setOnClickListener {
            val body = devBody ?: return@setOnClickListener
            val expand = body.visibility != View.VISIBLE
            body.visibility = if (expand) View.VISIBLE else View.GONE
            devChevron?.animate()?.rotation(if (expand) 90f else 0f)?.setDuration(140L)?.start()
        }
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
        masterVisionBridgeToggle = view.findViewById(R.id.masterVisionBridgeToggle)
        masterVisionBridgeSummaryText = view.findViewById(R.id.masterVisionBridgeSummaryText)
        visionBridgeSubOptionsContainer = view.findViewById(R.id.visionBridgeSubOptionsContainer)
        visionBridgeSummaryText = view.findViewById(R.id.visionBridgeSummaryText)
        visionBridgeSelectorBtn = view.findViewById(R.id.visionBridgeSelectorBtn)
        autoVisionBridgeToggle = view.findViewById(R.id.autoVisionBridgeToggle)
        autoVisionBridgeSummaryText = view.findViewById(R.id.autoVisionBridgeSummaryText)
        forceVisionBridgeToggle = view.findViewById(R.id.forceVisionBridgeToggle)
        forceVisionBridgeSummaryText = view.findViewById(R.id.forceVisionBridgeSummaryText)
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

    private fun installProviderKeyLookup(ctx: Context) {
        val appCtx = ctx.applicationContext
        CursedDialogHelper.providerKeyLookup = lookup@{ lookupCtx, hintOrTitle, maskedOrLabel ->
            val targetCtx = lookupCtx.applicationContext ?: appCtx
            val parts = hintOrTitle.split("|", limit = 2)
            val titleHint = parts.getOrNull(0)?.trim().orEmpty()
            val urlHint = parts.getOrNull(1)?.trim().orEmpty()
            val mgr = ProviderRegistryManager.getInstance(targetCtx)
            val matchedProfile = mgr.getAllProfiles().firstOrNull { p ->
                (urlHint.isNotEmpty() && p.baseUrl.equals(urlHint, ignoreCase = true)) ||
                    (titleHint.isNotEmpty() && p.displayName.equals(titleHint, ignoreCase = true)) ||
                    (titleHint.isNotEmpty() && p.id.equals(titleHint, ignoreCase = true))
            }
            val provId = matchedProfile?.id ?: agents.getProvider()
            val poolMgr = ProviderKeyPoolManager.getInstance(targetCtx)
            val keys = poolMgr.getKeys(provId)
            if (!maskedOrLabel.isNullOrBlank() && keys.isNotEmpty()) {
                val byMask = keys.firstOrNull { maskedOrLabel.contains(it.maskedPreview) }
                if (byMask != null) {
                    return@lookup poolMgr.getPlaintextKey(provId, byMask.id)
                }
                val idxMatch = Regex("API Key\\s+(\\d+)").find(maskedOrLabel)
                val idx = idxMatch?.groupValues?.getOrNull(1)?.toIntOrNull()?.minus(1)
                if (idx != null && idx in keys.indices) {
                    return@lookup poolMgr.getPlaintextKey(provId, keys[idx].id)
                }
            }
            val activePair = poolMgr.getActiveHealthyKey(provId)
                ?: poolMgr.getActiveEntry(provId)?.let { e -> poolMgr.getPlaintextKey(provId, e.id)?.let { Pair(e, it) } }
            activePair?.second?.takeIf { it.isNotBlank() }
                ?: SecureKeyStore.getProviderApiKey(targetCtx, provId)
        }
    }

    private fun hasSignedInOpenCodeOAuth(ctx: Context): Boolean {
        val ocCreds = runCatching { OpenCodeAuthClient.getInstance(ctx).getCachedCredentials() }.getOrDefault(emptyList())
        if (ocCreds.isNotEmpty()) return true
        val oauthReg = OAuthAccountRegistry.getInstance(ctx)
        return oauthReg.getAccounts("opencode").isNotEmpty() ||
            oauthReg.getAccounts("opencode_zen").isNotEmpty() ||
            oauthReg.getAccounts("opencode-zen").isNotEmpty()
    }

    private fun isAccountLoginProvider(profile: ProviderProfile?): Boolean {
        val ctx = context ?: return false
        val rawId = (profile?.id ?: agents.getProvider()).trim()
        val lower = rawId.lowercase()
        val oauthReg = OAuthAccountRegistry.getInstance(ctx)
        val keyPoolMgr = ProviderKeyPoolManager.getInstance(ctx)
        val hasApiKey = keyPoolMgr.getKeys(rawId).isNotEmpty() ||
            !SecureKeyStore.getProviderApiKey(ctx, rawId).isNullOrBlank()
        return when {
            lower == "antigravity" || lower == "agy" ||
                lower == "google-antigravity" || lower == "google_antigravity" ||
                lower == "antigravity_oauth" -> true
            lower == "chatgpt_oauth" || lower == "codex_oauth" -> true
            lower == "opencode" || lower == "opencode_zen" || lower == "opencode-zen" ->
                hasSignedInOpenCodeOAuth(ctx) || !hasApiKey
            lower == "openai" || lower == "chatgpt" ->
                !hasApiKey || oauthReg.getAccounts("openai").isNotEmpty()
            else ->
                oauthReg.getAccounts(rawId).isNotEmpty() && !hasApiKey
        }
    }

    private var accountLoginShortcutBanner: LinearLayout? = null
    private var syncMaxAiSuggestionsControl: (() -> Unit)? = null

    private fun setupMaxAiSuggestionsControl(rootView: View) {
        val count3 = rootView.findViewById<View>(R.id.predCount3Btn) ?: return
        val buttonRow = count3.parent as? ViewGroup ?: return
        val section = buttonRow.parent as? ViewGroup ?: return
        buttonRow.visibility = View.GONE

        val ctx = requireContext()
        val d = resources.displayMetrics.density
        val tag = "max_ai_suggestions_slider_v2"
        if (section.findViewWithTag<View>(tag) != null) return

        fun readCount(): Int {
            val prefs = ctx.applicationContext.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
            return prefs.getInt("pred_max_suggestions", 10).coerceIn(1, 50)
        }

        fun persistCount(value: Int) {
            val clamped = value.coerceIn(1, 50)
            ctx.applicationContext.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
                .edit()
                .putInt("pred_max_suggestions", clamped)
                .apply()
            val cur = com.tom.rv2ide.artificial.completion.AICodePredictionStore.loadConfig(ctx)
            if (cur.maxAiSuggestions != clamped) {
                com.tom.rv2ide.artificial.completion.AICodePredictionStore.saveConfig(
                    ctx,
                    cur.copy(maxAiSuggestions = clamped),
                )
            }
            com.tom.rv2ide.app.BaseApplication.getBaseInstance().prefManager
                .putInt("pred_max_suggestions", clamped)
        }

        val wrapper = LinearLayout(ctx).apply {
            this.tag = tag
            orientation = LinearLayout.VERTICAL
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = DesignTokens.roundedSurface(
                ctx,
                DesignTokens.surface(ctx),
                DesignTokens.border(ctx),
                cornerDp = 10,
                strokeDp = 1,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (6 * d).toInt()
            }
        }

        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hintTv = TextView(ctx).apply {
            text = "Range 1–50 suggestions"
            textSize = 11.5f
            setTextColor(DesignTokens.textSecondary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badgeTv = TextView(ctx).apply {
            textSize = 12f
            setTextColor(DesignTokens.onAccent(ctx))
            setPadding((10 * d).toInt(), (3 * d).toInt(), (10 * d).toInt(), (3 * d).toInt())
            background = DesignTokens.roundedSurface(
                ctx,
                DesignTokens.accent(ctx),
                DesignTokens.accent(ctx),
                cornerDp = 8,
                strokeDp = 0,
            )
        }
        topRow.addView(hintTv)
        topRow.addView(badgeTv)

        val controlsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = (6 * d).toInt() }
        }
        val minusBtn = CursedDialogHelper.createPillButton(
            ctx, "-", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 30
        ) {}
        val plusBtn = CursedDialogHelper.createPillButton(
            ctx, "+", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 30
        ) {}
        val seekBar = android.widget.SeekBar(ctx).apply {
            max = 49
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (6 * d).toInt()
                marginEnd = (6 * d).toInt()
            }
        }

        fun applyVal(v: Int, save: Boolean) {
            val clamped = v.coerceIn(1, 50)
            badgeTv.text = "$clamped"
            if (seekBar.progress != clamped - 1) {
                seekBar.progress = clamped - 1
            }
            if (save) persistCount(clamped)
        }

        applyVal(readCount(), save = false)
        minusBtn.setOnClickListener { applyVal(readCount() - 1, save = true) }
        plusBtn.setOnClickListener { applyVal(readCount() + 1, save = true) }
        seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val c = (progress + 1).coerceIn(1, 50)
                badgeTv.text = "$c"
                if (fromUser) persistCount(c)
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        })

        controlsRow.addView(minusBtn)
        controlsRow.addView(seekBar)
        controlsRow.addView(plusBtn)
        wrapper.addView(topRow)
        wrapper.addView(controlsRow)

        val insertAt = (section.indexOfChild(buttonRow) + 1).coerceAtMost(section.childCount)
        section.addView(wrapper, insertAt)
        syncMaxAiSuggestionsControl = { applyVal(readCount(), save = false) }
    }

    private fun ensureAccountLoginShortcutBanner(ctx: Context): LinearLayout {
        accountLoginShortcutBanner?.let { return it }
        val d = resources.displayMetrics.density
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * d).toInt(), (9 * d).toInt(), (12 * d).toInt(), (9 * d).toInt())
            background = DesignTokens.roundedSurface(
                ctx,
                DesignTokens.surface(ctx),
                DesignTokens.border(ctx),
                cornerDp = 10,
                strokeDp = 1,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (8 * d).toInt()
                bottomMargin = (4 * d).toInt()
            }
            setOnClickListener {
                preferencesTabLayout.getTabAt(1)?.select()
            }
        }
        val statusTv = TextView(ctx).apply {
            tag = "oauth_shortcut_text"
            textSize = 12f
            setTextColor(DesignTokens.textSecondary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val linkTv = TextView(ctx).apply {
            text = "Accounts →"
            textSize = 12f
            setTextColor(DesignTokens.accent(ctx))
            setPadding((8 * d).toInt(), 0, 0, 0)
        }
        row.addView(statusTv)
        row.addView(linkTv)

        val host = cardApiProvidersContent ?: containerApiProviders
        val anchorIdx = host.indexOfChild(modelDiscoveryStatusText)
        val insertIdx = if (anchorIdx >= 0) anchorIdx + 1 else host.childCount
        host.addView(row, insertIdx.coerceIn(0, host.childCount))
        accountLoginShortcutBanner = row
        return row
    }

    private fun updateProviderActionButtonsState() {
        val ctx = context ?: return
        if (!::editProviderBtn.isInitialized || !::addProviderBtn.isInitialized || !::testProviderBtn.isInitialized) return
        if (savedEditBtnBgTint == null) {
            savedEditBtnBgTint = editProviderBtn.backgroundTintList
            savedEditBtnTextColors = editProviderBtn.textColors
            savedAddBtnBgTint = addProviderBtn.backgroundTintList
            savedAddBtnTextColors = addProviderBtn.textColors
            savedAddBtnIconTint = addProviderBtn.iconTint
            savedTestBtnBgTint = testProviderBtn.backgroundTintList
            savedTestBtnTextColors = testProviderBtn.textColors
        }
        val currentId = agents.getProvider()
        val profile = registryManager.getProfile(currentId)
        val isAccountLogin = isAccountLoginProvider(profile)
        val allowOverride = CursedDialogHelper.isAllowConfigureForAccountLogin(ctx)
        val hideManualForOAuth = isAccountLogin && !allowOverride

        val providerButtonsRow = editProviderBtn.parent as? View
        val modelButtonsRow =
            if (::fetchModelsBtn.isInitialized) fetchModelsBtn.parent as? View else null

        if (hideManualForOAuth) {
            editProviderBtn.visibility = View.GONE
            addProviderBtn.visibility = View.GONE
            testProviderBtn.visibility = View.GONE
            providerButtonsRow?.visibility = View.GONE

            // Keep Fetch Models permanently visible and functional for OAuth providers too
            modelButtonsRow?.visibility = View.VISIBLE
            if (::fetchModelsBtn.isInitialized) {
                fetchModelsBtn.visibility = View.VISIBLE
                fetchModelsBtn.isEnabled = true
                fetchModelsBtn.isClickable = true
                (fetchModelsBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.marginEnd = 0
                    fetchModelsBtn.layoutParams = lp
                }
            }
            if (::searchModelsBtn.isInitialized) searchModelsBtn.visibility = View.GONE

            val banner = ensureAccountLoginShortcutBanner(ctx)
            val label = banner.findViewWithTag<TextView>("oauth_shortcut_text")
            val displayName = profile?.displayName ?: currentId
            label?.text = "Account login active ($displayName) · Manage in Accounts tab"
            banner.visibility = View.VISIBLE
        } else {
            providerButtonsRow?.visibility = View.VISIBLE
            modelButtonsRow?.visibility = View.VISIBLE
            accountLoginShortcutBanner?.visibility = View.GONE

            editProviderBtn.visibility = View.VISIBLE
            editProviderBtn.isEnabled = true
            editProviderBtn.isClickable = true
            editProviderBtn.alpha = 1.0f
            editProviderBtn.backgroundTintList = savedEditBtnBgTint
            savedEditBtnTextColors?.let { editProviderBtn.setTextColor(it) }

            addProviderBtn.visibility = View.VISIBLE
            addProviderBtn.isEnabled = true
            addProviderBtn.isClickable = true
            addProviderBtn.alpha = 1.0f
            addProviderBtn.backgroundTintList = savedAddBtnBgTint
            savedAddBtnTextColors?.let { addProviderBtn.setTextColor(it) }
            addProviderBtn.iconTint = savedAddBtnIconTint

            testProviderBtn.visibility = View.VISIBLE
            testProviderBtn.isEnabled = true
            testProviderBtn.isClickable = true
            testProviderBtn.alpha = 1.0f
            testProviderBtn.backgroundTintList = savedTestBtnBgTint
            savedTestBtnTextColors?.let { testProviderBtn.setTextColor(it) }

            if (::fetchModelsBtn.isInitialized) {
                fetchModelsBtn.visibility = View.VISIBLE
                fetchModelsBtn.isEnabled = true
                fetchModelsBtn.isClickable = true
                (fetchModelsBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.marginEnd = DesignTokens.dp(ctx, 6)
                    fetchModelsBtn.layoutParams = lp
                }
            }
            if (::searchModelsBtn.isInitialized) {
                searchModelsBtn.visibility = View.VISIBLE
                searchModelsBtn.isEnabled = true
                searchModelsBtn.isClickable = true
            }
        }
    }

    private fun formatProviderLabel(profile: ProviderProfile): String {
        val ctx = context
        val lower = profile.id.lowercase()
        val isOpenCode = lower == "opencode" || lower == "opencode_zen" || lower == "opencode-zen"
        val isAntigravity = lower == "antigravity" || lower == "agy" ||
            lower == "google-antigravity" || lower == "google_antigravity"
        val isOpenAi = lower == "openai" || lower == "chatgpt"
        val oauthReg = ctx?.let { OAuthAccountRegistry.getInstance(it) }
        val openCodeSignedIn = ctx != null && isOpenCode && hasSignedInOpenCodeOAuth(ctx)
        val openCodeReadyFree = ctx != null && isOpenCode &&
            runCatching { OpenCodeEngineManager.getInstance(ctx).isReady() }.getOrDefault(false) &&
            ProviderKeyPoolManager.getInstance(ctx).getKeys(profile.id).isEmpty()
        val oauthSignedIn = ctx != null && oauthReg != null && when {
            isAntigravity -> oauthReg.getAccounts("antigravity").isNotEmpty()
            isOpenAi -> oauthReg.getAccounts("openai").isNotEmpty()
            else -> oauthReg.getAccounts(profile.id).isNotEmpty()
        }

        val state = registryManager.getConnectionState(profile)
        val badge = when {
            openCodeSignedIn -> "Account Signed In"
            oauthSignedIn && state == ProviderConnectionStatus.KEY_REQUIRED -> "Account Signed In"
            oauthSignedIn && isAccountLoginProvider(profile) -> "Account Signed In"
            openCodeReadyFree && state == ProviderConnectionStatus.KEY_REQUIRED -> "Free Tier Ready"
            state == ProviderConnectionStatus.VERIFIED -> "Verified"
            state == ProviderConnectionStatus.CONFIGURED_UNTESTED -> "Untested"
            state == ProviderConnectionStatus.TEST_FAILED -> "Failed"
            else -> "Key Needed"
        }
        val cleanName = if (isOpenCode && profile.displayName.contains("OpenCode", ignoreCase = true)) {
            "OpenCode / Zen"
        } else {
            profile.displayName.replace(" (Native + Grounding)", " (Grounding)")
        }
        val starPrefix = if (registryManager.isFavoriteProvider(profile.id)) "* " else ""
        return "$starPrefix$cleanName · $badge"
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
            val host = cardApiProvidersContent ?: containerApiProviders
            val insertIdx = if (host.childCount >= 4) 4 else host.childCount
            host.addView(btn, insertIdx)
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
                updateProviderActionButtonsState()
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
            val ctx = context ?: return@setOnClickListener
            if (CursedDialogHelper.isCopyApiKeyButtonEnabled(ctx)) {
                openWebSearchSettingsWithCopy(ctx)
            } else {
                ProviderProfileDialogs.showWebSearchConfigDialog(
                    context = ctx,
                    scope = viewLifecycleOwner.lifecycleScope
                ) {
                    updateWebSearchStatusDisplay()
                    showSnackbar("Web search settings updated")
                }
            }
        }
    }

    private fun openWebSearchSettingsWithCopy(ctx: Context) {
        val currentCfg = webSearchManager.getConfig()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dlg: androidx.appcompat.app.AlertDialog? = null
        val shell = CursedDialogHelper.createDialogShell(ctx, 18)
        shell.addView(CursedDialogHelper.createHeader(ctx, "Web Search & Grounding Tools") { dlg?.dismiss() })

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(10)
                bottomMargin = px(10)
            }
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val enabledCheck = android.widget.CheckBox(ctx).apply {
            text = "Enable Live Web Search & URL Fetching Tools"
            isChecked = currentCfg.enabled
        }
        body.addView(enabledCheck)

        val types = com.tom.rv2ide.artificial.tools.SearchProviderType.entries
        val typeSpinner = android.widget.Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, types.map { it.displayName })
            setSelection(types.indexOf(currentCfg.providerType).coerceAtLeast(0))
        }
        body.addView(TextView(ctx).apply { text = "Web Search Provider"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        body.addView(typeSpinner)

        val existingSearchKey = webSearchManager.getSearchApiKey(currentCfg.providerType).orEmpty()
        val keyHint = if (existingSearchKey.isNotBlank()) "Saved API Key (leave blank to keep)" else "Enter Search API Key"
        body.addView(TextView(ctx).apply { text = "Search API Key"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })

        val keyRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchKeyInput = CursedDialogHelper.createInput(ctx, keyHint).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copySearchKeyBtn = CursedDialogHelper.createCompactCopyIconButton(ctx, "Copy Search API Key") {
            val selectedType = types[typeSpinner.selectedItemPosition]
            val secret = searchKeyInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: webSearchManager.getSearchApiKey(selectedType)
            CursedDialogHelper.copySecretToClipboard(ctx, "Search API Key", secret)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = px(6)
        }
        keyRow.addView(searchKeyInput)
        keyRow.addView(copySearchKeyBtn)
        body.addView(keyRow)

        body.addView(TextView(ctx).apply { text = "Custom Search Endpoint URL (optional)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val customUrlInput = CursedDialogHelper.createInput(ctx, "https://search.example.com/search", currentCfg.customEndpointUrl).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        body.addView(customUrlInput)

        val cleartextCheck = android.widget.CheckBox(ctx).apply {
            text = "Allow Cleartext HTTP for Custom Search Endpoint (LAN only)"
            isChecked = currentCfg.allowCleartextCustomEndpoint
        }
        body.addView(cleartextCheck)

        body.addView(TextView(ctx).apply { text = "Max Search Results (1 - 10)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val limitInput = CursedDialogHelper.createInput(ctx, "5", currentCfg.resultLimit.toString()).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        body.addView(limitInput)

        body.addView(TextView(ctx).apply { text = "Timeout (seconds, 5 - 60)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val timeoutInput = CursedDialogHelper.createInput(ctx, "15", currentCfg.timeoutSec.toString()).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        body.addView(timeoutInput)

        scroll.addView(body)
        shell.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 38) {
            dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = px(8) })
        btnRow.addView(CursedDialogHelper.createPillButton(ctx, "Save", CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 38) {
            val selectedType = types[typeSpinner.selectedItemPosition]
            val enteredKey = searchKeyInput.text?.toString()?.trim().orEmpty()
            if (enteredKey.isNotEmpty()) {
                webSearchManager.setSearchApiKey(selectedType, enteredKey)
            }
            val newCfg = com.tom.rv2ide.artificial.tools.WebSearchConfig(
                enabled = enabledCheck.isChecked,
                providerType = selectedType,
                customEndpointUrl = customUrlInput.text?.toString()?.trim().orEmpty(),
                allowCleartextCustomEndpoint = cleartextCheck.isChecked,
                resultLimit = limitInput.text?.toString()?.toIntOrNull()?.coerceIn(1, 10) ?: 5,
                timeoutSec = timeoutInput.text?.toString()?.toIntOrNull()?.coerceIn(5, 60) ?: 15
            )
            webSearchManager.saveConfig(newCfg)
            dlg?.dismiss()
            updateWebSearchStatusDisplay()
            showSnackbar("Web search settings updated")
        })
        shell.addView(btnRow)
        dlg = CursedDialogHelper.showCustomDialog(ctx, shell, 0.92f, softInputAdjustResize = true)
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
        updateProviderActionButtonsState()
    }

    private fun updateCurrentStatus() {
        val ctx = context ?: return
        val currentProvider = agents.getProvider()
        val currentModel = agents.getAgent()
        val profile = registryManager.getProfile(currentProvider)
        val lowerProv = currentProvider.lowercase()
        val isOpenCode = lowerProv == "opencode" || lowerProv == "opencode_zen" || lowerProv == "opencode-zen"
        val providerDisplayName = if (isOpenCode) "OpenCode / Zen" else (profile?.displayName ?: currentProvider)
        val cachedCount = registryManager.getCachedModels(currentProvider).size

        currentProviderText.text = providerDisplayName
        currentModelText.text = currentModel

        val oauthReg = OAuthAccountRegistry.getInstance(ctx)
        val openCodeSignedIn = isOpenCode && hasSignedInOpenCodeOAuth(ctx)
        val openCodeReadyFree = isOpenCode &&
            runCatching { OpenCodeEngineManager.getInstance(ctx).isReady() }.getOrDefault(false) &&
            ProviderKeyPoolManager.getInstance(ctx).getKeys(currentProvider).isEmpty()
        val hasOAuth = when {
            lowerProv == "antigravity" || lowerProv == "agy" ||
                lowerProv == "google-antigravity" || lowerProv == "google_antigravity" ->
                oauthReg.getAccounts("antigravity").isNotEmpty()
            lowerProv == "openai" || lowerProv == "chatgpt" ->
                oauthReg.getAccounts("openai").isNotEmpty()
            else -> oauthReg.getAccounts(currentProvider).isNotEmpty()
        }

        val connState = if (profile != null) registryManager.getConnectionState(profile) else ProviderConnectionStatus.CONFIGURED_UNTESTED
        val connBadge = when {
            openCodeSignedIn -> "Account Signed In"
            hasOAuth && isAccountLoginProvider(profile) -> "Account Signed In"
            openCodeReadyFree && connState == ProviderConnectionStatus.KEY_REQUIRED -> "Free Tier Ready"
            connState == ProviderConnectionStatus.VERIFIED -> "Verified (${profile?.lastConnectionTestLatencyMs}ms)"
            connState == ProviderConnectionStatus.CONFIGURED_UNTESTED -> "Configured (Untested)"
            connState == ProviderConnectionStatus.TEST_FAILED -> "Connection Failed"
            else -> "API Key Required"
        }

        val effectiveCaps = if (profile != null) registryManager.getEffectiveModelCapabilities(currentProvider, currentModel) else ModelCapabilities()
        val toolsLabel = when (effectiveCaps.supportsToolCalling) {
            TriStateCapability.SUPPORTED -> "Tools: Yes"
            TriStateCapability.UNSUPPORTED -> "Tools: No"
            TriStateCapability.UNKNOWN -> "Tools: ?"
        }
        val streamLabel = if (profile?.streamingEnabled == true) "Stream: Yes" else "Stream: No"
        val groundingLabel = if (profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableGeminiNativeGrounding) "Grounding: On" else "Grounding: Off"

        val keyPoolCount = ProviderKeyPoolManager.getInstance(requireContext()).getKeys(currentProvider).size
        val keyPoolSuffix = if (keyPoolCount > 1) " · $keyPoolCount keys" else ""

        modelDiscoveryStatusText.setTextColor(DesignTokens.textSecondary(requireContext()))
        modelDiscoveryStatusText.text = buildString {
            append("$connBadge$keyPoolSuffix · $toolsLabel · $streamLabel · $groundingLabel")
            if (cachedCount > 0) {
                append(" · $cachedCount models cached")
            } else {
                append(" · Preset list")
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

            predictionPrefsController?.syncEnabled(isChecked)

            lifecycleScope.launch {
                applyCompletionStateChange(isChecked)
            }

            showSnackbar(if (isChecked) "AI code prediction enabled" else "AI code prediction disabled")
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

        val applyVisionBridgeMasterUi: (Boolean) -> Unit = { masterEnabled ->
            masterVisionBridgeSummaryText?.text = if (masterEnabled) {
                "Enabled — routes images through Vision Bridge for text-only models"
            } else {
                "Disabled — Vision Bridge bypassed; images sent directly/natively"
            }
            visionBridgeSubOptionsContainer?.visibility = if (masterEnabled) View.VISIBLE else View.GONE
            visionBridgeSubOptionsContainer?.alpha = if (masterEnabled) 1.0f else 0.45f
            visionBridgeSelectorBtn?.isEnabled = masterEnabled
            autoVisionBridgeToggle?.isEnabled = masterEnabled
            forceVisionBridgeToggle?.isEnabled = masterEnabled
            if (masterEnabled) {
                updateVisionBridgeUi()
            }
        }
        val masterVb = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(requireContext())
        masterVisionBridgeToggle?.isChecked = masterVb
        applyVisionBridgeMasterUi(masterVb)
        masterVisionBridgeToggle?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setVisionBridgeEnabled(c, isChecked)
            applyVisionBridgeMasterUi(isChecked)
            showSnackbar(
                if (isChecked) "Vision Bridge enabled"
                else "Vision Bridge disabled — images will be sent directly/natively"
            )
        }

        if (masterVb) {
            updateVisionBridgeUi()
        }
        visionBridgeSelectorBtn?.setOnClickListener {
            showVisionBridgePickerDialog()
        }

        val autoVb = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isAutoVisionBridgeEnabled(requireContext())
        autoVisionBridgeToggle?.isChecked = autoVb
        autoVisionBridgeSummaryText?.text = if (autoVb) {
            "Automatically analyzes images for text-only models (OpenCode, Hermes & CURSED)"
        } else {
            "Disabled — text-only models will reject image attachments instead of bridging"
        }
        autoVisionBridgeToggle?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setAutoVisionBridgeEnabled(c, isChecked)
            autoVisionBridgeSummaryText?.text = if (isChecked) {
                "Automatically analyzes images for text-only models (OpenCode, Hermes & CURSED)"
            } else {
                "Disabled — text-only models will reject image attachments instead of bridging"
            }
            showSnackbar(
                if (isChecked) "Auto Vision Bridge (for non-vision models) enabled"
                else "Auto Vision Bridge (for non-vision models) disabled"
            )
        }

        val forceVb = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isForceVisionBridgeOnVisionModels(requireContext())
        forceVisionBridgeToggle?.isChecked = forceVb
        forceVisionBridgeSummaryText?.text = if (forceVb) {
            "Forces Vision Bridge text extraction even for vision-capable models"
        } else {
            "Vision-capable models receive native images directly (Recommended)"
        }
        forceVisionBridgeToggle?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setForceVisionBridgeOnVisionModels(c, isChecked)
            forceVisionBridgeSummaryText?.text = if (isChecked) {
                "Forces Vision Bridge text extraction even for vision-capable models"
            } else {
                "Vision-capable models receive native images directly (Recommended)"
            }
            showSnackbar(
                if (isChecked) "Force Vision Bridge on Vision Models enabled"
                else "Force Vision Bridge on Vision Models disabled"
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
            showSnackbar(if (isChecked) "Secret Guard & .acsignore enabled" else "Secret Guard & .acsignore disabled")
        }
        editAcsIgnoreBtn?.setOnClickListener {
            showAcsIgnoreEditorDialog()
        }

        val devAllowCfgSwitch = view?.findViewById<MaterialSwitch>(R.id.devAllowConfigureAccountLoginToggle)
        val devCopyKeySwitch = view?.findViewById<MaterialSwitch>(R.id.devEnableCopyApiKeyBtnToggle)
        if (ctx != null) {
            devAllowCfgSwitch?.isChecked = CursedDialogHelper.isAllowConfigureForAccountLogin(ctx)
            devCopyKeySwitch?.isChecked = CursedDialogHelper.isCopyApiKeyButtonEnabled(ctx)
        }
        devAllowCfgSwitch?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            CursedDialogHelper.setAllowConfigureForAccountLogin(c, isChecked)
            updateProviderActionButtonsState()
            setupProviderDropdown()
            updateCurrentStatus()
            showSnackbar(
                if (isChecked) "Configure unlocked for Account-Login providers"
                else "Configure disabled for Account-Login providers"
            )
        }
        devCopyKeySwitch?.setOnCheckedChangeListener { _, isChecked ->
            val c = context ?: return@setOnCheckedChangeListener
            CursedDialogHelper.setCopyApiKeyButtonEnabled(c, isChecked)
            predictionPrefsController?.syncCopyButtonVisibility()
            showSnackbar(
                if (isChecked) "Copy API Key button enabled across dialogs"
                else "Copy API Key button hidden"
            )
        }
        updateProviderActionButtonsState()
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
            textSize = 14f
            typeface = DesignTokens.figtreeMedium(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (disableActive) {
            disableRow.addView(android.widget.ImageView(ctx).apply {
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_check)
                imageTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(ctx))
                layoutParams = LinearLayout.LayoutParams(px(16), px(16))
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
                textSize = 14f
                typeface = DesignTokens.figtreeMedium(ctx)
                setTextColor(DesignTokens.textPrimary(ctx))
            })
            tCol.addView(TextView(ctx).apply {
                text = if (isSelectedProv) "Current: ${currentBackup?.second}" else "Tap to choose backup model"
                textSize = 11.5f
                setTextColor(
                    if (isSelectedProv) DesignTokens.accent(ctx)
                    else DesignTokens.textSecondary(ctx)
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
            val vbMgr = com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx)
            val cached = vbMgr.getCachedBestCandidateOrNull()
            visionBridgeSummaryText?.text = if (cached != null) {
                "Auto (${cached.profile.displayName} · ${cached.modelId})"
            } else {
                "Auto (Detecting best vision model...)"
            }
            visionBridgeSelectorBtn?.text = "Auto"
            viewLifecycleOwner.lifecycleScope.launch {
                val autoCand = withContext(Dispatchers.IO) { vbMgr.findBestCandidate() }
                if (!isAdded) return@launch
                if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getVisionBridgeModel(ctx) == null) {
                    visionBridgeSummaryText?.text = if (autoCand != null) {
                        "Auto (${autoCand.profile.displayName} · ${autoCand.modelId})"
                    } else {
                        "Auto (No vision account/key configured)"
                    }
                }
            }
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
            textSize = 14f
            typeface = DesignTokens.figtreeMedium(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (autoActive) {
            autoRow.addView(android.widget.ImageView(ctx).apply {
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_check)
                imageTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(ctx))
                layoutParams = LinearLayout.LayoutParams(px(16), px(16))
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
                textSize = 14f
                typeface = DesignTokens.figtreeMedium(ctx)
                setTextColor(DesignTokens.textPrimary(ctx))
            })
            tCol.addView(TextView(ctx).apply {
                text = if (isSelectedProv) "Current: ${currentVb?.second}" else "Tap to choose vision model"
                textSize = 11.5f
                setTextColor(
                    if (isSelectedProv) DesignTokens.accent(ctx)
                    else DesignTokens.textSecondary(ctx)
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
                textSize = 14f
                typeface = DesignTokens.figtreeMedium(ctx)
                setTextColor(DesignTokens.textPrimary(ctx))
            })
            tCol.addView(TextView(ctx).apply {
                text = desc
                textSize = 11.5f
                setTextColor(DesignTokens.textSecondary(ctx))
            })
            row.addView(tCol)
            if (active) {
                row.addView(android.widget.ImageView(ctx).apply {
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_check)
                    imageTintList = android.content.res.ColorStateList.valueOf(DesignTokens.accent(ctx))
                    layoutParams = LinearLayout.LayoutParams(px(16), px(16))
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
        predictionPrefsController?.syncEnabled(savedState)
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
        updateProviderActionButtonsState()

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
        val ctx = context ?: return
        CursedToast.info(ctx, message)
    }

    private fun setupSectionResetButtons(root: View) {
        val ctx = context ?: return
        fun confirmReset(title: String, desc: String, onReset: () -> Unit) {
            var dlg: androidx.appcompat.app.AlertDialog? = null
            val shell = CursedDialogHelper.createDialogShell(ctx)
            shell.addView(CursedDialogHelper.createHeader(ctx, title, desc) { dlg?.dismiss() })
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = DesignTokens.dp(ctx, 16)
                }
            }
            row.addView(CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 38) {
                dlg?.dismiss()
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8) })
            row.addView(CursedDialogHelper.createPillButton(ctx, "Reset", CursedDialogHelper.ButtonRole.DANGER, heightDp = 38) {
                dlg?.dismiss()
                onReset()
            })
            shell.addView(row)
            dlg = CursedDialogHelper.showCustomDialog(ctx, shell, 0.88f)
        }

        root.findViewById<View>(R.id.btnResetModelApi)?.setOnClickListener {
            confirmReset("Reset Model & API?", "Reset inline prediction timing & auto-switch defaults?") {
                isCompletionEnabled = true
                codeCompletionToggle.isChecked = true
                autoSwitchToggle.isChecked = true
                providerSwitchDialog.setAutoSwitch(true)
                showSnackbar("Model & API defaults restored")
            }
        }
        root.findViewById<View>(R.id.btnResetBehaviour)?.setOnClickListener {
            confirmReset("Reset Behaviour?", "Restore Vision Bridge, failover, and provider auto-switch defaults?") {
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setVisionBridgeEnabled(ctx, true)
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setAutoVisionBridgeEnabled(ctx, true)
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setForceVisionBridgeOnVisionModels(ctx, false)
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setBackupModel(ctx, null, null)
                masterVisionBridgeToggle?.isChecked = true
                autoVisionBridgeToggle?.isChecked = true
                forceVisionBridgeToggle?.isChecked = false
                autoSwitchToggle.isChecked = true
                updateBackupModelUi()
                updateVisionBridgeUi()
                showSnackbar("Behaviour defaults restored")
            }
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
            text = "Connected Accounts"
            textSize = 15f
            typeface = DesignTokens.figtreeSemibold(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        privacyRow.addView(hubTitle)

        lateinit var refreshAllBtn: MaterialButton
        refreshAllBtn = CursedDialogHelper.createPillButton(
            ctx,
            "Refresh Quotas",
            CursedDialogHelper.ButtonRole.SECONDARY,
            iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_refresh_cw,
            heightDp = 34
        ) {
            isRefreshingAccounts = true
            renderAccountCards()
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                val allAccs = registry.getAllAccounts()
                registry.expireRateLimitCooldowns()
                val activeProvNow = agents.getProvider()
                val activeModelForAgy = if (activeProvNow.equals("antigravity", ignoreCase = true) ||
                    activeProvNow.equals("agy", ignoreCase = true)
                ) agents.getAgent().takeIf { it.isNotBlank() } else null

                var probedCount = 0
                var failedCount = 0
                var lastErr: String? = null

                for (acc in allAccs) {
                    val canon = OAuthAccountRegistry.canonicalProvider(acc.provider)
                    try {
                        val refreshedAcc = ProviderOAuthManager.refreshOAuthTokenIfNeeded(ctx, acc) ?: acc
                        if (canon == "antigravity") {
                            val agyRes = com.tom.rv2ide.artificial.auth.AntigravityManager.fetchAntigravityAccountQuota(
                                token = refreshedAcc.accessToken,
                                projectIdHint = null,
                                accountKey = refreshedAcc.id,
                                targetModelId = activeModelForAgy,
                                context = ctx
                            )
                            if (agyRes.fullQuota.rawLoaded || agyRes.remainingFraction != null) {
                                probedCount++
                            } else {
                                failedCount++
                                lastErr = agyRes.probe.errorMessage ?: agyRes.summaryText
                            }
                            continue
                        }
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
                    val ocAuth = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx)
                    val ocCreds = ocAuth.fetchCredentials().getOrNull().orEmpty()
                        .filter { it.integrationId.equals("opencode", ignoreCase = true) }
                    openCodeCredCount = ocCreds.size
                    if (ocCreds.isEmpty() && openCodeKeyCount == 0) {
                        runCatching { ocAuth.fetchBuiltinFreeQuota() }
                    } else {
                        for (cred in ocCreds) {
                            runCatching { ocAuth.fetchLiveQuotaForCredential(cred, manualRefresh = true) }
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    if (isAdded) {
                        isRefreshingAccounts = false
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
            isEnabled = !isRefreshingAccounts
            if (isRefreshingAccounts) text = "Refreshing..."
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, DesignTokens.dp(ctx, 34)).apply {
                marginEnd = DesignTokens.dp(ctx, 6)
            }
        }
        privacyRow.addView(refreshAllBtn)

        val privacyBtn = CursedDialogHelper.createPillButton(
            ctx,
            if (isHidden) "Show Email" else "Hide Email",
            CursedDialogHelper.ButtonRole.OUTLINE,
            iconRes = if (isHidden) com.tom.rv2ide.resources.R.drawable.ic_lucide_eye else com.tom.rv2ide.resources.R.drawable.ic_lucide_eye_off,
            heightDp = 34
        ) {
            EmailMasker.setEmailHidden(ctx, !isHidden)
            renderAccountCards()
            CursedToast.info(ctx, if (!isHidden) "Emails masked" else "Emails unmasked")
        }.apply {
            if (isHidden) {
                setTextColor(DesignTokens.success(ctx))
                strokeColor = android.content.res.ColorStateList.valueOf(DesignTokens.success(ctx))
            }
        }
        privacyRow.addView(privacyBtn)
        accountCardsContainer.addView(privacyRow)

        if (isRefreshingAccounts) {
            repeat(2) {
                accountCardsContainer.addView(
                    ShimmerPlaceholderView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            DesignTokens.dp(ctx, 76)
                        ).apply { bottomMargin = DesignTokens.dp(ctx, 10) }
                    }
                )
            }
        }

        data class ProviderMeta(val id: String, val name: String, val icon: String, val subtitle: String)
        val providers = listOf(
            ProviderMeta("antigravity", "Google Antigravity", "", "1-Tap Chrome OAuth · Multi-Account Pool"),
            ProviderMeta("openai", "OpenAI / ChatGPT", "", "1-Tap Chrome OAuth · Multi-Account Pool"),
            ProviderMeta("opencode", "OpenCode / Zen", "", "Built-in Free Models & OpenCode Account · Multi-Account")
        )

        val globalActiveProvider = OAuthAccountRegistry.canonicalProvider(registryManager.getActiveProviderId())
        val globalTargetKey = registry.getGlobalActiveTargetKey()

        for (p in providers) {
            val isOpenCodeHub = p.id == "opencode"
            val keyPoolMgr = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(ctx)
            val openCodeKeys = if (isOpenCodeHub) keyPoolMgr.getKeys("opencode") else emptyList()
            val accounts = registry.getAccounts(p.id)

            val card = MaterialCardView(ctx).apply {
                radius = DesignTokens.RADIUS_CARD_DP * density
                strokeWidth = DesignTokens.dp(ctx, 1)
                strokeColor = DesignTokens.border(ctx)
                setCardBackgroundColor(DesignTokens.surface(ctx))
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
                val ocEngineMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx)
                val ocAuthClient = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx)
                ocAuthClient.clearStaleFreeTierCooldownsOnStartup()
                val cleanedOpenCodeKeys = keyPoolMgr.getKeys("opencode")
                val cachedCreds = ocAuthClient.getCachedCredentials()
                    .filter { it.integrationId.equals("opencode", ignoreCase = true) }

                val isOpenCodeActiveProvider = (globalActiveProvider == "opencode")
                val hasActiveOAuthCred = cachedCreds.any {
                    globalTargetKey == "oauth:${it.id}" || (globalTargetKey.isBlank() && it.active)
                }
                val hasActivePoolKey = cleanedOpenCodeKeys.any {
                    globalTargetKey == "key:${it.id}" || (globalTargetKey.isBlank() && it.isActive && !hasActiveOAuthCred)
                }
                val isFreeRowActive = isOpenCodeActiveProvider && (
                    globalTargetKey == "builtin_free" ||
                        (!hasActiveOAuthCred && !hasActivePoolKey)
                    )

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

                val isOcReady = ocEngineMgr.isReady()
                val freeCard = MaterialCardView(ctx).apply {
                    radius = DesignTokens.RADIUS_INPUT_DP * density
                    strokeWidth = DesignTokens.dp(ctx, 1)
                    strokeColor = if (isFreeRowActive) DesignTokens.success(ctx) else DesignTokens.border(ctx)
                    setCardBackgroundColor(DesignTokens.surfaceRaised(ctx))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = DesignTokens.dp(ctx, 10)
                        bottomMargin = DesignTokens.dp(ctx, 6)
                    }
                }
                val freeInner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10))
                }
                val freeTopRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val freeQuotaSync = ocAuthClient.getCredentialQuotaInfo("builtin_free")
                val isFreeGoPlan = freeQuotaSync.plan.equals("Go", ignoreCase = true) &&
                    (freeQuotaSync.usedPercent != null || freeQuotaSync.remainingPercent != null)
                val freeRingView = QuotaRingView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(ctx, 22), DesignTokens.dp(ctx, 22)).apply {
                        marginEnd = DesignTokens.dp(ctx, 10)
                    }
                    bindFromUsage(
                        usedPercent = if (isFreeGoPlan) freeQuotaSync.usedPercent else null,
                        isExhausted = false,
                        isRateLimited = false,
                        isHealthyUnknown = !isFreeGoPlan && isFreeRowActive
                    )
                }
                freeTopRow.addView(freeRingView)
                freeTopRow.addView(TextView(ctx).apply {
                    text = "OpenCode Built-in Free Models"
                    textSize = 14f
                    typeface = DesignTokens.figtreeSemibold(ctx)
                    setTextColor(DesignTokens.textPrimary(ctx))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                freeTopRow.addView(TextView(ctx).apply {
                    text = "FREE TIER"
                    textSize = 10.5f
                    typeface = DesignTokens.figtreeMedium(ctx)
                    setTextColor(DesignTokens.success(ctx))
                    setPadding(DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2), DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2))
                    background = DesignTokens.pillDrawable(ctx, DesignTokens.successTint(ctx), DesignTokens.success(ctx), 1)
                })
                freeInner.addView(freeTopRow)

                val freeBottomRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = DesignTokens.dp(ctx, 6)
                    }
                }
                val freeStatusTv = TextView(ctx).apply {
                    text = when {
                        !isOcReady -> "Not installed · Install OpenCode in Chat"
                        else -> ocAuthClient.formatUsageDisplayLine(isFreeRowActive, freeQuotaSync)
                    }
                    textSize = 12f
                    setTextColor(
                        when {
                            !isOcReady -> DesignTokens.textSecondary(ctx)
                            isFreeRowActive -> DesignTokens.success(ctx)
                            else -> DesignTokens.textSecondary(ctx)
                        }
                    )
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                freeBottomRow.addView(freeStatusTv)
                val freeBtns = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                freeBtns.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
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
                if (!isFreeRowActive) {
                    freeBtns.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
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
                            registry.setGlobalActiveTarget("opencode", "builtin_free")
                            agents.setProvider("opencode")
                            aiAgent.setProvider("opencode")
                            registryManager.setActiveProvider("opencode")
                            aiAgent.reinitializeWithSelectedModel()
                            val selectedModelId = agents.getAgent().ifBlank { "default" }
                            val activeProj = runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
                            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                ocAuthClient.syncAuthStoreForActiveTarget(
                                    forceAnonymousFree = true,
                                    modelId = selectedModelId,
                                    workspaceDir = activeProj
                                )
                                ocEngineMgr.markFreshSessionRequired(activeProj)
                                ocEngineMgr.refreshConfigAndReloadIfAlive(
                                    modelId = selectedModelId,
                                    workspaceDir = activeProj,
                                    providerId = "opencode"
                                )
                                runCatching {
                                    ctx.getSharedPreferences("opencode_session_map_v1", Context.MODE_PRIVATE)
                                        .edit()
                                        .clear()
                                        .apply()
                                }
                            }
                            renderAccountCards()
                            showSnackbar("Active account set to OpenCode Built-in Free Models")
                        }
                    })
                }
                freeBottomRow.addView(freeBtns)
                freeInner.addView(freeBottomRow)
                freeCard.addView(freeInner)
                val hasSignedInOpenCodeAccounts = cachedCreds.isNotEmpty() || cleanedOpenCodeKeys.isNotEmpty()
                freeCard.visibility = if (hasSignedInOpenCodeAccounts) View.GONE else View.VISIBLE
                cardContent.addView(freeCard)

                val ocCredsHost = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                cardContent.addView(ocCredsHost)

                data class CredRowViewRefs(
                    val ringView: QuotaRingView,
                    val statusTv: TextView,
                    val badgeTv: TextView,
                    val isRowActive: Boolean
                )
                val credRowRefs = HashMap<String, CredRowViewRefs>()

                fun formatCredStatusLine(
                    isRowActive: Boolean,
                    quotaInfo: com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.OpenCodeQuotaInfo
                ): Pair<String, Int> {
                    if (quotaInfo.isAuthError) {
                        return quotaInfo.statusText.ifBlank { "Session expired" } to DesignTokens.error(ctx)
                    }
                    val text = ocAuthClient.formatUsageDisplayLine(isRowActive, quotaInfo)
                    val color = if (isRowActive) DesignTokens.success(ctx) else DesignTokens.textSecondary(ctx)
                    return text to color
                }

                fun populateOpenCodeCredRows(creds: List<com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.SavedCredential>) {
                    freeCard.visibility = if (creds.isNotEmpty() || cleanedOpenCodeKeys.isNotEmpty()) View.GONE else View.VISIBLE
                    ocCredsHost.removeAllViews()
                    credRowRefs.clear()
                    for (cred in creds) {
                        val isCredActive = isOpenCodeActiveProvider && (
                            globalTargetKey == "oauth:${cred.id}" ||
                                (globalTargetKey.isBlank() && cred.active)
                            )
                        val quotaInfo = ocAuthClient.getCredentialQuotaInfo(cred.id)
                        val isGoAccount = quotaInfo.plan.equals("Go", ignoreCase = true) &&
                            (quotaInfo.usedPercent != null || quotaInfo.remainingPercent != null)

                        val cCard = MaterialCardView(ctx).apply {
                            radius = DesignTokens.RADIUS_INPUT_DP * density
                            strokeWidth = DesignTokens.dp(ctx, 1)
                            strokeColor = if (isCredActive) DesignTokens.success(ctx) else DesignTokens.border(ctx)
                            setCardBackgroundColor(DesignTokens.surfaceRaised(ctx))
                            cardElevation = 0f
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = DesignTokens.dp(ctx, 6)
                                bottomMargin = DesignTokens.dp(ctx, 6)
                            }
                        }
                        val innerCred = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10))
                        }
                        val topCredRow = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                        }
                        val ringView = QuotaRingView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(ctx, 24), DesignTokens.dp(ctx, 24)).apply { marginEnd = DesignTokens.dp(ctx, 10) }
                            bindFromUsage(
                                usedPercent = if (isGoAccount) quotaInfo.usedPercent else null,
                                isExhausted = quotaInfo.isAuthError,
                                isRateLimited = false,
                                isHealthyUnknown = !isGoAccount && !quotaInfo.isAuthError && isCredActive
                            )
                        }
                        topCredRow.addView(ringView)
                        val credTitle = if (cred.email.isNotBlank()) {
                            "${cred.integrationId} · ${EmailMasker.formatEmailForDisplay(ctx, cred.email)}"
                        } else {
                            "${cred.integrationId} · ${cred.label}"
                        }
                        topCredRow.addView(TextView(ctx).apply {
                            text = credTitle
                            textSize = 14f
                            typeface = DesignTokens.figtreeSemibold(ctx)
                            setTextColor(DesignTokens.textPrimary(ctx))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        val badgeLabel = if (isGoAccount) "GO" else "FREE"
                        val badgeTv = TextView(ctx).apply {
                            text = badgeLabel
                            textSize = 10.5f
                            typeface = DesignTokens.figtreeMedium(ctx)
                            setTextColor(DesignTokens.success(ctx))
                            setPadding(DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2), DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2))
                            background = DesignTokens.pillDrawable(ctx, DesignTokens.successTint(ctx), DesignTokens.success(ctx), 1)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                marginStart = DesignTokens.dp(ctx, 6)
                            }
                        }
                        topCredRow.addView(badgeTv)
                        innerCred.addView(topCredRow)

                        val bottomCredRow = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = (6 * density).toInt()
                            }
                        }
                        val (initialStatusText, initialStatusColor) = formatCredStatusLine(isCredActive, quotaInfo)
                        val credStatusTv = TextView(ctx).apply {
                            text = initialStatusText
                            textSize = 11.5f
                            setTextColor(initialStatusColor)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        bottomCredRow.addView(credStatusTv)
                        credRowRefs[cred.id] = CredRowViewRefs(ringView, credStatusTv, badgeTv, isCredActive)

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
                        if (!isCredActive) {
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
                                    registry.setGlobalActiveTarget("opencode", "oauth:${cred.id}")
                                    agents.setProvider("opencode")
                                    aiAgent.setProvider("opencode")
                                    registryManager.setActiveProvider("opencode")
                                    aiAgent.reinitializeWithSelectedModel()
                                    val selectedModelId = agents.getAgent().ifBlank { "default" }
                                    val activeProj = runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
                                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                        ocAuthClient.activateCredential(
                                            id = cred.id,
                                            modelId = selectedModelId,
                                            workspaceDir = activeProj
                                        )
                                        // Clear stale OpenCode session map so next turn loads fresh session with full rules + carry-over context
                                        runCatching {
                                            ctx.getSharedPreferences("opencode_session_map_v1", Context.MODE_PRIVATE)
                                                .edit()
                                                .clear()
                                                .apply()
                                        }
                                        withContext(Dispatchers.Main) {
                                            if (isAdded) renderAccountCards()
                                        }
                                    }
                                    renderAccountCards()
                                    showSnackbar("Active OpenCode account set to ${cred.email.ifBlank { cred.label }}")
                                }
                            })
                        }
                        credBtns.addView(
                            CursedDialogHelper.createPillButton(
                                ctx,
                                "Remove",
                                CursedDialogHelper.ButtonRole.DANGER,
                                heightDp = 30
                            ) {
                                var rmDlg: androidx.appcompat.app.AlertDialog? = null
                                val rShell = CursedDialogHelper.createDialogShell(ctx)
                                rShell.addView(CursedDialogHelper.createHeader(
                                    ctx,
                                    "Remove Account?",
                                    "Disconnect $credTitle from OpenCode"
                                ) { rmDlg?.dismiss() })
                                val rBtns = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.END
                                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                        topMargin = DesignTokens.dp(ctx, 14)
                                    }
                                }
                                val rCancel = CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 38) { rmDlg?.dismiss() }
                                (rCancel.layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8)
                                val rOut = CursedDialogHelper.createPillButton(ctx, "Remove", CursedDialogHelper.ButtonRole.DANGER, heightDp = 38) {
                                    rmDlg?.dismiss()
                                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                        ocAuthClient.removeCredential(cred.id)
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
                                rmDlg = CursedDialogHelper.showCustomDialog(ctx, rShell, 0.88f)
                            }.apply {
                                (layoutParams as LinearLayout.LayoutParams).marginStart = DesignTokens.dp(ctx, 6)
                            }
                        )
                        bottomCredRow.addView(credBtns)
                        innerCred.addView(bottomCredRow)
                        cCard.addView(innerCred)
                        ocCredsHost.addView(cCard)
                    }
                }

                // 1. Instant synchronous render from local cached storage (zero blocking network/daemon calls)
                if (cachedCreds.isNotEmpty()) {
                    populateOpenCodeCredRows(cachedCreds)
                }

                // 2. Async background quota & credential refresh, diff-updating only status/ring views
                if (isOcReady) {
                    viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                        val liveCreds = if (ocEngineMgr.pingRunningServerInfo().first || cachedCreds.isEmpty()) {
                            ocAuthClient.fetchCredentials().getOrNull()
                                ?.filter { it.integrationId.equals("opencode", ignoreCase = true) }
                                ?: cachedCreds
                        } else {
                            cachedCreds
                        }
                        val credsListChanged = liveCreds.map { it.id } != cachedCreds.map { it.id }
                        if (credsListChanged) {
                            withContext(Dispatchers.Main) {
                                if (isAdded) populateOpenCodeCredRows(liveCreds)
                            }
                        }
                        if (liveCreds.isEmpty() && cleanedOpenCodeKeys.isEmpty()) {
                            val freeQuota = ocAuthClient.fetchBuiltinFreeQuota()
                            val isFreeGo = freeQuota.plan.equals("Go", ignoreCase = true) &&
                                (freeQuota.usedPercent != null || freeQuota.remainingPercent != null)
                            withContext(Dispatchers.Main) {
                                if (!isAdded) return@withContext
                                freeRingView.bindFromUsage(
                                    usedPercent = if (isFreeGo) freeQuota.usedPercent else null,
                                    isExhausted = false,
                                    isRateLimited = false,
                                    isHealthyUnknown = !isFreeGo && isFreeRowActive
                                )
                                val (freeText, freeColor) = formatCredStatusLine(isFreeRowActive, freeQuota)
                                freeStatusTv.text = freeText
                                freeStatusTv.setTextColor(freeColor)
                            }
                        }
                        for (cred in liveCreds) {
                            val quotaInfo = ocAuthClient.fetchLiveQuotaForCredential(cred)
                            val isGoAccount = quotaInfo.plan.equals("Go", ignoreCase = true) &&
                                (quotaInfo.usedPercent != null || quotaInfo.remainingPercent != null)
                            withContext(Dispatchers.Main) {
                                if (!isAdded) return@withContext
                                val refs = credRowRefs[cred.id] ?: return@withContext
                                refs.ringView.bindFromUsage(
                                    usedPercent = if (isGoAccount) quotaInfo.usedPercent else null,
                                    isExhausted = quotaInfo.isAuthError,
                                    isRateLimited = false,
                                    isHealthyUnknown = !isGoAccount && !quotaInfo.isAuthError && refs.isRowActive
                                )
                                val (newText, newColor) = formatCredStatusLine(refs.isRowActive, quotaInfo)
                                refs.statusTv.text = newText
                                refs.statusTv.setTextColor(newColor)
                                refs.badgeTv.text = if (isGoAccount) "GO" else "FREE"
                            }
                        }
                    }
                }

                if (cleanedOpenCodeKeys.isNotEmpty()) {
                    for ((idx, entry) in cleanedOpenCodeKeys.withIndex()) {
                        val isKeyActive = isOpenCodeActiveProvider && (
                            globalTargetKey == "key:${entry.id}" ||
                                (globalTargetKey.isBlank() && entry.isActive && !hasActiveOAuthCred)
                            )
                        val keyQuota = ocAuthClient.getCredentialQuotaInfo("key_${entry.id}")
                        val mergedKeyInfo = keyQuota.copy(
                            requestsToday = maxOf(entry.requestsUsedToday, keyQuota.requestsToday),
                            tokensToday = maxOf(entry.tokensUsedToday, keyQuota.tokensToday)
                        )
                        val kCard = MaterialCardView(ctx).apply {
                            radius = DesignTokens.RADIUS_INPUT_DP * density
                            strokeWidth = DesignTokens.dp(ctx, 1)
                            strokeColor = if (isKeyActive) DesignTokens.success(ctx) else DesignTokens.border(ctx)
                            setCardBackgroundColor(DesignTokens.surfaceRaised(ctx))
                            cardElevation = 0f
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = DesignTokens.dp(ctx, 6)
                                bottomMargin = DesignTokens.dp(ctx, 4)
                            }
                        }
                        val kCol = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10))
                        }
                        val top = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        top.addView(QuotaRingView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(ctx, 22), DesignTokens.dp(ctx, 22)).apply { marginEnd = DesignTokens.dp(ctx, 10) }
                            bindFromUsage(usedPercent = null, isExhausted = false, isRateLimited = false, isHealthyUnknown = isKeyActive)
                        })
                        val labelCol = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        labelCol.addView(TextView(ctx).apply {
                            text = "Key ${idx + 1} · ${entry.maskedPreview}" + if (isKeyActive) " (Active)" else ""
                            textSize = 13.5f
                            typeface = DesignTokens.figtreeSemibold(ctx)
                            setTextColor(DesignTokens.textPrimary(ctx))
                        })
                        labelCol.addView(TextView(ctx).apply {
                            text = ocAuthClient.formatUsageDisplayLine(isKeyActive, mergedKeyInfo)
                            textSize = 11.5f
                            setTextColor(if (isKeyActive) DesignTokens.success(ctx) else DesignTokens.textSecondary(ctx))
                        })
                        top.addView(labelCol)
                        kCol.addView(top)

                        val actions = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.END
                            setPadding(0, (6 * density).toInt(), 0, 0)
                        }
                        if (!isKeyActive) {
                            actions.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Set Active", heightDp = 28) {
                                keyPoolMgr.setActiveKey("opencode", entry.id)
                                registry.setGlobalActiveTarget("opencode", "key:${entry.id}")
                                agents.setProvider("opencode")
                                aiAgent.setProvider("opencode")
                                registryManager.setActiveProvider("opencode")
                                aiAgent.reinitializeWithSelectedModel()
                                val selectedModelId = agents.getAgent().ifBlank { "default" }
                                val activeProj = runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
                                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                                    ocAuthClient.syncAuthStoreForActiveTarget(
                                        forceAnonymousFree = false,
                                        modelId = selectedModelId,
                                        workspaceDir = activeProj
                                    )
                                    ocEngineMgr.markFreshSessionRequired(activeProj)
                                    ocEngineMgr.refreshConfigAndReloadIfAlive(
                                        modelId = selectedModelId,
                                        workspaceDir = activeProj,
                                        providerId = "opencode"
                                    )
                                    runCatching {
                                        ctx.getSharedPreferences("opencode_session_map_v1", Context.MODE_PRIVATE)
                                            .edit()
                                            .clear()
                                            .apply()
                                    }
                                }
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
                val providerHasTargetMatch = accounts.any { it.id == globalTargetKey }
                for (acc in accounts) {
                    val isRowActive = (globalActiveProvider == p.id) && (
                        if (providerHasTargetMatch) acc.id == globalTargetKey else acc.isActive
                        )
                    val accCard = MaterialCardView(ctx).apply {
                        radius = DesignTokens.RADIUS_INPUT_DP * density
                        strokeWidth = DesignTokens.dp(ctx, 1)
                        strokeColor = if (isRowActive) DesignTokens.success(ctx) else DesignTokens.border(ctx)
                        setCardBackgroundColor(DesignTokens.surfaceRaised(ctx))
                        cardElevation = 0f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = DesignTokens.dp(ctx, 6)
                            bottomMargin = DesignTokens.dp(ctx, 6)
                        }
                    }

                    val innerContent = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10), DesignTokens.dp(ctx, 12), DesignTokens.dp(ctx, 10))
                    }

                    // Top Row: QuotaRingView, Email, Plan Pill
                    val topRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    }

                    val isAntigravityProvider = (p.id == "antigravity" || p.id == "agy")
                    val nowMs = System.currentTimeMillis()
                    val isActiveCooldown = acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > nowMs
                    val activeModelForAgy = if (isAntigravityProvider && (globalActiveProvider.equals("antigravity", ignoreCase = true) || globalActiveProvider.equals("agy", ignoreCase = true))) {
                        agents.getAgent().takeIf { it.isNotBlank() }
                    } else null
                    val cachedAgyQuota = if (isAntigravityProvider) {
                        com.tom.rv2ide.artificial.auth.AntigravityManager.getCachedAccountQuota(
                            accountKey = acc.id,
                            token = acc.accessToken,
                            targetModelId = activeModelForAgy,
                            context = ctx
                        )
                    } else null

                    val ringView = QuotaRingView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(ctx, 24), DesignTokens.dp(ctx, 24)).apply {
                            marginEnd = DesignTokens.dp(ctx, 10)
                        }
                        if (isAntigravityProvider) {
                            bindFromUsage(
                                usedPercent = cachedAgyQuota?.usedFraction,
                                isExhausted = acc.status == OAuthAccountStatus.EXPIRED || cachedAgyQuota?.isExhausted == true,
                                isRateLimited = isActiveCooldown,
                                isHealthyUnknown = false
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
                        textSize = 14f
                        typeface = DesignTokens.figtreeSemibold(ctx)
                        setTextColor(DesignTokens.textPrimary(ctx))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    topRow.addView(accEmailTv)

                    if (acc.plan.isNotBlank()) {
                        val planPill = TextView(ctx).apply {
                            text = acc.plan.uppercase()
                            textSize = 10.5f
                            typeface = DesignTokens.figtreeMedium(ctx)
                            setTextColor(DesignTokens.success(ctx))
                            setPadding(DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2), DesignTokens.dp(ctx, 8), DesignTokens.dp(ctx, 2))
                            background = DesignTokens.pillDrawable(ctx, DesignTokens.successTint(ctx), DesignTokens.success(ctx), 1)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                marginStart = DesignTokens.dp(ctx, 6)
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
                            topMargin = DesignTokens.dp(ctx, 6)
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
                            val dualSummary = cachedAgyQuota?.summaryText?.takeIf {
                                it.isNotBlank() && cachedAgyQuota.fullQuota.rawLoaded
                            }
                            text = when {
                                acc.status == OAuthAccountStatus.EXPIRED -> "Session Expired"
                                isActiveCooldown -> dualSummary ?: "Rate Limited · Cooldown $remLabel"
                                cachedAgyQuota?.isExhausted == true -> "Limit Reached · ${dualSummary ?: "0% Remaining"}"
                                dualSummary != null -> if (isRowActive) "Active · $dualSummary" else "Standby · $dualSummary"
                                isRowActive -> "Active · Not able to fetch quota"
                                else -> "Standby · Not able to fetch quota"
                            }
                            textSize = 12f
                            setTextColor(when {
                                acc.status == OAuthAccountStatus.EXPIRED || cachedAgyQuota?.isExhausted == true -> DesignTokens.error(ctx)
                                isActiveCooldown -> DesignTokens.warning(ctx)
                                isRowActive -> DesignTokens.success(ctx)
                                else -> DesignTokens.textSecondary(ctx)
                            })
                        } else {
                            val quotaNote = acc.usageSummary.takeIf { it.isNotBlank() }
                                ?: acc.usedPercent?.let { "${((1f - it) * 100f).toInt().coerceIn(0, 100)}% Remaining" }
                            text = when {
                                acc.status == OAuthAccountStatus.EXPIRED -> "Session Expired"
                                acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED ->
                                    quotaNote ?: "Quota Exhausted"
                                acc.status == OAuthAccountStatus.RATE_LIMITED -> {
                                    val remSec = ((acc.cooldownUntilMs - nowMs) / 1000L).coerceAtLeast(1L)
                                    val remLabel = if (remSec >= 60L) "${remSec / 60L}m" else "${remSec}s"
                                    "429 Cooldown $remLabel"
                                }
                                acc.status == OAuthAccountStatus.UNKNOWN ->
                                    quotaNote ?: "Quota unavailable · Tap Refresh"
                                isRowActive -> if (quotaNote != null) "Active · $quotaNote" else "Active Session"
                                else -> if (quotaNote != null) "Standby · $quotaNote" else "Standby Account"
                            }
                            textSize = 12f
                            setTextColor(when {
                                acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED || acc.status == OAuthAccountStatus.EXPIRED ->
                                    DesignTokens.error(ctx)
                                acc.status == OAuthAccountStatus.RATE_LIMITED ->
                                    DesignTokens.warning(ctx)
                                acc.status == OAuthAccountStatus.UNKNOWN ->
                                    DesignTokens.textSecondary(ctx)
                                isRowActive -> DesignTokens.success(ctx)
                                else -> DesignTokens.textSecondary(ctx)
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
                            val fq = cachedAgyQuota?.fullQuota
                            val g5Str = fq?.gemini5h?.let { "${(it.remainingFraction * 100).toInt()}% (${it.countdown.ifBlank { "Ready" }})" } ?: "--"
                            val gWkStr = fq?.geminiWeekly?.let { "${(it.remainingFraction * 100).toInt()}% (${it.countdown.ifBlank { "Ready" }})" } ?: "--"
                            val c5Str = fq?.claude5h?.let { "${(it.remainingFraction * 100).toInt()}% (${it.countdown.ifBlank { "Ready" }})" } ?: "--"
                            val cWkStr = fq?.claudeWeekly?.let { "${(it.remainingFraction * 100).toInt()}% (${it.countdown.ifBlank { "Ready" }})" } ?: "--"
                            "Provider: ${p.name}\nStatus: ${if (isActiveCooldown) "RATE_LIMITED (429 Cooldown)" else acc.status.name}\nGemini 5h: $g5Str\nGemini Weekly: $gWkStr\n3P 5h: $c5Str\n3P Weekly: $cWkStr\nEndpoint: ${cachedAgyQuota?.probe?.endpoint ?: "daily-cloudcode-pa"}"
                        } else {
                            "Provider: ${p.name}\nStatus: ${acc.status.name}\nSummary: ${acc.usageSummary.ifBlank { "Not probed yet — tap Refresh Quotas" }}"
                        }
                        val diagDlg = MaterialAlertDialogBuilder(ctx)
                            .setTitle("Account Status Diagnostics")
                            .setMessage(diagText)
                            .setPositiveButton("OK", null)
                            .show()
                        CursedDialogHelper.applyDialogWindowEffects(diagDlg, 0.90f)
                        true
                    }
                    bottomRow.addView(statusTv)

                    val btnRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }

                    val modelsBtn = CursedDialogHelper.createPillButton(
                        ctx,
                        "Models",
                        CursedDialogHelper.ButtonRole.OUTLINE,
                        heightDp = 30
                    ) {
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
                    btnRow.addView(modelsBtn)

                    if (!isRowActive) {
                        val makeActiveBtn = CursedDialogHelper.createPillButton(
                            ctx,
                            "Set Active",
                            CursedDialogHelper.ButtonRole.PRIMARY,
                            heightDp = 30
                        ) {
                            registry.setActiveAccount(p.id, acc.id)
                            registry.setGlobalActiveTarget(p.id, acc.id)
                            agents.setProvider(p.id)
                            aiAgent.setProvider(p.id)
                            registryManager.setActiveProvider(p.id)
                            aiAgent.reinitializeWithSelectedModel()
                            renderAccountCards()
                            val displayEmail = EmailMasker.formatEmailForDisplay(ctx, acc.email.ifBlank { acc.id.take(8) })
                            showSnackbar("Active account set to $displayEmail")
                        }.apply {
                            (layoutParams as LinearLayout.LayoutParams).marginStart = DesignTokens.dp(ctx, 6)
                        }
                        btnRow.addView(makeActiveBtn)
                    }

                    val removeBtn = CursedDialogHelper.createPillButton(
                        ctx,
                        "Remove",
                        CursedDialogHelper.ButtonRole.DANGER,
                        heightDp = 30
                    ) {
                        val displayEmail = EmailMasker.formatEmailForDisplay(ctx, acc.email.ifBlank { acc.id.take(8) })
                        var logoutDlg: androidx.appcompat.app.AlertDialog? = null
                        val lShell = CursedDialogHelper.createDialogShell(ctx)
                        lShell.addView(CursedDialogHelper.createHeader(
                            ctx,
                            "Remove Account?",
                            "Sign out $displayEmail from ${p.name}"
                        ) { logoutDlg?.dismiss() })
                        val lBtns = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.END
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = DesignTokens.dp(ctx, 14)
                            }
                        }
                        val lCancel = CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 38) { logoutDlg?.dismiss() }
                        (lCancel.layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(ctx, 8)
                        val lOut = CursedDialogHelper.createPillButton(ctx, "Log Out", CursedDialogHelper.ButtonRole.DANGER, heightDp = 38) {
                            logoutDlg?.dismiss()
                            registry.removeAccount(acc.id)
                            renderAccountCards()
                            showSnackbar("Removed account from ${p.name}")
                        }
                        lBtns.addView(lCancel)
                        lBtns.addView(lOut)
                        lShell.addView(lBtns)
                        logoutDlg = CursedDialogHelper.showCustomDialog(ctx, lShell, 0.88f)
                    }.apply {
                        (layoutParams as LinearLayout.LayoutParams).marginStart = DesignTokens.dp(ctx, 6)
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
