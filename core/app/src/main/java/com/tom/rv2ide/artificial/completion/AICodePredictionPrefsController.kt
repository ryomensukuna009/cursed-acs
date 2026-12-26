/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.artificial.completion

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.ui.design.CursedDialogHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Binds and manages the Personal AI Code Prediction / IntelliSense API configuration card
 * inside [com.tom.rv2ide.fragments.sidebar.AIPreferencesFragment].
 */
class AICodePredictionPrefsController(
    private val context: Context,
    private val scope: LifecycleCoroutineScope,
    private val rootView: View,
    private val notifyUser: (String) -> Unit,
) {

  private var presetRow: View? = null
  private var presetValueText: TextView? = null
  private var baseUrlInput: EditText? = null
  private var apiKeyInput: EditText? = null
  private var toggleKeyVisBtn: ImageButton? = null
  private var copyApiKeyBtn: ImageButton? = null
  private var modelIdInput: EditText? = null
  private var selectModelBtn: MaterialButton? = null
  private var fetchModelsBtn: MaterialButton? = null
  private var fetchModelsProgress: ProgressBar? = null
  private var speedFastBtn: MaterialButton? = null
  private var speedBalancedBtn: MaterialButton? = null
  private var speedBatteryBtn: MaterialButton? = null
  private var lengthShortBtn: MaterialButton? = null
  private var lengthMediumBtn: MaterialButton? = null
  private var lengthDetailedBtn: MaterialButton? = null
  private var count3Btn: MaterialButton? = null
  private var count5Btn: MaterialButton? = null
  private var count10Btn: MaterialButton? = null
  private var advancedTuningHeader: View? = null
  private var advancedTuningBody: View? = null
  private var advancedTuningChevron: View? = null
  private var modeChatBtn: MaterialButton? = null
  private var modeNativeBtn: MaterialButton? = null
  private var debounceInput: EditText? = null
  private var maxTokensInput: EditText? = null
  private var ctxBeforeInput: EditText? = null
  private var ctxAfterInput: EditText? = null
  private var testBtn: MaterialButton? = null
  private var saveBtn: MaterialButton? = null
  private var testProgress: ProgressBar? = null
  private var statusText: TextView? = null
  private var lastDiagText: TextView? = null
  private var quotaStatusText: TextView? = null
  private var quotaRefreshBtn: MaterialButton? = null
  private var containerView: View? = null

  private var currentPreset = PredictionProviderPreset.CUSTOM_OPENAI
  private var currentMode = PredictionRequestMode.AUTO_CHAT_FIM
  private var currentMaxSuggestions = 10
  private var isApiKeyVisible = false
  private var isSuppressingListeners = false
  private var testJob: Job? = null
  private var fetchModelsJob: Job? = null
  private var quotaJob: Job? = null
  private var cachedFetchedModels: List<FetchedPredictionModel> = emptyList()
  private var cachedModelsSourceKey: String = ""

  private val diagPrefListener =
      SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "pred_last_diag_msg" || key == "pred_last_diag_ok") {
          rootView.post { updateLastDiagnosticBanner() }
        }
      }

  fun bind() {
    containerView = rootView.findViewById(R.id.intellisenseApiContainer)
    presetRow = rootView.findViewById(R.id.predPresetRow)
    presetValueText = rootView.findViewById(R.id.predPresetValueText)
    baseUrlInput = rootView.findViewById(R.id.predBaseUrlInput)
    apiKeyInput = rootView.findViewById(R.id.predApiKeyInput)
    toggleKeyVisBtn = rootView.findViewById(R.id.predToggleKeyVisibilityBtn)
    copyApiKeyBtn = rootView.findViewById(R.id.predCopyApiKeyBtn)
    modelIdInput = rootView.findViewById(R.id.predModelIdInput)
    selectModelBtn = rootView.findViewById(R.id.predSelectModelBtn)
    fetchModelsBtn = rootView.findViewById(R.id.predFetchModelsBtn)
    fetchModelsProgress = rootView.findViewById(R.id.predFetchModelsProgress)
    speedFastBtn = rootView.findViewById(R.id.predSpeedFastBtn)
    speedBalancedBtn = rootView.findViewById(R.id.predSpeedBalancedBtn)
    speedBatteryBtn = rootView.findViewById(R.id.predSpeedBatteryBtn)
    lengthShortBtn = rootView.findViewById(R.id.predLengthShortBtn)
    lengthMediumBtn = rootView.findViewById(R.id.predLengthMediumBtn)
    lengthDetailedBtn = rootView.findViewById(R.id.predLengthDetailedBtn)
    count3Btn = rootView.findViewById(R.id.predCount3Btn)
    count5Btn = rootView.findViewById(R.id.predCount5Btn)
    count10Btn = rootView.findViewById(R.id.predCount10Btn)
    advancedTuningHeader = rootView.findViewById(R.id.predAdvancedTuningHeader)
    advancedTuningBody = rootView.findViewById(R.id.predAdvancedTuningBody)
    advancedTuningChevron = rootView.findViewById(R.id.ivPredAdvancedTuningChevron)
    modeChatBtn = rootView.findViewById(R.id.predModeChatFimBtn)
    modeNativeBtn = rootView.findViewById(R.id.predModeNativeFimBtn)
    debounceInput = rootView.findViewById(R.id.predDebounceInput)
    maxTokensInput = rootView.findViewById(R.id.predMaxTokensInput)
    ctxBeforeInput = rootView.findViewById(R.id.predCtxBeforeInput)
    ctxAfterInput = rootView.findViewById(R.id.predCtxAfterInput)
    testBtn = rootView.findViewById(R.id.predTestConnectionBtn)
    saveBtn = rootView.findViewById(R.id.predSaveConfigBtn)
    testProgress = rootView.findViewById(R.id.predTestProgress)
    statusText = rootView.findViewById(R.id.predConnectionStatusText)
    ensureLastDiagnosticView()
    quotaStatusText = rootView.findViewById(R.id.predQuotaStatusText)
    quotaRefreshBtn = rootView.findViewById(R.id.predQuotaRefreshBtn)

    val aiPrefs = context.applicationContext.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
    aiPrefs.registerOnSharedPreferenceChangeListener(diagPrefListener)
    rootView.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
          override fun onViewAttachedToWindow(v: View) {
            aiPrefs.registerOnSharedPreferenceChangeListener(diagPrefListener)
            updateLastDiagnosticBanner()
          }
          override fun onViewDetachedFromWindow(v: View) {
            aiPrefs.unregisterOnSharedPreferenceChangeListener(diagPrefListener)
          }
        }
    )

    loadFromStore()
    setupInteractions()
    syncCopyButtonVisibility()
    refreshQuotaAsync(silentIfMissingKey = true)
  }

  fun syncCopyButtonVisibility() {
    copyApiKeyBtn?.visibility =
        if (CursedDialogHelper.isCopyApiKeyButtonEnabled(context)) View.VISIBLE else View.GONE
  }

  fun syncEnabled(enabled: Boolean) {
    AICodePredictionStore.setEnabled(context, enabled)
    containerView?.alpha = if (enabled) 1.0f else 0.58f
    updateIdleStatusBanner(enabled)
  }

  private fun loadFromStore() {
    val cfg = AICodePredictionStore.loadConfig(context)
    val storedKey = AICodePredictionStore.getApiKey(context)

    val aiPrefs = context.applicationContext.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
    currentMaxSuggestions = aiPrefs.getInt("pred_max_suggestions", 10).coerceIn(3, 10)
    isSuppressingListeners = true
    try {
      currentPreset = cfg.preset
      currentMode = cfg.requestMode
      presetValueText?.text = cfg.preset.displayName
      baseUrlInput?.setText(cfg.baseUrl)
      modelIdInput?.setText(cfg.modelId)
      apiKeyInput?.setText(storedKey)
      debounceInput?.setText(cfg.debounceMs.toString())
      maxTokensInput?.setText(cfg.maxTokens.toString())
      ctxBeforeInput?.setText(cfg.contextLinesBefore.toString())
      ctxAfterInput?.setText(cfg.contextLinesAfter.toString())
      applyModeSelectorVisuals()
      applySimpleSelectorVisuals()
      containerView?.alpha = if (cfg.enabled) 1.0f else 0.58f
      updateIdleStatusBanner(cfg.enabled)
    } finally {
      isSuppressingListeners = false
    }
  }

  private fun setupInteractions() {
    presetRow?.setOnClickListener {
      val presets = PredictionProviderPreset.values()
      val labels = presets.map { it.displayName }.toTypedArray()
      val checked = presets.indexOf(currentPreset).coerceAtLeast(0)
      val dlg = MaterialAlertDialogBuilder(context)
          .setTitle("AI Prediction Provider Preset")
          .setSingleChoiceItems(labels, checked) { dialog, which ->
            val chosen = presets[which]
            applyPreset(chosen)
            dialog.dismiss()
          }
          .setNegativeButton(android.R.string.cancel, null)
          .show()
      com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dlg, 0.90f)
    }

    toggleKeyVisBtn?.setOnClickListener {
      val input = apiKeyInput ?: return@setOnClickListener
      val selStart = input.selectionStart
      val selEnd = input.selectionEnd
      isApiKeyVisible = !isApiKeyVisible
      input.inputType =
          if (isApiKeyVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
          } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
          }
      if (selStart >= 0 && selEnd >= 0) {
        input.setSelection(selStart.coerceAtMost(input.text.length), selEnd.coerceAtMost(input.text.length))
      }
      toggleKeyVisBtn?.setImageResource(
          if (isApiKeyVisible) com.tom.rv2ide.resources.R.drawable.ic_lucide_eye_off
          else com.tom.rv2ide.resources.R.drawable.ic_lucide_eye
      )
      toggleKeyVisBtn?.alpha = if (isApiKeyVisible) 1.0f else 0.72f
    }

    copyApiKeyBtn?.setOnClickListener {
      val secret =
          apiKeyInput?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
              ?: AICodePredictionStore.getApiKey(context)
      CursedDialogHelper.copySecretToClipboard(context, "Prediction API Key", secret)
    }

    advancedTuningHeader?.setOnClickListener {
      val body = advancedTuningBody ?: return@setOnClickListener
      val expand = body.visibility != View.VISIBLE
      body.visibility = if (expand) View.VISIBLE else View.GONE
      advancedTuningChevron?.animate()?.rotation(if (expand) 90f else 0f)?.setDuration(140L)?.start()
    }

    fun applySpeedPreset(debounceMs: Long) {
      isSuppressingListeners = true
      try {
        debounceInput?.setText(debounceMs.toString())
      } finally {
        isSuppressingListeners = false
      }
      applySimpleSelectorVisuals()
      persistAll(saveKeyToo = false)
      updateIdleStatusBanner(AICodePredictionStore.isEnabled(context))
    }

    speedFastBtn?.setOnClickListener { applySpeedPreset(250L) }
    speedBalancedBtn?.setOnClickListener { applySpeedPreset(450L) }
    speedBatteryBtn?.setOnClickListener { applySpeedPreset(800L) }

    fun applyLengthPreset(maxTok: Int, beforeLines: Int, afterLines: Int) {
      isSuppressingListeners = true
      try {
        maxTokensInput?.setText(maxTok.toString())
        ctxBeforeInput?.setText(beforeLines.toString())
        ctxAfterInput?.setText(afterLines.toString())
      } finally {
        isSuppressingListeners = false
      }
      applySimpleSelectorVisuals()
      persistAll(saveKeyToo = false)
    }

    lengthShortBtn?.setOnClickListener { applyLengthPreset(64, 40, 15) }
    lengthMediumBtn?.setOnClickListener { applyLengthPreset(128, 60, 20) }
    lengthDetailedBtn?.setOnClickListener { applyLengthPreset(256, 100, 30) }

    fun applyMaxSuggestions(count: Int) {
      currentMaxSuggestions = count
      context.applicationContext
          .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
          .edit()
          .putInt("pred_max_suggestions", count)
          .apply()
      applySimpleSelectorVisuals()
    }

    count3Btn?.setOnClickListener { applyMaxSuggestions(3) }
    count5Btn?.setOnClickListener { applyMaxSuggestions(5) }
    count10Btn?.setOnClickListener { applyMaxSuggestions(10) }

    modeChatBtn?.setOnClickListener {
      if (currentMode != PredictionRequestMode.AUTO_CHAT_FIM) {
        currentMode = PredictionRequestMode.AUTO_CHAT_FIM
        applyModeSelectorVisuals()
        persistAll(saveKeyToo = false)
      }
    }

    modeNativeBtn?.setOnClickListener {
      if (currentMode != PredictionRequestMode.NATIVE_FIM) {
        currentMode = PredictionRequestMode.NATIVE_FIM
        applyModeSelectorVisuals()
        persistAll(saveKeyToo = false)
      }
    }

    val autoSaveWatcher =
        object : TextWatcher {
          override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
          override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
          override fun afterTextChanged(s: Editable?) {
            if (!isSuppressingListeners) {
              applySimpleSelectorVisuals()
              persistAll(saveKeyToo = true)
            }
          }
        }

    baseUrlInput?.addTextChangedListener(autoSaveWatcher)
    modelIdInput?.addTextChangedListener(autoSaveWatcher)
    apiKeyInput?.addTextChangedListener(autoSaveWatcher)
    debounceInput?.addTextChangedListener(autoSaveWatcher)
    maxTokensInput?.addTextChangedListener(autoSaveWatcher)
    ctxBeforeInput?.addTextChangedListener(autoSaveWatcher)
    ctxAfterInput?.addTextChangedListener(autoSaveWatcher)

    saveBtn?.setOnClickListener {
      persistAll(saveKeyToo = true)
      updateIdleStatusBanner(AICodePredictionStore.isEnabled(context))
      notifyUser("Saved AI Code Prediction API configuration")
    }

    testBtn?.setOnClickListener {
      runConnectionTest()
    }

    fetchModelsBtn?.setOnClickListener {
      runFetchModels(openPickerOnSuccess = true)
    }

    selectModelBtn?.setOnClickListener {
      val (cfg, _) = readUiConfig()
      val key = "${cfg.preset.name}|${cfg.baseUrl.trim()}"
      if (cachedFetchedModels.isNotEmpty() && cachedModelsSourceKey == key) {
        showSearchableModelPicker(cachedFetchedModels)
      } else {
        runFetchModels(openPickerOnSuccess = true)
      }
    }

    quotaRefreshBtn?.setOnClickListener {
      refreshQuotaAsync(silentIfMissingKey = false)
    }
  }

  private fun applyPreset(preset: PredictionProviderPreset) {
    cachedFetchedModels = emptyList()
    cachedModelsSourceKey = ""
    isSuppressingListeners = true
    try {
      currentPreset = preset
      currentMode = preset.defaultMode
      presetValueText?.text = preset.displayName
      baseUrlInput?.setText(preset.defaultBaseUrl)
      modelIdInput?.setText(preset.defaultModelId)
      applyModeSelectorVisuals()
    } finally {
      isSuppressingListeners = false
    }
    persistAll(saveKeyToo = true)
    updateIdleStatusBanner(AICodePredictionStore.isEnabled(context))
    refreshQuotaAsync(silentIfMissingKey = true)
    notifyUser("Applied ${preset.displayName} preset")
  }

  private fun applyModeSelectorVisuals() {
    val activeBg = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accentTint(context))
    val inactiveBg = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.surface(context))
    val activeStroke = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(context))
    val inactiveStroke = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.border(context))
    val activeText = com.tom.rv2ide.ui.design.DesignTokens.accent(context)
    val inactiveText = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context)

    val isChat = currentMode == PredictionRequestMode.AUTO_CHAT_FIM
    modeChatBtn?.apply {
      backgroundTintList = if (isChat) activeBg else inactiveBg
      strokeColor = if (isChat) activeStroke else inactiveStroke
      setTextColor(if (isChat) activeText else inactiveText)
    }
    modeNativeBtn?.apply {
      backgroundTintList = if (!isChat) activeBg else inactiveBg
      strokeColor = if (!isChat) activeStroke else inactiveStroke
      setTextColor(if (!isChat) activeText else inactiveText)
    }
  }

  private fun styleSegmentButton(btn: MaterialButton?, selected: Boolean) {
    val activeBg = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accentTint(context))
    val inactiveBg = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.surface(context))
    val activeStroke = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(context))
    val inactiveStroke = ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.border(context))
    val activeText = com.tom.rv2ide.ui.design.DesignTokens.accent(context)
    val inactiveText = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context)
    btn?.apply {
      backgroundTintList = if (selected) activeBg else inactiveBg
      strokeColor = if (selected) activeStroke else inactiveStroke
      setTextColor(if (selected) activeText else inactiveText)
    }
  }

  private fun applySimpleSelectorVisuals() {
    val debounce =
        debounceInput?.text?.toString()?.toLongOrNull() ?: AICodePredictionConfig.DEFAULT_DEBOUNCE_MS
    styleSegmentButton(speedFastBtn, debounce <= 320L)
    styleSegmentButton(speedBalancedBtn, debounce in 321L..620L)
    styleSegmentButton(speedBatteryBtn, debounce > 620L)

    val maxTok =
        maxTokensInput?.text?.toString()?.toIntOrNull() ?: AICodePredictionConfig.DEFAULT_MAX_TOKENS
    styleSegmentButton(lengthShortBtn, maxTok <= 80)
    styleSegmentButton(lengthMediumBtn, maxTok in 81..192)
    styleSegmentButton(lengthDetailedBtn, maxTok > 192)

    styleSegmentButton(count3Btn, currentMaxSuggestions <= 3)
    styleSegmentButton(count5Btn, currentMaxSuggestions in 4..7)
    styleSegmentButton(count10Btn, currentMaxSuggestions >= 8)
  }

  private fun readUiConfig(): Pair<AICodePredictionConfig, String> {
    val enabled = AICodePredictionStore.isEnabled(context)
    val baseUrl = baseUrlInput?.text?.toString()?.trim().orEmpty()
    val modelId = modelIdInput?.text?.toString()?.trim().orEmpty()
    val apiKey = apiKeyInput?.text?.toString()?.trim().orEmpty()
    val debounce =
        debounceInput?.text?.toString()?.toLongOrNull() ?: AICodePredictionConfig.DEFAULT_DEBOUNCE_MS
    val maxTokens =
        maxTokensInput?.text?.toString()?.toIntOrNull() ?: AICodePredictionConfig.DEFAULT_MAX_TOKENS
    val before =
        ctxBeforeInput?.text?.toString()?.toIntOrNull() ?: AICodePredictionConfig.DEFAULT_CONTEXT_BEFORE
    val after =
        ctxAfterInput?.text?.toString()?.toIntOrNull() ?: AICodePredictionConfig.DEFAULT_CONTEXT_AFTER

    val cfg =
        AICodePredictionConfig(
            enabled = enabled,
            preset = currentPreset,
            baseUrl = baseUrl,
            modelId = modelId,
            requestMode = currentMode,
            debounceMs = debounce.coerceIn(120L, 3000L),
            maxTokens = maxTokens.coerceIn(16, 512),
            contextLinesBefore = before.coerceIn(10, 300),
            contextLinesAfter = after.coerceIn(0, 150),
        )
    return cfg to apiKey
  }

  private fun persistAll(saveKeyToo: Boolean) {
    val (cfg, apiKey) = readUiConfig()
    AICodePredictionStore.saveConfig(context, cfg, if (saveKeyToo) apiKey else null)
  }

  private fun ensureLastDiagnosticView() {
    if (lastDiagText != null) return
    val status = statusText ?: return
    val parent = status.parent as? ViewGroup ?: return
    val existing = parent.findViewWithTag<TextView>("pred_last_diag_tv")
    if (existing != null) {
      lastDiagText = existing
      return
    }
    val d = context.resources.displayMetrics.density
    val tv =
        TextView(context).apply {
          tag = "pred_last_diag_tv"
          textSize = 11f
          setPadding(0, (3 * d).toInt(), 0, 0)
          layoutParams =
              LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
        }
    val idx = parent.indexOfChild(status)
    if (idx >= 0) {
      parent.addView(tv, idx + 1)
    } else {
      parent.addView(tv)
    }
    lastDiagText = tv
  }

  private fun updateLastDiagnosticBanner() {
    val tv = lastDiagText ?: return
    val (msg, ok) = AICodePredictionStore.getLastDiagnostic(context)
    if (msg.isBlank()) {
      tv.text = "Last: No prediction requests yet"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
    } else {
      tv.text = msg
      tv.setTextColor(
          when {
            ok -> com.tom.rv2ide.ui.design.DesignTokens.success(context)
            msg.contains("HTTP 200", ignoreCase = true) ||
                msg.contains("empty", ignoreCase = true) ->
                com.tom.rv2ide.ui.design.DesignTokens.warning(context)
            else -> com.tom.rv2ide.ui.design.DesignTokens.error(context)
          }
      )
    }
  }

  private fun updateIdleStatusBanner(enabled: Boolean) {
    val (cfg, apiKey) = readUiConfig()
    val tv = statusText ?: return
    if (!enabled) {
      tv.text = "Disabled — toggle above to activate ghost-text suggestions"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
    } else if (!AICodePredictionStore.hasCredentials(cfg, apiKey)) {
      tv.text = "Enter Base URL, Model ID${if (cfg.preset.requiresApiKey) ", and API Key" else ""} to enable live predictions"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.warning(context))
    } else {
      tv.text = "Ready · ${cfg.preset.displayName} (${cfg.modelId}) · ${cfg.debounceMs}ms"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
    }
    updateLastDiagnosticBanner()
  }

  private fun runConnectionTest() {
    persistAll(saveKeyToo = true)
    val (cfg, apiKey) = readUiConfig()

    testJob?.cancel()
    testProgress?.visibility = View.VISIBLE
    testBtn?.isEnabled = false
    statusText?.text = "Testing ${cfg.modelId}..."
    statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.info(context))

    testJob =
        scope.launch {
          val result =
              withContext(Dispatchers.IO) {
                AICodePredictionClient.testConnection(cfg, apiKey, context)
              }
          testProgress?.visibility = View.GONE
          testBtn?.isEnabled = true
          if (result.success) {
            statusText?.text = result.message
            statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(context))
          } else {
            statusText?.text = result.message
            statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(context))
          }
          updateLastDiagnosticBanner()
          refreshQuotaAsync(silentIfMissingKey = true)
        }
  }

  private fun runFetchModels(openPickerOnSuccess: Boolean) {
    persistAll(saveKeyToo = true)
    val (cfg, apiKey) = readUiConfig()

    fetchModelsJob?.cancel()
    fetchModelsProgress?.visibility = View.VISIBLE
    fetchModelsBtn?.isEnabled = false
    selectModelBtn?.isEnabled = false
    statusText?.text = "Fetching models from ${cfg.preset.displayName}..."
    statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.info(context))

    fetchModelsJob =
        scope.launch {
          val res =
              withContext(Dispatchers.IO) {
                AICodePredictionClient.fetchModels(cfg, apiKey)
              }
          fetchModelsProgress?.visibility = View.GONE
          fetchModelsBtn?.isEnabled = true
          selectModelBtn?.isEnabled = true

          if (res.success && res.models.isNotEmpty()) {
            cachedFetchedModels = res.models
            cachedModelsSourceKey = "${cfg.preset.name}|${cfg.baseUrl.trim()}"
            statusText?.text = res.message
            statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(context))
            if (openPickerOnSuccess) {
              showSearchableModelPicker(res.models)
            }
          } else {
            statusText?.text = res.message
            statusText?.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(context))
            notifyUser(res.message)
          }
        }
  }

  private fun showSearchableModelPicker(models: List<FetchedPredictionModel>) {
    val d = context.resources.displayMetrics.density
    fun px(dp: Int) = (dp * d).toInt()

    val root = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(px(16), px(10), px(16), px(6))
    }

    val searchInput = EditText(context).apply {
      hint = "Search models (e.g. qwen, coder, flash, deepseek)..."
      textSize = 13.5f
      typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(context)
      setSingleLine(true)
      setPadding(px(12), px(10), px(12), px(10))
      setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(context))
      setHintTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
      background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
          context,
          fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(context),
          strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(context),
          cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_INPUT_DP,
          strokeDp = 1,
      )
    }
    root.addView(searchInput, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = px(8) })

    val filtered = models.toMutableList()
    val listView = ListView(context).apply {
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          px(300)
      )
    }

    val adapter = object : ArrayAdapter<FetchedPredictionModel>(
        context,
        android.R.layout.simple_list_item_2,
        android.R.id.text1,
        filtered
    ) {
      override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = super.getView(position, convertView, parent)
        val item = getItem(position)
        val t1 = v.findViewById<TextView>(android.R.id.text1)
        val t2 = v.findViewById<TextView>(android.R.id.text2)
        t1.text = item?.id.orEmpty()
        t1.textSize = 13.5f
        t1.typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(context)
        t1.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(context))
        val ctxSuffix = item?.contextWindow?.let { " · ${it / 1024}K ctx" }.orEmpty()
        val extra = if (item?.displayName != item?.id) item?.displayName.orEmpty() else ""
        val sub = "$extra$ctxSuffix".trim().trimStart('·').trim()
        t2.text = sub
        t2.textSize = 11.5f
        t2.typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(context)
        t2.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
        t2.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
        return v
      }
    }
    listView.adapter = adapter
    root.addView(listView)

    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle("Select Prediction Model (${models.size})")
        .setView(root)
        .setNegativeButton(android.R.string.cancel, null)
        .create()

    listView.setOnItemClickListener { _, _, position, _ ->
      val chosen = adapter.getItem(position) ?: return@setOnItemClickListener
      modelIdInput?.setText(chosen.id)
      persistAll(saveKeyToo = true)
      updateIdleStatusBanner(AICodePredictionStore.isEnabled(context))
      dialog.dismiss()
      notifyUser("Selected prediction model: ${chosen.id}")
    }

    searchInput.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
      override fun afterTextChanged(s: Editable?) {
        val q = s?.toString()?.trim().orEmpty()
        filtered.clear()
        if (q.isEmpty()) {
          filtered.addAll(models)
        } else {
          filtered.addAll(models.filter {
            it.id.contains(q, ignoreCase = true) || it.displayName.contains(q, ignoreCase = true)
          })
        }
        adapter.notifyDataSetChanged()
      }
    })

    dialog.show()
    com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)
  }

  private fun refreshQuotaAsync(silentIfMissingKey: Boolean) {
    val tv = quotaStatusText ?: return
    val (cfg, apiKey) = readUiConfig()
    val localSnap = AICodePredictionStore.getUsageSnapshot(context)
    val tokStr = AICodePredictionStore.formatCompactCount(localSnap.tokensToday)
    val localBaseline = "Session: ${localSnap.sessionRequests} req · Today: ${localSnap.requestsToday} req (${tokStr} tok)"
    if (localSnap.cooldownRemainingSec > 0L) {
      tv.text = "Rate-limited (${localSnap.cooldownRemainingSec}s) · $localBaseline"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(context))
    } else if (localSnap.rateLimitSummary.isNotBlank()) {
      tv.text = "${localSnap.rateLimitSummary} · $localBaseline"
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.info(context))
    } else {
      tv.text = localBaseline
      tv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
    }

    if (silentIfMissingKey && !AICodePredictionStore.hasCredentials(cfg, apiKey)) {
      return
    }

    quotaJob?.cancel()
    quotaRefreshBtn?.isEnabled = false
    quotaJob =
        scope.launch {
          val res =
              withContext(Dispatchers.IO) {
                AICodePredictionClient.fetchPredictionQuota(context, cfg, apiKey)
              }
          quotaRefreshBtn?.isEnabled = true
          quotaStatusText?.text = res.summary
          quotaStatusText?.setTextColor(
              when {
                res.summary.contains("Rate-limited", ignoreCase = true) ||
                    res.summary.contains("Depleted", ignoreCase = true) ->
                    com.tom.rv2ide.ui.design.DesignTokens.error(context)
                res.success -> com.tom.rv2ide.ui.design.DesignTokens.info(context)
                else -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context)
              }
          )
        }
  }
}
