/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.artificial.completion

import android.content.Context
import android.content.SharedPreferences
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

data class PredictionUsageSnapshot(
    val utcDay: String,
    val requestsToday: Int,
    val tokensToday: Int,
    val sessionRequests: Int,
    val sessionTokens: Int,
    val rateLimitSummary: String,
    val cooldownRemainingSec: Long,
    val lastDiagnostic: String = "",
    val lastDiagnosticOk: Boolean = true,
)

/**
 * Provider presets for the Personal AI Code Prediction / Inline Ghost-Text engine.
 */
enum class PredictionProviderPreset(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModelId: String,
    val defaultMode: PredictionRequestMode,
    val requiresApiKey: Boolean = true,
) {
  CUSTOM_OPENAI(
      displayName = "Custom OpenAI-Compatible",
      defaultBaseUrl = "https://api.openai.com/v1",
      defaultModelId = "gpt-4o-mini",
      defaultMode = PredictionRequestMode.AUTO_CHAT_FIM,
  ),
  OPENROUTER(
      displayName = "OpenRouter",
      defaultBaseUrl = "https://openrouter.ai/api/v1",
      defaultModelId = "qwen/qwen-2.5-coder-32b-instruct",
      defaultMode = PredictionRequestMode.AUTO_CHAT_FIM,
  ),
  GROQ(
      displayName = "Groq",
      defaultBaseUrl = "https://api.groq.com/openai/v1",
      defaultModelId = "llama-3.1-8b-instant",
      defaultMode = PredictionRequestMode.AUTO_CHAT_FIM,
  ),
  DEEPSEEK_FIM(
      displayName = "DeepSeek (FIM)",
      defaultBaseUrl = "https://api.deepseek.com/beta",
      defaultModelId = "deepseek-chat",
      defaultMode = PredictionRequestMode.NATIVE_FIM,
  ),
  OLLAMA(
      displayName = "Ollama / Self-Hosted",
      defaultBaseUrl = "http://127.0.0.1:11434",
      defaultModelId = "qwen2.5-coder:1.5b",
      defaultMode = PredictionRequestMode.NATIVE_FIM,
      requiresApiKey = false,
  ),
  GOOGLE_GEMINI(
      displayName = "Google Gemini API",
      defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
      defaultModelId = "gemini-2.0-flash",
      defaultMode = PredictionRequestMode.AUTO_CHAT_FIM,
  );

  companion object {
    fun fromName(raw: String?): PredictionProviderPreset {
      return values().firstOrNull { it.name == raw || it.displayName == raw } ?: CUSTOM_OPENAI
    }
  }
}

enum class PredictionRequestMode(val displayName: String) {
  AUTO_CHAT_FIM("Auto / Chat-FIM"),
  NATIVE_FIM("Native FIM (/completions)");

  companion object {
    fun fromName(raw: String?): PredictionRequestMode {
      return values().firstOrNull { it.name == raw || it.displayName == raw } ?: AUTO_CHAT_FIM
    }
  }
}

data class AICodePredictionConfig(
    val enabled: Boolean = true,
    val preset: PredictionProviderPreset = PredictionProviderPreset.CUSTOM_OPENAI,
    val baseUrl: String = PredictionProviderPreset.CUSTOM_OPENAI.defaultBaseUrl,
    val modelId: String = PredictionProviderPreset.CUSTOM_OPENAI.defaultModelId,
    val requestMode: PredictionRequestMode = PredictionRequestMode.AUTO_CHAT_FIM,
    val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val contextLinesBefore: Int = DEFAULT_CONTEXT_BEFORE,
    val contextLinesAfter: Int = DEFAULT_CONTEXT_AFTER,
    val maxAiSuggestions: Int = DEFAULT_MAX_SUGGESTIONS,
) {
  companion object {
    const val DEFAULT_DEBOUNCE_MS = 450L
    const val DEFAULT_MAX_TOKENS = 96
    const val DEFAULT_CONTEXT_BEFORE = 60
    const val DEFAULT_CONTEXT_AFTER = 20
    const val DEFAULT_MAX_SUGGESTIONS = 10
    const val MIN_AI_SUGGESTIONS = 1
    const val MAX_AI_SUGGESTIONS = 50
  }
}

/**
 * Persistent store for Personal AI Code Prediction settings.
 * API keys are encrypted via [SecureKeyStore] (AES-256-GCM).
 */
object AICodePredictionStore {

