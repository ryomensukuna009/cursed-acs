package com.tom.rv2ide.artificial.auth

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object AntigravityManager {
    private const val TAG = "AntigravityManager"
    const val ENDPOINT_PROD = "https://cloudcode-pa.googleapis.com"
    const val ENDPOINT_DAILY = "https://daily-cloudcode-pa.googleapis.com"
    const val ENDPOINT_SANDBOX = "https://daily-cloudcode-pa.sandbox.googleapis.com"
    const val FALLBACK_PROJECT = "aicode-consumers"

    private val ISO_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    const val DEFAULT_CLIENT_VERSION = "2.24.0"
    const val PREF_KEY_CLIENT_VERSION = "key_antigravity_client_version"

    fun getClientVersion(context: Context? = null): String {
        return try {
            val ctx = context ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
                .getString(PREF_KEY_CLIENT_VERSION, DEFAULT_CLIENT_VERSION)
                ?.takeIf { it.isNotBlank() } ?: DEFAULT_CLIENT_VERSION
        } catch (_: Throwable) {
            DEFAULT_CLIENT_VERSION
        }
    }

    fun getUserAgent(context: Context? = null): String {
        val version = getClientVersion(context)
        return "antigravity/hub/$version (aidev_client; os_type=android; arch=arm64)"
    }

    val USER_AGENT: String
        get() = getUserAgent(null)

    private fun logD(tag: String, msg: String) {
        try { Log.d(tag, msg) } catch (_: Throwable) {}
    }

    private fun logE(tag: String, msg: String) {
        try { Log.e(tag, msg) } catch (_: Throwable) {}
    }

    private fun logW(tag: String, msg: String) {
        try { Log.w(tag, msg) } catch (_: Throwable) {}
    }

    private val projectCache = ConcurrentHashMap<String, String>()
    @Volatile
    var activeProjectId: String? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun getBaseHeaders(token: String, modelId: String = ""): Map<String, String> {
        val map = mutableMapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "X-Goog-Api-Client" to "gl-node/22.17.0",
            "Client-Metadata" to """{"ideType":"ANTIGRAVITY","ideName":"antigravity","ideVersion":"${getClientVersion()}","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}"""
        )
        if (modelId.contains("thinking", ignoreCase = true) || modelId.contains("claude", ignoreCase = true)) {
            map["anthropic-beta"] = "interleaved-thinking-2025-05-14"
        }
        return map
    }

    fun resolveValidTokenSync(token: String, context: Context? = null): String {
        var effective = token.trim()
        val appCtx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        val reg = appCtx?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
        val acc = (if (effective.isNotBlank()) {
            reg?.getAllAccounts()?.firstOrNull { it.accessToken == effective }
        } else null) ?: reg?.getActiveAccount("antigravity")

        if (acc != null) {
            val now = System.currentTimeMillis()
            if (acc.refreshToken.isNotBlank() && ((acc.expiresAt <= 0 || now >= (acc.expiresAt - 300_000L)) || effective.isBlank() || effective.length < 20)) {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        val refreshed = ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken)
                        if (refreshed != null) {
                            val updated = acc.copy(
                                accessToken = refreshed.first,
                                expiresAt = System.currentTimeMillis() + (refreshed.second * 1000L),
                                isQuotaExhausted = false
                            )
                            reg?.saveAccount(updated)
                            try {
                                if (appCtx != null) {
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "antigravity", refreshed.first)
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "google", refreshed.first)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                } else {
                    val refreshed = ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken)
                    if (refreshed != null) {
                        val updated = acc.copy(
                            accessToken = refreshed.first,
                            expiresAt = now + (refreshed.second * 1000L),
                            isQuotaExhausted = false
                        )
                        reg?.saveAccount(updated)
                        try {
                            if (appCtx != null) {
                                com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "antigravity", refreshed.first)
                                com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "google", refreshed.first)
                            }
                        } catch (_: Throwable) {}
                        return refreshed.first
                    }
                }
            }
            if ((effective.isBlank() || effective.length < 20) && acc.accessToken.isNotBlank()) {
                return acc.accessToken
            }
        }
        return effective
    }

    /**
     * Forces an immediate OAuth token refresh on a background thread (e.g. after HTTP 401/403).
     * Returns the newly minted access token, or null if refresh failed or no refresh token exists.
     */
    fun forceRefreshTokenSync(token: String, context: Context? = null): String? {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return null
        val effective = token.trim()
        val appCtx = context ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
        val reg = appCtx?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
        val acc = (if (effective.isNotBlank()) {
            reg?.getAllAccounts()?.firstOrNull { it.accessToken == effective }
        } else null) ?: reg?.getActiveAccount("antigravity")
            ?: return null

        if (acc.refreshToken.isBlank()) return null
        val refreshed = ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken) ?: return null
        val now = System.currentTimeMillis()
        val updated = acc.copy(
            accessToken = refreshed.first,
            expiresAt = now + (refreshed.second * 1000L),
            isQuotaExhausted = false,
            quotaExhaustedAt = 0L
        )
        reg?.saveAccount(updated)
        try {
            if (appCtx != null) {
                com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "antigravity", refreshed.first)
                com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(appCtx, "google", refreshed.first)
            }
        } catch (_: Throwable) {}
        return refreshed.first
    }

    suspend fun loadCodeAssist(token: String, context: Context? = null): Pair<String, String> = withContext(Dispatchers.IO) {
        val effectiveToken = resolveValidTokenSync(token, context)
        if (effectiveToken.isBlank()) return@withContext Pair(activeProjectId ?: FALLBACK_PROJECT, "free-tier")

        val endpoints = listOf(ENDPOINT_PROD, ENDPOINT_DAILY, ENDPOINT_SANDBOX)
        val requestBodies = listOf(
            """{"metadata":{"ideType":"ANTIGRAVITY","ideName":"antigravity","ideVersion":"${getClientVersion(context)}","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""",
            """{"metadata":{"ideType":"IDE_UNSPECIFIED","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}"""
        )

        for (endpoint in endpoints) {
            for (bodyJson in requestBodies) {
                try {
                    logD(TAG, "[API] Calling loadCodeAssist on $endpoint")
                    val body = bodyJson.toRequestBody("application/json".toMediaType())

                    val builder = Request.Builder()
                        .url("$endpoint/v1internal:loadCodeAssist")
                        .post(body)

                    getBaseHeaders(effectiveToken).forEach { (k, v) -> builder.header(k, v) }

                    val response = httpClient.newCall(builder.build()).execute()
                    val text = response.body?.string().orEmpty()
                    logD(TAG, "[API] loadCodeAssist response code: ${response.code}")

                    if (response.isSuccessful && text.isNotBlank()) {
                        val root = JSONObject(text)
                        var projId: String? = null
                        val compProj = root.opt("cloudaicompanionProject")
                        if (compProj is JSONObject) {
                            projId = compProj.optString("id").takeIf { it.isNotBlank() }
                                ?: compProj.optString("name").takeIf { it.isNotBlank() }
                                ?: compProj.optString("projectId").takeIf { it.isNotBlank() }
                        } else if (compProj is String && compProj.isNotBlank()) {
                            projId = compProj
                        }
                        if (projId.isNullOrBlank()) {
                            projId = root.optString("project").takeIf { it.isNotBlank() }
                                ?: root.optString("projectNumber").takeIf { it.isNotBlank() }
                        }

                        val currentTier = root.optJSONObject("currentTier")?.optString("id")
                        val paidTier = root.optJSONObject("paidTier")?.optString("id")
                        val tier = paidTier ?: currentTier ?: "free-tier"

                        var finalProject = projId?.trim()?.takeIf { it.isNotBlank() && it != "rising-fact-p41fc" } ?: FALLBACK_PROJECT
                        logD(TAG, "[API] Discovered Project ID: $finalProject, Tier: $tier")

                        projectCache[token] = finalProject
                        projectCache[effectiveToken] = finalProject
                        activeProjectId = finalProject

                        // Update account in OAuthAccountRegistry if available
                        val registry = context?.let { OAuthAccountRegistry.getInstance(it) }
                            ?: OAuthAccountRegistry.getInstance()
                        if (registry != null) {
                            val allAccs = registry.getAllAccounts()
                            val matchingAcc = allAccs.firstOrNull { it.accessToken == token || it.accessToken == effectiveToken }
                                ?: registry.getActiveAccount("antigravity")
                            if (matchingAcc != null) {
                                val updated = matchingAcc.copy(
                                    projectId = finalProject,
                                    plan = "Antigravity ${tier.replaceFirstChar { it.uppercase() }}",
                                    isQuotaExhausted = false,
                                    quotaExhaustedAt = 0L
                                )
                                registry.saveAccount(updated)
                            }
                        }

                        return@withContext Pair(finalProject, tier)
                    }
                } catch (e: Exception) {
                    logE(TAG, "[API] loadCodeAssist error on $endpoint: ${e.message}")
                }
            }
        }
        Pair(projectCache[token] ?: projectCache[effectiveToken] ?: activeProjectId ?: FALLBACK_PROJECT, "free-tier")
    }

    const val ANTIGRAVITY_MANDATORY_PREFIX =
        "You are Antigravity, a powerful agentic AI assistant designed by the Google Deepmind team working on Advanced Agentic Coding."

    data class AntigravityWireSnapshot(
        val callerTag: String,
        val urlHostPath: String,
        val headerKeys: String,
        val userAgent: String,
        val xGoogApiClient: String,
        val projectMasked: String,
        val topLevelKeys: String,
        val model: String,
        val requestType: String,
        val bodyUserAgent: String,
        val thinkingConfig: String,
        val temperature: String,
        val maxOutputTokens: String,
        val systemInstructionLen: Int,
        val contentsSummary: String,
        val toolsCount: Int,
        val firstToolSample: String = "none",
        val rawHttpStatus: Int,
        val rawErrorBodySnippet: String,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val wireSnapshotsByCaller = ConcurrentHashMap<String, AntigravityWireSnapshot>()

    fun recordWireSnapshot(callerTag: String, snapshot: AntigravityWireSnapshot) {
        wireSnapshotsByCaller[callerTag.uppercase(Locale.ROOT)] = snapshot
    }

    fun getLastWireSnapshot(callerTag: String): AntigravityWireSnapshot? =
        wireSnapshotsByCaller[callerTag.uppercase(Locale.ROOT)]

    private fun shortHostTag(urlHostPath: String): String = when {
        urlHostPath.contains("sandbox") -> "sandbox"
        urlHostPath.contains("daily-cloudcode-pa") -> "daily"
        urlHostPath.contains("cloudcode-pa") -> "prod"
        else -> urlHostPath.substringBefore('/').ifBlank { "unknown" }
    }

    fun buildWireDiff(callerTag: String, googleReason: String? = null): String {
        val cur = wireSnapshotsByCaller[callerTag.uppercase(Locale.ROOT)] ?: return ""
        val ref = wireSnapshotsByCaller["CURSED"]
        val curHost = shortHostTag(cur.urlHostPath)
        val reasonPart = googleReason?.takeIf { it.isNotBlank() }?.let { " googleReason=$it" }.orEmpty()
        if (ref == null || callerTag.equals("CURSED", ignoreCase = true)) {
            return "wire(host=$curHost model=${cur.model} tools=${cur.toolsCount} firstTool=${cur.firstToolSample} sysLen=${cur.systemInstructionLen} thinking=${cur.thinkingConfig}$reasonPart)"
        }
        val refHost = shortHostTag(ref.urlHostPath)
        val diffs = mutableListOf<String>()
        if (curHost != refHost) diffs.add("host:$refHost->$curHost")
        if (cur.model != ref.model) diffs.add("model:${ref.model}->${cur.model}")
        if (cur.toolsCount != ref.toolsCount) diffs.add("tools:${ref.toolsCount}->${cur.toolsCount}")
        if (cur.firstToolSample != ref.firstToolSample) diffs.add("firstTool=${cur.firstToolSample}")
        if (cur.thinkingConfig != ref.thinkingConfig) diffs.add("thinking=${cur.thinkingConfig}")
        if (cur.temperature != ref.temperature) diffs.add("temp=${cur.temperature}")
        if (cur.maxOutputTokens != ref.maxOutputTokens) diffs.add("maxTok=${cur.maxOutputTokens}")
        if (cur.contentsSummary != ref.contentsSummary) diffs.add("contents=${cur.contentsSummary}")
        diffs.add("sysLen=${cur.systemInstructionLen}")
        if (!googleReason.isNullOrBlank()) diffs.add("googleReason=$googleReason")
        return "wireDiff(${diffs.joinToString(", ")})"
    }

    fun hasCachedProject(token: String): Boolean =
        token.isNotBlank() && projectCache.containsKey(token)

    fun getOrResolveProjectIdSync(token: String): String {
        if (token.isBlank()) return activeProjectId ?: FALLBACK_PROJECT
        projectCache[token]?.takeIf { it != "rising-fact-p41fc" }?.let { return it }

        val registry = OAuthAccountRegistry.getInstance()
        val matchedAcc = registry?.getAllAccounts()?.firstOrNull { it.accessToken == token }
        if (matchedAcc != null && !matchedAcc.projectId.isNullOrBlank() && matchedAcc.projectId != "rising-fact-p41fc") {
            projectCache[token] = matchedAcc.projectId!!
            activeProjectId = matchedAcc.projectId
            return matchedAcc.projectId!!
        }

        // Never leak another account's activeProjectId onto a different non-blank token;
        // returning FALLBACK_PROJECT ensures UnifiedTransportClient calls loadCodeAssist(token).
        return FALLBACK_PROJECT
    }

    /**
     * Single shared Antigravity request normalizer used by UnifiedTransportClient & LocalAgentLlmProxy
     * so CURSED and Hermes always send the exact same systemInstruction prefix, normalized contents,
     * and CloudCode-compatible generationConfig.
     */
    fun normalizeAntigravityChatRequest(
        request: com.tom.rv2ide.artificial.transport.UnifiedChatRequest,
        context: Context? = null
    ): com.tom.rv2ide.artificial.transport.UnifiedChatRequest {
        val sysParts = mutableListOf<String>()
        request.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { sysParts.add(it) }

        val normalizedMsgs = mutableListOf<com.tom.rv2ide.artificial.transport.UnifiedChatMessage>()
        for (m in request.messages) {
            when (m.role) {
                com.tom.rv2ide.artificial.transport.ChatRole.SYSTEM -> {
                    m.content.trim().takeIf { it.isNotEmpty() }?.let { sysParts.add(it) }
                }
                com.tom.rv2ide.artificial.transport.ChatRole.USER -> {
                    if (m.content.isBlank() && m.imageBase64.isNullOrBlank()) continue
                    val prev = normalizedMsgs.lastOrNull()
                    if (prev != null &&
                        prev.role == com.tom.rv2ide.artificial.transport.ChatRole.USER &&
                        prev.imageBase64.isNullOrBlank() &&
                        m.imageBase64.isNullOrBlank()
                    ) {
                        val merged = listOf(prev.content.trim(), m.content.trim())
                            .filter { it.isNotEmpty() }
                            .joinToString("\n\n")
                        normalizedMsgs[normalizedMsgs.lastIndex] = prev.copy(content = merged)
                    } else {
                        normalizedMsgs.add(m)
                    }
                }
                com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT -> {
                    if (m.content.isBlank() && m.toolCalls.isEmpty() && m.reasoningText.isNullOrBlank()) continue
                    normalizedMsgs.add(m)
                }
                com.tom.rv2ide.artificial.transport.ChatRole.TOOL -> {
                    normalizedMsgs.add(m)
                }
            }
        }

        if (normalizedMsgs.isEmpty()) {
            normalizedMsgs.add(
                com.tom.rv2ide.artificial.transport.UnifiedChatMessage(
                    role = com.tom.rv2ide.artificial.transport.ChatRole.USER,
                    content = "Hello"
                )
            )
        } else if (normalizedMsgs.first().role != com.tom.rv2ide.artificial.transport.ChatRole.USER) {
            normalizedMsgs.add(
                0,
                com.tom.rv2ide.artificial.transport.UnifiedChatMessage(
                    role = com.tom.rv2ide.artificial.transport.ChatRole.USER,
                    content = "Continue"
                )
            )
        }

        val combinedBody = sysParts.joinToString("\n\n").trim()
        val withPrefix = when {
            combinedBody.isEmpty() -> ANTIGRAVITY_MANDATORY_PREFIX
            combinedBody.startsWith("You are Antigravity", ignoreCase = true) -> combinedBody
            else -> "$ANTIGRAVITY_MANDATORY_PREFIX\n\n$combinedBody"
        }
        val cappedSys = if (withPrefix.length > 4800) {
            withPrefix.take(4770).trimEnd() + "\n\n[Trimmed]"
        } else {
            withPrefix
        }

        val resolvedEffort = request.reasoningEffort ?: runCatching {
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getEffectiveReasoningEffort(context, request.modelId)
        }.getOrDefault(com.tom.rv2ide.artificial.models.ReasoningEffort.AUTO)

        val safeTemp = request.temperature?.takeIf { !it.isNaN() && !it.isInfinite() && it in 0.0..2.0 } ?: 0.7
        val safeMaxTokens = request.maxTokens?.takeIf { it > 0 }?.coerceIn(256, 65536) ?: 4096

        return request.copy(
            messages = normalizedMsgs,
            systemPrompt = cappedSys,
            enableGeminiNativeGrounding = false,
            stream = true,
            temperature = safeTemp,
            maxTokens = safeMaxTokens,
            reasoningEffort = resolvedEffort
        )
    }

    data class AntigravityQuotaBucket(
        val window: String,             // "5h" or "weekly"
        val displayName: String,        // "5-Hour Session" or "Weekly (7-Day)"
        val remainingFraction: Double,  // 0.0 .. 1.0
        val resetTime: String?,         // ISO timestamp string
        val countdown: String,          // e.g. "Resets in 3h 15m"
        val group: String               // "gemini" or "claude"
    )

    data class AntigravityFullQuota(
        val gemini5h: AntigravityQuotaBucket?,
        val geminiWeekly: AntigravityQuotaBucket?,
        val claude5h: AntigravityQuotaBucket?,
        val claudeWeekly: AntigravityQuotaBucket?,
        val modelQuotas: Map<String, Double> = emptyMap(),
        val activeModelSessionFraction: Double? = null,
        val activeModelWeeklyFraction: Double? = null,
        val rawLoaded: Boolean = false
    )

    data class AntigravityDualQuota(
        val sessionFraction: Double?,
        val weeklyFraction: Double?,
        val modelQuotas: Map<String, Double> = emptyMap(),
        val fullQuota: AntigravityFullQuota? = null
    )

    data class AntigravityQuotaProbeDiagnostic(
        val accountKey: String,
        val endpoint: String,
        val httpStatus: Int?,
        val bucketsParsed: Int,
        val geminiFraction: Double?,
        val thirdPartyFraction: Double?,
        val headlineFraction: Double?,
        val resetCountdown: String,
        val summaryText: String,
        val errorMessage: String? = null,
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class AntigravityAccountQuotaResult(
        val isAvailable: Boolean,
        val remainingFraction: Double?,
        val usedFraction: Float?,
        val isExhausted: Boolean,
        val resetAtMs: Long?,
        val summaryText: String,
        val fullQuota: AntigravityFullQuota,
        val probe: AntigravityQuotaProbeDiagnostic
    )

    private val lastQuotaProbes = ConcurrentHashMap<String, AntigravityQuotaProbeDiagnostic>()
    private val cachedDualQuotaResults = ConcurrentHashMap<String, AntigravityAccountQuotaResult>()
    private const val PREFS_DUAL_QUOTA_CACHE = "antigravity_dual_quota_cache_v1"

    fun getProbeDiagnostic(accountKey: String): AntigravityQuotaProbeDiagnostic? =
        lastQuotaProbes[accountKey]

    fun getRecentQuotaProbes(): List<AntigravityQuotaProbeDiagnostic> =
        lastQuotaProbes.values.sortedByDescending { it.timestampMs }

    private fun isThirdPartyAntigravityModel(modelId: String?): Boolean {
        val m = modelId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (m.isEmpty()) return false
        return m.contains("claude") ||
            m.contains("gpt") ||
            m.contains("anthropic") ||
            m.contains("openai") ||
            m.contains("oss")
    }

    private fun bucketPriorityJson(b: AntigravityQuotaBucket?): JSONObject? {
        if (b == null) return null
        return JSONObject().apply {
            put("window", b.window)
            put("displayName", b.displayName)
            put("remainingFraction", b.remainingFraction)
            b.resetTime?.let { put("resetTime", it) }
            put("countdown", b.countdown)
            put("group", b.group)
        }
    }

    private fun bucketFromJson(o: JSONObject?): AntigravityQuotaBucket? {
        if (o == null) return null
        val frac = o.optDouble("remainingFraction", Double.NaN)
        if (frac.isNaN()) return null
        val reset = o.optString("resetTime", "").takeIf { it.isNotBlank() }
        val cd = reset?.let { formatQuotaResetCountdown(it) }?.takeIf { it.isNotBlank() }
            ?: o.optString("countdown", "")
        return AntigravityQuotaBucket(
            window = o.optString("window", "5h"),
            displayName = o.optString("displayName", "Quota"),
            remainingFraction = frac.coerceIn(0.0, 1.0),
            resetTime = reset,
            countdown = cd,
            group = o.optString("group", "gemini")
        )
    }

    private fun formatCooldownSecondsShort(totalSec: Long): String {
        val s = totalSec.coerceAtLeast(1L)
        val hours = s / 3600L
        val mins = (s % 3600L) / 60L
        return when {
            hours > 0 && mins > 0 -> "${hours}h ${mins}m"
            hours > 0 -> "${hours}h"
            mins > 0 -> "${mins}m"
            else -> "${s}s"
        }
    }

    private fun buildDualBucketHeadline(
        fiveHour: AntigravityQuotaBucket?,
        weekly: AntigravityQuotaBucket?
    ): Pair<String, String> {
        val h5Pct = fiveHour?.let { (it.remainingFraction * 100.0).toInt().coerceIn(0, 100) }
        val wkPct = weekly?.let { (it.remainingFraction * 100.0).toInt().coerceIn(0, 100) }
        val countdown = when {
            weekly != null && weekly.remainingFraction <= 0.0 && weekly.countdown.isNotBlank() -> weekly.countdown
            fiveHour != null && fiveHour.countdown.isNotBlank() -> fiveHour.countdown
            weekly != null && weekly.countdown.isNotBlank() -> weekly.countdown
            else -> ""
        }
        val summary = buildString {
            when {
                h5Pct != null && wkPct != null -> append("5h: $h5Pct% · Weekly: $wkPct%")
                h5Pct != null -> append("5h: $h5Pct%")
                wkPct != null -> append("Weekly: $wkPct%")
                else -> append("Quota Ready")
            }
            if (countdown.isNotBlank() && countdown != "Ready") {
                append(" · $countdown")
            }
        }
        return summary to countdown
    }

    private fun persistQuotaSnapshot(
        keys: List<String>,
        fullQuota: AntigravityFullQuota,
        endpointUsed: String,
        httpStatus: Int?,
        bucketsParsed: Int,
        context: Context?
    ) {
        val appCtx = context?.applicationContext
            ?: runCatching { com.tom.rv2ide.app.IDEApplication.instance.applicationContext }.getOrNull()
        val payload = JSONObject().apply {
            bucketPriorityJson(fullQuota.gemini5h)?.let { put("gemini5h", it) }
            bucketPriorityJson(fullQuota.geminiWeekly)?.let { put("geminiWeekly", it) }
            bucketPriorityJson(fullQuota.claude5h)?.let { put("claude5h", it) }
            bucketPriorityJson(fullQuota.claudeWeekly)?.let { put("claudeWeekly", it) }
            put("endpoint", endpointUsed)
            httpStatus?.let { put("httpStatus", it) }
            put("bucketsParsed", bucketsParsed)
            put("fetchedAtMs", System.currentTimeMillis())
        }.toString()
        if (appCtx != null) {
            val sp = appCtx.getSharedPreferences(PREFS_DUAL_QUOTA_CACHE, Context.MODE_PRIVATE)
            val ed = sp.edit()
            keys.filter { it.isNotBlank() }.distinct().forEach { k -> ed.putString("q_$k", payload) }
            ed.apply()
        }
    }

    private fun loadPersistedFullQuota(keys: List<String>, context: Context?): Triple<AntigravityFullQuota, String, Long>? {
        val appCtx = context?.applicationContext
            ?: runCatching { com.tom.rv2ide.app.IDEApplication.instance.applicationContext }.getOrNull()
            ?: return null
        val sp = appCtx.getSharedPreferences(PREFS_DUAL_QUOTA_CACHE, Context.MODE_PRIVATE)
        for (k in keys) {
            if (k.isBlank()) continue
            val raw = sp.getString("q_$k", null) ?: continue
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val g5 = bucketFromJson(obj.optJSONObject("gemini5h"))
            val gWk = bucketFromJson(obj.optJSONObject("geminiWeekly"))
            val c5 = bucketFromJson(obj.optJSONObject("claude5h"))
            val cWk = bucketFromJson(obj.optJSONObject("claudeWeekly"))
            if (g5 != null || gWk != null || c5 != null || cWk != null) {
                val gMin = listOfNotNull(g5?.remainingFraction, gWk?.remainingFraction).minOrNull()
                val full = AntigravityFullQuota(
                    gemini5h = g5,
                    geminiWeekly = gWk,
                    claude5h = c5,
                    claudeWeekly = cWk,
                    modelQuotas = emptyMap(),
                    activeModelSessionFraction = g5?.remainingFraction ?: c5?.remainingFraction,
                    activeModelWeeklyFraction = gWk?.remainingFraction ?: cWk?.remainingFraction,
                    rawLoaded = true
                )
                return Triple(full, obj.optString("endpoint", "cache"), obj.optLong("fetchedAtMs", 0L))
            }
        }
        return null
    }

    private fun applyLiveOverlay(
        fullQuota: AntigravityFullQuota,
        accountKey: String,
        token: String,
        targetModelId: String?,
        endpoint: String,
        httpStatus: Int?,
        bucketsParsed: Int,
        context: Context?,
        errorMessage: String? = null
    ): AntigravityAccountQuotaResult {
        val registry = context?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
        val acc = registry?.getAccounts("antigravity")?.let { list ->
            list.firstOrNull { accountKey.isNotBlank() && (it.id == accountKey || it.email.equals(accountKey, ignoreCase = true)) }
                ?: list.firstOrNull { token.isNotBlank() && it.accessToken == token }
                ?: list.firstOrNull { it.isActive }
        }
        val nowMs = System.currentTimeMillis()
        val isRateLimited = acc != null && acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > nowMs
        val isExpired = acc != null && acc.status == OAuthAccountStatus.EXPIRED

        val useThirdParty = isThirdPartyAntigravityModel(targetModelId)
        val active5h = if (useThirdParty) (fullQuota.claude5h ?: fullQuota.gemini5h) else (fullQuota.gemini5h ?: fullQuota.claude5h)
        val activeWeekly = if (useThirdParty) (fullQuota.claudeWeekly ?: fullQuota.geminiWeekly) else (fullQuota.geminiWeekly ?: fullQuota.claudeWeekly)

        val minFrac = listOfNotNull(active5h?.remainingFraction, activeWeekly?.remainingFraction).minOrNull()
        val (bucketHeadline, countdown) = buildDualBucketHeadline(active5h, activeWeekly)

        val cooldownStr = if (isRateLimited) formatCooldownSecondsShort((acc!!.cooldownUntilMs - nowMs) / 1000L) else ""
        val effectiveRemaining = when {
            isExpired -> 0.0
            isRateLimited -> 0.0
            else -> minFrac
        }
        val isQuotaZero = minFrac != null && minFrac <= 0.0
        val resetIso = when {
            activeWeekly != null && activeWeekly.remainingFraction <= 0.0 -> activeWeekly.resetTime
            active5h != null && active5h.resetTime != null -> active5h.resetTime
            else -> activeWeekly?.resetTime
        }
        val resetMs = when {
            isRateLimited -> acc?.cooldownUntilMs
            else -> parseIsoUtcMs(resetIso)
        }
        val summaryText = when {
            isExpired -> "Session Expired"
            isRateLimited -> {
                val base = "Rate Limited · Cooldown $cooldownStr"
                if (minFrac != null) "$base ($bucketHeadline)" else base
            }
            fullQuota.rawLoaded -> bucketHeadline
            else -> errorMessage?.takeIf { it.isNotBlank() } ?: "Not able to fetch quota"
        }
        val usedFrac = effectiveRemaining?.let { (1.0 - it).toFloat().coerceIn(0f, 1f) }
        val updatedFull = fullQuota.copy(
            activeModelSessionFraction = active5h?.remainingFraction,
            activeModelWeeklyFraction = activeWeekly?.remainingFraction
        )
        val geminiMin = listOfNotNull(fullQuota.gemini5h?.remainingFraction, fullQuota.geminiWeekly?.remainingFraction).minOrNull()
        val tpMin = listOfNotNull(fullQuota.claude5h?.remainingFraction, fullQuota.claudeWeekly?.remainingFraction).minOrNull()
        val probe = AntigravityQuotaProbeDiagnostic(
            accountKey = accountKey.ifBlank { "active" },
            endpoint = endpoint,
            httpStatus = if (isRateLimited) 429 else httpStatus,
            bucketsParsed = bucketsParsed,
            geminiFraction = geminiMin,
            thirdPartyFraction = tpMin,
            headlineFraction = effectiveRemaining,
            resetCountdown = if (isRateLimited) "Cooldown $cooldownStr" else countdown,
            summaryText = summaryText,
            errorMessage = errorMessage
        )
        if (accountKey.isNotBlank()) {
            lastQuotaProbes[accountKey] = probe
        }
        val res = AntigravityAccountQuotaResult(
            isAvailable = !isExpired && !isRateLimited && !isQuotaZero,
            remainingFraction = effectiveRemaining,
            usedFraction = usedFrac,
            isExhausted = isExpired || isQuotaZero,
            resetAtMs = resetMs,
            summaryText = summaryText,
            fullQuota = updatedFull,
            probe = probe
        )
        if (accountKey.isNotBlank()) {
            cachedDualQuotaResults[accountKey] = res
        }
        return res
    }

    fun getCachedAccountQuota(
        accountKey: String,
        token: String = "",
        targetModelId: String? = null,
        context: Context? = null
    ): AntigravityAccountQuotaResult? {
        val loaded = loadPersistedFullQuota(listOf(accountKey, token.takeLast(12)), context)
        if (loaded != null) {
            return applyLiveOverlay(
                fullQuota = loaded.first,
                accountKey = accountKey,
                token = token,
                targetModelId = targetModelId,
                endpoint = loaded.second,
                httpStatus = 200,
                bucketsParsed = listOfNotNull(loaded.first.gemini5h, loaded.first.geminiWeekly, loaded.first.claude5h, loaded.first.claudeWeekly).size,
                context = context
            )
        }
        val existing = cachedDualQuotaResults[accountKey]
        if (existing != null) {
            return applyLiveOverlay(
                fullQuota = existing.fullQuota,
                accountKey = accountKey,
                token = token,
                targetModelId = targetModelId,
                endpoint = existing.probe.endpoint,
                httpStatus = existing.probe.httpStatus,
                bucketsParsed = existing.probe.bucketsParsed,
                context = context
            )
        }
        return null
    }

    fun isAccountRateLimitedOverlay(account: OAuthAccount): Boolean {
        val now = System.currentTimeMillis()
        return account.status == OAuthAccountStatus.EXPIRED ||
            (account.status == OAuthAccountStatus.RATE_LIMITED && account.cooldownUntilMs > now)
    }

    /**
     * Returns the minimum of active 5h and weekly remaining fractions (0.0..1.0) for rotation sorting.
     * Returns 0.0 when live HTTP 429 cooldown or 0% quota is active (unless the cached reset time has passed).
     */
    fun getEffectiveFractionForRotation(
        account: OAuthAccount,
        targetModelId: String? = null,
        context: Context? = null
    ): Double {
        if (isAccountRateLimitedOverlay(account)) return 0.0
        val cached = getCachedAccountQuota(account.id, account.accessToken, targetModelId, context) ?: return 1.0
        val rem = cached.remainingFraction ?: return 1.0
        val now = System.currentTimeMillis()
        if (rem <= 0.0 && cached.resetAtMs != null && cached.resetAtMs > 0L && now >= cached.resetAtMs) {
            return 1.0
        }
        return rem.coerceIn(0.0, 1.0)
    }

    private fun parseIsoUtcMs(isoString: String?): Long? {
        if (isoString.isNullOrBlank()) return null
        return try {
            val cleanIso = if (isoString.length > 19) isoString.substring(0, 19) else isoString
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            sdf.parse(cleanIso)?.time
        } catch (_: Throwable) {
            null
        }
    }

    fun formatQuotaResetCountdown(isoString: String?): String {
        if (isoString.isNullOrBlank()) return ""
        return try {
            val cleanIso = if (isoString.length > 19) isoString.substring(0, 19) else isoString
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }
            val target = sdf.parse(cleanIso)?.time ?: return ""
            val diffMs = target - System.currentTimeMillis()
            if (diffMs <= 0) return "Ready"
            val totalMins = diffMs / (1000 * 60)
            val days = totalMins / (60 * 24)
            val hours = (totalMins % (60 * 24)) / 60
            val mins = totalMins % 60
            when {
                days > 0 && hours > 0 -> "Resets in ${days}d ${hours}h"
                days > 0 -> "Resets in ${days}d"
                hours > 0 && mins > 0 -> "Resets in ${hours}h ${mins}m"
                hours > 0 -> "Resets in ${hours}h"
                else -> "Resets in ${mins}m"
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun parseResetTime(b: JSONObject, customKeys: List<String> = listOf("resetTime", "reset_time")): String? {
        for (key in customKeys) {
            if (!b.has(key)) continue
            val obj = b.opt(key)
            if (obj is JSONObject) {
                val sec = when {
                    obj.has("seconds") -> obj.optLong("seconds", 0L)
                    obj.has("seconds_") -> obj.optLong("seconds_", 0L)
                    else -> 0L
                }
                val nanos = when {
                    obj.has("nanos") -> obj.optLong("nanos", 0L)
                    obj.has("nanos_") -> obj.optLong("nanos_", 0L)
                    else -> 0L
                }
                if (sec > 0L) {
                    val epochMs = sec * 1000L + (nanos / 1_000_000L)
                    return ISO_FORMAT.format(Date(epochMs))
                }
            } else if (obj is String) {
                val s = obj.trim()
                if (s.isNotBlank() && !s.startsWith("{")) return s
            } else if (obj is Number) {
                val num = obj.toLong()
                if (num > 1_000_000_000_000L) {
                    return ISO_FORMAT.format(Date(num))
                } else if (num > 1_000_000_000L) {
                    return ISO_FORMAT.format(Date(num * 1000L))
                }
            }
        }
        return null
    }

    private fun parseWeeklyResetTime(b: JSONObject?): String? {
        if (b == null) return null
        return parseResetTime(b, listOf(
            "weeklyResetTime", "weekly_reset_time", "weeklyResetsAt", "weekly_resets_at",
            "weeklyReset", "weekly_reset", "nextWeeklyResetTime", "next_weekly_reset_time"
        ))
    }

    private fun parseSummaryBucketObject(
        b: JSONObject,
        defaultGroup: String,
        index: Int,
        totalBuckets: Int
    ): AntigravityQuotaBucket? {
        if (b.optBoolean("disabled", false)) return null
        val bId = b.optString("bucketId", b.optString("bucket_id", b.optString("id", ""))).lowercase(Locale.ROOT)
        val bName = b.optString("displayName", b.optString("display_name", "")).lowercase(Locale.ROOT)
        val w = b.optString("window", b.optString("windowDuration", b.optString("window_duration", ""))).lowercase(Locale.ROOT)
        val desc = b.optString("description", "").lowercase(Locale.ROOT)
        val durSec = b.optLong("durationSeconds", b.optLong("duration_seconds", b.optLong("windowSeconds", 0L)))

        val group = when {
            bId.startsWith("3p") || bId.contains("claude") || bId.contains("gpt") || bId.contains("third") ||
                defaultGroup.contains("3p") || defaultGroup.contains("claude") || defaultGroup.contains("gpt") || defaultGroup.contains("third") -> "claude"
            else -> "gemini"
        }
        val isWeekly = bId == "gemini-weekly" || bId == "3p-weekly" ||
            bId.contains("weekly") || bId.contains("7d") ||
            w.contains("week") || w.contains("7d") || w.contains("168h") ||
            bName.contains("weekly") || bName.contains("7-day") || bName.contains("7 day") ||
            desc.contains("weekly") || durSec >= 500_000L || (totalBuckets == 2 && index == 1)
        val is5h = !isWeekly && (
            bId == "gemini-5h" || bId == "3p-5h" ||
                bId.contains("5h") || bId.contains("five") ||
                w.contains("5h") || w.contains("five") || w.contains("18000") ||
                bName.contains("5h") || bName.contains("5-hour") || bName.contains("5 hour") ||
                desc.contains("5 hour") || (durSec in 1L..28_800L) || (totalBuckets == 2 && index == 0) || totalBuckets == 1
            )
        if (!isWeekly && !is5h) return null

        val frac = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(b)
            ?: return null
        val rIso = parseResetTime(b)
            ?: b.optJSONObject("remaining")?.let { parseResetTime(it) }
            ?: if (isWeekly) parseWeeklyResetTime(b) else null
        val cd = formatQuotaResetCountdown(rIso)
        return AntigravityQuotaBucket(
            window = if (isWeekly) "weekly" else "5h",
            displayName = if (group == "claude") {
                if (isWeekly) "3P Weekly (7-Day)" else "3P 5-Hour Limit"
            } else {
                if (isWeekly) "Gemini Weekly (7-Day)" else "Gemini 5-Hour Limit"
            },
            remainingFraction = frac.coerceIn(0.0, 1.0),
            resetTime = rIso,
            countdown = cd,
            group = group
        )
    }

    private fun parseSummaryPayloadToFullQuota(root: JSONObject, targetModelId: String?): Pair<AntigravityFullQuota, Int> {
        val syncNow = System.currentTimeMillis()
        val respObj = root.optJSONObject("response")
            ?: root.optJSONObject("userQuota")
            ?: root.optJSONObject("quotaSummary")
            ?: root

        var g5: AntigravityQuotaBucket? = null
        var gWk: AntigravityQuotaBucket? = null
        var c5: AntigravityQuotaBucket? = null
        var cWk: AntigravityQuotaBucket? = null
        var parsedBucketsCount = 0

        fun ingestBucket(b: JSONObject, groupTag: String, idx: Int, total: Int) {
            val parsed = parseSummaryBucketObject(b, groupTag, idx, total) ?: return
            parsedBucketsCount++
            when {
                parsed.group == "gemini" && parsed.window == "5h" ->
                    g5 = g5?.let { if (parsed.remainingFraction < it.remainingFraction) parsed else it } ?: parsed
                parsed.group == "gemini" && parsed.window == "weekly" ->
                    gWk = gWk?.let { if (parsed.remainingFraction < it.remainingFraction) parsed else it } ?: parsed
                parsed.group == "claude" && parsed.window == "5h" ->
                    c5 = c5?.let { if (parsed.remainingFraction < it.remainingFraction) parsed else it } ?: parsed
                parsed.group == "claude" && parsed.window == "weekly" ->
                    cWk = cWk?.let { if (parsed.remainingFraction < it.remainingFraction) parsed else it } ?: parsed
            }
        }

        val groupsArr = respObj.optJSONArray("groups")
        if (groupsArr != null) {
            for (i in 0 until groupsArr.length()) {
                val grp = groupsArr.optJSONObject(i) ?: continue
                val gTag = (
                    grp.optString("groupId", grp.optString("group_id", grp.optString("id", ""))) + " " +
                        grp.optString("displayName", grp.optString("display_name", grp.optString("groupName", "")))
                    ).lowercase(Locale.ROOT)
                val buckets = grp.optJSONArray("buckets") ?: continue
                for (j in 0 until buckets.length()) {
                    val b = buckets.optJSONObject(j) ?: continue
                    ingestBucket(b, gTag, j, buckets.length())
                }
            }
        }

        val rootBuckets = respObj.optJSONArray("buckets")
        if (rootBuckets != null) {
            for (j in 0 until rootBuckets.length()) {
                val b = rootBuckets.optJSONObject(j) ?: continue
                ingestBucket(b, "", j, rootBuckets.length())
            }
        }

        // Supplement with dedicated parsers if any bucket still missing
        fun fromQuotaState(st: com.tom.rv2ide.artificial.quota.AntigravityQuotaState, window: String, title: String, grp: String): AntigravityQuotaBucket? {
            return (st as? com.tom.rv2ide.artificial.quota.AntigravityQuotaState.Fresh)?.let {
                parsedBucketsCount++
                AntigravityQuotaBucket(
                    window = window,
                    displayName = title,
                    remainingFraction = it.fraction.coerceIn(0.0, 1.0),
                    resetTime = it.resetTimeIso,
                    countdown = it.countdown,
                    group = grp
                )
            }
        }
        val gwParsed = com.tom.rv2ide.artificial.quota.GeminiWeeklyQuotaParser().parse(root, syncNow, targetModelId)
        val g5Parsed = com.tom.rv2ide.artificial.quota.GeminiFiveHourQuotaParser().parse(root, syncNow, false, targetModelId)
        val tpWkParsed = com.tom.rv2ide.artificial.quota.ThirdPartyWeeklyQuotaParser().parse(root, syncNow, targetModelId)
        val tp5Parsed = com.tom.rv2ide.artificial.quota.ThirdPartyFiveHourQuotaParser().parse(root, syncNow, false, targetModelId)

        if (gWk == null) gWk = fromQuotaState(gwParsed, "weekly", "Gemini Weekly (7-Day)", "gemini")
        if (g5 == null) g5 = fromQuotaState(g5Parsed, "5h", "Gemini 5-Hour Limit", "gemini")
        if (cWk == null) cWk = fromQuotaState(tpWkParsed, "weekly", "3P Weekly (7-Day)", "claude")
        if (c5 == null) c5 = fromQuotaState(tp5Parsed, "5h", "3P 5-Hour Limit", "claude")

        return AntigravityFullQuota(
            gemini5h = g5,
            geminiWeekly = gWk,
            claude5h = c5,
            claudeWeekly = cWk,
            modelQuotas = emptyMap(),
            activeModelSessionFraction = g5?.remainingFraction ?: c5?.remainingFraction,
            activeModelWeeklyFraction = gWk?.remainingFraction ?: cWk?.remainingFraction,
            rawLoaded = (g5 != null || gWk != null || c5 != null || cWk != null)
        ) to parsedBucketsCount
    }

    suspend fun fetchAntigravityAccountQuota(
        token: String,
        projectIdHint: String? = null,
        accountKey: String? = null,
        targetModelId: String? = null,
        context: Context? = null
    ): AntigravityAccountQuotaResult = withContext(Dispatchers.IO) {
        val probeKey = accountKey?.takeIf { it.isNotBlank() } ?: "active"
        val effectiveToken = token.trim()
        if (effectiveToken.isBlank()) {
            val emptyFull = AntigravityFullQuota(null, null, null, null, emptyMap(), null, null, false)
            val probe = AntigravityQuotaProbeDiagnostic(
                accountKey = probeKey,
                endpoint = "$ENDPOINT_DAILY/v1internal:retrieveUserQuotaSummary",
                httpStatus = 401,
                bucketsParsed = 0,
                geminiFraction = null,
                thirdPartyFraction = null,
                headlineFraction = null,
                resetCountdown = "",
                summaryText = "Sign in to Antigravity",
                errorMessage = "Missing access token"
            )
            lastQuotaProbes[probeKey] = probe
            return@withContext AntigravityAccountQuotaResult(
                isAvailable = false,
                remainingFraction = null,
                usedFraction = null,
                isExhausted = false,
                resetAtMs = null,
                summaryText = probe.summaryText,
                fullQuota = emptyFull,
                probe = probe
            )
        }

        var resolvedToken = resolveValidTokenSync(effectiveToken, context).ifBlank { effectiveToken }
        var discoveredProj = projectIdHint?.trim()?.takeIf { it.isNotBlank() && it != FALLBACK_PROJECT }
            ?: runCatching {
                loadCodeAssist(resolvedToken, context).first.takeIf { it.isNotBlank() && it != FALLBACK_PROJECT }
            }.getOrNull()
            ?: runCatching { getOrResolveProjectIdSync(resolvedToken) }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != FALLBACK_PROJECT }

        var parsedFull: AntigravityFullQuota? = null
        var endpointUsed = "$ENDPOINT_DAILY/v1internal:retrieveUserQuotaSummary"
        var lastHttpStatus: Int? = null
        var lastErrMsg: String? = null
        var parsedBucketsCount = 0

        // 1. Primary: POST https://daily-cloudcode-pa.googleapis.com/v1internal:retrieveUserQuotaSummary
        if (!discoveredProj.isNullOrBlank()) {
            val summaryUrls = listOf(
                "$ENDPOINT_DAILY/v1internal:retrieveUserQuotaSummary",
                "$ENDPOINT_PROD/v1internal:retrieveUserQuotaSummary"
            )
            var refreshedOnce = false
            loop@ for (url in summaryUrls) {
                var attempts = 0
                while (attempts < 2) {
                    attempts++
                    var shouldRetryAuth = false
                    var parsedReady = false
                    try {
                        val bodyJson = JSONObject().put("project", discoveredProj).toString()
                        val reqBuilder = Request.Builder()
                            .url(url)
                            .post(bodyJson.toRequestBody("application/json".toMediaType()))
                        getBaseHeaders(resolvedToken, targetModelId.orEmpty()).forEach { (k, v) -> reqBuilder.header(k, v) }
                        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                            lastHttpStatus = resp.code
                            val bodyStr = resp.body?.string().orEmpty()
                            if ((resp.code == 401 || resp.code == 403) && !refreshedOnce) {
                                refreshedOnce = true
                                val refreshed = forceRefreshTokenSync(resolvedToken, context)
                                if (!refreshed.isNullOrBlank()) {
                                    resolvedToken = refreshed
                                    shouldRetryAuth = true
                                }
                            }
                            if (!shouldRetryAuth) {
                                if (resp.isSuccessful && bodyStr.isNotBlank()) {
                                    val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                                    if (json != null) {
                                        val (full, count) = parseSummaryPayloadToFullQuota(json, targetModelId)
                                        if (full.rawLoaded) {
                                            parsedFull = full
                                            parsedBucketsCount = count
                                            endpointUsed = url
                                            parsedReady = true
                                        } else {
                                            lastErrMsg = "Empty buckets in retrieveUserQuotaSummary response"
                                        }
                                    }
                                } else {
                                    lastErrMsg = "HTTP ${resp.code}"
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        lastErrMsg = t.message ?: "Network error"
                    }
                    if (shouldRetryAuth) continue
                    if (parsedReady) break@loop
                    break
                }
                if (parsedFull?.rawLoaded == true) break
            }
        } else {
            lastErrMsg = "Project ID unavailable"
        }

        // 2. Fallback: fetchAvailableModels whenever project_id is missing or retrieveUserQuotaSummary fails / returns non-200
        if (parsedFull == null || !parsedFull!!.rawLoaded) {
            endpointUsed = "$ENDPOINT_DAILY/v1internal:fetchAvailableModels"
            val modelUrls = listOf(
                "$ENDPOINT_DAILY/v1internal:fetchAvailableModels",
                "$ENDPOINT_PROD/v1internal:fetchAvailableModels"
            )
            val fallbackPayloads = if (!discoveredProj.isNullOrBlank()) {
                listOf(JSONObject().put("project", discoveredProj).toString(), "{}")
            } else {
                listOf("{}")
            }
            for (url in modelUrls) {
                for (payload in fallbackPayloads) {
                    val ok = runCatching {
                        val reqBuilder = Request.Builder()
                            .url(url)
                            .post(payload.toRequestBody("application/json".toMediaType()))
                        getBaseHeaders(resolvedToken, targetModelId.orEmpty()).forEach { (k, v) -> reqBuilder.header(k, v) }
                        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                            lastHttpStatus = resp.code
                            val bodyStr = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful || bodyStr.isBlank()) {
                                lastErrMsg = "HTTP ${resp.code}"
                                return@use false
                            }
                            val root = JSONObject(bodyStr)
                            val inner = root.optJSONObject("response") ?: root
                            val modelQuotas = LinkedHashMap<String, Double>()
                            var gMinFrac: Double? = null
                            var gResetIso: String? = null
                            var cMinFrac: Double? = null
                            var cResetIso: String? = null

                            fun ingestModelQuota(mId: String, mObj: JSONObject?) {
                                if (mObj == null || mId.isBlank()) return
                                val qInfo = mObj.optJSONObject("quotaInfo") ?: mObj
                                val frac = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(qInfo)
                                    ?: return
                                val cleanId = mId.removePrefix("models/").trim()
                                modelQuotas[cleanId] = frac
                                val rIso = parseResetTime(qInfo)
                                val isTp = isThirdPartyAntigravityModel(cleanId)
                                if (isTp) {
                                    if (cMinFrac == null || frac < cMinFrac!!) {
                                        cMinFrac = frac
                                        cResetIso = rIso ?: cResetIso
                                    }
                                } else {
                                    if (gMinFrac == null || frac < gMinFrac!!) {
                                        gMinFrac = frac
                                        gResetIso = rIso ?: gResetIso
                                    }
                                }
                            }

                            val modelsObj = inner.optJSONObject("models") ?: root.optJSONObject("models")
                            if (modelsObj != null) {
                                val keys = modelsObj.keys()
                                while (keys.hasNext()) {
                                    val k = keys.next()
                                    ingestModelQuota(k, modelsObj.optJSONObject(k))
                                }
                            }
                            val modelsArr = inner.optJSONArray("models") ?: root.optJSONArray("models")
                            if (modelsArr != null) {
                                for (i in 0 until modelsArr.length()) {
                                    val mo = modelsArr.optJSONObject(i) ?: continue
                                    val id = mo.optString("name", mo.optString("id", ""))
                                    ingestModelQuota(id, mo)
                                }
                            }

                            if (gMinFrac != null || cMinFrac != null) {
                                val gB = gMinFrac?.let { f ->
                                    AntigravityQuotaBucket("5h", "Gemini Quota", f, gResetIso, formatQuotaResetCountdown(gResetIso), "gemini")
                                }
                                val cB = cMinFrac?.let { f ->
                                    AntigravityQuotaBucket("5h", "3P Quota", f, cResetIso, formatQuotaResetCountdown(cResetIso), "claude")
                                }
                                parsedFull = AntigravityFullQuota(
                                    gemini5h = gB,
                                    geminiWeekly = null,
                                    claude5h = cB,
                                    claudeWeekly = null,
                                    modelQuotas = modelQuotas,
                                    activeModelSessionFraction = gMinFrac ?: cMinFrac,
                                    activeModelWeeklyFraction = null,
                                    rawLoaded = true
                                )
                                parsedBucketsCount = modelQuotas.size
                                endpointUsed = url
                                lastErrMsg = null
                                true
                            } else {
                                false
                            }
                        }
                    }.getOrDefault(false)
                    if (ok) break
                }
                if (parsedFull?.rawLoaded == true) break
            }
        }

        val finalFull = parsedFull
            ?: getCachedAccountQuota(probeKey, resolvedToken, targetModelId, context)?.fullQuota
            ?: AntigravityFullQuota(null, null, null, null, emptyMap(), null, null, false)

        if (parsedFull?.rawLoaded == true) {
            persistQuotaSnapshot(
                keys = listOf(probeKey, resolvedToken.takeLast(12)),
                fullQuota = finalFull,
                endpointUsed = endpointUsed,
                httpStatus = lastHttpStatus,
                bucketsParsed = parsedBucketsCount,
                context = context
            )
        }

        applyLiveOverlay(
            fullQuota = finalFull,
            accountKey = probeKey,
            token = resolvedToken,
            targetModelId = targetModelId,
            endpoint = endpointUsed,
            httpStatus = lastHttpStatus,
            bucketsParsed = parsedBucketsCount,
            context = context,
            errorMessage = if (parsedFull?.rawLoaded == true) null else lastErrMsg
        )
    }

    suspend fun fetchAntigravityFullQuota(
        token: String,
        targetModelId: String? = null,
        context: Context? = null
    ): AntigravityFullQuota = withContext(Dispatchers.IO) {
        val res = fetchAntigravityAccountQuota(
            token = token,
            projectIdHint = null,
            accountKey = null,
            targetModelId = targetModelId,
            context = context
        )
        if ((res.remainingFraction ?: 0.0) > 0.01) {
            val registry = context?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
            registry?.getAccounts("antigravity")?.firstOrNull { it.accessToken == token }?.let { acc ->
                if (acc.isQuotaExhausted) {
                    registry.unmarkQuotaExhausted(acc.id)
                }
            }
        }
        res.fullQuota
    }

    suspend fun fetchAntigravityDualQuota(
        token: String,
        targetModelId: String? = null,
        context: Context? = null
    ): AntigravityDualQuota = withContext(Dispatchers.IO) {
        val full = fetchAntigravityFullQuota(token, targetModelId, context)
        AntigravityDualQuota(
            sessionFraction = full.activeModelSessionFraction,
            weeklyFraction = full.activeModelWeeklyFraction,
            modelQuotas = full.modelQuotas,
            fullQuota = full
        )
    }

    suspend fun fetchAvailableModelsQuota(
        token: String,
        targetModelId: String? = null,
        context: Context? = null
    ): Pair<Double?, Map<String, Double>> {
        val dual = fetchAntigravityDualQuota(token, targetModelId, context)
        return Pair(dual.sessionFraction, dual.modelQuotas)
    }

    /**
     * Resolves an Antigravity model ID to an executable CloudCode endpoint model.
     * Google CloudCode internal prediction service expects the concrete model ID registered
     * in retrieveUserQuota (e.g. `gemini-3.8-flash-tiered`, `gemini-2.5-flash`, `claude-sonnet-4-6`).
     * Sub-tier aliases like `-high`, `-medium`, `-low` or meta-names are resolved to the
     * canonical endpoint model ID.
     */
    fun resolveAntigravityModel(
        modelId: String,
        reasoningEffort: com.tom.rv2ide.artificial.models.ReasoningEffort? = null
    ): String {
        val clean = modelId.trim()
        val lower = clean.lowercase()
        return when {
            lower.contains("claude-opus") || lower.contains("opus") -> "claude-opus-4-6-thinking"
            lower.contains("claude") || lower.contains("sonnet") -> "claude-sonnet-4-6"
            lower.contains("gpt-oss") -> "gpt-oss-120b-medium"
            lower.contains("flash-high") -> "gemini-3.8-flash-high"
            lower.contains("flash-medium") -> "gemini-3.8-flash-medium"
            lower.contains("flash-low") -> "gemini-3.8-flash-low"
            lower.contains("tiered") || lower.contains("3.8-flash") -> "gemini-3.8-flash-tiered"
            lower.contains("3-flash") -> "gemini-3-flash"
            lower.contains("2.5-pro") || lower.contains("3.8-pro") -> "gemini-2.5-pro"
            lower.contains("2.5-flash-lite") -> "gemini-2.5-flash-lite"
            lower.contains("2.5-flash-thinking") -> "gemini-2.5-flash-thinking"
            lower.contains("2.5-flash") -> "gemini-2.5-flash"
            lower.contains("flash") -> "gemini-3.8-flash-high"
            lower.contains("hydrogen") || lower.contains("4-argon") || lower.contains("argon") -> "gemini-4-hydrogen-sonar"
            lower.startsWith("gemini-4") -> clean
            else -> "gemini-2.5-flash"
        }
    }

    /**
     * Checks if a model ID belongs to the genuine Google Antigravity model lineup,
     * filtering out internal embeddings, test suites, or auxiliary checkpoints.
     */
    fun isGenuineAntigravityModel(id: String): Boolean {
        val clean = id.lowercase().trim()
        if (clean.contains("embed") || clean.contains("test") || clean.contains("gecko")) {
            return false
        }
        return true
    }

    private val OFFICIAL_ANTIGRAVITY_ORDER = listOf(
        "gemini-4-argon" to "Gemini 4 Argon (Next Gen)",
        "gemini-4-argon-thinking" to "Gemini 4 Argon (Thinking)",
        "gemini-3.8-flash-high" to "Gemini 3.8 Flash (High Reasoning)",
        "gemini-3.8-flash-medium" to "Gemini 3.8 Flash (Medium Reasoning)",
        "gemini-3.8-flash-low" to "Gemini 3.8 Flash (Low Latency)",
        "gemini-3.8-pro" to "Gemini 3.8 Pro (Advanced)",
        "claude-sonnet-4-6" to "Claude Sonnet 4.6 (Thinking)",
        "claude-opus-4-6-thinking" to "Claude Opus 4.6 (Deep Thinking)",
        "gpt-oss-120b-medium" to "GPT-OSS 120B (Medium)",
        "gemini-2.5-pro" to "Gemini 2.5 Pro (Thinking)",
        "gemini-2.5-flash" to "Gemini 2.5 Flash (Ultra Fast)"
    )

    data class AntigravityModelsFetchResult(
        val models: List<com.tom.rv2ide.artificial.providers.DiscoveredModel>,
        val isLive: Boolean,
        val errorReason: String? = null,
        val httpStatusCode: Int = 0
    )

    suspend fun fetchAvailableModels(
        token: String,
        context: Context? = null
    ): List<com.tom.rv2ide.artificial.providers.DiscoveredModel> =
        fetchAvailableModelsResult(token, context).models

    suspend fun fetchAvailableModelsResult(
        token: String,
        context: Context? = null
    ): AntigravityModelsFetchResult = withContext(Dispatchers.IO) {
        var currentToken = resolveValidTokenSync(token, context)
        if (currentToken.isBlank()) {
            return@withContext AntigravityModelsFetchResult(
                models = emptyList(),
                isLive = false,
                errorReason = "No valid Antigravity OAuth token",
                httpStatusCode = 401
            )
        }
        var proj = loadCodeAssist(currentToken, context).first
        val endpoints = listOf(ENDPOINT_DAILY, ENDPOINT_PROD, ENDPOINT_SANDBOX)
        var lastErr = "No models returned"
        var lastCode = 0
        var refreshedAuthOnce = false

        var attemptPass = 0
        while (attemptPass < 2) {
            attemptPass++
            var sawAuthFailure = false
            val payloads = if (proj.isNotBlank()) listOf("""{"project":"$proj"}""", "{}") else listOf("{}")

            for (endpoint in endpoints) {
                for (bodyContent in payloads) {
                    try {
                        logD(TAG, "[API] fetchAvailableModels on $endpoint (body: $bodyContent)")
                        val body = bodyContent.toRequestBody("application/json".toMediaType())

                        val builder = Request.Builder()
                            .url("$endpoint/v1internal:fetchAvailableModels")
                            .post(body)

                        getBaseHeaders(currentToken).forEach { (k, v) -> builder.header(k, v) }

                        httpClient.newCall(builder.build()).execute().use { response ->
                            lastCode = response.code
                            val text = response.body?.string().orEmpty()

                            if (response.code == 401 || response.code == 403) {
                                lastErr = "HTTP ${response.code}"
                                sawAuthFailure = true
                                logW(TAG, "[API] fetchAvailableModels auth rejected (${response.code}) on $endpoint")
                            } else if (response.isSuccessful && text.isNotBlank()) {
                                val root = JSONObject(text)
                                val inner = root.optJSONObject("response") ?: root
                                val modelsObj = inner.optJSONObject("models") ?: root.optJSONObject("models")
                                val modelsArr = inner.optJSONArray("models") ?: root.optJSONArray("models")
                                val result = mutableListOf<com.tom.rv2ide.artificial.providers.DiscoveredModel>()
                                val nowMs = System.currentTimeMillis()

                                fun appendAntigravityModel(rawId: String, mObj: JSONObject?) {
                                    val mId = rawId.removePrefix("models/").trim()
                                    if (mId.isEmpty()) return
                                    if (mObj?.optBoolean("disabled", false) == true) return
                                    if (!isGenuineAntigravityModel(mId)) return

                                    val displayName = mObj?.optString("displayName")?.takeIf { it.isNotBlank() }
                                        ?: mObj?.optString("display_name")?.takeIf { it.isNotBlank() }
                                        ?: mId
                                    val caps = try {
                                        val ctx = context ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                                        com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(ctx).inferCapabilities("antigravity", mId)
                                    } catch (_: Throwable) { null }

                                    val rawContext = when {
                                        mObj?.has("maxTokens") == true -> mObj.optInt("maxTokens", 0)
                                        mObj?.has("max_tokens") == true -> mObj.optInt("max_tokens", 0)
                                        mObj?.has("inputTokenLimit") == true -> mObj.optInt("inputTokenLimit", 0)
                                        else -> 0
                                    }.takeIf { it > 0 } ?: when {
                                        mId.contains("argon", ignoreCase = true) || mId.contains("hydrogen", ignoreCase = true) -> 2097152
                                        mId.contains("gemini", ignoreCase = true) -> 1048576
                                        mId.contains("claude", ignoreCase = true) -> 200000
                                        mId.contains("gpt-oss", ignoreCase = true) -> 131072
                                        else -> 128000
                                    }

                                    val rawMaxOutput = when {
                                        mObj?.has("maxOutputTokens") == true -> mObj.optInt("maxOutputTokens", 0)
                                        mObj?.has("max_output_tokens") == true -> mObj.optInt("max_output_tokens", 0)
                                        mObj?.has("outputTokenLimit") == true -> mObj.optInt("outputTokenLimit", 0)
                                        else -> 0
                                    }.takeIf { it > 0 } ?: when {
                                        mId.contains("argon", ignoreCase = true) || mId.contains("hydrogen", ignoreCase = true) -> 65536
                                        mId.contains("gemini", ignoreCase = true) -> 65536
                                        mId.contains("claude", ignoreCase = true) -> 64000
                                        mId.contains("gpt-oss", ignoreCase = true) -> 16384
                                        else -> 8192
                                    }

                                    val isThinkingSupported = mObj?.optBoolean("supportsThinking", false) == true ||
                                            mObj?.optBoolean("supports_thinking", false) == true ||
                                            mId.contains("thinking", ignoreCase = true) ||
                                            mId.contains("claude", ignoreCase = true) ||
                                            mId.contains("argon", ignoreCase = true) ||
                                            mId.contains("hydrogen", ignoreCase = true) ||
                                            mId.contains("gemini-2.5", ignoreCase = true) ||
                                            mId.contains("gemini-3", ignoreCase = true) ||
                                            mId.contains("gemini-4", ignoreCase = true)

                                    val baseCaps = caps ?: com.tom.rv2ide.artificial.providers.ModelCapabilities()
                                    val realCaps = baseCaps.copy(
                                        contextLength = rawContext,
                                        maxOutputTokens = rawMaxOutput,
                                        supportsStreaming = com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED,
                                        supportsToolCalling = com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED,
                                        supportsThinking = if (isThinkingSupported) com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED else baseCaps.supportsThinking
                                    )

                                    try {
                                        val ctx = context ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                                        com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(ctx).registerModel(
                                            providerId = "antigravity",
                                            modelId = mId,
                                            displayName = displayName,
                                            supportsVision = mObj?.optBoolean("supportsImages", true) ?: true,
                                            supportsReasoning = isThinkingSupported,
                                            supportsTools = true,
                                            contextLength = rawContext,
                                            maxOutputTokens = rawMaxOutput
                                        )
                                    } catch (_: Throwable) {}

                                    result.add(
                                        com.tom.rv2ide.artificial.providers.DiscoveredModel(
                                            providerId = "antigravity",
                                            id = mId,
                                            displayName = displayName,
                                            capabilities = realCaps,
                                            discoveredAtMs = nowMs
                                        )
                                    )
                                }

                                if (modelsObj != null) {
                                    val keys = modelsObj.keys()
                                    while (keys.hasNext()) {
                                        val mId = keys.next()
                                        appendAntigravityModel(mId, modelsObj.optJSONObject(mId))
                                    }
                                } else if (modelsArr != null) {
                                    for (i in 0 until modelsArr.length()) {
                                        val mObj = modelsArr.optJSONObject(i)
                                        val mId = if (mObj != null) {
                                            mObj.optString("id").ifBlank { mObj.optString("model").ifBlank { mObj.optString("name") } }
                                        } else {
                                            modelsArr.optString(i)
                                        }
                                        if (mId.isNotBlank()) appendAntigravityModel(mId, mObj)
                                    }
                                }

                                // Sort models cleanly so official lineup appears first without altering live model IDs
                                result.sortBy { model ->
                                    val idx = OFFICIAL_ANTIGRAVITY_ORDER.indexOfFirst { it.first.equals(model.id, ignoreCase = true) }
                                    if (idx >= 0) idx else 999
                                }

                                if (result.isNotEmpty()) {
                                    logD(TAG, "[API] fetchAvailableModels live success from $endpoint: ${result.size} models")
                                    return@withContext AntigravityModelsFetchResult(
                                        models = result,
                                        isLive = true,
                                        httpStatusCode = response.code
                                    )
                                } else {
                                    lastErr = "Empty models payload from $endpoint"
                                }
                            } else {
                                lastErr = "HTTP ${response.code}"
                            }
                        }
                    } catch (e: Exception) {
                        lastErr = e.message ?: e.javaClass.simpleName
                        logE(TAG, "[API] fetchAvailableModels error on $endpoint: ${e.message}")
                    }
                }
            }

            if (sawAuthFailure && !refreshedAuthOnce) {
                refreshedAuthOnce = true
                val newTok = forceRefreshTokenSync(currentToken, context)
                if (!newTok.isNullOrBlank() && newTok != currentToken) {
                    currentToken = newTok
                    proj = loadCodeAssist(currentToken, context).first
                    continue
                }
            }
            break
        }

        // Honest fallback: return fallback list explicitly marked isLive=false!
        val nowMs = System.currentTimeMillis()
        val fallbackList = OFFICIAL_ANTIGRAVITY_ORDER.map { (id, name) ->
            val inferred = try {
                val ctx = context ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(ctx).inferCapabilities("antigravity", id)
            } catch (_: Throwable) { null }

            val fallbackContext = when {
                id.contains("gemini", ignoreCase = true) -> 1048576
                id.contains("claude", ignoreCase = true) -> 200000
                id.contains("gpt-oss", ignoreCase = true) -> 131072
                else -> 128000
            }
            val fallbackMaxOutput = when {
                id.contains("gemini", ignoreCase = true) -> 65536
                id.contains("claude", ignoreCase = true) -> 64000
                id.contains("gpt-oss", ignoreCase = true) -> 16384
                else -> 8192
            }

            val fallbackCaps = (inferred ?: com.tom.rv2ide.artificial.providers.ModelCapabilities()).copy(
                contextLength = fallbackContext,
                maxOutputTokens = fallbackMaxOutput,
                supportsStreaming = com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED,
                supportsToolCalling = com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED,
                supportsThinking = com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED
            )

            com.tom.rv2ide.artificial.providers.DiscoveredModel(
                providerId = "antigravity",
                id = id,
                displayName = name,
                capabilities = fallbackCaps,
                discoveredAtMs = nowMs
            )
        }
        AntigravityModelsFetchResult(
            models = fallbackList,
            isLive = false,
            errorReason = lastErr,
            httpStatusCode = lastCode
        )
    }
}
