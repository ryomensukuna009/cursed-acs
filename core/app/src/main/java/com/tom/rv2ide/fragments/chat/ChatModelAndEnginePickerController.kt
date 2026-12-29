package com.tom.rv2ide.fragments.chat

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.auth.EmailMasker
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.auth.ProviderOAuthManager
import com.tom.rv2ide.artificial.chat.AgentEngineType
import com.tom.rv2ide.artificial.chat.ConversationCompactor
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.chat.ProviderIconHelper
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.artificial.dialogs.ProviderProfileDialogs
import com.tom.rv2ide.artificial.hermes.HermesEngineManager
import com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderConnectionStatus
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.artificial.quota.AntigravityQuotaCoordinator
import com.tom.rv2ide.artificial.quota.QuotaBucketUiModel
import com.tom.rv2ide.artificial.quota.QuotaRingView
import com.tom.rv2ide.artificial.tools.WebSearchManager
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.stats.TokenTelemetryTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Self-contained controller for model picker (`★` Favorites pin-to-top), provider switcher,
 * model telemetry/quota inspector, and the chat engine switcher (`CURSED` | `Hermes` —
 * structured via [EngineSpec] so adding `OpenCode` in Fix 36B is a 1-entry drop-in).
 *
 * Call [release] in `Fragment.onDestroyView()` to prevent leaks.
 */
