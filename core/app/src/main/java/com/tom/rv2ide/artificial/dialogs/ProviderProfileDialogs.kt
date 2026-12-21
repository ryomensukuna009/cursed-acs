package com.tom.rv2ide.artificial.dialogs

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.artificial.discovery.ModelDiscoveryService
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.DiscoveredModel
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderApiKeyEntry
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.ProviderTemplates
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.artificial.quota.QuotaRingView
import com.tom.rv2ide.artificial.secrets.SecretRedactor
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.tools.SearchProviderType
import com.tom.rv2ide.artificial.tools.WebSearchConfig
import com.tom.rv2ide.artificial.tools.WebSearchManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ProviderProfileDialogs {

    fun showAddFromTemplateDialog(
        context: Context,
        scope: CoroutineScope,
        onProfileSaved: (ProviderProfile) -> Unit
    ) {
        val templates = ProviderTemplates.getSetupTemplates()
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = ObsidianDialogHelper.createDialogShell(context, 16)
        shell.addView(ObsidianDialogHelper.createHeader(
            context,
            "Add AI Provider",
            "Choose a preset protocol template"
        ) { dialog?.dismiss() })

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (340 * d).toInt()
            ).apply { topMargin = px(12) }
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)

        for (chosen in templates) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = ObsidianDialogHelper.rippleSurface(context, ObsidianDialogHelper.BG_SURFACE, ObsidianDialogHelper.STROKE_HAIRLINE, 8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(6) }
                isClickable = true
                isFocusable = true
            }
            val logo = android.widget.ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
                com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, chosen.id, null)
            }
            row.addView(logo)

            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(context).apply {
                text = chosen.displayName
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
            })
            col.addView(TextView(context).apply {
                text = chosen.protocol.name
                textSize = 11f
                setTextColor(ObsidianDialogHelper.TEXT_MUTED)
            })
            row.addView(col)

            row.setOnClickListener {
                dialog?.dismiss()
                val newProfile = ProviderTemplates.createCustomProfileFromTemplate(
                    template = chosen,
                    customDisplayName = if (chosen.id == "custom") "Custom Provider" else "${chosen.displayName} (Custom)"
                )
                showEditProfileDialog(
                    context = context,
                    scope = scope,
                    profile = newProfile,
                    isNew = true,
                    onProfileSaved = onProfileSaved,
                    onProfileDeleted = {}
                )
            }
            list.addView(row)
        }
        shell.addView(scroll)
        dialog = ObsidianDialogHelper.showCustomDialog(context, shell, 0.90f)
    }

    fun showEditProfileDialog(
        context: Context,
        scope: CoroutineScope,
        profile: ProviderProfile,
        isNew: Boolean = false,
        onProfileSaved: (ProviderProfile) -> Unit,
        onProfileDeleted: (String) -> Unit = {}
    ) {
        val registry = ProviderRegistryManager.getInstance(context)
        val discoveryService = ModelDiscoveryService()
        val pad = (16 * context.resources.displayMetrics.density).toInt()

        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad)
        }
        scroll.addView(container)

        fun addLabel(text: String): TextView {
            return TextView(context).apply {
                this.text = text
                textSize = 12f
                setPadding(0, pad / 2, 0, 4)
                container.addView(this)
            }
        }

        addLabel("Display Name")
        val nameInput = EditText(context).apply {
            setText(profile.displayName)
            hint = "e.g., OpenRouter, Ollama LAN, Custom vLLM"
            container.addView(this)
        }

        addLabel("API Protocol / Compatibility Type")
        val protocols = ApiProtocol.entries
        val protocolSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                protocols.map { it.name }
            )
            setSelection(protocols.indexOf(profile.protocol).coerceAtLeast(0))
            container.addView(this)
        }

        addLabel("Base URL")
        val baseUrlInput = EditText(context).apply {
            setText(profile.baseUrl)
            hint = "https://api.openai.com/v1"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            container.addView(this)
        }

        val keyPool = ProviderKeyPoolManager.getInstance(context)
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        // --- Obsidian API Keys Pool Section ---
        val poolSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = ObsidianDialogHelper.roundedSurface(context, ObsidianDialogHelper.BG_SURFACE, ObsidianDialogHelper.STROKE_HAIRLINE, 8, 1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(6) }
        }

        val poolHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val poolTitleTv = TextView(context).apply {
            text = "API Keys Pool"
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        poolHeaderRow.addView(poolTitleTv)

        val refreshQuotaBtn = ObsidianDialogHelper.createButton(context, "Refresh", indigo = true, heightDp = 28) {}
        poolHeaderRow.addView(refreshQuotaBtn)
        poolSection.addView(poolHeaderRow)

        val poolHintTv = TextView(context).apply {
            text = "Paste one or more API keys (one per line or comma-separated). Auto-rotates on 429/402."
            textSize = 11f
            setTextColor(ObsidianDialogHelper.TEXT_MUTED)
            setPadding(0, px(3), 0, px(6))
        }
        poolSection.addView(poolHintTv)

        val bulkKeyInput = ObsidianDialogHelper.createInput(
            context,
            "Paste one or more API keys — one per line or comma-separated",
            minLines = 2,
            maxLines = 4
        ).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(6)
            }
        }
        poolSection.addView(bulkKeyInput)

        val addKeysRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        val addKeysBtn = ObsidianDialogHelper.createButton(context, "+ Add Key(s)", indigo = true, heightDp = 32) {}
        addKeysRow.addView(addKeysBtn)
        poolSection.addView(addKeysRow)

        val keysListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        poolSection.addView(keysListContainer)
        container.addView(poolSection)

        fun formatKeySubtitle(entry: ProviderApiKeyEntry): Pair<String, Int> {
            val activeTag = if (entry.isActive) " · Active" else ""
            return when (entry.status) {
                KeyEntryStatus.EXHAUSTED -> {
                    val base = entry.quotaSummary?.takeIf { it.isNotBlank() } ?: "Exhausted"
                    Pair("$base$activeTag", ObsidianDialogHelper.STATUS_ERROR)
                }
                KeyEntryStatus.INVALID -> {
                    Pair("Invalid / Unauthorized$activeTag", ObsidianDialogHelper.STATUS_ERROR)
                }
                KeyEntryStatus.RATE_LIMITED -> {
                    val rem = keyPool.formatCooldownRemaining(entry.cooldownUntilMs)
                    val base = if (entry.cooldownUntilMs > System.currentTimeMillis()) "429 Cooldown $rem" else "Rate limited"
                    Pair("$base$activeTag", ObsidianDialogHelper.STATUS_WARNING)
                }
                KeyEntryStatus.HEALTHY -> {
                    val base = when {
                        !entry.quotaSummary.isNullOrBlank() -> entry.quotaSummary
                        entry.limitAmount != null && entry.remainingAmount != null ->
                            String.format(java.util.Locale.US, "$%.2f / $%.2f left", entry.remainingAmount, entry.limitAmount)
                        entry.requestsUsedToday > 0 || entry.tokensUsedToday > 0L -> {
                            val tokPart = if (entry.tokensUsedToday > 0L) {
                                " · ${ProviderKeyPoolManager.formatCompactTokens(entry.tokensUsedToday)} tok"
                            } else ""
                            "Healthy · ${entry.requestsUsedToday} req$tokPart today"
                        }
                        entry.lastCheckedMs > 0L -> "Healthy"
                        else -> "Tap to activate"
                    }
                    Pair("$base$activeTag", if (entry.isActive) ObsidianDialogHelper.STATUS_SUCCESS else ObsidianDialogHelper.TEXT_SECONDARY)
                }
            }
        }

        fun renderKeyPoolRows() {
            keysListContainer.removeAllViews()
            val keys = keyPool.getKeys(profile.id)
            poolTitleTv.text = if (keys.isEmpty()) "API Keys Pool" else "API Keys Pool (${keys.size})"
            if (keys.isEmpty()) {
                keysListContainer.addView(TextView(context).apply {
                    text = "No keys saved yet. Paste one or more keys above and tap '+ Add Key(s)'."
                    textSize = 11.5f
                    setTextColor(ObsidianDialogHelper.TEXT_MUTED)
                    setPadding(px(2), px(4), px(2), px(4))
                })
                return
            }
            for (entry in keys) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(8), px(8), px(8))
                    background = ObsidianDialogHelper.rippleSurface(
                        context,
                        ObsidianDialogHelper.BG_CHIP,
                        if (entry.isActive) ObsidianDialogHelper.STROKE_INDIGO else ObsidianDialogHelper.STROKE_HAIRLINE,
                        6
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        keyPool.setActiveKey(profile.id, entry.id)
                        renderKeyPoolRows()
                        Toast.makeText(context, "Active key: ${entry.label} (${entry.maskedPreview})", Toast.LENGTH_SHORT).show()
                    }
                }

                val ring = QuotaRingView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(px(24), px(24)).apply { marginEnd = px(10) }
                    bindFromUsage(
                        usedPercent = entry.usedPercent,
                        isExhausted = entry.status == KeyEntryStatus.EXHAUSTED || entry.status == KeyEntryStatus.INVALID,
                        isRateLimited = entry.status == KeyEntryStatus.RATE_LIMITED,
                        isHealthyUnknown = entry.status == KeyEntryStatus.HEALTHY && entry.usedPercent == null && entry.lastCheckedMs > 0L
                    )
                }
                row.addView(ring)

                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(context).apply {
                    text = "${entry.label} · ${entry.maskedPreview}"
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
                val (subText, subColor) = formatKeySubtitle(entry)
                infoCol.addView(TextView(context).apply {
                    text = subText
                    textSize = 11f
                    setTextColor(subColor)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                row.addView(infoCol)

                val delBtn = TextView(context).apply {
                    text = "✕"
                    textSize = 12f
                    setTextColor(ObsidianDialogHelper.STATUS_ERROR)
                    gravity = Gravity.CENTER
                    background = ObsidianDialogHelper.rippleSurface(context, android.graphics.Color.parseColor("#261316"), android.graphics.Color.parseColor("#522328"), 6)
                    layoutParams = LinearLayout.LayoutParams(px(28), px(28)).apply { marginStart = px(6) }
                    isClickable = true
                    isFocusable = true
                    contentDescription = "Delete key ${entry.label}"
                    setOnClickListener {
                        keyPool.removeKey(profile.id, entry.id)
                        renderKeyPoolRows()
                    }
                }
                row.addView(delBtn)
                keysListContainer.addView(row)
            }
        }

        fun refreshPoolQuotas(showToast: Boolean) {
            val keys = keyPool.getKeys(profile.id)
            val typedKey = com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(context, profile.id)?.takeIf { it.isNotBlank() }
            if (keys.isEmpty() && typedKey.isNullOrBlank()) {
                if (showToast) Toast.makeText(context, "Add or enter an API key first", Toast.LENGTH_SHORT).show()
                return
            }
            refreshQuotaBtn.isEnabled = false
            refreshQuotaBtn.text = "..."
            scope.launch {
                val baseUrlOverride = baseUrlInput.text?.toString()?.trim()?.takeIf { it.isNotBlank() } ?: profile.baseUrl
                var updatedCount = 0
                var lastHeadline = ""
                if (keys.isNotEmpty()) {
                    for (entry in keys) {
                        val plain = keyPool.getPlaintextKey(profile.id, entry.id) ?: continue
                        val snap = registry.fetchProviderQuota(
                            providerId = profile.id,
                            apiKeyOrToken = plain,
                            modelId = profile.selectedModelId,
                            force = true,
                            baseUrlOverride = baseUrlOverride
                        )
                        lastHeadline = snap.headline
                        if (snap.isSupported || snap.isError) {
                            updatedCount++
                            val usedPct = snap.usedPercent ?: snap.remainingPercent?.let { (100 - it).coerceIn(0, 100) / 100f }
                            keyPool.updateKeyQuota(
                                providerId = profile.id,
                                keyId = entry.id,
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
                    }
                } else if (!typedKey.isNullOrBlank()) {
                    val snap = registry.fetchProviderQuota(
                        providerId = profile.id,
                        apiKeyOrToken = typedKey,
                        modelId = profile.selectedModelId,
                        force = true,
                        baseUrlOverride = baseUrlOverride
                    )
                    updatedCount = 1
                    lastHeadline = snap.headline
                }
                withContext(Dispatchers.Main) {
                    refreshQuotaBtn.isEnabled = true
                    refreshQuotaBtn.text = "Refresh"
                    renderKeyPoolRows()
                    if (showToast) {
                        val msg = if (keys.isNotEmpty()) {
                            "Refreshed quota for $updatedCount/${keys.size} key(s)"
                        } else {
                            "${profile.displayName}: ${lastHeadline.ifBlank { "Ready · Quota checked on request" }}"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        addKeysBtn.setOnClickListener {
            val raw = bulkKeyInput.text?.toString().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(context, "Paste one or more API keys first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val res = keyPool.addKeysBulk(profile.id, raw)
            bulkKeyInput.setText("")
            renderKeyPoolRows()
            val dupNote = if (res.duplicateCount > 0) " (${res.duplicateCount} duplicate skipped)" else ""
            Toast.makeText(context, "Added ${res.added.size} key(s)$dupNote", Toast.LENGTH_SHORT).show()
            if (res.added.isNotEmpty()) {
                refreshPoolQuotas(showToast = false)
            }
        }

        refreshQuotaBtn.setOnClickListener {
            refreshPoolQuotas(showToast = true)
        }

        renderKeyPoolRows()
        val currentKey = keyPool.getActiveHealthyKey(profile.id)?.second
            ?: SecureKeyStore.getProviderApiKey(context, profile.id).orEmpty()

        if (profile.id.lowercase() in listOf("openai", "chatgpt", "antigravity", "agy")) {
            val loginBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "🔑 Sign In with Account (OAuth / Device Code)"
                setOnClickListener {
                    com.tom.rv2ide.artificial.auth.ProviderOAuthManager.showAccountLoginDialog(
                        context,
                        scope,
                        profile.id
                    ) { _ ->
                        renderKeyPoolRows()
                    }
                }
            }
            container.addView(loginBtn)
        }

        addLabel("Authentication Header Style")
        val authStyles = AuthStyle.entries
        val authSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                authStyles.map { it.name }
            )
            setSelection(authStyles.indexOf(profile.authStyle).coerceAtLeast(0))
            container.addView(this)
        }

        addLabel("Custom Auth Header Name (only for CUSTOM_HEADER)")
        val customAuthHeaderInput = EditText(context).apply {
            setText(profile.customAuthHeaderName.orEmpty())
            hint = "e.g., X-API-Key or Api-Key"
            container.addView(this)
        }

        addLabel("Models Discovery Endpoint Path (optional override)")
        val modelsPathInput = EditText(context).apply {
            setText(profile.modelsEndpointPath)
            hint = "/models"
            container.addView(this)
        }

        addLabel("Chat / Generation Endpoint Path (optional override)")
        val chatPathInput = EditText(context).apply {
            setText(profile.chatEndpointPath)
            hint = "/chat/completions"
            container.addView(this)
        }

        addLabel("Manual Model ID Override (optional, used if discovery is unavailable)")
        val manualModelInput = EditText(context).apply {
            setText(profile.manualModelIdOverride)
            hint = "e.g., openai/gpt-4o or llama3.2:latest"
            container.addView(this)
        }

        addLabel("Custom Headers (one 'Header-Name: value' per line)")
        val customHeadersInput = EditText(context).apply {
            val headerLines = profile.customHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" }
            setText(headerLines)
            hint = "HTTP-Referer: https://example.com\nX-Title: My IDE"
            minLines = 2
            container.addView(this)
        }

        addLabel("Timeout (seconds)")
        val timeoutInput = EditText(context).apply {
            setText(profile.timeoutSec.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            container.addView(this)
        }

        val enabledCheck = CheckBox(context).apply {
            text = "Provider Enabled"
            isChecked = profile.enabled
            container.addView(this)
        }

        val streamingCheck = CheckBox(context).apply {
            text = "Enable SSE / NDJSON Streaming"
            isChecked = profile.streamingEnabled
            container.addView(this)
        }

        val cleartextCheck = CheckBox(context).apply {
            text = "Allow Cleartext HTTP (for trusted LAN / localhost only)"
            isChecked = profile.allowCleartextHttp
            container.addView(this)
        }

        val geminiGroundingCheck = CheckBox(context).apply {
            text = "Enable Gemini Native Google Search Grounding (GEMINI_NATIVE only)"
            isChecked = profile.enableGeminiNativeGrounding
            container.addView(this)
        }

        addLabel("Tool Calling Capability Override")
        val toolCapOptions = listOf(
            "Auto / Discovered (Default)",
            "Force Enabled (Support Tool Calling)",
            "Disabled (Plain Text Only)"
        )
        val toolCapValues = listOf(
            TriStateCapability.UNKNOWN,
            TriStateCapability.SUPPORTED,
            TriStateCapability.UNSUPPORTED
        )
        val toolCapSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, toolCapOptions)
            val currentIdx = toolCapValues.indexOf(profile.userOverrideToolCalling).coerceAtLeast(0)
            setSelection(currentIdx)
            container.addView(this)
        }

        val testStatusView = TextView(context).apply {
            text = ""
            textSize = 12f
            setPadding(0, pad / 2, 0, pad / 2)
            container.addView(this)
        }

        fun buildDraftProfile(): Pair<ProviderProfile, String?> {
            val pendingPaste = bulkKeyInput.text?.toString()?.trim().orEmpty()
            val firstPending = pendingPaste.split('\n', '\r', ',', ';').map { it.trim() }.firstOrNull { it.isNotEmpty() }
            val activePoolKey = keyPool.getActiveHealthyKey(profile.id)?.second
                ?: SecureKeyStore.getProviderApiKey(context, profile.id).takeIf { !it.isNullOrBlank() }
            val effectiveKey = firstPending ?: activePoolKey ?: currentKey.takeIf { it.isNotBlank() }

            val headersMap = mutableMapOf<String, String>()
            customHeadersInput.text?.toString().orEmpty().lines().forEach { line ->
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim()
                    val v = line.substring(idx + 1).trim()
                    if (k.isNotEmpty()) headersMap[k] = v
                }
            }

            val draft = profile.copy(
                displayName = nameInput.text?.toString()?.trim()?.ifBlank { profile.displayName } ?: profile.displayName,
                protocol = protocols[protocolSpinner.selectedItemPosition],
                baseUrl = baseUrlInput.text?.toString()?.trim().orEmpty(),
                authStyle = authStyles[authSpinner.selectedItemPosition],
                customAuthHeaderName = customAuthHeaderInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                customHeaders = headersMap,
                modelsEndpointPath = modelsPathInput.text?.toString()?.trim().orEmpty(),
                chatEndpointPath = chatPathInput.text?.toString()?.trim().orEmpty(),
                manualModelIdOverride = manualModelInput.text?.toString()?.trim().orEmpty(),
                selectedModelId = manualModelInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: profile.selectedModelId,
                timeoutSec = timeoutInput.text?.toString()?.toIntOrNull()?.coerceIn(5, 600) ?: 90,
                enabled = enabledCheck.isChecked,
                streamingEnabled = streamingCheck.isChecked,
                allowCleartextHttp = cleartextCheck.isChecked,
                enableGeminiNativeGrounding = geminiGroundingCheck.isChecked,
                userOverrideToolCalling = toolCapValues[toolCapSpinner.selectedItemPosition.coerceIn(toolCapValues.indices)]
            )
            return Pair(draft, effectiveKey)
        }

        val testBtn = MaterialButton(context).apply {
            text = "Test Connection & Fetch Models"
            setOnClickListener {
                val (draft, effectiveKey) = buildDraftProfile()
                testStatusView.text = "Testing connection to ${draft.baseUrl}..."
                isEnabled = false
                scope.launch {
                    val disc = discoveryService.discoverModels(draft, effectiveKey)
                    if (disc.isSuccess && disc.isLive && !disc.usedFallback && disc.models.isNotEmpty()) {
                        registry.saveCachedModelsForProfile(draft, disc.models)
                    }
                    withContext(Dispatchers.Main) {
                        isEnabled = true
                        if (disc.isSuccess && disc.isLive && !disc.usedFallback) {
                            val preview = disc.models.take(5).joinToString(", ") { it.id }
                            val suffix = if (disc.models.size > 5) " (+${disc.models.size - 5} more)" else ""
                            testStatusView.text = if (disc.models.isNotEmpty()) {
                                "✅ Connected (${disc.models.size} live model${if (disc.models.size == 1) "" else "s"} in ${disc.latencyMs}ms): $preview$suffix"
                            } else {
                                "✅ Connected in ${disc.latencyMs}ms (endpoint returned 0 models — enter Model ID manually)"
                            }
                        } else {
                            val reason = disc.fallbackReason ?: disc.errorMessage ?: "Connection failed (${disc.status})"
                            testStatusView.text = "❌ Live fetch failed ($reason)"
                        }
                    }
                }
            }
            container.addView(this)
        }

        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(if (isNew) "Add Provider: ${profile.displayName}" else "Configure ${profile.displayName}")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val (updated, _) = buildDraftProfile()
                val pendingPaste = bulkKeyInput.text?.toString()?.trim().orEmpty()
                if (pendingPaste.isNotEmpty()) {
                    keyPool.addKeysBulk(updated.id, pendingPaste)
                }
                keyPool.getActiveHealthyKey(updated.id)?.second?.let { activeKey ->
                    registry.setProviderApiKey(updated.id, activeKey)
                }
                registry.saveProfile(updated)
                com.tom.rv2ide.artificial.agents.UniversalProviderAgent.registerForProfile(context, updated.id)
                onProfileSaved(updated)
            }
            .setNegativeButton("Cancel", null)

        if (!isNew && !profile.isBuiltInPreset) {
            builder.setNeutralButton("Delete") { _, _ ->
                keyPool.clearAllKeys(profile.id)
                registry.deleteProfile(profile.id)
                onProfileDeleted(profile.id)
            }
        } else if (!isNew && (currentKey.isNotBlank() || keyPool.getKeys(profile.id).isNotEmpty())) {
            builder.setNeutralButton("Clear Keys") { _, _ ->
                keyPool.clearAllKeys(profile.id)
                registry.clearProviderApiKey(profile.id)
                Toast.makeText(context, "Cleared API keys for ${profile.displayName}", Toast.LENGTH_SHORT).show()
                onProfileSaved(profile)
            }
        }

        builder.show()
    }

    fun showSearchableModelPickerDialog(
        context: Context,
        scope: CoroutineScope,
        providerId: String,
        onShowModelInfo: ((DiscoveredModel) -> Unit)? = null,
        onSwitchProviderClick: (() -> Unit)? = null,
        onModelSelected: (String) -> Unit
    ) {
        val registry = ProviderRegistryManager.getInstance(context)
        val profile = registry.getProfile(providerId) ?: return
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = ObsidianDialogHelper.createDialogShell(context, 14)

        // Header with colorful logo + title + Info + Close
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerLogo = android.widget.ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(px(22), px(22)).apply { marginEnd = px(10) }
            com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, providerId, profile.selectedModelId)
        }
        headerRow.addView(headerLogo)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = "Select Model"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
        })
        titleCol.addView(TextView(context).apply {
            text = profile.displayName
            textSize = 11.5f
            setTextColor(ObsidianDialogHelper.TEXT_SECONDARY)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        headerRow.addView(titleCol)

        if (onSwitchProviderClick != null) {
            val switchBtn = TextView(context).apply {
                text = "Providers"
                textSize = 11.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ObsidianDialogHelper.ACCENT_INDIGO)
                setPadding(px(10), px(5), px(10), px(5))
                background = ObsidianDialogHelper.rippleSurface(context, ObsidianDialogHelper.BG_INDIGO_FILL, ObsidianDialogHelper.STROKE_INDIGO, 6)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = px(6)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onSwitchProviderClick()
                }
            }
            headerRow.addView(switchBtn)
        }

        if (onShowModelInfo != null) {
            val activeInfoBtn = TextView(context).apply {
                text = "ⓘ"
                textSize = 13f
                setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
                gravity = Gravity.CENTER
                background = ObsidianDialogHelper.rippleSurface(context, ObsidianDialogHelper.BG_CHIP, ObsidianDialogHelper.STROKE_HAIRLINE, 6)
                layoutParams = LinearLayout.LayoutParams(px(28), px(28)).apply { marginEnd = px(6) }
                isClickable = true
                isFocusable = true
                contentDescription = "Active model info"
                setOnClickListener {
                    dialog?.dismiss()
                    val activeId = try {
                        com.tom.rv2ide.artificial.agents.Agents(context).getAgent()
                    } catch (_: Throwable) { profile.selectedModelId }
                    val caps = registry.getEffectiveModelCapabilities(providerId, activeId)
                    onShowModelInfo(DiscoveredModel(providerId, activeId, activeId, capabilities = caps))
                }
            }
            headerRow.addView(activeInfoBtn)
        }

        val closeBtn = TextView(context).apply {
            text = "✕"
            textSize = 13f
            setTextColor(ObsidianDialogHelper.TEXT_SECONDARY)
            gravity = Gravity.CENTER
            background = ObsidianDialogHelper.rippleSurface(context, ObsidianDialogHelper.BG_CHIP, ObsidianDialogHelper.STROKE_HAIRLINE, 6)
            layoutParams = LinearLayout.LayoutParams(px(28), px(28))
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog?.dismiss() }
        }
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val statusRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(8); bottomMargin = px(8) }
        }
        val fetchProgress = com.google.android.material.progressindicator.CircularProgressIndicator(context).apply {
            isIndeterminate = true
            indicatorSize = px(14)
            trackThickness = px(2)
            setIndicatorColor(ObsidianDialogHelper.STATUS_SUCCESS)
            visibility = android.view.View.GONE
            layoutParams = LinearLayout.LayoutParams(px(14), px(14)).apply { marginEnd = px(6) }
        }
        statusRow.addView(fetchProgress)

        val statusHeader = TextView(context).apply {
            val cachedCount = registry.getCachedModels(providerId).size
            text = if (cachedCount > 0) {
                "$cachedCount cached models • tap Fetch to refresh"
            } else {
                "Tap Fetch Live Models or type a manual Model ID"
            }
            textSize = 11.5f
            setTextColor(ObsidianDialogHelper.TEXT_MUTED)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusRow.addView(statusHeader)
        root.addView(statusRow)

        val searchInput = ObsidianDialogHelper.createInput(
            context,
            "Search models or type manual ID..."
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        root.addView(searchInput)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }

        val fetchBtn = ObsidianDialogHelper.createButton(context, "Fetch Live", indigo = true, heightDp = 34) {}
        fetchBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(34)).apply {
            marginEnd = px(6)
        }
        buttonRow.addView(fetchBtn)

        val useManualBtn = ObsidianDialogHelper.createButton(context, "Use Typed ID", primary = false, heightDp = 34) {}
        buttonRow.addView(useManualBtn)
        root.addView(buttonRow)

        val listView = ListView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (320 * d).toInt()
            )
            divider = null
            dividerHeight = 0
            setSelector(android.R.color.transparent)
            root.addView(this)
        }

        var currentModels: List<DiscoveredModel> = registry.getCachedModels(providerId)
        var displayedModels: List<DiscoveredModel> = currentModels

        val catalog = com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(context)
        var modelAdapter: DiscoveredModelAdapter? = null

        val currentActiveModelId = try {
            com.tom.rv2ide.artificial.agents.Agents(context).getAgent()
        } catch (_: Throwable) { "" }

        fun refreshList(query: String) {
            val q = query.trim().lowercase()
            displayedModels = if (q.isEmpty()) {
                currentModels
            } else {
                currentModels.filter {
                    it.id.lowercase().contains(q) ||
                        it.displayName.lowercase().contains(q) ||
                        it.ownedBy?.lowercase()?.contains(q) == true
                }
            }
            if (modelAdapter == null) {
                modelAdapter = DiscoveredModelAdapter(
                    context = context,
                    items = displayedModels,
                    catalog = catalog,
                    activeModelId = currentActiveModelId,
                    providerId = providerId,
                    onInfoClick = onShowModelInfo?.let { cb ->
                        { chosen ->
                            dialog?.dismiss()
                            cb(chosen)
                        }
                    }
                ) { chosen ->
                    registry.setManualModelOverride(providerId, "")
                    registry.selectModelForProvider(providerId, chosen.id)
                    onModelSelected(chosen.id)
                    dialog?.dismiss()
                }
                listView.adapter = modelAdapter
                listView.divider = null
                listView.dividerHeight = 0
            } else {
                modelAdapter?.updateItems(displayedModels)
            }
        }

        refreshList("")

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refreshList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        fetchBtn.setOnClickListener {
            fetchBtn.isEnabled = false
            fetchProgress.visibility = android.view.View.VISIBLE
            statusHeader.setTextColor(ObsidianDialogHelper.STATUS_SUCCESS)
            statusHeader.text = "Fetching models from ${profile.displayName}..."
            scope.launch {
                val res = registry.fetchAndCacheModels(providerId)
                withContext(Dispatchers.Main) {
                    fetchBtn.isEnabled = true
                    fetchProgress.visibility = android.view.View.GONE
                    if (res.isSuccess && res.isLive && !res.usedFallback && res.models.isNotEmpty()) {
                        currentModels = res.models
                        statusHeader.setTextColor(ObsidianDialogHelper.STATUS_SUCCESS)
                        statusHeader.text = "Fetched ${res.models.size} live models from ${profile.displayName}"
                        refreshList(searchInput.text?.toString().orEmpty())
                    } else if (res.models.isNotEmpty()) {
                        currentModels = res.models
                        val reason = res.fallbackReason ?: res.errorMessage ?: if (res.httpStatusCode > 0) "HTTP ${res.httpStatusCode}" else "unavailable"
                        statusHeader.setTextColor(ObsidianDialogHelper.STATUS_WARNING)
                        statusHeader.text = "Live fetch failed ($reason) · Showing ${res.models.size} fallback/cached"
                        refreshList(searchInput.text?.toString().orEmpty())
                    } else {
                        val fallbackList = when {
                            providerId.equals("openai", ignoreCase = true) -> listOf(
                                "gpt-4o" to "GPT-4o (Omni Multimodal & Vision)",
                                "chatgpt-4o-latest" to "ChatGPT-4o Latest",
                                "o1" to "OpenAI o1 (Advanced Reasoning)",
                                "o3-mini" to "OpenAI o3-mini (High-Speed Reasoning)",
                                "gpt-4o-mini" to "GPT-4o Mini",
                                "gpt-4-turbo" to "GPT-4 Turbo"
                            )
                            providerId.equals("grok", ignoreCase = true) -> listOf(
                                "grok-4-1-fast-reasoning" to "Grok 4.1 Fast Reasoning",
                                "grok-4-fast-reasoning" to "Grok 4 Fast Reasoning",
                                "grok-code-fast-1" to "Grok Code Fast 1",
                                "grok-3" to "Grok 3 (Deep Thinking & Multimodal)",
                                "grok-3-mini" to "Grok 3 Mini (Fast Reasoning)",
                                "grok-beta" to "Grok Beta",
                                "grok-2-latest" to "Grok 2 Latest (Vision & Tools)"
                            )
                            providerId.equals("kimi", ignoreCase = true) -> listOf(
                                "kimi-k3.1-pro" to "Kimi 3.1 Pro (Flagship Coding & Reasoning)",
                                "kimi-k3.1-pro-highspeed" to "Kimi 3.1 Pro High-Speed",
                                "kimi-for-coding" to "Kimi for Coding (Optimized)",
                                "kimi-for-coding-highspeed" to "Kimi for Coding Highspeed",
                                "k3" to "Kimi K3",
                                "k3-256k" to "Kimi K3 256k Long Context",
                                "moonshot-v1-8k" to "Moonshot v1 8k",
                                "moonshot-v1-32k" to "Moonshot v1 32k",
                                "moonshot-v1-128k" to "Moonshot v1 128k"
                            )
                            providerId.equals("antigravity", ignoreCase = true) || providerId.equals("agy", ignoreCase = true) -> listOf(
                                "gemini-3.8-flash-high" to "Gemini 3.8 Flash (High Reasoning)",
                                "gemini-3.8-flash-medium" to "Gemini 3.8 Flash (Medium)",
                                "gemini-3.8-flash-low" to "Gemini 3.8 Flash (Low Latency)",
                                "claude-sonnet-4-6" to "Claude Sonnet 4.6 (Thinking)",
                                "claude-opus-4-6-thinking" to "Claude Opus 4.6 (Deep Thinking)",
                                "gpt-oss-120b-medium" to "GPT-OSS 120B (Medium)",
                                "gemini-2.5-pro" to "Gemini 2.5 Pro (Antigravity Thinking)",
                                "gemini-2.5-flash" to "Gemini 2.5 Flash (Ultra Fast)"
                            )
                            providerId.equals("opencode", ignoreCase = true) -> listOf(
                                "big-pickle" to "OpenCode Big Pickle (Free Coding)",
                                "gpt-5-nano" to "GPT-5 Nano (Free Tier)",
                                "minimax-m2.5-free" to "MiniMax M2.5 Free",
                                "qwen3-coder" to "Qwen 3 Coder (Zen)",
                                "claude-sonnet-4-5" to "Claude Sonnet 4.5 (Zen)",
                                "gemini-2.5-pro" to "Gemini 2.5 Pro (Zen)"
                            )
                            providerId.equals("qwen", ignoreCase = true) -> listOf(
                                "qwen3-coder-plus" to "Qwen 3 Coder Plus (DashScope / Model Studio)",
                                "qwen3-coder-flash" to "Qwen 3 Coder Flash",
                                "qwen3-235b-a22b-instruct-2507" to "Qwen 3 235B Instruct",
                                "qwen-max" to "Qwen Max",
                                "qwen-plus" to "Qwen Plus",
                                "qwen-turbo" to "Qwen Turbo"
                            )
                            providerId.equals("sambanova", ignoreCase = true) -> listOf(
                                "DeepSeek-R1-Distill-Llama-70B" to "DeepSeek R1 Distill Llama 70B (Free Tier)",
                                "DeepSeek-V3-0324" to "DeepSeek V3 0324 (SambaNova)",
                                "Qwen3-32B" to "Qwen3 32B (SambaNova)",
                                "Meta-Llama-3.3-70B-Instruct" to "Llama 3.3 70B Instruct (SambaNova)",
                                "Llama-4-Maverick-17B-128E-Instruct" to "Llama 4 Maverick 17B (SambaNova)"
                            )
                            providerId.equals("nvidia", ignoreCase = true) -> listOf(
                                "qwen/qwen2.5-coder-32b-instruct" to "Qwen 2.5 Coder 32B Instruct (NVIDIA NIM)",
                                "deepseek-ai/deepseek-r1" to "DeepSeek R1 (NVIDIA NIM)",
                                "meta/llama-3.3-70b-instruct" to "Llama 3.3 70B Instruct (NVIDIA NIM)",
                                "mistralai/codestral-22b-instruct-v0.1" to "Codestral 22B Instruct (NVIDIA NIM)"
                            )
                            providerId.equals("cerebras", ignoreCase = true) -> listOf(
                                "qwen-3-32b" to "Qwen 3 32B (Cerebras Ultra-Fast)",
                                "llama-3.3-70b" to "Llama 3.3 70B (Cerebras)",
                                "llama3.1-8b" to "Llama 3.1 8B (Cerebras)",
                                "gpt-oss-120b" to "GPT-OSS 120B (Cerebras)"
                            )
                            providerId.equals("huggingface", ignoreCase = true) -> listOf(
                                "Qwen/Qwen2.5-Coder-32B-Instruct" to "Qwen 2.5 Coder 32B Instruct (HF Router)",
                                "deepseek-ai/DeepSeek-R1" to "DeepSeek R1 (HF Router)",
                                "meta-llama/Llama-3.3-70B-Instruct" to "Llama 3.3 70B Instruct (HF Router)"
                            )
                            providerId.equals("kilo", ignoreCase = true) -> listOf(
                                "kilo-auto/free" to "Kilo Auto Free",
                                "z-ai/glm-5:free" to "GLM-5 Free (Kilo Gateway)",
                                "minimax/minimax-m2.5:free" to "MiniMax M2.5 Free (Kilo Gateway)"
                            )
                            else -> emptyList()
                        }
                        if (fallbackList.isNotEmpty()) {
                            currentModels = fallbackList.map { (id, name) ->
                                val caps = catalog.inferCapabilities(providerId, id)
                                com.tom.rv2ide.artificial.providers.DiscoveredModel(
                                    providerId = providerId,
                                    id = id,
                                    displayName = name,
                                    capabilities = caps,
                                    discoveredAtMs = System.currentTimeMillis()
                                )
                            }
                            statusHeader.setTextColor(ObsidianDialogHelper.STATUS_WARNING)
                            val reason = res.fallbackReason ?: res.errorMessage ?: if (res.httpStatusCode > 0) "HTTP ${res.httpStatusCode}" else "offline"
                            statusHeader.text = "Live fetch failed ($reason) · Showing ${currentModels.size} fallback/cached"
                            refreshList(searchInput.text?.toString().orEmpty())
                        } else {
                            statusHeader.setTextColor(ObsidianDialogHelper.STATUS_WARNING)
                            statusHeader.text = res.errorMessage ?: "Endpoint returned 0 models. Use manual Model ID."
                        }
                    }
                }
            }
        }

        useManualBtn.setOnClickListener {
            val typed = searchInput.text?.toString()?.trim().orEmpty()
            if (typed.isEmpty()) {
                Toast.makeText(context, "Type a Model ID in the search box first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            registry.setManualModelOverride(providerId, typed)
            onModelSelected(typed)
            dialog?.dismiss()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val chosenId = if (displayedModels.isNotEmpty() && position < displayedModels.size) {
                displayedModels[position].id
            } else {
                ""
            }
            if (chosenId.isNotEmpty()) {
                registry.setManualModelOverride(providerId, "")
                registry.selectModelForProvider(providerId, chosenId)
                onModelSelected(chosenId)
                dialog?.dismiss()
            }
        }

        dialog = ObsidianDialogHelper.showCustomDialog(context, root, 0.94f)
    }

    fun showWebSearchConfigDialog(
        context: Context,
        scope: CoroutineScope,
        onConfigSaved: (WebSearchConfig) -> Unit
    ) {
        val searchManager = WebSearchManager(context)
        val currentConfig = searchManager.getConfig()
        val pad = (16 * context.resources.displayMetrics.density).toInt()

        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad)
        }
        scroll.addView(container)

        fun addLabel(text: String): TextView {
            return TextView(context).apply {
                this.text = text
                textSize = 12f
                setPadding(0, pad / 2, 0, 4)
                container.addView(this)
            }
        }

        val enabledCheck = CheckBox(context).apply {
            text = "Enable Live Web Search & URL Fetching Tools"
            isChecked = currentConfig.enabled
            container.addView(this)
        }

        addLabel("Web Search Provider")
        val providerTypes = SearchProviderType.entries
        val providerSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                providerTypes.map { it.displayName }
            )
            setSelection(providerTypes.indexOf(currentConfig.providerType).coerceAtLeast(0))
            container.addView(this)
        }

        val existingSearchKey = searchManager.getSearchApiKey(currentConfig.providerType).orEmpty()
        val keyHint = if (existingSearchKey.isNotBlank()) {
            "Saved: ${SecretRedactor.maskKey(existingSearchKey)} (leave blank to keep)"
        } else {
            "Enter Search API Key (separate from LLM API key)"
        }
        addLabel("Search API Key ($keyHint)")
        val searchKeyInput = EditText(context).apply {
            hint = keyHint
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            container.addView(this)
        }

        addLabel("Custom Search Endpoint URL (required for Custom JSON, optional override for Tavily/Brave)")
        val customUrlInput = EditText(context).apply {
            setText(currentConfig.customEndpointUrl)
            hint = "https://search.example.com/search"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            container.addView(this)
        }

        val cleartextSearchCheck = CheckBox(context).apply {
            text = "Allow Cleartext HTTP for Custom Search Endpoint (LAN only)"
            isChecked = currentConfig.allowCleartextCustomEndpoint
            container.addView(this)
        }

        addLabel("Max Search Results (1 - 10)")
        val limitInput = EditText(context).apply {
            setText(currentConfig.resultLimit.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            container.addView(this)
        }

        addLabel("Search / URL Fetch Timeout (seconds, 5 - 60)")
        val timeoutInput = EditText(context).apply {
            setText(currentConfig.timeoutSec.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            container.addView(this)
        }

        val statusView = TextView(context).apply {
            text = "Status: ${searchManager.getSearchStatus(currentConfig).label}"
            textSize = 12f
            setPadding(0, pad / 2, 0, pad / 2)
            container.addView(this)
        }

        fun buildDraftConfig(): Pair<WebSearchConfig, String?> {
            val selectedType = providerTypes[providerSpinner.selectedItemPosition]
            val enteredKey = searchKeyInput.text?.toString()?.trim().orEmpty()
            val effectiveKey = if (enteredKey.isNotEmpty()) {
                enteredKey
            } else {
                searchManager.getSearchApiKey(selectedType)
            }
            val cfg = WebSearchConfig(
                enabled = enabledCheck.isChecked,
                providerType = selectedType,
                customEndpointUrl = customUrlInput.text?.toString()?.trim().orEmpty(),
                allowCleartextCustomEndpoint = cleartextSearchCheck.isChecked,
                resultLimit = limitInput.text?.toString()?.toIntOrNull()?.coerceIn(1, 10) ?: 5,
                timeoutSec = timeoutInput.text?.toString()?.toIntOrNull()?.coerceIn(5, 60) ?: 15
            )
            return Pair(cfg, effectiveKey)
        }

        MaterialButton(context).apply {
            text = "Test Web Search Connection"
            setOnClickListener {
                val (draftCfg, effectiveKey) = buildDraftConfig()
                isEnabled = false
                statusView.text = "Testing ${draftCfg.providerType.displayName}..."
                scope.launch {
                    val res = searchManager.testSearchConnection(draftCfg, effectiveKey)
                    withContext(Dispatchers.Main) {
                        isEnabled = true
                        statusView.text = if (res.success) "✅ ${res.message}" else "❌ ${res.message}"
                    }
                }
            }
            container.addView(this)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Web Search & Grounding Tools")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                val (newCfg, _) = buildDraftConfig()
                val enteredKey = searchKeyInput.text?.toString()?.trim().orEmpty()
                if (enteredKey.isNotEmpty()) {
                    searchManager.setSearchApiKey(newCfg.providerType, enteredKey)
                }
                searchManager.saveConfig(newCfg)
                onConfigSaved(newCfg)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

class DiscoveredModelAdapter(
    private val context: android.content.Context,
    private var items: List<com.tom.rv2ide.artificial.providers.DiscoveredModel>,
    private val catalog: com.tom.rv2ide.artificial.models.ModelCatalogManager,
    private val activeModelId: String = "",
    private val providerId: String = "",
    private val onInfoClick: ((com.tom.rv2ide.artificial.providers.DiscoveredModel) -> Unit)? = null,
    private val onItemClick: (com.tom.rv2ide.artificial.providers.DiscoveredModel) -> Unit
) : android.widget.BaseAdapter() {
    override fun getCount(): Int = items.size
    override fun getItem(position: Int): com.tom.rv2ide.artificial.providers.DiscoveredModel = items[position]
    override fun getItemId(position: Int): Long = position.toLong()

    fun updateItems(newItems: List<com.tom.rv2ide.artificial.providers.DiscoveredModel>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup?): android.view.View {
        val view = convertView ?: android.view.LayoutInflater.from(context).inflate(com.tom.rv2ide.R.layout.item_discovered_model, parent, false)
        val m = getItem(position)

        val cardRoot = view.findViewById<com.google.android.material.card.MaterialCardView>(com.tom.rv2ide.R.id.cardModelRoot)
        val ivLogo = view.findViewById<android.widget.ImageView>(com.tom.rv2ide.R.id.ivModelLogo)
        val dotActive = view.findViewById<android.view.View>(com.tom.rv2ide.R.id.dotActiveModel)
        val badgeActive = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeActiveStatus)
        val tvName = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.tvModelName)
        val tvFamily = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.tvModelFamily)
        val btnInfo = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.btnModelRowInfo)
        val tvDesc = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.tvModelDescription)
        val badgeVision = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeVision)
        val badgeTools = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeTools)
        val badgeThinking = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeThinking)
        val badgeContext = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeContext)
        val badgeTier = view.findViewById<android.widget.TextView>(com.tom.rv2ide.R.id.badgeTier)

        if (ivLogo != null) {
            com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(
                ivLogo,
                m.providerId.ifBlank { providerId },
                m.id
            )
        }

        val cleanMid = m.id.removePrefix("models/").trim().lowercase()
        val cleanActive = activeModelId.removePrefix("models/").trim().lowercase()
        val isActive = cleanActive.isNotEmpty() && (cleanMid == cleanActive || cleanActive == m.displayName.lowercase().trim())

        dotActive?.visibility = if (isActive) android.view.View.VISIBLE else android.view.View.GONE
        badgeActive?.visibility = if (isActive) android.view.View.VISIBLE else android.view.View.GONE

        if (isActive && cardRoot != null) {
            cardRoot.strokeColor = ObsidianDialogHelper.STROKE_INDIGO
            cardRoot.setCardBackgroundColor(ObsidianDialogHelper.BG_INDIGO_FILL)
            cardRoot.strokeWidth = (1.2f * context.resources.displayMetrics.density + 0.5f).toInt()
        } else if (cardRoot != null) {
            cardRoot.strokeColor = ObsidianDialogHelper.STROKE_HAIRLINE
            cardRoot.setCardBackgroundColor(ObsidianDialogHelper.BG_SURFACE)
            cardRoot.strokeWidth = (1f * context.resources.displayMetrics.density + 0.5f).toInt()
        }

        val displayName = if (m.displayName.isNotBlank() && m.displayName != m.id) {
            m.displayName
        } else {
            m.id
        }
        tvName.text = displayName

        val family = m.ownedBy ?: m.id.substringBefore("/", "").takeIf { it.isNotBlank() && it != m.id }
        if (!family.isNullOrBlank()) {
            tvFamily.text = family
            tvFamily.visibility = android.view.View.VISIBLE
        } else {
            tvFamily.visibility = android.view.View.GONE
        }

        if (btnInfo != null) {
            if (onInfoClick != null) {
                btnInfo.visibility = android.view.View.VISIBLE
                btnInfo.setOnClickListener { onInfoClick.invoke(m) }
            } else {
                btnInfo.visibility = android.view.View.GONE
            }
        }

        if (!m.description.isNullOrBlank()) {
            tvDesc.text = m.description
            tvDesc.visibility = android.view.View.VISIBLE
        } else {
            tvDesc.visibility = android.view.View.GONE
        }

        val caps = m.capabilities
        val isVision = caps.supportsVision == com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED || catalog.isVisionSupported(m.id)
        val isTools = caps.supportsToolCalling == com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED || catalog.isToolCallingSupported(m.id)
        val isThinking = caps.supportsThinking == com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED || catalog.isReasoningSupported(m.id)
        val ctxLen = caps.contextLength ?: catalog.getCapabilities(m.id).contextLength

        badgeVision.visibility = if (isVision) android.view.View.VISIBLE else android.view.View.GONE
        badgeTools.visibility = if (isTools) android.view.View.VISIBLE else android.view.View.GONE
        badgeThinking.visibility = if (isThinking) android.view.View.VISIBLE else android.view.View.GONE

        if (ctxLen != null && ctxLen > 0) {
            val k = if (ctxLen >= 1000000) "${ctxLen / 1000000}M" else "${ctxLen / 1000}k"
            badgeContext.text = k
            badgeContext.visibility = android.view.View.VISIBLE
        } else {
            badgeContext.visibility = android.view.View.GONE
        }

        if (badgeTier != null) {
            val promptCost = m.pricingPrompt?.toDoubleOrNull()
            val compCost = m.pricingCompletion?.toDoubleOrNull()
            val hasExplicitZeroPricing = promptCost != null && compCost != null && promptCost == 0.0 && compCost == 0.0
            val hasExplicitPaidPricing = (promptCost != null && promptCost > 0.0) || (compCost != null && compCost > 0.0)

            when {
                m.capabilities.requiresSubscription == true -> {
                    badgeTier.text = "SUB REQUIRED"
                    badgeTier.setTextColor(android.graphics.Color.parseColor("#38BDF8"))
                    badgeTier.visibility = android.view.View.VISIBLE
                }
                hasExplicitZeroPricing -> {
                    badgeTier.text = "FREE"
                    badgeTier.setTextColor(android.graphics.Color.parseColor("#22C55E"))
                    badgeTier.visibility = android.view.View.VISIBLE
                }
                hasExplicitPaidPricing -> {
                    badgeTier.text = "PAID"
                    badgeTier.setTextColor(android.graphics.Color.parseColor("#F59E0B"))
                    badgeTier.visibility = android.view.View.VISIBLE
                }
                else -> {
                    badgeTier.visibility = android.view.View.GONE
                }
            }
        }

        view.setOnClickListener {
            onItemClick(m)
        }
        return view
    }
}

}
