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

    fun getProbeDiagnostic(accountKey: String): AntigravityQuotaProbeDiagnostic? =
        lastQuotaProbes[accountKey]

    fun getRecentQuotaProbes(): List<AntigravityQuotaProbeDiagnostic> =
        lastQuotaProbes.values.sortedByDescending { it.timestampMs }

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
                endpoint = "request-driven",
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

        // Request-driven status only: zero remote retrieveUserQuotaSummary / fetchAvailableModels quota polling.
        val registry = context?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
        val acc = registry?.getAccounts("antigravity")?.let { list ->
            list.firstOrNull { !accountKey.isNullOrBlank() && it.id == accountKey }
                ?: list.firstOrNull { it.accessToken == effectiveToken }
                ?: list.firstOrNull { it.isActive }
        }
        val nowMs = System.currentTimeMillis()
        val isRateLimited = acc != null && acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > nowMs
        val remainingSec = if (isRateLimited) ((acc!!.cooldownUntilMs - nowMs) / 1000L).coerceAtLeast(1L) else 0L
        val cooldownLabel = when {
            remainingSec >= 3600L -> "${remainingSec / 3600L}h ${(remainingSec % 3600L) / 60L}m"
            remainingSec >= 60L -> "${remainingSec / 60L}m"
            else -> "${remainingSec}s"
        }
        val summaryText = if (isRateLimited) {
            "Rate limited · Cooldown $cooldownLabel"
        } else {
            "Ready · Switches only on HTTP 429"
        }
        val frac = if (isRateLimited) 0.0 else 1.0
        val cdText = if (isRateLimited) "Cooldown $cooldownLabel" else "Ready"

        val finalG5h = AntigravityQuotaBucket("5h", "Gemini 5-Hour Limit", frac, null, cdText, "gemini")
        val finalGWeekly = AntigravityQuotaBucket("weekly", "Gemini Weekly (7-Day)", frac, null, cdText, "gemini")
        val finalC5h = AntigravityQuotaBucket("5h", "Claude 5-Hour Limit", frac, null, cdText, "claude")
        val finalCWeekly = AntigravityQuotaBucket("weekly", "Claude Weekly (7-Day)", frac, null, cdText, "claude")

        val fullQuota = AntigravityFullQuota(
            gemini5h = finalG5h,
            geminiWeekly = finalGWeekly,
            claude5h = finalC5h,
            claudeWeekly = finalCWeekly,
            modelQuotas = emptyMap(),
            activeModelSessionFraction = frac,
            activeModelWeeklyFraction = frac,
            rawLoaded = true
        )

        val probe = AntigravityQuotaProbeDiagnostic(
            accountKey = probeKey,
            endpoint = "request-driven",
            httpStatus = if (isRateLimited) 429 else 200,
            bucketsParsed = 0,
            geminiFraction = frac,
            thirdPartyFraction = frac,
            headlineFraction = frac,
            resetCountdown = cdText,
            summaryText = summaryText,
            errorMessage = null
        )
        lastQuotaProbes[probeKey] = probe

        AntigravityAccountQuotaResult(
            isAvailable = !isRateLimited,
            remainingFraction = frac,
            usedFraction = if (isRateLimited) 1f else 0f,
            isExhausted = false,
            resetAtMs = if (isRateLimited) acc?.cooldownUntilMs else null,
            summaryText = summaryText,
            fullQuota = fullQuota,
            probe = probe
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
