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

    const val DEFAULT_CLIENT_VERSION = "2.6.0"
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
        return "antigravity/$version windows/amd64"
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

    fun getOrResolveProjectIdSync(token: String): String {
        if (token.isBlank()) return activeProjectId ?: FALLBACK_PROJECT
        projectCache[token]?.takeIf { it != "rising-fact-p41fc" }?.let { return it }
        activeProjectId?.takeIf { it != "rising-fact-p41fc" }?.let { return it }

        val registry = OAuthAccountRegistry.getInstance()
        val acc = registry?.getAllAccounts()?.firstOrNull { it.accessToken == token }
            ?: registry?.getActiveAccount("antigravity")
        if (acc != null && !acc.projectId.isNullOrBlank() && acc.projectId != "rising-fact-p41fc") {
            projectCache[token] = acc.projectId!!
            activeProjectId = acc.projectId
            return acc.projectId!!
        }
        return FALLBACK_PROJECT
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

    suspend fun fetchAntigravityFullQuota(
        token: String,
        targetModelId: String? = null,
        context: Context? = null
    ): AntigravityFullQuota = withContext(Dispatchers.IO) {
        val effectiveToken = resolveValidTokenSync(token, context)
        if (effectiveToken.isBlank()) {
            return@withContext AntigravityFullQuota(null, null, null, null, emptyMap(), null, null, false)
        }

        val (proj, _) = loadCodeAssist(effectiveToken, context)
        val endpoints = listOf(ENDPOINT_PROD, ENDPOINT_DAILY, ENDPOINT_SANDBOX)

        var g5h: AntigravityQuotaBucket? = null
        var gWeekly: AntigravityQuotaBucket? = null
        var c5h: AntigravityQuotaBucket? = null
        var cWeekly: AntigravityQuotaBucket? = null
        val perModelQuotas = mutableMapOf<String, Double>()
        var foundAny = false

        val payloads = if (proj.isNotBlank()) listOf("""{"project":"$proj"}""", "{}") else listOf("{}")

        // 1. Fetch available models first: verified Google Cloud Code PA endpoint returning models and quotaInfo
        for (endpoint in endpoints) {
            for (bodyContent in payloads) {
                try {
                    logD(TAG, "[API] Calling fetchAvailableModels on $endpoint (body: $bodyContent)")
                    val body = bodyContent.toRequestBody("application/json".toMediaType())

                    val builder = Request.Builder()
                        .url("$endpoint/v1internal:fetchAvailableModels")
                        .post(body)

                    getBaseHeaders(effectiveToken).forEach { (k, v) -> builder.header(k, v) }

                    val response = httpClient.newCall(builder.build()).execute()
                    val text = response.body?.string().orEmpty()
                    logD(TAG, "[API] fetchAvailableModels response code: ${response.code}")

                    if (response.isSuccessful && text.isNotBlank()) {
                        val root = JSONObject(text)
                        val parseModelEntry = { mId: String, mObj: JSONObject ->
                            val qInfo = mObj.optJSONObject("quotaInfo") ?: mObj.optJSONObject("quota") ?: mObj
                            val rTime = parseResetTime(qInfo) ?: parseResetTime(mObj)
                            val remFrac = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(qInfo)
                                ?: com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(mObj)
                            if (remFrac != null) {
                                perModelQuotas[mId] = remFrac
                                val cd = formatQuotaResetCountdown(rTime)

                                val isClaudeModel = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.isThirdPartyModelId(mId, mObj)
                                if (isClaudeModel) {
                                    if (c5h == null) c5h = AntigravityQuotaBucket("5h", "Claude 5-Hour Limit", remFrac, rTime, cd, "claude")
                                } else {
                                    if (g5h == null) g5h = AntigravityQuotaBucket("5h", "Gemini 5-Hour Limit", remFrac, rTime, cd, "gemini")
                                }
                            }

                            val isClaudeModel = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.isThirdPartyModelId(mId, mObj)
                            val weeklyObj = qInfo.optJSONObject("weeklyQuota") ?: qInfo.optJSONObject("weekly_quota")
                                ?: mObj.optJSONObject("weeklyQuota") ?: mObj.optJSONObject("weekly_quota")
                                ?: qInfo.optJSONObject("weekly") ?: mObj.optJSONObject("weekly")
                            val weeklyResetTime = if (weeklyObj != null) {
                                parseResetTime(weeklyObj, listOf("resetTime", "reset_time", "resetsAt", "reset_at", "weeklyResetTime", "weekly_reset_time"))
                            } else {
                                parseWeeklyResetTime(qInfo)
                            }
                            val weeklyFrac = (weeklyObj?.let {
                                com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(it)
                            }) ?: when {
                                qInfo.has("weeklyRemainingFraction") && !qInfo.isNull("weeklyRemainingFraction") ->
                                    qInfo.optDouble("weeklyRemainingFraction", Double.NaN).takeIf { !it.isNaN() }
                                qInfo.has("weekly_remaining_fraction") && !qInfo.isNull("weekly_remaining_fraction") ->
                                    qInfo.optDouble("weekly_remaining_fraction", Double.NaN).takeIf { !it.isNaN() }
                                qInfo.has("weeklyQuotaRemainingFraction") && !qInfo.isNull("weeklyQuotaRemainingFraction") ->
                                    qInfo.optDouble("weeklyQuotaRemainingFraction", Double.NaN).takeIf { !it.isNaN() }
                                qInfo.has("weeklyRemainingPercent") && !qInfo.isNull("weeklyRemainingPercent") ->
                                    qInfo.optDouble("weeklyRemainingPercent", Double.NaN).takeIf { !it.isNaN() }?.div(100.0)
                                else -> null
                            }
                            if (weeklyFrac != null) {
                                val validW = weeklyFrac.coerceIn(0.0, 1.0)
                                val weeklyCd = formatQuotaResetCountdown(weeklyResetTime)
                                if (isClaudeModel && cWeekly == null) {
                                    cWeekly = AntigravityQuotaBucket("weekly", "Claude Weekly (7-Day)", validW, weeklyResetTime, weeklyCd, "claude")
                                } else if (!isClaudeModel && gWeekly == null) {
                                    gWeekly = AntigravityQuotaBucket("weekly", "Gemini Weekly (7-Day)", validW, weeklyResetTime, weeklyCd, "gemini")
                                }
                            }
                        }

                        val modelsObj = root.optJSONObject("models")
                        if (modelsObj != null) {
                            val keys = modelsObj.keys()
                            while (keys.hasNext()) {
                                val mId = keys.next()
                                val mObj = modelsObj.optJSONObject(mId) ?: continue
                                parseModelEntry(mId, mObj)
                            }
                        } else {
                            val modelsArr = root.optJSONArray("models")
                            if (modelsArr != null) {
                                for (idx in 0 until modelsArr.length()) {
                                    val mObj = modelsArr.optJSONObject(idx) ?: continue
                                    val mId = mObj.optString("name", mObj.optString("model", mObj.optString("id", "")))
                                    if (mId.isNotBlank()) {
                                        parseModelEntry(mId, mObj)
                                    }
                                }
                            }
                        }

                        // Check root-level account quotas if present
                        val rootQuota = root.optJSONObject("accountQuota") ?: root.optJSONObject("quotaInfo")
                        if (rootQuota != null) {
                            val rootWeekly = rootQuota.optJSONObject("weeklyQuota") ?: rootQuota.optJSONObject("weekly_quota")
                            val rootFrac = rootWeekly?.let {
                                when {
                                    it.has("remainingFraction") -> it.optDouble("remainingFraction", 1.0)
                                    it.has("remaining_fraction") -> it.optDouble("remaining_fraction", 1.0)
                                    else -> 1.0
                                }
                            } ?: when {
                                rootQuota.has("weeklyRemainingFraction") -> rootQuota.optDouble("weeklyRemainingFraction", 1.0)
                                rootQuota.has("weekly_remaining_fraction") -> rootQuota.optDouble("weekly_remaining_fraction", 1.0)
                                else -> null
                            }
                            if (rootFrac != null) {
                                val rootReset = if (rootWeekly != null) {
                                    parseResetTime(rootWeekly, listOf("resetTime", "reset_time", "resetsAt", "reset_at", "weeklyResetTime", "weekly_reset_time"))
                                } else {
                                    parseWeeklyResetTime(rootQuota)
                                }
                                val rootCd = formatQuotaResetCountdown(rootReset)
                                if (gWeekly == null) gWeekly = AntigravityQuotaBucket("weekly", "Gemini Weekly (7-Day)", rootFrac, rootReset, rootCd, "gemini")
                                if (cWeekly == null) cWeekly = AntigravityQuotaBucket("weekly", "Claude Weekly (7-Day)", rootFrac, rootReset, rootCd, "claude")
                            }
                        }

                        foundAny = true
                        break
                    }
                } catch (e: Exception) {
                    logE(TAG, "[API] fetchAvailableModels quota parse error: ${e.message}")
                }
                if (foundAny) break
            }
            if (foundAny && gWeekly != null && cWeekly != null && g5h != null && c5h != null) break
        }

        // 2. Fetch or enrich quota buckets from retrieveUserQuotaSummary / retrieveUserQuota on real endpoints
        if (gWeekly == null || cWeekly == null || g5h == null || c5h == null) {
            val quotaEndpoints = listOf(
                Pair(ENDPOINT_PROD, "v1internal:retrieveUserQuota"),
                Pair(ENDPOINT_DAILY, "v1internal:retrieveUserQuota"),
                Pair(ENDPOINT_PROD, "v1internal:retrieveUserQuotaSummary"),
                Pair(ENDPOINT_DAILY, "v1internal:retrieveUserQuotaSummary"),
                Pair(ENDPOINT_SANDBOX, "v1internal:retrieveUserQuota")
            )
            val summaryPayloads = buildList {
                if (proj.isNotBlank()) {
                    add("""{"project":"$proj","metadata":{"ideType":"ANTIGRAVITY","ideName":"antigravity","extensionName":"antigravity","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
                    add("""{"project":"$proj","metadata":{"ideType":"IDE_UNSPECIFIED","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
                    add("""{"project":"$proj"}""")
                }
                add("""{"metadata":{"ideType":"ANTIGRAVITY","ideName":"antigravity","extensionName":"antigravity","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
                add("""{"metadata":{"ideType":"IDE_UNSPECIFIED","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
                add("{}")
            }

            for ((endpoint, method) in quotaEndpoints) {
                for (bodyContent in summaryPayloads) {
                    try {
                        logD(TAG, "[API] Calling $method on $endpoint (body: $bodyContent)")
                        val body = bodyContent.toRequestBody("application/json".toMediaType())

                        val builder = Request.Builder()
                            .url("$endpoint/$method")
                            .post(body)

                        getBaseHeaders(effectiveToken).forEach { (k, v) -> builder.header(k, v) }

                        val response = httpClient.newCall(builder.build()).execute()
                        val text = response.body?.string().orEmpty()
                        logD(TAG, "[API] $method code: ${response.code}")

                        if (response.isSuccessful && text.isNotBlank()) {
                            val root = JSONObject(text)
                            val respObj = root.optJSONObject("response") ?: root.optJSONObject("userQuota") ?: root.optJSONObject("quotaSummary") ?: root

                            fun parseBucketDetails(b: JSONObject): Triple<Double?, String?, String> {
                                val remainingObj = b.optJSONObject("remaining")
                                val rTime = parseResetTime(b) ?: remainingObj?.let { parseResetTime(it) }
                                val remFrac = com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.extractRemainingFraction(b)
                                val cd = formatQuotaResetCountdown(rTime)
                                return Triple(remFrac, rTime, cd)
                            }

                            fun isWeeklyBucket(b: JSONObject, w: String, bName: String, bId: String, bDesc: String, diffHours: Long?, durationSec: Long?): Boolean {
                                return (durationSec != null && durationSec >= 172800L) ||
                                        (diffHours != null && diffHours > 24) ||
                                        w.contains("week") || w.contains("7d") || w == "604800s" || w == "604800" ||
                                        bName.contains("week") || bName.contains("7d") || bName.contains("7-day") || bName.contains("weekly") ||
                                        bId.contains("week") || bId.contains("7d") || bId.contains("weekly") ||
                                        bDesc.contains("week") || bDesc.contains("7-day") || bDesc.contains("weekly")
                            }

                            fun is5hBucket(b: JSONObject, w: String, bName: String, bId: String, bDesc: String, diffHours: Long?, durationSec: Long?): Boolean {
                                return (durationSec != null && durationSec in 3600L..86400L) ||
                                        (diffHours != null && diffHours in 0..24) ||
                                        w.contains("5h") || w.contains("hour") || w == "18000s" || w == "18000" ||
                                        bName.contains("5h") || bName.contains("5-hour") || bName.contains("5 hour") || bName.contains("session") ||
                                        bId.contains("5h") || bId.contains("hour") || bId.contains("session") ||
                                        bDesc.contains("5h") || bDesc.contains("5-hour") || bDesc.contains("5 hour") || bDesc.contains("session")
                            }

                            val groupsArr = respObj.optJSONArray("groups")
                            if (groupsArr != null && groupsArr.length() > 0) {
                                for (i in 0 until groupsArr.length()) {
                                    val grp = groupsArr.optJSONObject(i) ?: continue
                                    val dName = grp.optString("displayName", grp.optString("display_name", grp.optString("groupName", grp.optString("group_name", ""))))
                                    val gId = grp.optString("groupId", grp.optString("group_id", grp.optString("id", "")))
                                    val isClaude = dName.contains("claude", ignoreCase = true) || dName.contains("gpt", ignoreCase = true) ||
                                                   dName.contains("anthropic", ignoreCase = true) || dName.contains("3p", ignoreCase = true) ||
                                                   dName.contains("third_party", ignoreCase = true) ||
                                                   gId.contains("claude", ignoreCase = true) || gId.contains("gpt", ignoreCase = true) ||
                                                   gId.contains("anthropic", ignoreCase = true) || gId.contains("3p", ignoreCase = true) ||
                                                   gId.contains("third_party", ignoreCase = true)

                                    val buckets = grp.optJSONArray("buckets")
                                    if (buckets != null) {
                                        for (j in 0 until buckets.length()) {
                                            val b = buckets.optJSONObject(j) ?: continue
                                            val w = b.optString("window", b.optString("windowDuration", b.optString("window_duration", b.optString("duration", "")))).lowercase()
                                            val bName = b.optString("displayName", b.optString("display_name", "")).lowercase()
                                            val bId = b.optString("bucketId", b.optString("bucket_id", "")).lowercase()
                                            val bDesc = b.optString("description", "").lowercase()

                                            val durationSec = try {
                                                if (w.endsWith("s")) w.removeSuffix("s").toDoubleOrNull()?.toLong()
                                                else w.toLongOrNull()
                                            } catch (_: Exception) { null } ?: b.optLong("durationSeconds", b.optLong("duration_seconds", b.optLong("windowSeconds", b.optLong("window_seconds", 0L))))

                                            val (remFrac, rTime, cd) = parseBucketDetails(b)
                                            val targetResetMs = rTime?.let {
                                                try {
                                                    val cleanIso = if (it.length > 19) it.substring(0, 19) else it
                                                    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                                                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                                                    }
                                                    sdf.parse(cleanIso)?.time
                                                } catch (_: Exception) { null }
                                            }
                                            val diffHours = targetResetMs?.let { (it - System.currentTimeMillis()) / (1000 * 3600) }

                                            val weeklyMatch = isWeeklyBucket(b, w, bName, bId, bDesc, diffHours, durationSec)
                                            val sessionMatch = !weeklyMatch && is5hBucket(b, w, bName, bId, bDesc, diffHours, durationSec)

                                            // Fallback if 2 buckets exist in group: first is 5h, second is weekly
                                            val finalWeekly = weeklyMatch || (!sessionMatch && buckets.length() == 2 && j == 1)
                                            val final5h = sessionMatch || (!weeklyMatch && buckets.length() == 2 && j == 0)

                                            if (remFrac != null && finalWeekly) {
                                                val bucket = AntigravityQuotaBucket("weekly", if (isClaude) "Claude Weekly (7-Day)" else "Gemini Weekly (7-Day)", remFrac, rTime, cd, if (isClaude) "claude" else "gemini")
                                                if (isClaude) { if (cWeekly == null) cWeekly = bucket } else { if (gWeekly == null) gWeekly = bucket }
                                            } else if (remFrac != null && final5h) {
                                                val bucket = AntigravityQuotaBucket("5h", if (isClaude) "Claude 5-Hour Limit" else "Gemini 5-Hour Limit", remFrac, rTime, cd, if (isClaude) "claude" else "gemini")
                                                if (isClaude) { if (c5h == null) c5h = bucket } else { if (g5h == null) g5h = bucket }
                                            }
                                        }
                                    }
                                }
                            }

                            val rootBuckets = respObj.optJSONArray("buckets")
                            if (rootBuckets != null && rootBuckets.length() > 0) {
                                for (i in 0 until rootBuckets.length()) {
                                    val b = rootBuckets.optJSONObject(i) ?: continue
                                    val bName = b.optString("displayName", b.optString("display_name", "")).lowercase()
                                    val bId = b.optString("bucketId", b.optString("bucket_id", "")).lowercase()
                                    val bDesc = b.optString("description", "").lowercase()
                                    val w = b.optString("window", b.optString("windowDuration", b.optString("window_duration", b.optString("duration", "")))).lowercase()

                                    val isClaude = bName.contains("claude") || bName.contains("gpt") || bName.contains("anthropic") ||
                                                   bName.contains("3p") || bName.contains("third_party") ||
                                                   bId.contains("claude") || bId.contains("gpt") || bId.contains("anthropic") ||
                                                   bId.contains("3p") || bId.contains("third_party") ||
                                                   bDesc.contains("claude") || bDesc.contains("anthropic") || bDesc.contains("3p")

                                    val durationSec = try {
                                        if (w.endsWith("s")) w.removeSuffix("s").toDoubleOrNull()?.toLong()
                                        else w.toLongOrNull()
                                    } catch (_: Exception) { null } ?: b.optLong("durationSeconds", b.optLong("duration_seconds", b.optLong("windowSeconds", b.optLong("window_seconds", 0L))))

                                    val (remFrac, rTime, cd) = parseBucketDetails(b)
                                    val targetResetMs = rTime?.let {
                                        try {
                                            val cleanIso = if (it.length > 19) it.substring(0, 19) else it
                                            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                                                timeZone = java.util.TimeZone.getTimeZone("UTC")
                                            }
                                            sdf.parse(cleanIso)?.time
                                        } catch (_: Exception) { null }
                                    }
                                    val diffHours = targetResetMs?.let { (it - System.currentTimeMillis()) / (1000 * 3600) }

                                    val weeklyMatch = isWeeklyBucket(b, w, bName, bId, bDesc, diffHours, durationSec)
                                    val sessionMatch = !weeklyMatch && is5hBucket(b, w, bName, bId, bDesc, diffHours, durationSec)
                                    val finalWeekly = weeklyMatch || (!sessionMatch && rootBuckets.length() == 2 && i == 1)
                                    val final5h = sessionMatch || (!weeklyMatch && rootBuckets.length() == 2 && i == 0)

                                    if (remFrac != null && finalWeekly) {
                                        val bucket = AntigravityQuotaBucket("weekly", if (isClaude) "Claude Weekly (7-Day)" else "Gemini Weekly (7-Day)", remFrac, rTime, cd, if (isClaude) "claude" else "gemini")
                                        if (isClaude) { if (cWeekly == null) cWeekly = bucket } else { if (gWeekly == null) gWeekly = bucket }
                                    } else if (remFrac != null && final5h) {
                                        val bucket = AntigravityQuotaBucket("5h", if (isClaude) "Claude 5-Hour Limit" else "Gemini 5-Hour Limit", remFrac, rTime, cd, if (isClaude) "claude" else "gemini")
                                        if (isClaude) { if (c5h == null) c5h = bucket } else { if (g5h == null) g5h = bucket }
                                    }
                                }
                            }

                            if (g5h != null || gWeekly != null || c5h != null || cWeekly != null) {
                                foundAny = true
                                break
                            }
                        }
                    } catch (e: Exception) {
                        logW(TAG, "[API] $method error on $endpoint: ${e.message}")
                    }
                }
                if (foundAny && gWeekly != null && cWeekly != null) break
            }
        }

        // Do not fabricate fake 100% quotas if the server does not return telemetry
        if (g5h == null) g5h = AntigravityQuotaBucket("5h", "Gemini 5-Hour Limit", -1.0, null, "Not Reported", "gemini")
        if (gWeekly == null) gWeekly = AntigravityQuotaBucket("weekly", "Gemini Weekly (7-Day)", -1.0, null, "Not Reported", "gemini")
        if (c5h == null) c5h = AntigravityQuotaBucket("5h", "Claude 5-Hour Limit", -1.0, null, "Not Reported", "claude")
        if (cWeekly == null) cWeekly = AntigravityQuotaBucket("weekly", "Claude Weekly (7-Day)", -1.0, null, "Not Reported", "claude")

        val isTargetClaude = targetModelId?.let {
            com.tom.rv2ide.artificial.quota.AntigravityQuotaParserUtils.isThirdPartyModelId(it)
        } == true
        val activeSessionFrac = (if (isTargetClaude) c5h.remainingFraction else g5h.remainingFraction).takeIf { it >= 0.0 }
        val activeWeeklyFrac = (if (isTargetClaude) cWeekly.remainingFraction else gWeekly.remainingFraction).takeIf { it >= 0.0 }

        if ((activeSessionFrac ?: 0.0) > 0.0) {
            val registry = context?.let { OAuthAccountRegistry.getInstance(it) } ?: OAuthAccountRegistry.getInstance()
            registry?.getAccounts("antigravity")?.forEach { acc ->
                if (acc.isQuotaExhausted) {
                    registry.unmarkQuotaExhausted(acc.id)
                }
            }
        }

        AntigravityFullQuota(
            gemini5h = g5h,
            geminiWeekly = gWeekly,
            claude5h = c5h,
            claudeWeekly = cWeekly,
            modelQuotas = perModelQuotas,
            activeModelSessionFraction = activeSessionFrac,
            activeModelWeeklyFraction = activeWeeklyFrac,
            rawLoaded = foundAny
        )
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

    suspend fun fetchAvailableModels(
        token: String,
        context: Context? = null
    ): List<com.tom.rv2ide.artificial.providers.DiscoveredModel> = withContext(Dispatchers.IO) {
        val effectiveToken = resolveValidTokenSync(token, context)
        if (effectiveToken.isBlank()) return@withContext emptyList()
        val (proj, _) = loadCodeAssist(effectiveToken, context)
        val endpoints = listOf(ENDPOINT_PROD, ENDPOINT_DAILY, ENDPOINT_SANDBOX)
        val payloads = if (proj.isNotBlank()) listOf("""{"project":"$proj"}""", "{}") else listOf("{}")

        for (endpoint in endpoints) {
            for (bodyContent in payloads) {
                try {
                    logD(TAG, "[API] fetchAvailableModels on $endpoint (body: $bodyContent)")
                    val body = bodyContent.toRequestBody("application/json".toMediaType())

                    val builder = Request.Builder()
                        .url("$endpoint/v1internal:fetchAvailableModels")
                        .post(body)

                    getBaseHeaders(effectiveToken).forEach { (k, v) -> builder.header(k, v) }

                    val response = httpClient.newCall(builder.build()).execute()
                    val text = response.body?.string().orEmpty()

                    if (response.isSuccessful && text.isNotBlank()) {
                        val root = JSONObject(text)
                        val modelsObj = root.optJSONObject("models") ?: JSONObject()
                        val result = mutableListOf<com.tom.rv2ide.artificial.providers.DiscoveredModel>()
                        val nowMs = System.currentTimeMillis()

                        val keys = modelsObj.keys()
                        while (keys.hasNext()) {
                            val mId = keys.next()
                            val mObj = modelsObj.optJSONObject(mId)
                            val disabled = mObj?.optBoolean("disabled", false) ?: false
                            if (disabled) {
                                continue
                            }

                            // Filter out non-coding endpoints
                            if (!isGenuineAntigravityModel(mId)) {
                                continue
                            }
                            val displayName = mObj?.optString("displayName")?.takeIf { it.isNotBlank() } ?: mId
                            val caps = try {
                                val ctx = context ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(ctx).inferCapabilities("antigravity", mId)
                            } catch (_: Throwable) { null }

                            val rawContext = when {
                                mObj?.has("maxTokens") == true -> mObj.optInt("maxTokens", 0)
                                mObj?.has("max_tokens") == true -> mObj.optInt("max_tokens", 0)
                                else -> 0
                            }.takeIf { it > 0 } ?: when {
                                mId.contains("argon", ignoreCase = true) -> 2097152
                                mId.contains("gemini", ignoreCase = true) -> 1048576
                                mId.contains("claude", ignoreCase = true) -> 200000
                                mId.contains("gpt-oss", ignoreCase = true) -> 131072
                                else -> 128000
                            }

                            val rawMaxOutput = when {
                                mObj?.has("maxOutputTokens") == true -> mObj.optInt("maxOutputTokens", 0)
                                mObj?.has("max_output_tokens") == true -> mObj.optInt("max_output_tokens", 0)
                                else -> 0
                            }.takeIf { it > 0 } ?: when {
                                mId.contains("argon", ignoreCase = true) -> 65536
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

                            // Also register in ModelCatalogManager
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

                        // Sort models cleanly so official lineup appears first in logical priority
                        result.sortBy { model ->
                            val idx = OFFICIAL_ANTIGRAVITY_ORDER.indexOfFirst { it.first.equals(model.id, ignoreCase = true) }
                            if (idx >= 0) idx else 999
                        }

                        if (result.isNotEmpty()) {
                            return@withContext result
                        }
                    }
                } catch (e: Exception) {
                    logE(TAG, "[API] fetchAvailableModels error on $endpoint: ${e.message}")
                }
            }
        }

        // Clean official Antigravity fallback
        val nowMs = System.currentTimeMillis()
        OFFICIAL_ANTIGRAVITY_ORDER.map { (id, name) ->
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
    }
}
