package com.tom.rv2ide.artificial.quota

import android.content.Context
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderApiKeyEntry
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager.ProviderQuotaSnapshot
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient.RateLimitHeaderTelemetry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Fix 18 — Universal Dynamic Multi-Strategy Quota Engine.
 *
 * All `usedPercent` fractions use `0.0f .. 1.0f` to match [ProviderQuotaSnapshot],
 * [ProviderKeyPoolManager], and [QuotaRingView]. `remainingPercent` uses `0 .. 100`.
 *
 * Strategy 1: Provider-specific balance & key endpoints (OpenRouter `/key` + `/credits`,
 *             DeepSeek `/user/balance`, Moonshot `/users/me/balance`).
 * Strategy 2: Universal HTTP `x-ratelimit-*` / `anthropic-ratelimit-*` / `retry-after`
 *             header telemetry captured live from API responses per key and provider.
 * Strategy 3: Local daily request/token usage tracker + sticky 429/402 exhaustion state
 *             so exhausted free keys never flip back to 100% Green on Refresh.
 */
object ProviderQuotaEngine {

    private const val CACHE_TTL_MS = 45_000L

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val snapshotCache = ConcurrentHashMap<String, ProviderQuotaSnapshot>()

    fun clearCache(providerId: String? = null) {
        if (providerId == null) {
            snapshotCache.clear()
        } else {
            val prefix = canonicalId(providerId) + ":"
            snapshotCache.keys.removeAll { it.startsWith(prefix) }
        }
    }

    fun canonicalId(providerId: String): String {
        return UnifiedTransportClient.canonicalProviderKey(providerId)
    }

    /**
     * Called on every live HTTP response from [UnifiedTransportClient].
     * Converts live rate-limit headers into a normalized `0f..1f` used fraction and persists
     * them onto the matching [ProviderApiKeyEntry] while preserving sticky exhaustion.
     */
    fun onRateLimitHeadersCaptured(
        context: Context?,
        providerId: String,
        credentialKey: String?,
        telemetry: RateLimitHeaderTelemetry
    ) {
        val canonical = canonicalId(providerId)
        val reqUsedFraction = computeUsedFraction(telemetry.remainingRequests, telemetry.limitRequests)
        val tokUsedFraction = computeUsedFraction(telemetry.remainingTokens, telemetry.limitTokens)
        val usedFraction = listOfNotNull(reqUsedFraction, tokUsedFraction).maxOrNull()

        val resetAtMs = parseResetTimestampMs(
            telemetry.resetRequestsRaw ?: telemetry.resetTokensRaw,
            telemetry.retryAfterSeconds
        )
        val longWindowLimit = (telemetry.retryAfterSeconds != null && telemetry.retryAfterSeconds > 3600L) ||
            (resetAtMs != null && (resetAtMs - System.currentTimeMillis()) > 3600_000L)
        val isExhaustedByHeader = longWindowLimit && (
            (telemetry.limitRequests != null && telemetry.remainingRequests == 0L) ||
                (telemetry.limitTokens != null && telemetry.remainingTokens == 0L)
            )

        val summary = buildHeaderSummary(telemetry)
        if (!credentialKey.isNullOrBlank()) {
            val prefix = "$canonical:${credentialKey.hashCode()}:"
            snapshotCache.keys.removeAll { it.startsWith(prefix) }
        } else {
            snapshotCache.keys.removeAll { it.startsWith("$canonical:") }
        }

        if (context == null || credentialKey.isNullOrBlank()) return

        if (canonical == "opencode") {
            runCatching {
                com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(context)
                    .onRateLimitHeadersCaptured(credentialKey, telemetry)
            }
        }

        val keyPool = ProviderKeyPoolManager.getInstance(context)
        val matchingEntry = keyPool.findEntryByPlaintext(canonical, credentialKey)
            ?: keyPool.findEntryByPlaintext(providerId, credentialKey)
            ?: return

        val now = System.currentTimeMillis()
        val stickyExhausted = matchingEntry.status == KeyEntryStatus.EXHAUSTED &&
            (matchingEntry.resetAtMs <= 0L || matchingEntry.resetAtMs > now)

        keyPool.updateKeyQuota(
            providerId = canonical,
            keyId = matchingEntry.id,
            usedAmount = matchingEntry.usedAmount,
            limitAmount = matchingEntry.limitAmount,
            remainingAmount = matchingEntry.remainingAmount,
            usedPercent = if (stickyExhausted) 1f else (usedFraction ?: matchingEntry.usedPercent),
            quotaSummary = if (stickyExhausted) (matchingEntry.quotaSummary ?: summary) else summary,
            isExhausted = stickyExhausted || isExhaustedByHeader,
            isInvalid = false,
            resetAtMs = if (stickyExhausted) matchingEntry.resetAtMs else resetAtMs
        )
    }