  private const val PREF_AI = "ai_preferences"
  private const val KEY_MASTER_ENABLED = "code_completion_enabled"
  private const val KEY_PRESET = "pred_provider_preset"
  private const val KEY_BASE_URL = "pred_base_url"
  private const val KEY_MODEL_ID = "pred_model_id"
  private const val KEY_REQUEST_MODE = "pred_request_mode"
  private const val KEY_DEBOUNCE_MS = "pred_debounce_ms"
  private const val KEY_MAX_TOKENS = "pred_max_tokens"
  private const val KEY_CTX_BEFORE = "pred_context_lines_before"
  private const val KEY_CTX_AFTER = "pred_context_lines_after"
  private const val KEY_MAX_SUGGESTIONS = "pred_max_suggestions"
  private const val KEY_USAGE_UTC_DAY = "pred_usage_utc_day"
  private const val KEY_USAGE_REQ_TODAY = "pred_usage_req_today"
  private const val KEY_USAGE_TOK_TODAY = "pred_usage_tok_today"
  private const val KEY_LAST_QUOTA_SUMMARY = "pred_last_quota_summary"
  private const val KEY_COOLDOWN_UNTIL_MS = "pred_cooldown_until_ms"
  private const val KEY_LAST_DIAG_MSG = "pred_last_diag_msg"
  private const val KEY_LAST_DIAG_OK = "pred_last_diag_ok"
  private const val SECRET_ALIAS_API_KEY = "ai_code_prediction_api_key"

  private val sessionRequests = AtomicInteger(0)
  private val sessionTokens = AtomicInteger(0)

  private fun prefs(context: Context): SharedPreferences {
    return context.applicationContext.getSharedPreferences(PREF_AI, Context.MODE_PRIVATE)
  }

  fun isEnabled(context: Context): Boolean {
    return prefs(context).getBoolean(KEY_MASTER_ENABLED, true)
  }

  fun setEnabled(context: Context, enabled: Boolean) {
    prefs(context).edit().putBoolean(KEY_MASTER_ENABLED, enabled).apply()
  }

  fun loadConfig(context: Context): AICodePredictionConfig {
    val p = prefs(context)
    val preset = PredictionProviderPreset.fromName(p.getString(KEY_PRESET, null))
    return AICodePredictionConfig(
        enabled = p.getBoolean(KEY_MASTER_ENABLED, true),
        preset = preset,
        baseUrl = p.getString(KEY_BASE_URL, preset.defaultBaseUrl)?.trim().orEmpty(),
        modelId = p.getString(KEY_MODEL_ID, preset.defaultModelId)?.trim().orEmpty(),
        requestMode = PredictionRequestMode.fromName(p.getString(KEY_REQUEST_MODE, null)),
        debounceMs = p.getLong(KEY_DEBOUNCE_MS, AICodePredictionConfig.DEFAULT_DEBOUNCE_MS).coerceIn(120L, 3000L),
        maxTokens = p.getInt(KEY_MAX_TOKENS, AICodePredictionConfig.DEFAULT_MAX_TOKENS).coerceIn(16, 512),
        contextLinesBefore = p.getInt(KEY_CTX_BEFORE, AICodePredictionConfig.DEFAULT_CONTEXT_BEFORE).coerceIn(10, 300),
        contextLinesAfter = p.getInt(KEY_CTX_AFTER, AICodePredictionConfig.DEFAULT_CONTEXT_AFTER).coerceIn(0, 150),
        maxAiSuggestions =
            p.getInt(KEY_MAX_SUGGESTIONS, AICodePredictionConfig.DEFAULT_MAX_SUGGESTIONS)
                .coerceIn(AICodePredictionConfig.MIN_AI_SUGGESTIONS, AICodePredictionConfig.MAX_AI_SUGGESTIONS),
    )
  }

  fun saveConfig(context: Context, config: AICodePredictionConfig, apiKey: String? = null) {
    prefs(context)
        .edit()
        .putBoolean(KEY_MASTER_ENABLED, config.enabled)
        .putString(KEY_PRESET, config.preset.name)
        .putString(KEY_BASE_URL, config.baseUrl.trim())
        .putString(KEY_MODEL_ID, config.modelId.trim())
        .putString(KEY_REQUEST_MODE, config.requestMode.name)
        .putLong(KEY_DEBOUNCE_MS, config.debounceMs.coerceIn(120L, 3000L))
        .putInt(KEY_MAX_TOKENS, config.maxTokens.coerceIn(16, 2048))
        .putInt(KEY_CTX_BEFORE, config.contextLinesBefore.coerceIn(10, 300))
        .putInt(KEY_CTX_AFTER, config.contextLinesAfter.coerceIn(0, 150))
        .putInt(
            KEY_MAX_SUGGESTIONS,
            config.maxAiSuggestions.coerceIn(
                AICodePredictionConfig.MIN_AI_SUGGESTIONS,
                AICodePredictionConfig.MAX_AI_SUGGESTIONS,
            ),
        )
        .apply()

    if (apiKey != null) {
      saveApiKey(context, apiKey)
    }
  }

  fun getApiKey(context: Context): String {
    return SecureKeyStore.getEncryptedSecret(SECRET_ALIAS_API_KEY, context.applicationContext)?.trim().orEmpty()
  }