internal class ChatModelAndEnginePickerController(
    private val agentsHelper: Agents,
    private val aiAgent: AIAgentManager,
    private val registryManager: ProviderRegistryManager,
    private val sessionManager: ConversationSessionManager,
    private val webSearchManager: WebSearchManager,
    private val activeSessionIdProvider: () -> String,
    private val userRootProjectProvider: () -> String,
    private val explicitWebSearchProvider: () -> Boolean,
    private val onModelOrProviderChanged: () -> Unit,
    private val onPerformManualCompaction: ((onFinished: () -> Unit) -> Unit),
    private val onShowSnackbar: (String) -> Unit,
    private val onOpenAiSettings: ((tabIndex: Int) -> Unit)? = null
) {
    /**
     * Declarative descriptor for each chat engine tab in the composer switcher pill.
     * Adding a new engine (e.g. `OpenCode`) requires only adding one entry here.
     */
    data class EngineSpec(
        val type: AgentEngineType,
        val label: String,
        val accentHex: String,
        val readyCheck: ((Context) -> Boolean)? = null,
        val onNotReady: ((Context) -> Unit)? = null,
        val switchedToast: String
    )

    private var agentSwitcherPill: LinearLayout? = null
    private val engineOptionViews = LinkedHashMap<AgentEngineType, TextView>()
    private var pillObserverScope: CoroutineScope? = null
    private var pillObserverJob: Job? = null
    private var autoLockedOpenCodePrevEngine: AgentEngineType? = null

    private fun supportedEngines(context: Context): List<EngineSpec> = listOf(
        EngineSpec(
            type = AgentEngineType.CURSED,
            label = "CURSED",
            accentHex = "#282E3A",
            switchedToast = "Switched chat to CURSED Default Agent"
        ),
        EngineSpec(
            type = AgentEngineType.HERMES,
            label = "Hermes",
            accentHex = "#1E3A8A",
            readyCheck = { ctx -> HermesEngineManager.getInstance(ctx).isReady() },
            onNotReady = { ctx -> showHermesSetupPromptDialog(ctx) },
            switchedToast = "Switched chat to Hermes Agent (ACP)"
        ),
        EngineSpec(
            type = AgentEngineType.OPENCODE,
            label = "OpenCode",
            accentHex = "#0369A1",
            readyCheck = { ctx -> OpenCodeEngineManager.getInstance(ctx).isReady() },
            onNotReady = { ctx -> showOpenCodeSetupPromptDialog(ctx) },
            switchedToast = "Switched chat to OpenCode Agent (Native)"
        )
    )

    private fun isOpenCodeEngineLocked(
        providerId: String? = agentsHelper.getProvider(),
        modelId: String? = agentsHelper.getAgent()
    ): Boolean {
        return OpenCodeAuthClient.isOpenCodeProviderOrModel(providerId, modelId)
    }

    fun injectAgentSwitcherPill(activeModelChipBtn: View) {
        val parentRow = activeModelChipBtn.parent as? LinearLayout ?: return
        if (agentSwitcherPill != null) return
        val ctx = activeModelChipBtn.context
        val d = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(2), px(2), px(2), px(2))
            background = GradientDrawable().apply {
                cornerRadius = 6 * d
                setColor(Color.parseColor("#16191F"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                px(30)
            ).apply { marginEnd = px(6) }
        }

        engineOptionViews.clear()
        for (spec in supportedEngines(ctx)) {
            val tv = TextView(ctx).apply {
                text = spec.label
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(px(7), px(3), px(7), px(3))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val activeProvider = agentsHelper.getProvider()
                    val activeModel = agentsHelper.getAgent()
                    if (isOpenCodeEngineLocked(activeProvider, activeModel) && spec.type != AgentEngineType.OPENCODE) {
                        android.widget.Toast.makeText(
                            ctx,
                            "OpenCode models always run on the OpenCode engine",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        updateAgentSwitcherPillUi(AgentEngineType.OPENCODE)
                        return@setOnClickListener
                    }
                    if (spec.readyCheck != null && !spec.readyCheck.invoke(ctx)) {
                        spec.onNotReady?.invoke(ctx)
                        return@setOnClickListener
                    }
                    val sid = activeSessionIdProvider()
                    autoLockedOpenCodePrevEngine = null
                    sessionManager.setConversationEngine(sid, spec.type)
                    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentEngineSelected(ctx, spec.type)
                    updateAgentSwitcherPillUi(spec.type)
                    onShowSnackbar(spec.switchedToast)
                }
            }
            engineOptionViews[spec.type] = tv
            pill.addView(tv)
        }

        agentSwitcherPill = pill
        val modelIdx = parentRow.indexOfChild(activeModelChipBtn).coerceAtLeast(0)
        parentRow.addView(pill, modelIdx + 1)
        updateAgentSwitcherPillUi(sessionManager.getConversationEngine(activeSessionIdProvider()))
        pillObserverJob?.cancel()
        val scope = pillObserverScope ?: CoroutineScope(Dispatchers.Main.immediate + SupervisorJob()).also {
            pillObserverScope = it
        }
        pillObserverJob = scope.launch {
            registryManager.onProviderOrModelChanged.collect {
                if (agentSwitcherPill != null) {
                    updateAgentSwitcherPillUi(sessionManager.getConversationEngine(activeSessionIdProvider()))
                }
            }
        }
    }

    fun updateAgentSwitcherPillUi(engineType: AgentEngineType) {
        val ctx = agentSwitcherPill?.context ?: return
        val d = ctx.resources.displayMetrics.density
        val specsByType = supportedEngines(ctx).associateBy { it.type }
        val openCodeLocked = isOpenCodeEngineLocked(agentsHelper.getProvider(), agentsHelper.getAgent())
        val effectiveEngine = when {
            openCodeLocked && engineType != AgentEngineType.OPENCODE -> {
                autoLockedOpenCodePrevEngine = engineType
                sessionManager.setConversationEngine(activeSessionIdProvider(), AgentEngineType.OPENCODE)
                com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentEngineSelected(ctx, AgentEngineType.OPENCODE)
                AgentEngineType.OPENCODE
            }
            !openCodeLocked && engineType == AgentEngineType.OPENCODE && autoLockedOpenCodePrevEngine != null -> {
                val restored = autoLockedOpenCodePrevEngine ?: AgentEngineType.CURSED
                autoLockedOpenCodePrevEngine = null
                sessionManager.setConversationEngine(activeSessionIdProvider(), restored)
                com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentEngineSelected(ctx, restored)
                restored
            }
            else -> {
                if (!openCodeLocked && engineType != AgentEngineType.OPENCODE) {
                    autoLockedOpenCodePrevEngine = null
                }
                engineType
            }
        }
        for ((type, tv) in engineOptionViews) {
            val active = (type == effectiveEngine)
            val spec = specsByType[type]
            val ready = spec?.readyCheck?.invoke(ctx) ?: true
            val disabledByProvider = openCodeLocked && type != AgentEngineType.OPENCODE
            tv.alpha = if (disabledByProvider) 0.38f else 1.0f
            tv.text = if (ready || active) (spec?.label ?: type.name) else "${spec?.label ?: type.name} ·"
            if (active) {
                val accentHex = spec?.accentHex ?: "#282E3A"
                tv.setTextColor(Color.WHITE)
                tv.background = GradientDrawable().apply {
                    cornerRadius = 5 * d
                    setColor(Color.parseColor(accentHex))
                }
            } else {
                tv.setTextColor(
                    when {
                        disabledByProvider -> Color.parseColor("#555D6B")
                        ready -> Color.parseColor("#9AA3B2")
                        else -> Color.parseColor("#6B7280")
                    }
                )
                tv.background = null
            }
        }
    }

    fun showHermesSetupPromptDialog(ctx: Context) {
        val helper = ObsidianDialogHelper
        val shell = helper.createDialogShell(ctx)
        var dRef: AlertDialog? = null
        shell.addView(
            helper.createHeader(
                ctx = ctx,
                title = "Hermes Agent Not Installed",
                subtitle = "On-Demand Download · 0 MB APK Bloat",
                onClose = { dRef?.dismiss() }
            )
        )
        shell.addView(TextView(ctx).apply {
            text = "Hermes Agent downloads cleanly into ~/.acs/engines/hermes/ on demand and automatically connects to your active CURSED ACS provider, OAuth accounts, Rules, Skills, Plugins, and MCP tools."
            textSize = 12.5f
            setTextColor(helper.TEXT_SECONDARY)
            setPadding(0, helper.dp(ctx, 10), 0, helper.dp(ctx, 14))
        })
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(helper.createButton(ctx, "Cancel", heightDp = 36) { dRef?.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                helper.dp(ctx, 36)
            ).apply { marginEnd = helper.dp(ctx, 8) }
        })
        row.addView(helper.createButton(ctx, "Download & Setup Hermes", primary = true, heightDp = 36) {
            dRef?.dismiss()
            val intent = Intent(ctx, IDEConfigurations::class.java).apply {
                putExtra(IDEConfigurations.EXTRA_TARGET_TAB, 3)
            }
            ctx.startActivity(intent)
        })
        shell.addView(row)
        dRef = helper.showCustomDialog(ctx, shell)
    }

    fun showOpenCodeSetupPromptDialog(ctx: Context) {
        val helper = ObsidianDialogHelper
        val shell = helper.createDialogShell(ctx)
        var dRef: AlertDialog? = null
        shell.addView(
            helper.createHeader(
                ctx = ctx,
                title = "OpenCode Agent Not Installed",
                subtitle = "Native On-Demand · 0 MB APK Bloat · No PRoot",
                onClose = { dRef?.dismiss() }
            )
        )
        shell.addView(TextView(ctx).apply {
            text = "OpenCode downloads cleanly into ~/.acs/engines/opencode/ on demand (no 2.5 GB Ubuntu PRoot needed) and routes through CURSED ACS's 127.0.0.1 proxy for Antigravity, OpenAI, OpenCode rotating keys, all 321 API providers, and /mcp build/diagnostics tools."
            textSize = 12.5f
            setTextColor(helper.TEXT_SECONDARY)
            setPadding(0, helper.dp(ctx, 10), 0, helper.dp(ctx, 14))
        })
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(helper.createButton(ctx, "Cancel", heightDp = 36) { dRef?.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                helper.dp(ctx, 36)
            ).apply { marginEnd = helper.dp(ctx, 8) }
        })
        row.addView(helper.createButton(ctx, "Download & Setup OpenCode", primary = true, heightDp = 36) {
            dRef?.dismiss()
            val intent = Intent(ctx, IDEConfigurations::class.java).apply {
                putExtra(IDEConfigurations.EXTRA_TARGET_TAB, 3)
            }
            ctx.startActivity(intent)
        })
        shell.addView(row)
        dRef = helper.showCustomDialog(ctx, shell)
    }

    fun openObsidianModelPicker(ctx: Context, scope: LifecycleCoroutineScope, layoutInflater: LayoutInflater) {
        val providerId = agentsHelper.getProvider()
        ProviderProfileDialogs.showSearchableModelPickerDialog(
            context = ctx,
            scope = scope,
            providerId = providerId,
            onShowModelInfo = { _ -> showModelInformationDialog(ctx, scope, layoutInflater) },
            onSwitchProviderClick = { showDualTabSwitchProviderDialog(ctx, scope) }
        ) { selectedModel ->
            agentsHelper.setAgent(selectedModel)
            aiAgent.reinitializeWithSelectedModel()
            updateAgentSwitcherPillUi(sessionManager.getConversationEngine(activeSessionIdProvider()))
            onModelOrProviderChanged()
            onShowSnackbar("Model: $selectedModel")
        }
    }

    fun showModelInformationDialog(
        ctx: Context,
        scope: LifecycleCoroutineScope,
        layoutInflater: LayoutInflater
    ) {
        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        val profile = registryManager.getProfile(providerId)
        val lowerProv = providerId.trim().lowercase(Locale.ROOT)
        val oauthRegInit = OAuthAccountRegistry.getInstance(ctx)
        val keyPoolInit = ProviderKeyPoolManager.getInstance(ctx)
        val ocAuthClient = OpenCodeAuthClient.getInstance(ctx)
        val isAntigravityProv = lowerProv == "antigravity" || lowerProv == "agy" ||
            lowerProv == "google-antigravity" || lowerProv == "google_antigravity" ||
            profile?.id?.contains("antigravity", ignoreCase = true) == true
        val isOpenCodeProv = lowerProv == "opencode" || lowerProv == "opencode_zen" || lowerProv == "opencode-zen"
        val ocCredsInit = if (isOpenCodeProv) runCatching { ocAuthClient.getCachedCredentials() }.getOrDefault(emptyList()) else emptyList()
        val ocOAuthCount = oauthRegInit.getAccounts("opencode").size
        val openCodeSignedIn = isOpenCodeProv && (ocCredsInit.isNotEmpty() || ocOAuthCount > 0)
        val isOpenAiOAuthProv = (lowerProv == "openai" || lowerProv == "chatgpt") &&
            oauthRegInit.getAccounts("openai").isNotEmpty() && keyPoolInit.getKeys(providerId).isEmpty()
        val isAccountLoginProv = isAntigravityProv ||
            (isOpenCodeProv && (openCodeSignedIn || (keyPoolInit.getKeys(providerId).isEmpty() && SecureKeyStore.getProviderApiKey(ctx, providerId).isNullOrBlank()))) ||
            isOpenAiOAuthProv ||
            (oauthRegInit.getAccounts(providerId).isNotEmpty() && keyPoolInit.getKeys(providerId).isEmpty())
        val providerName = if (isOpenCodeProv) "OpenCode / Zen" else (profile?.displayName ?: providerId)
        val hasKey = registryManager.hasProviderApiKey(providerId) || profile?.authStyle?.name == "NONE" || openCodeSignedIn
        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)

        val dialogView = layoutInflater.inflate(R.layout.dialog_model_info, null)
        dialogView.findViewById<ImageView>(R.id.dialogModelIcon)?.let {
            ProviderIconHelper.bindLogo(it, providerId, modelId)
        }
        val agyDiagHintView = dialogView.findViewById<TextView>(R.id.dialogAgyDiagnosticHint)
        val btnCloseModelInfo = dialogView.findViewById<View>(R.id.dialogBtnCloseModelInfo)
        val titleView = dialogView.findViewById<TextView>(R.id.dialogModelTitle)
        val statusView = dialogView.findViewById<TextView>(R.id.dialogProviderStatus)
        val contextView = dialogView.findViewById<TextView>(R.id.dialogContextLength)
        val maxOutputView = dialogView.findViewById<TextView>(R.id.dialogMaxOutput)
        val reasoningEngineView = dialogView.findViewById<TextView>(R.id.dialogReasoningEngine)
        val knowledgeCutoffView = dialogView.findViewById<TextView>(R.id.dialogKnowledgeCutoff)
        val meterText = dialogView.findViewById<TextView>(R.id.dialogContextMeterText)
        val progressBar = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogContextProgress)
        val standardQuotaContainer = dialogView.findViewById<View>(R.id.dialogStandardQuotaContainer)
        val antigravityQuotaContainer = dialogView.findViewById<View>(R.id.dialogAntigravityQuotaContainer)
        val agyHintText = dialogView.findViewById<TextView>(R.id.dialogAgyActiveQuotaBucketHint)
        val agy5hText = dialogView.findViewById<TextView>(R.id.dialogAntigravity5hText)
        val agy5hProgress = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogAntigravity5hProgress)
        val agyWeeklyText = dialogView.findViewById<TextView>(R.id.dialogAntigravityWeeklyText)
        val agyWeeklyProgress = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogAntigravityWeeklyProgress)
        val agyClaude5hText = dialogView.findViewById<TextView>(R.id.dialogAntigravityClaude5hText)
        val agyClaude5hProgress = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogAntigravityClaude5hProgress)
        val agyClaudeWeeklyText = dialogView.findViewById<TextView>(R.id.dialogAntigravityClaudeWeeklyText)
        val agyClaudeWeeklyProgress = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogAntigravityClaudeWeeklyProgress)
        val btnRefreshAgyQuota = dialogView.findViewById<View>(R.id.dialogBtnRefreshAntigravityQuota)
        val remainingMeterText = dialogView.findViewById<TextView>(R.id.dialogRemainingBudgetText)
        val remainingProgressBar = dialogView.findViewById<LinearProgressIndicator>(R.id.dialogRemainingBudgetProgress)
        val standardQuotaRing = dialogView.findViewById<QuotaRingView>(R.id.dialogStandardQuotaRing)
        val btnRefreshQuota = dialogView.findViewById<View>(R.id.dialogBtnRefreshQuota)

        val chipTool = dialogView.findViewById<TextView>(R.id.chipToolCalling)
        val chipVis = dialogView.findViewById<TextView>(R.id.chipVision)
        val chipStream = dialogView.findViewById<TextView>(R.id.chipStreaming)
        val chipReason = dialogView.findViewById<TextView>(R.id.chipReasoning)
        val chipCode = dialogView.findViewById<TextView>(R.id.chipCodeEdit)
        val chipSearch = dialogView.findViewById<TextView>(R.id.chipWebSearch)

        chipTool?.visibility = if (caps.supportsTools != TriStateCapability.UNSUPPORTED) View.VISIBLE else View.GONE
        val hasVision = caps.inputModalities?.any { it.contains("vision", true) || it.contains("image", true) } == true ||
            modelId.contains("vision", true) || modelId.contains("omni", true) || modelId.contains("gpt-4o", true) || modelId.contains("gemini", true)
        chipVis?.visibility = if (hasVision) View.VISIBLE else View.GONE
        chipStream?.visibility = if (profile?.streamingEnabled == true) View.VISIBLE else View.GONE
        val hasReasoning = modelId.contains("o1", true) || modelId.contains("o3", true) || modelId.contains("r1", true) ||
            modelId.contains("reason", true) || modelId.contains("thinking", true) || modelId.contains("terra", true)
        chipReason?.visibility = if (hasReasoning) View.VISIBLE else View.GONE
        chipSearch?.visibility = if (webSearchManager.getConfig().enabled || explicitWebSearchProvider()) View.VISIBLE else View.GONE
        chipCode?.visibility = View.VISIBLE

        val breakdownText = dialogView.findViewById<TextView>(R.id.dialogTokenBreakdownText)
        val cumulativeText = dialogView.findViewById<TextView>(R.id.dialogCumulativeText)
        val accountQuotaView = dialogView.findViewById<TextView>(R.id.dialogAccountQuotaText)
        val activeKeyRing = dialogView.findViewById<QuotaRingView>(R.id.dialogActiveKeyRing)
        val activeKeyLabel = dialogView.findViewById<TextView>(R.id.dialogActiveKeyLabel)
        val activeKeyPoolSummary = dialogView.findViewById<TextView>(R.id.dialogActiveKeyPoolSummary)
        val btnSwitchCredential = dialogView.findViewById<TextView>(R.id.dialogBtnSwitchCredential)
        val ctxWindowRowText = dialogView.findViewById<TextView>(R.id.dialogContextWindowRowText)
        val reqSentRowText = dialogView.findViewById<TextView>(R.id.dialogRequestsSentRowText)
        val inputTokRowText = dialogView.findViewById<TextView>(R.id.dialogInputTokensRowText)
        val outputTokRowText = dialogView.findViewById<TextView>(R.id.dialogOutputTokensRowText)
        val speedRowText = dialogView.findViewById<TextView>(R.id.dialogSpeedRowText)
        val compactBtn = dialogView.findViewById<MaterialButton>(R.id.dialogBtnCompactContext)

        titleView.text = modelId
        val connStatus = when {
            isOpenCodeProv && openCodeSignedIn -> "● Account Signed In"
            isOpenCodeProv && runCatching { OpenCodeEngineManager.getInstance(ctx).isReady() }.getOrDefault(false) && keyPoolInit.getKeys(providerId).isEmpty() ->
                "● Built-in Free Ready"
            isAntigravityProv && oauthRegInit.getAccounts("antigravity").isNotEmpty() -> "● Account Signed In"
            isAccountLoginProv && (oauthRegInit.getAccounts(providerId).isNotEmpty() || oauthRegInit.getAccounts("openai").isNotEmpty()) ->
                "● Account Signed In"
            profile == null -> if (hasKey) "● Ready" else "○ Key Required"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.VERIFIED -> "● Ready (Verified)"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.TEST_FAILED -> "✕ Test Failed"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.CONFIGURED_UNTESTED -> "○ Configured (Untested)"
            else -> "○ Key Required"
        }
        statusView.text = "$providerName • $connStatus"

        val ctxLen = caps.contextLength
        contextView.text = if (ctxLen != null && ctxLen > 0) {
            String.format(Locale.US, "%,d tokens (~%.1fM chars)", ctxLen, (ctxLen * 4) / 1_000_000.0)
        } else {
            "Standard Context Window (Auto-budgeted)"
        }

        val maxOut = caps.maxOutputTokens ?: when {
            modelId.contains("claude-3-7", true) || modelId.contains("claude-3.7", true) -> 65536
            modelId.contains("claude-3-5", true) || modelId.contains("claude-3.5", true) -> 8192
            modelId.contains("gemini-2.5-pro", true) || modelId.contains("gemini-2.0-pro", true) -> 65536
            modelId.contains("gemini-2.5-flash", true) || modelId.contains("gemini-2.0-flash", true) -> 8192
            modelId.contains("gpt-4o", true) -> 16384
            modelId.contains("o1", true) || modelId.contains("o3", true) -> 65536
            else -> 8192
        }
        maxOutputView.text = String.format(Locale.US, "%,d tokens (~%.0fk chars)", maxOut, (maxOut * 4) / 1000.0)

        reasoningEngineView.text = when {
            modelId.contains("o1", true) || modelId.contains("o3", true) || modelId.contains("r1", true) ||
                modelId.contains("thinking", true) || modelId.contains("reason", true) ->
                "⚡ Extended CoT • Deep Reasoning Active"
            providerId.contains("antigravity", true) || providerId.contains("agy", true) ->
                "Autonomous ReAct & Tool Multi-Step Planning"
            modelId.contains("claude", true) -> "Adaptive Chain-of-Thought (Extended Thinking)"
            modelId.contains("flash", true) -> "Direct Latency-Optimized High-Speed Stream"
            else -> "Standard Direct Generation (Zero-Shot)"
        }

        val isWebSearchEnabled = webSearchManager.getConfig().enabled || explicitWebSearchProvider()
        knowledgeCutoffView.text = when {
            isWebSearchEnabled -> "🌐 Live Grounded (Real-Time Web)"
            providerId.contains("antigravity", true) || providerId.contains("agy", true) -> "🌐 March 2026 (Live CodeAssist)"
            modelId.contains("gemini", true) -> "March 2026 (Continuous Index)"
            modelId.contains("claude", true) -> "October 2024 (Indexed)"
            modelId.contains("gpt-4o", true) || modelId.contains("o1", true) || modelId.contains("o3", true) -> "October 2024 (Indexed)"
            modelId.contains("deepseek", true) -> "December 2024 (Checkpoint)"
            else -> "Up to Date (Dynamic Grounding)"
        }

        fun updateTelemetryUi() {
            val conv = sessionManager.getActiveConversation(userRootProjectProvider())
            val estTokens = sessionManager.getEffectiveContextTokens(conv)
            val limit = caps.contextLength ?: ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT
            val pct = ((estTokens.toDouble() / limit.toDouble()) * 100.0).coerceIn(0.0, 100.0).toInt()
            meterText?.text = String.format(Locale.US, "%,d / %,d tk (%d%%)", estTokens, limit, pct)
            progressBar?.progress = pct

            val oauthReg = OAuthAccountRegistry.getInstance(ctx)
            val keyPoolMgr = ProviderKeyPoolManager.getInstance(ctx)
            val oauthAccounts = when {
                isAntigravityProv -> oauthReg.getAccounts("antigravity")
                lowerProv == "openai" || lowerProv == "chatgpt" -> oauthReg.getAccounts("openai")
                else -> oauthReg.getAccounts(providerId)
            }
            val activeOAuthAcc = when {
                isAntigravityProv -> oauthReg.getActiveAccount("antigravity")
                lowerProv == "openai" || lowerProv == "chatgpt" -> oauthReg.getActiveAccount("openai")
                else -> oauthReg.getActiveAccount(providerId)
            }
            val ocCreds = if (isOpenCodeProv) runCatching { ocAuthClient.getCachedCredentials() }.getOrDefault(emptyList()) else emptyList()
            val poolKeys = keyPoolMgr.getKeys(providerId)
            val activePoolKey = keyPoolMgr.getActiveEntry(providerId)

            var activeKeyReqsToday = 0
            if (isOpenCodeProv && ocCreds.isNotEmpty() && poolKeys.isEmpty()) {
                val activeOc = ocCreds.firstOrNull { it.active } ?: ocCreds.first()
                val ocQuota = ocAuthClient.getCredentialQuotaInfo(activeOc.id)
                activeKeyReqsToday = ocQuota.requestsToday
                val rawIdentity = activeOc.email.ifBlank { activeOc.label.ifBlank { activeOc.integrationId } }
                val masked = EmailMasker.formatEmailForDisplay(ctx, rawIdentity)
                val isGoAccount = ocQuota.plan.equals("Go", ignoreCase = true) &&
                    (ocQuota.usedPercent != null || ocQuota.remainingPercent != null)
                activeKeyLabel?.text = "OpenCode OAuth · $masked"
                activeKeyPoolSummary?.text = ocAuthClient.formatUsageDisplayLine(isActive = true, info = ocQuota)
                activeKeyRing?.bindFromUsage(
                    usedPercent = if (isGoAccount) ocQuota.usedPercent else null,
                    isExhausted = ocQuota.isAuthError,
                    isRateLimited = false,
                    isHealthyUnknown = !isGoAccount && !ocQuota.isAuthError
                )
                btnSwitchCredential?.visibility = View.VISIBLE
                btnSwitchCredential?.text = if (ocCreds.size > 1) "Switch Account" else "Accounts"
                btnSwitchCredential?.setOnClickListener {
                    val labels = ocCreds.map { cred ->
                        val isCurCred = cred.id == activeOc.id
                        val mark = if (isCurCred) "✓ " else ""
                        val m = EmailMasker.formatEmailForDisplay(ctx, cred.email.ifBlank { cred.label })
                        val q = ocAuthClient.getCredentialQuotaInfo(cred.id)
                        "${mark}$m · ${ocAuthClient.formatUsageDisplayLine(isCurCred, q)}"
                    }.toTypedArray()
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle("Switch OpenCode Account")
                        .setItems(labels) { _, which ->
                            val picked = ocCreds[which]
                            scope.launch {
                                ocAuthClient.activateCredential(picked.id, modelId = modelId)
                                runCatching {
                                    ctx.getSharedPreferences("opencode_session_map_v1", Context.MODE_PRIVATE).edit().clear().apply()
                                }
                                aiAgent.reinitializeWithSelectedModel()
                                updateTelemetryUi()
                                onShowSnackbar("Switched OpenCode account")
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else if (oauthAccounts.isNotEmpty() && activeOAuthAcc != null) {
                val accIndex = oauthAccounts.indexOfFirst { it.id == activeOAuthAcc.id }.let { if (it >= 0) it + 1 else 1 }
                val masked = EmailMasker.formatEmailForDisplay(ctx, activeOAuthAcc.email.ifBlank { activeOAuthAcc.plan.ifBlank { "Signed In" } })
                activeKeyLabel?.text = "Active: Account $accIndex ($masked)"
                val healthyCount = oauthAccounts.count { !it.isQuotaExhausted && it.status == OAuthAccountStatus.HEALTHY }
                activeKeyPoolSummary?.text = "$healthyCount of ${oauthAccounts.size} account${if (oauthAccounts.size == 1) "" else "s"} healthy"
                val isAgyOAuth = providerId.equals("antigravity", ignoreCase = true) || providerId.equals("agy", ignoreCase = true)
                val cachedAgyQ = if (isAgyOAuth) {
                    AntigravityManager.getCachedAccountQuota(activeOAuthAcc.id, activeOAuthAcc.accessToken, modelId, ctx)
                } else null
                val isAgyRateLimited = isAgyOAuth && AntigravityManager.isAccountRateLimitedOverlay(activeOAuthAcc)
                val effectiveRingUsed = if (isAgyOAuth) cachedAgyQ?.usedFraction else activeOAuthAcc.usedPercent
                val effectiveRingExhausted = if (isAgyOAuth) (activeOAuthAcc.status == OAuthAccountStatus.EXPIRED || cachedAgyQ?.isExhausted == true) else (activeOAuthAcc.isQuotaExhausted || activeOAuthAcc.status == OAuthAccountStatus.EXHAUSTED)
                activeKeyRing?.bindFromUsage(
                    usedPercent = effectiveRingUsed,
                    isExhausted = effectiveRingExhausted,
                    isRateLimited = isAgyRateLimited || activeOAuthAcc.status == OAuthAccountStatus.RATE_LIMITED,
                    isHealthyUnknown = if (isAgyOAuth) false else (effectiveRingUsed == null && !isAgyRateLimited && !effectiveRingExhausted)
                )
                btnSwitchCredential?.visibility = View.VISIBLE
                btnSwitchCredential?.text = if (oauthAccounts.size > 1) "Switch Account" else "Accounts"
                btnSwitchCredential?.setOnClickListener {
                    val labels = oauthAccounts.mapIndexed { idx, acc ->
                        val mark = if (acc.id == activeOAuthAcc.id) "✓ " else ""
                        val m = EmailMasker.formatEmailForDisplay(ctx, acc.email.ifBlank { acc.plan })
                        val st = if (acc.isQuotaExhausted) "Exhausted" else acc.status.name.lowercase()
                        "${mark}Account ${idx + 1} ($m) · $st"
                    }.toTypedArray()
                    MaterialAlertDialogBuilder(ctx)
                        .setTitle("Switch Active $providerName Account")
                        .setItems(labels) { _, which ->
                            val picked = oauthAccounts[which]
                            oauthReg.setActiveAccount(providerId, picked.id)
                            SecureKeyStore.putProviderApiKey(ctx, providerId, picked.accessToken)
                            aiAgent.reinitializeWithSelectedModel()
                            updateTelemetryUi()
                            onShowSnackbar("Switched to Account ${which + 1}")
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else if (poolKeys.isNotEmpty() && activePoolKey != null) {
                val keyIdx = poolKeys.indexOfFirst { it.id == activePoolKey.id }.let { if (it >= 0) it + 1 else 1 }
                if (isOpenCodeProv) {
                    val keyQuota = ocAuthClient.getCredentialQuotaInfo("key_${activePoolKey.id}")
                    val mergedReq = maxOf(activePoolKey.requestsUsedToday, keyQuota.requestsToday)
                    val mergedTok = maxOf(activePoolKey.tokensUsedToday, keyQuota.tokensToday)
                    val mergedInfo = keyQuota.copy(requestsToday = mergedReq, tokensToday = mergedTok)
                    activeKeyReqsToday = mergedReq
                    activeKeyLabel?.text = "Active: API Key $keyIdx (${activePoolKey.maskedPreview})"
                    activeKeyPoolSummary?.text = ocAuthClient.formatUsageDisplayLine(isActive = true, info = mergedInfo)
                    activeKeyRing?.bindFromUsage(
                        usedPercent = null,
                        isExhausted = false,
                        isRateLimited = false,
                        isHealthyUnknown = true
                    )
                    btnSwitchCredential?.visibility = View.VISIBLE
                    btnSwitchCredential?.text = if (poolKeys.size > 1) "Switch Key" else "Keys"
                    btnSwitchCredential?.setOnClickListener {
                        val labels = poolKeys.mapIndexed { idx, entry ->
                            val isCurKey = entry.id == activePoolKey.id
                            val mark = if (isCurKey) "✓ " else ""
                            val kq = ocAuthClient.getCredentialQuotaInfo("key_${entry.id}")
                            val mInfo = kq.copy(
                                requestsToday = maxOf(entry.requestsUsedToday, kq.requestsToday),
                                tokensToday = maxOf(entry.tokensUsedToday, kq.tokensToday)
                            )
                            "${mark}API Key ${idx + 1} (${entry.maskedPreview}) · ${ocAuthClient.formatUsageDisplayLine(isCurKey, mInfo)}"
                        }.toTypedArray()
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Switch Active $providerName Key")
                            .setItems(labels) { _, which ->
                                val picked = poolKeys[which]
                                keyPoolMgr.setActiveKey(providerId, picked.id)
                                aiAgent.reinitializeWithSelectedModel()
                                updateTelemetryUi()
                                onShowSnackbar("Switched to API Key ${which + 1}")
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                } else {
                    activeKeyReqsToday = activePoolKey.requestsUsedToday
                    activeKeyLabel?.text = "Active: API Key $keyIdx (${activePoolKey.maskedPreview})"
                    val healthyCount = poolKeys.count { it.status == KeyEntryStatus.HEALTHY }
                    activeKeyPoolSummary?.text = "$healthyCount of ${poolKeys.size} key${if (poolKeys.size == 1) "" else "s"} healthy"
                    activeKeyRing?.bindFromUsage(
                        usedPercent = activePoolKey.usedPercent,
                        isExhausted = activePoolKey.status == KeyEntryStatus.EXHAUSTED || activePoolKey.status == KeyEntryStatus.INVALID,
                        isRateLimited = activePoolKey.status == KeyEntryStatus.RATE_LIMITED,
                        isHealthyUnknown = activePoolKey.status == KeyEntryStatus.HEALTHY && activePoolKey.usedPercent == null
                    )
                    btnSwitchCredential?.visibility = View.VISIBLE
                    btnSwitchCredential?.text = if (poolKeys.size > 1) "Switch Key" else "Keys"
                    btnSwitchCredential?.setOnClickListener {
                        val labels = poolKeys.mapIndexed { idx, entry ->
                            val mark = if (entry.id == activePoolKey.id) "✓ " else ""
                            val st = if (entry.status == KeyEntryStatus.HEALTHY) entry.quotaSummary ?: "Healthy" else entry.status.name.lowercase()
                            "${mark}API Key ${idx + 1} (${entry.maskedPreview}) · $st"
                        }.toTypedArray()
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Switch Active $providerName Key")
                            .setItems(labels) { _, which ->
                                val picked = poolKeys[which]
                                keyPoolMgr.setActiveKey(providerId, picked.id)
                                aiAgent.reinitializeWithSelectedModel()
                                updateTelemetryUi()
                                onShowSnackbar("Switched to API Key ${which + 1}")
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
            } else if (isOpenCodeProv && poolKeys.isEmpty() && SecureKeyStore.getProviderApiKey(ctx, providerId).isNullOrBlank() &&
                runCatching { OpenCodeEngineManager.getInstance(ctx).isReady() }.getOrDefault(false)
            ) {
                val freeQuota = ocAuthClient.getCredentialQuotaInfo("builtin_free")
                activeKeyReqsToday = freeQuota.requestsToday
                val isGoAccount = freeQuota.plan.equals("Go", ignoreCase = true) &&
                    (freeQuota.usedPercent != null || freeQuota.remainingPercent != null)
                activeKeyLabel?.text = "OpenCode Zen · Built-in Free"
                activeKeyPoolSummary?.text = ocAuthClient.formatUsageDisplayLine(isActive = true, info = freeQuota)
                activeKeyRing?.bindFromUsage(
                    usedPercent = if (isGoAccount) freeQuota.usedPercent else null,
                    isExhausted = false,
                    isRateLimited = false,
                    isHealthyUnknown = !isGoAccount
                )
                btnSwitchCredential?.visibility = View.GONE
            } else if (profile?.authStyle == AuthStyle.NONE) {
                activeKeyLabel?.text = "Auth: None (Local / LAN)"
                activeKeyPoolSummary?.text = profile.baseUrl
                activeKeyRing?.setQuotaState(QuotaRingView.RingState.HEALTHY_UNLIMITED, 0f)
                btnSwitchCredential?.visibility = View.GONE
            } else {
                val rawStored = SecureKeyStore.getProviderApiKey(ctx, providerId).orEmpty()
                if (rawStored.isNotBlank()) {
                    activeKeyLabel?.text = "Active: API Key 1 (${ProviderKeyPoolManager.buildMaskedPreview(rawStored)})"
                    activeKeyPoolSummary?.text = "1 of 1 healthy"
                    activeKeyRing?.setQuotaState(QuotaRingView.RingState.HEALTHY_UNLIMITED, 0f)
                } else {
                    activeKeyLabel?.text = "No API Key / Account Configured"
                    activeKeyPoolSummary?.text = "Tap Configure below to add credentials"
                    activeKeyRing?.setQuotaState(QuotaRingView.RingState.EXHAUSTED, 1f)
                }
                btnSwitchCredential?.visibility = View.GONE
            }

            val telemSummary = TokenTelemetryTracker.getInstance(ctx).getSessionSummary()
            val lastCtxTok = if (conv.lastPromptTokens > 0) conv.lastPromptTokens else estTokens
            ctxWindowRowText?.text = String.format(Locale.US, "Context Window: %,d / %,d (%d%%)", lastCtxTok, limit, pct)
            val reqTodayStr = if (activeKeyReqsToday > 0) " · $activeKeyReqsToday today on key" else ""
            reqSentRowText?.text = "Requests Sent: ${conv.sessionRequests} this chat$reqTodayStr"
            val totalIn = if (conv.sessionPromptTokens > 0L) conv.sessionPromptTokens else telemSummary.promptTokens
            val totalCached = if (conv.sessionPromptTokens > 0L) conv.sessionCachedTokens else telemSummary.cachedTokens
            val totalFresh = (totalIn - totalCached).coerceAtLeast(0L)
            val totalOut = if (conv.sessionCompletionTokens > 0L) conv.sessionCompletionTokens else telemSummary.completionTokens
            inputTokRowText?.text = String.format(Locale.US, "Input Tokens: %,d (Cached: %,d · Fresh: %,d)", totalIn, totalCached, totalFresh)
            outputTokRowText?.text = String.format(Locale.US, "Output Tokens: %,d", totalOut)
            val avgSpeedStr = if (telemSummary.avgTokensPerSecond > 0.0) String.format(Locale.US, "%.1f tok/s", telemSummary.avgTokensPerSecond) else "-- tok/s"
            val avgTtftStr = if (telemSummary.avgTtftSeconds > 0.0) String.format(Locale.US, "%.2fs", telemSummary.avgTtftSeconds) else "--"
            speedRowText?.text = "Speed: $avgSpeedStr · Avg TTFT $avgTtftStr"

            fun updateQuotaTelemetry(manual: Boolean = false) {
                val isAntigravity = providerId.equals("antigravity", ignoreCase = true) ||
                    providerId.equals("agy", ignoreCase = true) ||
                    providerId.equals("google-antigravity", ignoreCase = true) ||
                    providerId.equals("google_antigravity", ignoreCase = true) ||
                    profile?.id?.contains("antigravity", ignoreCase = true) == true

                val activeAccount = if (isAntigravity) {
                    oauthReg.getActiveAccount("antigravity")
                        ?: oauthReg.getAllAccounts().firstOrNull { it.provider.contains("antigravity", ignoreCase = true) }
                } else {
                    when (lowerProv) {
                        "openai", "chatgpt" -> oauthReg.getActiveAccount("openai")
                        else -> oauthReg.getActiveAccount(providerId)
                    }
                }

                if (isAntigravity) {
                    standardQuotaContainer?.visibility = View.GONE
                    antigravityQuotaContainer?.visibility = View.VISIBLE
                    val isClaude = modelId.contains("claude", ignoreCase = true)
                    agyHintText?.text = if (isClaude) "Active model uses Anthropic Claude quota pool" else "Active model uses Google Gemini quota pool"
                    val tokenToUse = activeAccount?.accessToken?.takeIf { it.isNotBlank() }
                        ?: SecureKeyStore.getProviderApiKey(ctx, "antigravity")
                        ?: SecureKeyStore.getProviderApiKey(ctx, "google")
                        ?: oauthReg.getActiveAccount("google")?.accessToken
                    if (tokenToUse.isNullOrBlank()) {
                        agy5hText?.text = "Sign in to Antigravity"
                        agyWeeklyText?.text = "Sign in to Antigravity"
                        agyClaude5hText?.text = "Sign in to Antigravity"
                        agyClaudeWeeklyText?.text = "Sign in to Antigravity"
                        accountQuotaView?.text = "Account Quota: Not signed in to Antigravity"
                        return
                    }
                    val statusLabel = if (activeAccount?.isQuotaExhausted == true) "Refreshing token..." else "Fetching..."
                    agy5hText?.text = statusLabel; agyWeeklyText?.text = statusLabel
                    agyClaude5hText?.text = statusLabel; agyClaudeWeeklyText?.text = statusLabel
                    scope.launch {
                        val refreshedAcc = if (activeAccount != null) {
                            runCatching { ProviderOAuthManager.refreshOAuthTokenIfNeeded(ctx, activeAccount) }.getOrNull() ?: activeAccount
                        } else null
                        val effToken = refreshedAcc?.accessToken?.takeIf { it.isNotBlank() } ?: tokenToUse
                        val agyRes = AntigravityManager.fetchAntigravityAccountQuota(
                            token = effToken,
                            projectIdHint = null,
                            accountKey = refreshedAcc?.id ?: providerId,
                            targetModelId = modelId,
                            context = ctx
                        )
                        val fq = agyRes.fullQuota
                        val isLive429 = refreshedAcc != null && AntigravityManager.isAccountRateLimitedOverlay(refreshedAcc)
                        fun applyBucket(b: AntigravityManager.AntigravityQuotaBucket?, tv: TextView?, pb: LinearProgressIndicator?, defaultHex: String) {
                            if (b == null) {
                                tv?.text = "N/A"
                                tv?.setTextColor(Color.parseColor("#808A93"))
                                pb?.progress = 0
                                pb?.setIndicatorColor(Color.parseColor("#808A93"))
                                return
                            }
                            val pctInt = (b.remainingFraction * 100.0).toInt().coerceIn(0, 100)
                            val colHex = when {
                                isLive429 -> "#D29922"
                                pctInt <= 10 -> "#EF4444"
                                pctInt <= 30 -> "#F59E0B"
                                else -> defaultHex
                            }
                            val cdPart = b.countdown.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
                            tv?.text = "$pctInt%$cdPart"
                            tv?.setTextColor(Color.parseColor(colHex))
                            pb?.progress = pctInt
                            pb?.setIndicatorColor(Color.parseColor(colHex))
                        }
                        applyBucket(fq.gemini5h, agy5hText, agy5hProgress, "#22C55E")
                        applyBucket(fq.geminiWeekly, agyWeeklyText, agyWeeklyProgress, "#3B82F6")
                        applyBucket(fq.claude5h, agyClaude5hText, agyClaude5hProgress, "#F59E0B")
                        applyBucket(fq.claudeWeekly, agyClaudeWeeklyText, agyClaudeWeeklyProgress, "#A855F7")

                        accountQuotaView?.text = when {
                            fq.rawLoaded || isLive429 -> "Account Quota: ${agyRes.summaryText}"
                            else -> "Account Quota: Active · Not able to fetch quota"
                        }
                        val hintText = agyRes.probe.errorMessage?.takeIf { it.isNotBlank() }
                        if (!hintText.isNullOrBlank()) {
                            agyDiagHintView?.text = "Endpoint: ${agyRes.probe.endpoint} ($hintText)"
                            agyDiagHintView?.visibility = View.VISIBLE
                        } else {
                            agyDiagHintView?.text = "Source: ${agyRes.probe.endpoint.substringAfterLast(':')}"
                            agyDiagHintView?.visibility = View.VISIBLE
                        }
                        if ((agyRes.remainingFraction ?: 0.0) > 0.01 && refreshedAcc?.isQuotaExhausted == true) {
                            oauthReg.unmarkQuotaExhausted(refreshedAcc.id)
                        }
                        updateTelemetryUi()
                        if (manual) onShowSnackbar("Antigravity quota: ${agyRes.summaryText}")
                    }
                } else if (isOpenCodeProv) {
                    standardQuotaContainer?.visibility = View.VISIBLE
                    antigravityQuotaContainer?.visibility = View.GONE
                    val cachedCreds = ocAuthClient.getCachedCredentials()
                    val activeOc = cachedCreds.firstOrNull { it.active } ?: cachedCreds.firstOrNull()
                    val activeOcPoolKey = keyPoolMgr.getActiveEntry(providerId)
                    fun bindOpenCodeQuotaUi(q: OpenCodeAuthClient.OpenCodeQuotaInfo) {
                        val effectiveQ = if (activeOc == null && activeOcPoolKey != null) {
                            q.copy(
                                requestsToday = maxOf(q.requestsToday, activeOcPoolKey.requestsUsedToday),
                                tokensToday = maxOf(q.tokensToday, activeOcPoolKey.tokensUsedToday)
                            )
                        } else q
                        val isGoAccount = effectiveQ.plan.equals("Go", ignoreCase = true) &&
                            (effectiveQ.remainingPercent != null || effectiveQ.usedPercent != null)
                        val remPct = if (isGoAccount) {
                            effectiveQ.remainingPercent ?: effectiveQ.usedPercent?.let { ((1f - it) * 100f).toInt().coerceIn(0, 100) }
                        } else null
                        val lineText = ocAuthClient.formatUsageDisplayLine(isActive = true, info = effectiveQ)
                        val col = when {
                            effectiveQ.isAuthError -> "#F85149"
                            isGoAccount && remPct != null && remPct <= 10 -> "#F85149"
                            isGoAccount && remPct != null && remPct <= 30 -> "#D29922"
                            else -> "#3FB950"
                        }
                        remainingMeterText?.text = lineText
                        remainingMeterText?.setTextColor(Color.parseColor(col))
                        remainingProgressBar?.progress = remPct ?: if (effectiveQ.isAuthError) 0 else 100
                        remainingProgressBar?.setIndicatorColor(Color.parseColor(col))
                        standardQuotaRing?.bindFromUsage(
                            usedPercent = if (isGoAccount) effectiveQ.usedPercent else null,
                            isExhausted = effectiveQ.isAuthError,
                            isRateLimited = false,
                            isHealthyUnknown = !isGoAccount && !effectiveQ.isAuthError
                        )
                        accountQuotaView?.text = "Account Quota: $lineText"
                    }
                    val initialQ = when {
                        activeOc != null -> ocAuthClient.getCredentialQuotaInfo(activeOc.id)
                        activeOcPoolKey != null -> ocAuthClient.getCredentialQuotaInfo("key_${activeOcPoolKey.id}")
                        else -> ocAuthClient.getCredentialQuotaInfo("builtin_free")
                    }
                    bindOpenCodeQuotaUi(initialQ)
                    scope.launch {
                        val liveQ = when {
                            activeOc != null -> ocAuthClient.fetchLiveQuotaForCredential(activeOc, manualRefresh = manual)
                            activeOcPoolKey != null -> initialQ
                            else -> ocAuthClient.fetchBuiltinFreeQuota()
                        }
                        bindOpenCodeQuotaUi(liveQ)
                        if (manual) onShowSnackbar("OpenCode / Zen: ${ocAuthClient.formatUsageDisplayLine(true, liveQ)}")
                    }
                } else {
                    standardQuotaContainer?.visibility = View.VISIBLE
                    antigravityQuotaContainer?.visibility = View.GONE
                    val activePoolPair = keyPoolMgr.getActiveHealthyKey(providerId)
                        ?: keyPoolMgr.getActiveEntry(providerId)?.let { e -> keyPoolMgr.getPlaintextKey(providerId, e.id)?.let { k -> Pair(e, k) } }
                    val tokenToUse = activeAccount?.accessToken?.takeIf { it.isNotBlank() }
                        ?: activePoolPair?.second?.takeIf { it.isNotBlank() }
                        ?: SecureKeyStore.getProviderApiKey(ctx, providerId)
                    if (tokenToUse.isNullOrBlank() && profile?.authStyle != AuthStyle.NONE) {
                        val msg = "API key / auth not configured"
                        remainingMeterText?.text = msg
                        remainingMeterText?.setTextColor(Color.parseColor("#9E9E9E"))
                        remainingProgressBar?.progress = 0
                        remainingProgressBar?.setIndicatorColor(Color.parseColor("#555555"))
                        standardQuotaRing?.setQuotaState(QuotaRingView.RingState.UNCHECKED)
                        accountQuotaView?.text = "Account Quota: $msg"
                        return
                    }
                    remainingMeterText?.text = "Fetching quota..."
                    remainingMeterText?.setTextColor(Color.parseColor("#9E9E9E"))
                    standardQuotaRing?.setQuotaState(QuotaRingView.RingState.UNCHECKED)
                    scope.launch {
                        val snap = registryManager.fetchProviderQuota(providerId, tokenToUse, modelId, manual)
                        if (snap.isSupported) {
                            val pct = snap.remainingPercent
                            val usedPct = snap.usedPercent ?: pct?.let { (100 - it).coerceIn(0, 100) / 100f }
                            val col = when {
                                snap.isExhausted || (pct != null && pct <= 10) -> "#F85149"
                                pct != null && pct <= 30 -> "#D29922"
                                pct != null -> "#3FB950"
                                else -> "#6E8BFF"
                            }
                            remainingMeterText?.text = snap.headline
                            remainingMeterText?.setTextColor(Color.parseColor(col))
                            remainingProgressBar?.progress = pct ?: 0
                            remainingProgressBar?.setIndicatorColor(Color.parseColor(col))
                            standardQuotaRing?.bindFromUsage(usedPct, snap.isExhausted, false, usedPct == null)
                            accountQuotaView?.text = snap.detailText
                            if (activePoolPair != null) {
                                keyPoolMgr.updateKeyQuota(
                                    providerId = providerId,
                                    keyId = activePoolPair.first.id,
                                    usedAmount = snap.usedAmount,
                                    limitAmount = snap.limitAmount,
                                    remainingAmount = snap.remainingAmount,
                                    usedPercent = usedPct,
                                    quotaSummary = snap.headline,
                                    isExhausted = snap.isExhausted,
                                    isInvalid = snap.isUnauthorized,
                                    resetAtMs = snap.resetAtMs
                                )
                            }
                            if (activeAccount != null) {
                                oauthReg.updateAccountQuota(
                                    accountId = activeAccount.id,
                                    usedPercent = usedPct,
                                    usageSummary = snap.headline,
                                    isExhausted = snap.isExhausted
                                )
                            }
                        } else if (snap.isError) {
                            remainingMeterText?.text = snap.headline
                            remainingMeterText?.setTextColor(Color.parseColor("#F85149"))
                            remainingProgressBar?.progress = 0
                            remainingProgressBar?.setIndicatorColor(Color.parseColor("#F85149"))
                            standardQuotaRing?.setQuotaState(QuotaRingView.RingState.EXHAUSTED, 1f)
                            accountQuotaView?.text = snap.detailText
                        } else if ((lowerProv == "openai" || lowerProv == "chatgpt") && activeAccount?.accessToken?.isNotBlank() == true) {
                            val gpt = ProviderOAuthManager.fetchChatGptQuota(activeAccount.accessToken)
                            val remPct = gpt.remainingFraction?.let { (it * 100.0).toInt().coerceIn(0, 100) }
                            val usedPct = gpt.remainingFraction?.let { (1.0 - it).toFloat().coerceIn(0f, 1f) } ?: activeAccount.usedPercent
                            val col = when {
                                gpt.isExhausted || (remPct != null && remPct <= 10) -> "#F85149"
                                remPct != null && remPct <= 30 -> "#D29922"
                                else -> "#3FB950"
                            }
                            remainingMeterText?.text = gpt.label
                            remainingMeterText?.setTextColor(Color.parseColor(col))
                            remainingProgressBar?.progress = remPct ?: if (gpt.isExhausted) 0 else 100
                            remainingProgressBar?.setIndicatorColor(Color.parseColor(col))
                            standardQuotaRing?.bindFromUsage(usedPct, gpt.isExhausted, false, usedPct == null)
                            accountQuotaView?.text = "Account Quota: ${gpt.label}"
                            oauthReg.updateAccountQuota(
                                accountId = activeAccount.id,
                                usedPercent = usedPct,
                                usageSummary = gpt.label,
                                isExhausted = gpt.isExhausted
                            )
                        } else {
                            remainingMeterText?.text = snap.headline
                            remainingMeterText?.setTextColor(Color.parseColor("#9E9E9E"))
                            remainingProgressBar?.progress = 0
                            remainingProgressBar?.setIndicatorColor(Color.parseColor("#555555"))
                            standardQuotaRing?.setQuotaState(QuotaRingView.RingState.UNCHECKED)
                            accountQuotaView?.text = "Account Quota: ${snap.detailText}"
                        }
                        if (manual) onShowSnackbar("${profile?.displayName ?: providerId}: ${snap.headline}")
                    }
                }
            }

            btnRefreshQuota?.setOnClickListener { updateQuotaTelemetry(manual = true) }
            btnRefreshAgyQuota?.setOnClickListener { updateQuotaTelemetry(manual = true) }
            updateQuotaTelemetry(manual = false)

            val lastUsage = aiAgent.getLastTokenUsage()
            breakdownText?.text = if (lastUsage != null) {
                val cachedInfo = (lastUsage.cachedPromptTokens ?: 0).takeIf { it > 0 }?.let { " • Cached: $it" }.orEmpty()
                val reasoningInfo = (lastUsage.thinkingTokens ?: 0).takeIf { it > 0 }?.let { " • Reason: $it" }.orEmpty()
                val latInfo = if (lastUsage.latencyMs > 0) String.format(Locale.US, " • Latency: %.1fs", lastUsage.latencyMs / 1000.0) else ""
                "Last Request: In: ${lastUsage.promptTokens} • Out: ${lastUsage.completionTokens}$reasoningInfo$cachedInfo$latInfo"
            } else "Last Request: No metrics recorded yet in this session."

            val cumUsage = aiAgent.getCumulativeTokenUsage()
            cumulativeText?.text = String.format(Locale.US, "Session Usage: %,d prompt + %,d completion tokens", cumUsage.promptTokens, cumUsage.completionTokens)
        }

        updateTelemetryUi()
        compactBtn?.setOnClickListener { onPerformManualCompaction { updateTelemetryUi() } }

        val dialog = ObsidianDialogHelper.showCustomDialog(ctx, dialogView, 0.94f)
        btnCloseModelInfo?.setOnClickListener { dialog.dismiss() }
        dialogView.findViewById<MaterialButton>(R.id.dialogBtnSearchModels).setOnClickListener {
            dialog.dismiss()
            ProviderProfileDialogs.showSearchableModelPickerDialog(ctx, scope, providerId) { selectedModel ->
                agentsHelper.setAgent(selectedModel)
                aiAgent.reinitializeWithSelectedModel()
                onModelOrProviderChanged()
                onShowSnackbar("Model: $selectedModel (conversation preserved)")
            }
        }
        dialogView.findViewById<MaterialButton>(R.id.dialogBtnSwitchProvider).setOnClickListener {
            dialog.dismiss()
            showDualTabSwitchProviderDialog(ctx, scope)
        }
        val configureKeyBtn = dialogView.findViewById<MaterialButton>(R.id.dialogBtnConfigureKey)
        val disableConfigureBtn = isAccountLoginProv && !CursedDialogHelper.isAllowConfigureForAccountLogin(ctx)
        if (disableConfigureBtn) {
            configureKeyBtn.isEnabled = false
            configureKeyBtn.isClickable = false
            configureKeyBtn.alpha = 0.38f
            configureKeyBtn.backgroundTintList = ColorStateList.valueOf(DesignTokens.border(ctx))
            configureKeyBtn.setTextColor(DesignTokens.textSecondary(ctx))
        }
        configureKeyBtn.setOnClickListener {
            if (!configureKeyBtn.isEnabled) return@setOnClickListener
            dialog.dismiss()
            if (profile != null) {
                ProviderProfileDialogs.showEditProfileDialog(
                    context = ctx,
                    scope = scope,
                    profile = profile,
                    isNew = false,
                    onProfileSaved = { updated ->
                        aiAgent.refreshRegisteredProfiles()
                        aiAgent.setProvider(updated.id)
                        onModelOrProviderChanged()
                    }
                )
            }
        }
    }

    fun showDualTabSwitchProviderDialog(context: Context, scope: LifecycleCoroutineScope) {
        val density = context.resources.displayMetrics.density
        val rootLayout = ObsidianDialogHelper.createDialogShell(context, 14)
        var dialog: AlertDialog? = null
        rootLayout.addView(ObsidianDialogHelper.createHeader(
            context, "Switch AI Provider", "Choose API profile or connected OAuth account"
        ) { dialog?.dismiss() })

        val indigo = Color.parseColor("#6E8BFF")
        val mutedSlate = Color.parseColor("#6B7280")
        val tabLayout = TabLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            tabMode = TabLayout.MODE_FIXED
            tabGravity = TabLayout.GRAVITY_FILL
            setSelectedTabIndicatorColor(indigo)
            setTabTextColors(mutedSlate, indigo)
            addTab(newTab().setText("API Providers"))
            addTab(newTab().setText("Account Login"))
        }
        rootLayout.addView(tabLayout)

        val container = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * density).toInt()
            )
        }
        rootLayout.addView(container)

        fun onSurfaceColor(): Int {
            val tv = TypedValue()
            return if (context.theme.resolveAttribute(com.google.android.material.R.attr.colorOnSurface, tv, true)) tv.data else Color.WHITE
        }

        fun openAiSettingsOrHub(tabIndex: Int) {
            if (onOpenAiSettings != null) {
                onOpenAiSettings.invoke(tabIndex)
            } else {
                ProviderOAuthManager.showOAuthAccountsHubDialog(context, scope) { connected ->
                    if (connected.isNotBlank()) {
                        agentsHelper.setProvider(connected)
                        aiAgent.setProvider(connected)
                        aiAgent.reinitializeWithSelectedModel()
                        onModelOrProviderChanged()
                        onShowSnackbar("Switched to $connected")
                    }
                }
            }
        }

        fun renderManageFooterButton(targetTab: Int): MaterialButton = MaterialButton(context).apply {
            text = "+ Manage / Add Providers & Accounts"
            textSize = 12f
            cornerRadius = (8 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * density).toInt() }
            setOnClickListener {
                dialog?.dismiss()
                openAiSettingsOrHub(targetTab)
            }
        }

        fun hasRealStoredApiKey(providerId: String): Boolean {
            val raw = runCatching { SecureKeyStore.getProviderApiKey(context, providerId).orEmpty().trim() }.getOrDefault("")
            return raw.isNotBlank() && !raw.equals("public", ignoreCase = true)
        }

        fun renderApiTab(): View {
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            }
            scroll.addView(list)

            val favIds = registryManager.getFavoriteProviderIds()
            val keyPoolMgr = ProviderKeyPoolManager.getInstance(context)
            val oauthReg = OAuthAccountRegistry.getInstance(context)
            val accountOnlyIds = setOf("antigravity", "agy", "opencode", "opencode_zen", "opencode-zen")
            val configuredProfiles = registryManager.getSortedProfilesWithFavoritesFirst(onlyEnabled = true)
                .filter { p ->
                    val pidLower = p.id.lowercase(Locale.ROOT)
                    if (pidLower in accountOnlyIds) return@filter false
                    val poolHasKeys = keyPoolMgr.getKeys(p.id).isNotEmpty()
                    if (pidLower == "openai" && !poolHasKeys && oauthReg.getAccounts("openai").isNotEmpty()) {
                        return@filter false
                    }
                    val hasManualKey = poolHasKeys || hasRealStoredApiKey(p.id)
                    val isNoAuthCustom = p.authStyle == AuthStyle.NONE && p.baseUrl.isNotBlank()
                    hasManualKey || isNoAuthCustom
                }
            val currentProv = agentsHelper.getProvider()
            var addedFavHeader = false
            var addedRestHeader = false

            if (configuredProfiles.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = "No configured API providers yet. Add a key or custom endpoint in AI Settings."
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#9AA3B2"))
                    setPadding((4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt(), (8 * density).toInt())
                })
            }

            for (p in configuredProfiles) {
                val isFav = p.id.lowercase(Locale.ROOT) in favIds
                if (isFav && !addedFavHeader) {
                    addedFavHeader = true
                    list.addView(TextView(context).apply {
                        text = "★ FAVORITES"
                        textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#FBBF24"))
                        setPadding((4 * density).toInt(), (2 * density).toInt(), 0, (6 * density).toInt())
                    })
                } else if (!isFav && addedFavHeader && !addedRestHeader) {
                    addedRestHeader = true
                    list.addView(TextView(context).apply {
                        text = "CONFIGURED PROVIDERS"
                        textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#6B7280"))
                        setPadding((4 * density).toInt(), (8 * density).toInt(), 0, (6 * density).toInt())
                    })
                }
                val connState = registryManager.getConnectionState(p)
                val isActive = p.id.equals(currentProv, ignoreCase = true)

                val card = MaterialCardView(context).apply {
                    radius = 8 * density
                    cardElevation = 0f
                    strokeWidth = (1 * density).toInt()
                    strokeColor = Color.parseColor(if (isActive) "#3A4D8F" else "#282E3A")
                    setCardBackgroundColor(Color.parseColor(if (isActive) "#1A2238" else "#16191F"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                    isClickable = true; isFocusable = true
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }
                row.addView(ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()).apply { marginEnd = (10 * density).toInt() }
                    ProviderIconHelper.bindLogo(this, p.id, null)
                })
                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(context).apply {
                    text = p.displayName; textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(onSurfaceColor())
                })
                info.addView(TextView(context).apply {
                    val statusText = when {
                        isActive -> "● Active in Chat"
                        connState == ProviderConnectionStatus.VERIFIED -> "✓ Verified & Ready"
                        connState == ProviderConnectionStatus.TEST_FAILED -> "✕ Verification Failed"
                        else -> "✓ Configured & Ready"
                    }
                    text = "$statusText • Model: ${p.selectedModelId}"; textSize = 11.5f
                    setTextColor(when {
                        isActive -> Color.parseColor("#6E8BFF")
                        connState == ProviderConnectionStatus.VERIFIED -> Color.parseColor("#3FB950")
                        connState == ProviderConnectionStatus.TEST_FAILED -> Color.parseColor("#F85149")
                        else -> Color.parseColor("#9AA3B2")
                    })
                })
                row.addView(info)
                val actionBtn = MaterialButton(context).apply {
                    text = if (isActive) "Active" else "Switch"; isEnabled = !isActive
                    textSize = 11.5f; cornerRadius = (8 * density).toInt()
                    setOnClickListener {
                        dialog?.dismiss()
                        agentsHelper.setProvider(p.id)
                        aiAgent.setProvider(p.id)
                        if (p.selectedModelId.isNotBlank()) agentsHelper.setAgent(p.selectedModelId)
                        aiAgent.reinitializeWithSelectedModel()
                        onModelOrProviderChanged()
                        onShowSnackbar("Switched to ${p.displayName} (${p.selectedModelId})")
                    }
                }
                row.addView(actionBtn)
                card.addView(row)
                card.setOnClickListener { actionBtn.performClick() }
                list.addView(card)
            }
            list.addView(renderManageFooterButton(targetTab = 0))
            return scroll
        }

        fun renderAccountTab(): View {
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            }
            scroll.addView(list)

            val registry = OAuthAccountRegistry.getInstance(context)
            val keyPoolMgr = ProviderKeyPoolManager.getInstance(context)
            val currentProv = agentsHelper.getProvider()
            val openCodeReady = OpenCodeEngineManager.getInstance(context).isReady()
            val openCodeKeysCount = keyPoolMgr.getKeys("opencode").size
            val openCodeStoredKey = hasRealStoredApiKey("opencode")

            data class ConnectedAccountCard(
                val providerId: String,
                val displayName: String,
                val defaultModel: String,
                val statusLine: String,
                val isActive: Boolean
            )

            val connectedCards = mutableListOf<ConnectedAccountCard>()

            val agyAccs = registry.getAccounts("antigravity")
            val agyActive = registry.getActiveAccount("antigravity")
            if (agyAccs.isNotEmpty() && agyActive != null) {
                val isCur = currentProv.equals("antigravity", ignoreCase = true) || currentProv.equals("agy", ignoreCase = true)
                val email = EmailMasker.formatEmailForDisplay(context, agyActive.email.ifBlank { agyActive.plan.ifBlank { "Signed In" } })
                connectedCards.add(
                    ConnectedAccountCard(
                        providerId = "antigravity",
                        displayName = "Google Antigravity",
                        defaultModel = "gemini-3.8-flash-tiered",
                        statusLine = if (isCur) "● Active: $email (${agyAccs.size} connected)" else "✓ Logged In: $email (${agyAccs.size} account${if (agyAccs.size > 1) "s" else ""})",
                        isActive = isCur
                    )
                )
            }

            val openaiAccs = registry.getAccounts("openai")
            val openaiActive = registry.getActiveAccount("openai")
            if (openaiAccs.isNotEmpty() && openaiActive != null) {
                val isCur = currentProv.equals("openai", ignoreCase = true)
                val email = EmailMasker.formatEmailForDisplay(context, openaiActive.email.ifBlank { openaiActive.plan.ifBlank { "Signed In" } })
                connectedCards.add(
                    ConnectedAccountCard(
                        providerId = "openai",
                        displayName = "OpenAI / ChatGPT",
                        defaultModel = "gpt-4o",
                        statusLine = if (isCur) "● Active: $email (${openaiAccs.size} connected)" else "✓ Logged In: $email (${openaiAccs.size} account${if (openaiAccs.size > 1) "s" else ""})",
                        isActive = isCur
                    )
                )
            }

            val ocAccs = registry.getAccounts("opencode")
            val ocActiveAcc = registry.getActiveAccount("opencode")
            if (openCodeReady || ocAccs.isNotEmpty() || openCodeKeysCount > 0 || openCodeStoredKey) {
                val isCur = currentProv.equals("opencode", ignoreCase = true) ||
                    currentProv.equals("opencode_zen", ignoreCase = true) ||
                    currentProv.equals("opencode-zen", ignoreCase = true)
                val detail = when {
                    ocActiveAcc != null -> {
                        val mail = EmailMasker.formatEmailForDisplay(context, ocActiveAcc.email.ifBlank { ocActiveAcc.plan.ifBlank { "OpenCode Account" } })
                        "$mail (${ocAccs.size} account${if (ocAccs.size > 1) "s" else ""})"
                    }
                    openCodeKeysCount > 0 -> "Built-in Free Models + $openCodeKeysCount key${if (openCodeKeysCount > 1) "s" else ""}"
                    openCodeStoredKey -> "Built-in Free Models + API Key"
                    else -> "Built-in Free Models Ready"
                }
                connectedCards.add(
                    ConnectedAccountCard(
                        providerId = "opencode",
                        displayName = "OpenCode / Zen",
                        defaultModel = "big-pickle",
                        statusLine = if (isCur) "● Active: $detail" else "✓ Ready: $detail",
                        isActive = isCur
                    )
                )
            }

            if (connectedCards.isEmpty()) {
                list.addView(TextView(context).apply {
                    text = "No connected accounts yet. Sign in to Google Antigravity, OpenAI, or OpenCode in AI Settings."
                    textSize = 12.5f
                    setTextColor(Color.parseColor("#9AA3B2"))
                    setPadding((4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt(), (8 * density).toInt())
                })
            }

            for (meta in connectedCards) {
                val card = MaterialCardView(context).apply {
                    radius = 8 * density; cardElevation = 0f; strokeWidth = (1 * density).toInt()
                    strokeColor = Color.parseColor(if (meta.isActive) "#3A4D8F" else "#282E3A")
                    setCardBackgroundColor(Color.parseColor(if (meta.isActive) "#1A2238" else "#16191F"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                    isClickable = true; isFocusable = true
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }
                row.addView(ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()).apply { marginEnd = (10 * density).toInt() }
                    ProviderIconHelper.bindLogo(this, meta.providerId, meta.defaultModel)
                })
                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(context).apply {
                    text = meta.displayName; textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(onSurfaceColor())
                })
                info.addView(TextView(context).apply {
                    text = meta.statusLine
                    textSize = 11.5f
                    setTextColor(Color.parseColor(if (meta.isActive) "#6E8BFF" else "#3FB950"))
                })
                row.addView(info)
                val actionBtn = MaterialButton(context).apply {
                    text = if (meta.isActive) "Active" else "Switch"
                    isEnabled = !meta.isActive
                    textSize = 11.5f; cornerRadius = (8 * density).toInt()
                    setOnClickListener {
                        dialog?.dismiss()
                        agentsHelper.setProvider(meta.providerId)
                        aiAgent.setProvider(meta.providerId)
                        val model = registryManager.getProfile(meta.providerId)?.selectedModelId?.takeIf { it.isNotBlank() } ?: meta.defaultModel
                        agentsHelper.setAgent(model)
                        aiAgent.reinitializeWithSelectedModel()
                        onModelOrProviderChanged()
                        onShowSnackbar("Switched to ${meta.displayName} ($model)")
                    }
                }
                row.addView(actionBtn)
                card.addView(row)
                card.setOnClickListener { actionBtn.performClick() }
                list.addView(card)
            }

            list.addView(renderManageFooterButton(targetTab = 1))
            return scroll
        }

        container.removeAllViews()
        container.addView(renderApiTab())
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                container.removeAllViews()
                container.addView(if (tab?.position == 0) renderApiTab() else renderAccountTab())
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
        dialog = ObsidianDialogHelper.showCustomDialog(context, rootLayout, 0.94f)
    }

    fun release() {
        pillObserverJob?.cancel()
        pillObserverJob = null
        pillObserverScope?.cancel()
        pillObserverScope = null
        agentSwitcherPill = null
        engineOptionViews.clear()
    }
}