    /**
     * Strategy 1 for providers exposing HTTP balance/key endpoints (OpenRouter, DeepSeek, Moonshot).
     * Returns null for other providers so OAuth handlers run or [evaluateUniversalHeaderAndLocalQuota] takes over.
     */
    suspend fun fetchDynamicApiQuota(
        context: Context,
        profile: ProviderProfile?,
        providerId: String,
        apiKeyOrToken: String,
        modelId: String? = null,
        force: Boolean = false,
        baseUrlOverride: String? = null
    ): ProviderQuotaSnapshot? = withContext(Dispatchers.IO) {
        val canonical = canonicalId(providerId)
        val cacheKey = "$canonical:${apiKeyOrToken.hashCode()}:${modelId.orEmpty()}:${baseUrlOverride.orEmpty()}"
        if (!force) {
            snapshotCache[cacheKey]?.let { cached ->
                if (System.currentTimeMillis() - cached.fetchedAtMs < CACHE_TTL_MS) {
                    return@withContext cached
                }
            }
        }

        val keyEntry = findMatchingKeyEntry(context, canonical, providerId, apiKeyOrToken)
        val effectiveBaseUrl = (baseUrlOverride ?: profile?.baseUrl.orEmpty()).trim()

        val result = when {
            canonical == "antigravity" || canonical == "agy" -> {
                if (apiKeyOrToken.isBlank()) {
                    null
                } else {
                    val reg = runCatching { OAuthAccountRegistry.getInstance(context) }.getOrNull()
                    val acc = reg?.getAccounts("antigravity")?.let { list ->
                        list.firstOrNull { it.accessToken == apiKeyOrToken } ?: list.firstOrNull { it.isActive }
                    }
                    val now = System.currentTimeMillis()
                    if (acc != null && acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > now) {
                        ProviderQuotaSnapshot(
                            providerId = providerId,
                            headline = "Rate limited · Cooldown ${formatResetRelative(acc.cooldownUntilMs)}",
                            detailText = "Switches automatically on HTTP 429",
                            remainingPercent = 0,
                            isSupported = true,
                            isExhausted = false,
                            usedPercent = 1f,
                            resetAtMs = acc.cooldownUntilMs
                        )
                    } else {
                        ProviderQuotaSnapshot(
                            providerId = providerId,
                            headline = OAuthAccountRegistry.ANTIGRAVITY_READY_SUMMARY,
                            detailText = "Request-driven status (no remote quota polling)",
                            remainingPercent = 100,
                            isSupported = true,
                            isExhausted = false,
                            usedPercent = 0f
                        )
                    }
                }
            }
            canonical == "opencode" -> {
                val ocAuth = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(context)
                val credId = ocAuth.resolveActiveCredentialId()
                val cred = ocAuth.getCachedCredentials().firstOrNull { it.id == credId }
                val ocInfo = if (cred != null) {
                    ocAuth.fetchLiveQuotaForCredential(cred)
                } else {
                    ocAuth.fetchBuiltinFreeQuota()
                }
                ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = ocInfo.statusText,
                    detailText = if (ocInfo.requestsToday > 0 || ocInfo.tokensToday > 0L) {
                        "OpenCode ${ocInfo.plan.ifBlank { "Free" }} · ${ocInfo.requestsToday} req / ${ProviderKeyPoolManager.formatCompactTokens(ocInfo.tokensToday)} tok today"
                    } else {
                        "OpenCode ${ocInfo.plan.ifBlank { "Free" }} · Live tracking"
                    },
                    remainingPercent = ocInfo.remainingPercent,
                    isSupported = true,
                    isExhausted = ocInfo.isExhausted,
                    isUnauthorized = ocInfo.isAuthError,
                    usedPercent = ocInfo.usedPercent,
                    resetAtMs = ocInfo.resetAtMs.takeIf { it > 0L } ?: ocInfo.cooldownUntilMs.takeIf { it > 0L }
                )
            }
            canonical == "openrouter" || effectiveBaseUrl.contains("openrouter.ai", ignoreCase = true) -> {
                fetchOpenRouterQuota(providerId, effectiveBaseUrl, apiKeyOrToken, modelId, keyEntry)
            }
            canonical == "deepseek" || effectiveBaseUrl.contains("deepseek.com", ignoreCase = true) -> {
                fetchDeepSeekQuota(providerId, effectiveBaseUrl, apiKeyOrToken, keyEntry)
            }
            canonical == "kimi" || effectiveBaseUrl.contains("moonshot.", ignoreCase = true) -> {
                fetchMoonshotQuota(providerId, effectiveBaseUrl, apiKeyOrToken, keyEntry)
            }
            else -> null
        }