  fun saveApiKey(context: Context, apiKey: String) {
    val clean = apiKey.trim()
    if (clean.isEmpty()) {
      SecureKeyStore.removeEncryptedSecret(SECRET_ALIAS_API_KEY, context.applicationContext)
    } else {
      SecureKeyStore.putEncryptedSecret(SECRET_ALIAS_API_KEY, clean, context.applicationContext)
    }
  }

  fun hasCredentials(config: AICodePredictionConfig, apiKey: String): Boolean {
    if (config.baseUrl.isBlank() || config.modelId.isBlank()) return false
    val isLocalUrl =
        config.baseUrl.contains("127.0.0.1") ||
            config.baseUrl.contains("localhost") ||
            config.baseUrl.contains("10.0.2.2")
    if (!config.preset.requiresApiKey || isLocalUrl) {
      return true
    }
    return apiKey.isNotBlank()
  }

  fun isReady(context: Context): Boolean {
    val cfg = loadConfig(context)
    if (!cfg.enabled) return false
    return hasCredentials(cfg, getApiKey(context))
  }

  private fun currentUtcDay(): String {
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
      timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
  }

  fun recordPredictionCall(context: Context, totalTokens: Int, rateLimitSummary: String? = null) {
    val safeTok = totalTokens.coerceAtLeast(0)
    sessionRequests.incrementAndGet()
    if (safeTok > 0) sessionTokens.addAndGet(safeTok)

    val p = prefs(context)
    val today = currentUtcDay()
    val storedDay = p.getString(KEY_USAGE_UTC_DAY, "") ?: ""
    val prevReq = if (storedDay == today) p.getInt(KEY_USAGE_REQ_TODAY, 0) else 0
    val prevTok = if (storedDay == today) p.getInt(KEY_USAGE_TOK_TODAY, 0) else 0

    val ed =
        p.edit()
            .putString(KEY_USAGE_UTC_DAY, today)
            .putInt(KEY_USAGE_REQ_TODAY, prevReq + 1)
            .putInt(KEY_USAGE_TOK_TODAY, prevTok + safeTok)
    if (!rateLimitSummary.isNullOrBlank()) {
      ed.putString(KEY_LAST_QUOTA_SUMMARY, rateLimitSummary.trim())
    }
    ed.apply()
  }

  fun recordRateLimit429(context: Context, retryAfterSec: Long?, detail: String? = null) {
    val waitSec = (retryAfterSec ?: 60L).coerceIn(1L, 86400L)
    val untilMs = System.currentTimeMillis() + waitSec * 1000L
    val ed = prefs(context).edit().putLong(KEY_COOLDOWN_UNTIL_MS, untilMs)
    if (!detail.isNullOrBlank()) {
      ed.putString(KEY_LAST_QUOTA_SUMMARY, detail.trim())
    }
    ed.apply()
  }

  fun saveQuotaSummary(context: Context, summary: String) {
    prefs(context).edit().putString(KEY_LAST_QUOTA_SUMMARY, summary.trim()).apply()
  }

  fun saveLastDiagnostic(context: Context, message: String, ok: Boolean) {
    prefs(context)
        .edit()
        .putString(KEY_LAST_DIAG_MSG, message.trim())
        .putBoolean(KEY_LAST_DIAG_OK, ok)
        .apply()
  }

  fun getLastDiagnostic(context: Context): Pair<String, Boolean> {
    val p = prefs(context)
    val msg = p.getString(KEY_LAST_DIAG_MSG, "").orEmpty()
    val ok = p.getBoolean(KEY_LAST_DIAG_OK, true)
    return msg to ok
  }

  fun getUsageSnapshot(context: Context): PredictionUsageSnapshot {
    val p = prefs(context)
    val today = currentUtcDay()
    val storedDay = p.getString(KEY_USAGE_UTC_DAY, "") ?: ""
    val reqToday = if (storedDay == today) p.getInt(KEY_USAGE_REQ_TODAY, 0) else 0
    val tokToday = if (storedDay == today) p.getInt(KEY_USAGE_TOK_TODAY, 0) else 0
    val cooldownUntil = p.getLong(KEY_COOLDOWN_UNTIL_MS, 0L)
    val remSec = ((cooldownUntil - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
    return PredictionUsageSnapshot(
        utcDay = today,
        requestsToday = reqToday,
        tokensToday = tokToday,
        sessionRequests = sessionRequests.get(),
        sessionTokens = sessionTokens.get(),
        rateLimitSummary = p.getString(KEY_LAST_QUOTA_SUMMARY, "").orEmpty(),
        cooldownRemainingSec = remSec,
        lastDiagnostic = p.getString(KEY_LAST_DIAG_MSG, "").orEmpty(),
        lastDiagnosticOk = p.getBoolean(KEY_LAST_DIAG_OK, true),
    )
  }

  fun formatCompactCount(count: Int): String {
    return when {
      count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000f)
      count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000f)
      else -> count.toString()
    }
  }
}