        if (result != null) {
            snapshotCache[cacheKey] = result
            if (force && keyEntry != null && !result.isExhausted && !result.isUnauthorized && !result.isError) {
                ProviderKeyPoolManager.getInstance(context).updateKeyQuota(
                    providerId = canonical,
                    keyId = keyEntry.id,
                    usedAmount = result.usedAmount,
                    limitAmount = result.limitAmount,
                    remainingAmount = result.remainingAmount,
                    usedPercent = result.usedPercent,
                    quotaSummary = result.headline,
                    isExhausted = false,
                    isInvalid = false,
                    resetAtMs = result.resetAtMs,
                    forceClearRateLimitCooldown = true
                )
            }
        }
        result
    }

    /**
     * Strategy 2 + Strategy 3 fallback for ALL providers without dedicated balance endpoints
     * (Groq, Cerebras, Gemini, Mistral, SambaNova, NVIDIA NIM, Anthropic, OpenAI API, Custom APIs).
     */
    fun evaluateUniversalHeaderAndLocalQuota(
        context: Context,
        providerId: String,
        apiKeyOrToken: String?,
        modelId: String? = null
    ): ProviderQuotaSnapshot {
        val canonical = canonicalId(providerId)
        val now = System.currentTimeMillis()
        val keyEntry = apiKeyOrToken?.let { findMatchingKeyEntry(context, canonical, providerId, it) }
        val oauthAccount = runCatching {
            val reg = OAuthAccountRegistry.getInstance(context)
            val all = reg.getAccounts(canonical)
            if (!apiKeyOrToken.isNullOrBlank()) {
                all.firstOrNull { it.accessToken == apiKeyOrToken }
            } else {
                reg.getActiveAccount(canonical)
            }
        }.getOrNull()

        // Sticky exhaustion check first (429 daily limit / 402 credits)
        if (keyEntry != null && keyEntry.status == KeyEntryStatus.EXHAUSTED) {
            val resetAt = keyEntry.resetAtMs
            if (resetAt <= 0L || resetAt > now) {
                val resetNote = if (resetAt > 0L) {
                    "Resets ${formatResetRelative(resetAt)}"
                } else {
                    "Daily limit / credits exhausted"
                }
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = keyEntry.quotaSummary ?: "Exhausted (0% left)",
                    detailText = resetNote,
                    remainingPercent = 0,
                    isSupported = true,
                    isExhausted = true,
                    usedPercent = 1f,
                    resetAtMs = resetAt.takeIf { it > 0L }
                )
            }
        }

        if (keyEntry != null && keyEntry.status == KeyEntryStatus.RATE_LIMITED && keyEntry.cooldownUntilMs > now) {
            val liveHeaders = UnifiedTransportClient.getRateLimitTelemetry(canonical, apiKeyOrToken)
            val headersShowHealthy = liveHeaders != null &&
                ((liveHeaders.remainingRequests ?: -1L) > 0L || (liveHeaders.remainingTokens ?: -1L) > 0L)
            if (headersShowHealthy) {
                ProviderKeyPoolManager.getInstance(context).clearCooldownIfHealthy(canonical, apiKeyOrToken)
            } else {
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = "429 Cooldown · ${formatResetRelative(keyEntry.cooldownUntilMs)}",
                    detailText = keyEntry.quotaSummary ?: "Key temporarily rate-limited; pool uses other healthy keys",
                    remainingPercent = 0,
                    isSupported = true,
                    isExhausted = false,
                    usedPercent = 1f,
                    resetAtMs = keyEntry.cooldownUntilMs
                )
            }
        }

        if (keyEntry != null && keyEntry.status == KeyEntryStatus.INVALID) {
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "Invalid API key (401)",
                detailText = keyEntry.quotaSummary ?: "Authentication rejected",
                remainingPercent = 0,
                isSupported = true,
                isUnauthorized = true,
                usedPercent = 1f
            )
        }

        if (canonical == "opencode") {
            val ocAuth = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(context)
            val ocInfo = ocAuth.getCredentialQuotaInfo(ocAuth.resolveActiveCredentialId())
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = ocInfo.statusText,
                detailText = if (ocInfo.requestsToday > 0 || ocInfo.tokensToday > 0L) {
                    "OpenCode ${ocInfo.plan.ifBlank { "Free" }} · ${ocInfo.requestsToday} req / ${ProviderKeyPoolManager.formatCompactTokens(ocInfo.tokensToday)} tok today"
                } else {
                    "OpenCode ${ocInfo.plan.ifBlank { "Free" }} · Live tracking"
                },
                remainingPercent = ocInfo.remainingPercent,
                isSupported = true,
                isExhausted = ocInfo.isExhausted,
                isUnauthorized = ocInfo.isAuthError,
                usedPercent = ocInfo.usedPercent,
                resetAtMs = ocInfo.resetAtMs.takeIf { it > 0L } ?: ocInfo.cooldownUntilMs.takeIf { it > 0L }
            )
        }

        if (canonical == "antigravity") {
            if (oauthAccount != null && oauthAccount.status == OAuthAccountStatus.RATE_LIMITED && oauthAccount.cooldownUntilMs > now) {
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = "Rate limited · Cooldown ${formatResetRelative(oauthAccount.cooldownUntilMs)}",
                    detailText = "Switches automatically on HTTP 429",
                    remainingPercent = 0,
                    isSupported = true,
                    isExhausted = false,
                    usedPercent = 1f,
                    resetAtMs = oauthAccount.cooldownUntilMs
                )
            }
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = OAuthAccountRegistry.ANTIGRAVITY_READY_SUMMARY,
                detailText = "Request-driven status (no remote quota polling)",
                remainingPercent = 100,
                isSupported = true,
                usedPercent = 0f
            )
        }

        if (keyEntry == null && oauthAccount != null &&
            (oauthAccount.isQuotaExhausted || oauthAccount.status == OAuthAccountStatus.EXHAUSTED)
        ) {
            val resetAt = oauthAccount.quotaResetAtMs
            if (resetAt <= 0L || resetAt > now) {
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = oauthAccount.usageSummary.ifBlank { "Exhausted (0% left)" },
                    detailText = if (resetAt > 0L) "Resets ${formatResetRelative(resetAt)}" else "OAuth account quota exhausted",
                    remainingPercent = 0,
                    isSupported = true,
                    isExhausted = true,
                    usedPercent = 1f,
                    resetAtMs = resetAt.takeIf { it > 0L }
                )
            }
        }

        // Strategy 2: Live HTTP rate-limit header telemetry (strictly per-key when credential is supplied)
        val telemetry = UnifiedTransportClient.getRateLimitTelemetry(canonical, apiKeyOrToken)
        if (telemetry != null && (now - telemetry.capturedAtMs) < 30 * 60_000L) {
            val reqUsed = computeUsedFraction(telemetry.remainingRequests, telemetry.limitRequests)
            val tokUsed = computeUsedFraction(telemetry.remainingTokens, telemetry.limitTokens)
            val tightUsed = listOfNotNull(reqUsed, tokUsed).maxOrNull()
            if (tightUsed != null) {
                val remPct = ((1f - tightUsed) * 100f).toInt().coerceIn(0, 100)
                val headerSummary = buildHeaderSummary(telemetry)
                val localReq = keyEntry?.requestsUsedToday ?: 0
                val localTok = keyEntry?.tokensUsedToday ?: 0L
                val localSuffix = if (localReq > 0 || localTok > 0L) {
                    " · Today: $localReq req / ${ProviderKeyPoolManager.formatCompactTokens(localTok)} tok"
                } else ""
                val isRateLimited = (telemetry.remainingRequests == 0L || telemetry.remainingTokens == 0L)
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = headerSummary,
                    detailText = "Live rate-limit headers$localSuffix",
                    remainingPercent = remPct,
                    isSupported = true,
                    isExhausted = isRateLimited && (telemetry.retryAfterSeconds ?: 0L) > 3600L,
                    usedPercent = tightUsed,
                    resetAtMs = parseResetTimestampMs(
                        telemetry.resetRequestsRaw ?: telemetry.resetTokensRaw,
                        telemetry.retryAfterSeconds
                    )
                )
            }
        }

        // Strategy 3: Local request & token tracking fallback
        val localReq = keyEntry?.requestsUsedToday ?: 0
        val localTok = keyEntry?.tokensUsedToday ?: 0L
        if (localReq > 0 || localTok > 0L) {
            val estimatedUsedFraction = ((localReq.coerceAtMost(180) / 200f) +
                (localTok.coerceAtMost(500_000L) / 2_500_000f)).coerceIn(0.02f, 0.92f)
            val remPct = ((1f - estimatedUsedFraction) * 100f).toInt().coerceIn(8, 98)
            val tokText = ProviderKeyPoolManager.formatCompactTokens(localTok)
            val modelTag = modelId?.substringAfterLast('/')?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "$localReq req · $tokText tok today",
                detailText = "Local daily telemetry$modelTag",
                remainingPercent = remPct,
                isSupported = true,
                usedPercent = estimatedUsedFraction,
                resetAtMs = keyEntry?.resetAtMs?.takeIf { it > 0L } ?: ProviderKeyPoolManager.nextUtcMidnightMs()
            )
        }

        return ProviderQuotaSnapshot(
            providerId = providerId,
            headline = "Ready · Live header tracking active",
            detailText = "0 requests today · responses capture live rate-limit headers",
            remainingPercent = 100,
            isSupported = true,
            usedPercent = 0f
        )
    }

    /**
     * OpenRouter dual-endpoint check (`/api/v1/key` + `/api/v1/credits`).
     * Fixes the `:free` + `$100` key cap false-100%-Green bug and preserves sticky exhaustion.
     */
    private fun fetchOpenRouterQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        modelId: String?,
        keyEntry: ProviderApiKeyEntry?
    ): ProviderQuotaSnapshot {
        val now = System.currentTimeMillis()
        val apiRoot = normalizeOpenRouterRoot(baseUrl)

        var keyCode = -1
        var keyJson: JSONObject? = null
        var keyErr: String? = null
        try {
            val req = Request.Builder()
                .url("$apiRoot/api/v1/key")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                keyCode = resp.code
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    keyJson = JSONObject(raw).optJSONObject("data") ?: JSONObject(raw)
                } else {
                    keyErr = parseApiErrorMessage(raw, resp.code)
                }
            }
        } catch (e: Exception) {
            keyErr = e.message ?: "Network error"
        }

        if (keyCode == 401 || keyCode == 403) {
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "Invalid OpenRouter key ($keyCode)",
                detailText = keyErr ?: "Authentication rejected",
                remainingPercent = 0,
                isSupported = true,
                isUnauthorized = true,
                usedPercent = 1f
            )
        }

        var creditsJson: JSONObject? = null
        try {
            val req = Request.Builder()
                .url("$apiRoot/api/v1/credits")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    creditsJson = JSONObject(raw).optJSONObject("data") ?: JSONObject(raw)
                }
            }
        } catch (_: Exception) {
            // Scoped keys may restrict /credits; /key already exposes is_free_tier
        }

        val stickyExhausted = keyEntry != null &&
            keyEntry.status == KeyEntryStatus.EXHAUSTED &&
            (keyEntry.resetAtMs <= 0L || keyEntry.resetAtMs > now)

        if (keyJson == null && creditsJson == null) {
            if (stickyExhausted) {
                val resetAt = keyEntry?.resetAtMs?.takeIf { it > 0L } ?: ProviderKeyPoolManager.nextUtcMidnightMs()
                return ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = keyEntry?.quotaSummary ?: "Free Tier · Daily limit reached",
                    detailText = "Sticky 429 exhaustion active · Resets ${formatResetRelative(resetAt)}",
                    remainingPercent = 0,
                    isSupported = true,
                    isExhausted = true,
                    usedPercent = 1f,
                    resetAtMs = resetAt
                )
            }
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "Unknown (Quota unavailable)",
                detailText = keyErr ?: "HTTP $keyCode",
                remainingPercent = null,
                isSupported = false,
                isError = false,
                isExhausted = false,
                usedPercent = null
            )
        }

        val totalCredits = creditsJson?.optDoubleOrNull("total_credits")
        val totalUsage = creditsJson?.optDoubleOrNull("total_usage")
        val accountRemaining = if (totalCredits != null && totalUsage != null) {
            (totalCredits - totalUsage).coerceAtLeast(0.0)
        } else null

        val keyLimit = keyJson?.optDoubleOrNull("limit")
        val keyUsage = keyJson?.optDoubleOrNull("usage")
        val keyUsageDaily = keyJson?.optDoubleOrNull("usage_daily")
        val keyRemainingRaw = keyJson?.optDoubleOrNull("limit_remaining")
        val isFreeTierFlag = keyJson?.optBoolean("is_free_tier", false) ?: false

        val keyRemainingUsd = when {
            keyRemainingRaw != null -> keyRemainingRaw.coerceAtLeast(0.0)
            keyLimit != null && keyUsage != null -> (keyLimit - keyUsage).coerceAtLeast(0.0)
            else -> null
        }

        val isFreeModel = modelId?.trim()?.endsWith(":free", ignoreCase = true) == true
        val hasRealPaidBalance = (accountRemaining != null && accountRemaining > 0.005)
        val isFreeTierKey = isFreeTierFlag ||
            (!hasRealPaidBalance && ((keyUsage ?: 0.0) < 0.0005)) ||
            (isFreeModel && (keyUsageDaily ?: 0.0) < 0.0005)

        val localReqToday = keyEntry?.requestsUsedToday ?: 0
        val freeDailyLimit = if ((totalCredits ?: 0.0) >= 10.0) 1000 else 50

        // NEVER clear an active 429 exhaustion back to 100% Green on Refresh until resetAtMs passes!
        if (stickyExhausted) {
            val resetAt = keyEntry?.resetAtMs?.takeIf { it > 0L } ?: ProviderKeyPoolManager.nextUtcMidnightMs()
            val detail = buildString {
                append("429 limit reached")
                if (localReqToday > 0) append(" ($localReqToday/$freeDailyLimit req)")
                append(" · Resets ${formatResetRelative(resetAt)}")
            }
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = keyEntry?.quotaSummary ?: "Free Tier · Daily limit reached",
                detailText = detail,
                remainingPercent = 0,
                isSupported = true,
                isExhausted = true,
                usedAmount = keyUsage ?: 0.0,
                limitAmount = keyLimit ?: totalCredits,
                remainingAmount = 0.0,
                usedPercent = 1f,
                resetAtMs = resetAt
            )
        }

        if (isFreeTierKey) {
            val reqRatio = (localReqToday.toFloat() / freeDailyLimit.toFloat()).coerceIn(0f, 1f)
            val usdRatio = if (keyLimit != null && keyLimit > 0.0 && keyUsage != null && keyUsage > 0.001) {
                (keyUsage / keyLimit).toFloat().coerceIn(0f, 1f)
            } else 0f
            val usedFraction = maxOf(reqRatio, usdRatio).coerceIn(0f, 1f)
            val remPct = ((1f - usedFraction) * 100f).toInt().coerceIn(0, 100)
            val exhaustedByReq = localReqToday >= freeDailyLimit
            val exhaustedByUsd = (keyRemainingUsd != null && keyLimit != null && keyLimit > 0.0 && keyRemainingUsd <= 0.0001)
            val exhausted = exhaustedByReq || exhaustedByUsd
            val capSuffix = if (keyLimit != null && keyLimit > 0.0 && keyRemainingUsd != null) {
                " · Cap $${fmtUsd(keyRemainingUsd)}/$${fmtUsd(keyLimit)}"
            } else if (accountRemaining != null) {
                " · Credits $${fmtUsd(accountRemaining)}"
            } else ""
            val headline = if (exhausted) {
                "Free Tier · Daily limit reached ($localReqToday/$freeDailyLimit req)"
            } else {
                "Free: $localReqToday/$freeDailyLimit req today$capSuffix"
            }
            val tokToday = keyEntry?.tokensUsedToday ?: 0L
            val detail = buildString {
                append("OpenRouter Free Tier ($freeDailyLimit req/day)")
                if (tokToday > 0L) append(" · ${ProviderKeyPoolManager.formatCompactTokens(tokToday)} tok")
                if (totalCredits != null) append(" · Purchased $${fmtUsd(totalCredits)}")
            }
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = headline,
                detailText = detail,
                remainingPercent = if (exhausted) 0 else remPct,
                isSupported = true,
                isExhausted = exhausted,
                usedAmount = keyUsage,
                limitAmount = keyLimit ?: totalCredits,
                remainingAmount = keyRemainingUsd ?: accountRemaining,
                usedPercent = if (exhausted) 1f else usedFraction,
                resetAtMs = ProviderKeyPoolManager.nextUtcMidnightMs()
            )
        }

        // Paid key limit + account credits: choose the tighter remaining USD constraint
        val effectiveLimit = when {
            keyLimit != null && keyLimit > 0.0 && totalCredits != null && totalCredits > 0.0 -> minOf(keyLimit, totalCredits)
            keyLimit != null && keyLimit > 0.0 -> keyLimit
            totalCredits != null && totalCredits > 0.0 -> totalCredits
            else -> null
        }
        val effectiveRemaining = when {
            keyRemainingUsd != null && accountRemaining != null -> minOf(keyRemainingUsd, accountRemaining)
            keyRemainingUsd != null -> keyRemainingUsd
            accountRemaining != null -> accountRemaining
            else -> null
        }

        if (effectiveLimit != null && effectiveLimit > 0.0 && effectiveRemaining != null) {
            val used = (effectiveLimit - effectiveRemaining).coerceAtLeast(0.0)
            val usedFraction = (used / effectiveLimit).toFloat().coerceIn(0f, 1f)
            val remPct = ((1f - usedFraction) * 100f).toInt().coerceIn(0, 100)
            val exhausted = effectiveRemaining <= 0.0005
            return ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "$${fmtUsd(effectiveRemaining)} / $${fmtUsd(effectiveLimit)} left ($remPct%)",
                detailText = "Used $${fmtUsd(used)}${if ((keyUsageDaily ?: 0.0) > 0.0) " · Today $${fmtUsd(keyUsageDaily!!)}" else ""}",
                remainingPercent = if (exhausted) 0 else remPct,
                isSupported = true,
                isExhausted = exhausted,
                usedAmount = used,
                limitAmount = effectiveLimit,
                remainingAmount = effectiveRemaining,
                usedPercent = if (exhausted) 1f else usedFraction
            )
        }

        val spent = keyUsage ?: totalUsage ?: 0.0
        return ProviderQuotaSnapshot(
            providerId = providerId,
            headline = "Pay-as-you-go · $${fmtUsd(spent)} used",
            detailText = "$localReqToday req today",
            remainingPercent = 100,
            isSupported = true,
            isExhausted = false,
            usedAmount = spent,
            usedPercent = 0f
        )
    }

    /**
     * DeepSeek balance endpoint: `GET https://api.deepseek.com/user/balance`.
     */
    private fun fetchDeepSeekQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        keyEntry: ProviderApiKeyEntry?
    ): ProviderQuotaSnapshot {
        val root = normalizeSchemeHost(baseUrl, "https://api.deepseek.com")
        return try {
            val req = Request.Builder()
                .url("$root/user/balance")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = "Invalid DeepSeek key (${resp.code})",
                        detailText = parseApiErrorMessage(raw, resp.code),
                        remainingPercent = 0,
                        isSupported = true,
                        isUnauthorized = true,
                        usedPercent = 1f
                    )
                }
                if (resp.code == 402) {
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = "Balance: exhausted (402)",
                        detailText = parseApiErrorMessage(raw, resp.code),
                        remainingPercent = 0,
                        isSupported = true,
                        isExhausted = true,
                        usedAmount = 0.0,
                        remainingAmount = 0.0,
                        usedPercent = 1f
                    )
                }
                if (!resp.isSuccessful) {
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = "Unknown (DeepSeek quota unavailable)",
                        detailText = parseApiErrorMessage(raw, resp.code),
                        remainingPercent = null,
                        isSupported = false,
                        isError = false,
                        isExhausted = false,
                        usedPercent = null
                    )
                }

                val json = JSONObject(raw)
                val isAvailable = json.optBoolean("is_available", true)
                val infos = json.optJSONArray("balance_infos") ?: JSONArray()
                var totalBal = 0.0
                var grantedBal = 0.0
                var toppedBal = 0.0
                var currency = "USD"
                for (i in 0 until infos.length()) {
                    val obj = infos.optJSONObject(i) ?: continue
                    val cur = obj.optString("currency", "USD").uppercase(Locale.US)
                    val tot = obj.optString("total_balance").toDoubleOrNull() ?: obj.optDouble("total_balance", 0.0)
                    val gra = obj.optString("granted_balance").toDoubleOrNull() ?: obj.optDouble("granted_balance", 0.0)
                    val top = obj.optString("topped_up_balance").toDoubleOrNull() ?: obj.optDouble("topped_up_balance", 0.0)
                    if (i == 0 || cur == "USD") {
                        currency = cur
                        totalBal = tot
                        grantedBal = gra
                        toppedBal = top
                        if (cur == "USD") break
                    }
                }

                val sym = if (currency == "CNY") "¥" else "$"
                val exhausted = !isAvailable || totalBal <= 0.0001
                val baseline = maxOf(keyEntry?.limitAmount ?: 0.0, totalBal, 5.0)
                val remPct = if (exhausted) 0 else ((totalBal / baseline) * 100.0).toInt().coerceIn(5, 100)
                val usedFraction = if (exhausted) 1f else (1f - (remPct / 100f)).coerceIn(0f, 1f)
                val localReq = keyEntry?.requestsUsedToday ?: 0
                val localTok = keyEntry?.tokensUsedToday ?: 0L

                ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = if (exhausted) "Balance: $sym 0.00 left" else "Balance: $sym${fmtUsd(totalBal)} $currency left",
                    detailText = "Top-up $sym${fmtUsd(toppedBal)} · Granted $sym${fmtUsd(grantedBal)} · $localReq req / ${ProviderKeyPoolManager.formatCompactTokens(localTok)} tok",
                    remainingPercent = remPct,
                    isSupported = true,
                    isExhausted = exhausted,
                    limitAmount = baseline,
                    remainingAmount = totalBal,
                    usedPercent = usedFraction
                )
            }
        } catch (e: Exception) {
            ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "Unknown (DeepSeek quota unavailable)",
                detailText = e.message ?: "Network error",
                remainingPercent = null,
                isSupported = false,
                isError = false,
                isExhausted = false,
                usedPercent = null
            )
        }
    }

    /**
     * Moonshot / Kimi balance endpoint: `GET /v1/users/me/balance`.
     */
    private fun fetchMoonshotQuota(
        providerId: String,
        baseUrl: String,
        apiKey: String,
        keyEntry: ProviderApiKeyEntry?
    ): ProviderQuotaSnapshot {
        val defaultHost = if (baseUrl.contains(".cn", ignoreCase = true)) {
            "https://api.moonshot.cn"
        } else {
            "https://api.moonshot.ai"
        }
        val root = normalizeSchemeHost(baseUrl, defaultHost)
        return try {
            val req = Request.Builder()
                .url("$root/v1/users/me/balance")
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = "Invalid Kimi key (${resp.code})",
                        detailText = parseApiErrorMessage(raw, resp.code),
                        remainingPercent = 0,
                        isSupported = true,
                        isUnauthorized = true,
                        usedPercent = 1f
                    )
                }
                if (!resp.isSuccessful) {
                    return ProviderQuotaSnapshot(
                        providerId = providerId,
                        headline = "Unknown (Kimi quota unavailable)",
                        detailText = parseApiErrorMessage(raw, resp.code),
                        remainingPercent = null,
                        isSupported = false,
                        isError = false,
                        isExhausted = false,
                        usedPercent = null
                    )
                }
                val rootJson = JSONObject(raw)
                val data = rootJson.optJSONObject("data") ?: rootJson
                val available = data.optDoubleOrNull("available_balance") ?: 0.0
                val cash = data.optDoubleOrNull("cash_balance") ?: 0.0
                val voucher = data.optDoubleOrNull("voucher_balance") ?: 0.0
                val exhausted = available <= 0.0001
                val baseline = maxOf(keyEntry?.limitAmount ?: 0.0, available, 5.0)
                val remPct = if (exhausted) 0 else ((available / baseline) * 100.0).toInt().coerceIn(5, 100)
                val usedFraction = if (exhausted) 1f else (1f - (remPct / 100f)).coerceIn(0f, 1f)
                val sym = if (root.contains(".cn")) "¥" else "$"

                ProviderQuotaSnapshot(
                    providerId = providerId,
                    headline = if (exhausted) "Balance: $sym 0.00 left" else "Balance: $sym${fmtUsd(available)} left",
                    detailText = "Cash $sym${fmtUsd(cash)} · Voucher $sym${fmtUsd(voucher)}",
                    remainingPercent = remPct,
                    isSupported = true,
                    isExhausted = exhausted,
                    limitAmount = baseline,
                    remainingAmount = available,
                    usedPercent = usedFraction
                )
            }
        } catch (e: Exception) {
            ProviderQuotaSnapshot(
                providerId = providerId,
                headline = "Unknown (Kimi quota unavailable)",
                detailText = e.message ?: "Network error",
                remainingPercent = null,
                isSupported = false,
                isError = false,
                isExhausted = false,
                usedPercent = null
            )
        }
    }

    private fun oauthAccountProjectId(context: Context, token: String): String? {
        return runCatching {
            val reg = OAuthAccountRegistry.getInstance(context)
            reg.getAccounts("antigravity").firstOrNull { it.accessToken == token }?.projectId
                ?: reg.getActiveAccount("antigravity")?.projectId
        }.getOrNull()
    }

    private fun findMatchingKeyEntry(
        context: Context,
        canonical: String,
        rawProviderId: String,
        secret: String
    ): ProviderApiKeyEntry? {
        val pool = ProviderKeyPoolManager.getInstance(context)
        return pool.findEntryByPlaintext(canonical, secret)
            ?: pool.findEntryByPlaintext(rawProviderId, secret)
    }

    private fun computeUsedFraction(remaining: Long?, limit: Long?): Float? {
        if (remaining == null || limit == null || limit <= 0L) return null
        return (1f - (remaining.toFloat() / limit.toFloat())).coerceIn(0f, 1f)
    }

    private fun buildHeaderSummary(t: RateLimitHeaderTelemetry): String {
        val parts = mutableListOf<String>()
        if (t.remainingRequests != null && t.limitRequests != null) {
            parts.add("Req: ${t.remainingRequests}/${t.limitRequests}")
        } else if (t.remainingRequests != null) {
            parts.add("Req: ${t.remainingRequests} left")
        }
        if (t.remainingTokens != null && t.limitTokens != null) {
            parts.add("Tok: ${ProviderKeyPoolManager.formatCompactTokens(t.remainingTokens)}/${ProviderKeyPoolManager.formatCompactTokens(t.limitTokens)}")
        }
        if (parts.isEmpty() && t.retryAfterSeconds != null) {
            parts.add("Retry in ${t.retryAfterSeconds}s")
        }
        return if (parts.isEmpty()) "Rate-limit active" else parts.joinToString(" · ")
    }

    private fun parseResetTimestampMs(rawReset: String?, retryAfterSeconds: Long?): Long? {
        val now = System.currentTimeMillis()
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return now + retryAfterSeconds * 1000L
        }
        val raw = rawReset?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let { numeric ->
            return when {
                numeric > 1_000_000_000_000L -> numeric
                numeric > 1_000_000_000L -> numeric * 1000L
                else -> now + numeric * 1000L
            }
        }
        var totalMs = 0L
        val regex = Regex("(\\d+(?:\\.\\d+)?)(ms|s|m|h|d)")
        regex.findAll(raw.lowercase(Locale.US)).forEach { m ->
            val v = m.groupValues[1].toDoubleOrNull() ?: 0.0
            when (m.groupValues[2]) {
                "ms" -> totalMs += v.toLong()
                "s" -> totalMs += (v * 1000.0).toLong()
                "m" -> totalMs += (v * 60_000.0).toLong()
                "h" -> totalMs += (v * 3_600_000.0).toLong()
                "d" -> totalMs += (v * 86_400_000.0).toLong()
            }
        }
        return if (totalMs > 0L) now + totalMs else null
    }

    private fun formatResetRelative(resetAtMs: Long): String {
        val diffSec = ((resetAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        return when {
            diffSec < 60L -> "in ${diffSec}s"
            diffSec < 3600L -> "in ${diffSec / 60L}m"
            else -> "in ${diffSec / 3600L}h ${(diffSec % 3600L) / 60L}m"
        }
    }

    private fun normalizeOpenRouterRoot(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return "https://openrouter.ai"
        return trimmed
            .removeSuffix("/api/v1")
            .removeSuffix("/v1")
            .trimEnd('/')
            .ifBlank { "https://openrouter.ai" }
    }

    private fun normalizeSchemeHost(baseUrl: String, fallback: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (trimmed.isBlank()) return fallback
        return try {
            val uri = android.net.Uri.parse(trimmed)
            val scheme = uri.scheme ?: "https"
            val host = uri.host ?: return fallback
            val port = if (uri.port > 0) ":${uri.port}" else ""
            "$scheme://$host$port"
        } catch (_: Exception) {
            fallback
        }
    }

    private fun parseApiErrorMessage(raw: String, code: Int): String {
        return try {
            val json = JSONObject(raw)
            json.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
                ?: json.optString("message").takeIf { it.isNotBlank() }
                ?: json.optString("error_msg").takeIf { it.isNotBlank() }
                ?: "HTTP $code"
        } catch (_: Exception) {
            raw.trim().take(120).ifBlank { "HTTP $code" }
        }
    }

    private fun JSONObject.optDoubleOrNull(name: String): Double? {
        if (!has(name) || isNull(name)) return null
        val v = optDouble(name, Double.NaN)
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    private fun fmtUsd(amount: Double): String {
        return String.format(Locale.US, "%.2f", amount)
    }
}
