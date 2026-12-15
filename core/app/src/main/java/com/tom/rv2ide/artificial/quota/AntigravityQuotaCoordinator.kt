/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Antigravity Quota Coordinator - Manages independent states, deduplication, and cache policies.
 */

package com.tom.rv2ide.artificial.quota

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AntigravityQuotaCoordinator(
    private val apiClient: AntigravityQuotaApiClient = AntigravityQuotaApiClient(),
    private val gemini5hParser: GeminiFiveHourQuotaParser = GeminiFiveHourQuotaParser(),
    private val geminiWeeklyParser: GeminiWeeklyQuotaParser = GeminiWeeklyQuotaParser(),
    private val thirdParty5hParser: ThirdPartyFiveHourQuotaParser = ThirdPartyFiveHourQuotaParser(),
    private val thirdPartyWeeklyParser: ThirdPartyWeeklyQuotaParser = ThirdPartyWeeklyQuotaParser(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    companion object {
        private const val TAG = "QuotaCoordinator"
        val instance by lazy { AntigravityQuotaCoordinator() }

        // Cache freshness window (e.g. 2 minutes)
        private const val CACHE_TTL_MS = 120_000L
    }

    private val refreshMutex = Mutex()

    private val _geminiFiveHour = MutableStateFlow<AntigravityQuotaState>(
        AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_FIVE_HOUR)
    )
    val geminiFiveHour: StateFlow<AntigravityQuotaState> = _geminiFiveHour.asStateFlow()

    private val _geminiWeekly = MutableStateFlow<AntigravityQuotaState>(
        AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_WEEKLY)
    )
    val geminiWeekly: StateFlow<AntigravityQuotaState> = _geminiWeekly.asStateFlow()

    private val _thirdPartyFiveHour = MutableStateFlow<AntigravityQuotaState>(
        AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR)
    )
    val thirdPartyFiveHour: StateFlow<AntigravityQuotaState> = _thirdPartyFiveHour.asStateFlow()

    private val _thirdPartyWeekly = MutableStateFlow<AntigravityQuotaState>(
        AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY)
    )
    val thirdPartyWeekly: StateFlow<AntigravityQuotaState> = _thirdPartyWeekly.asStateFlow()

    private data class CachedAccountQuota(
        val gemini5h: AntigravityQuotaState,
        val geminiWeekly: AntigravityQuotaState,
        val thirdParty5h: AntigravityQuotaState,
        val thirdPartyWeekly: AntigravityQuotaState,
        val syncTimeMs: Long,
        val diagnosticHint: String? = null
    )

    private val accountCache = java.util.concurrent.ConcurrentHashMap<String, CachedAccountQuota>()

    @Volatile
    private var lastSuccessfulSyncMs: Long = 0L

    @Volatile
    private var lastCacheKey: String = ""

    @Volatile
    private var lastDiagnosticHint: String? = null

    fun getLastSyncTimestamp(): Long = lastSuccessfulSyncMs

    private fun buildCacheKey(accountKey: String?, token: String, targetModelId: String?): String {
        val accPart = accountKey?.takeIf { it.isNotBlank() } ?: token.takeLast(16)
        return "$accPart|${targetModelId.orEmpty().lowercase()}"
    }

    /**
     * Checks if current cache is fresh for the given account & model key.
     */
    fun isCacheFresh(cacheKey: String = lastCacheKey): Boolean {
        val entry = accountCache[cacheKey] ?: return false
        if (entry.syncTimeMs <= 0L) return false
        val age = System.currentTimeMillis() - entry.syncTimeMs
        return age < CACHE_TTL_MS && entry.gemini5h is AntigravityQuotaState.Fresh
    }

    /**
     * Refreshes all four quota buckets using merged Antigravity endpoints.
     * Prevents overlapping concurrent network requests and strictly isolates cache by account/model.
     */
    suspend fun refresh(
        token: String,
        projectId: String? = null,
        force: Boolean = false,
        targetModelId: String? = null,
        accountKey: String? = null
    ): Boolean {
        if (token.isBlank()) {
            val errState = AntigravityQuotaState.Error(
                bucketId = "",
                error = null,
                httpStatus = 401,
                message = "No authenticated session token available"
            )
            _geminiFiveHour.value = errState.copy(bucketId = AntigravityQuotaBucketId.GEMINI_FIVE_HOUR)
            _geminiWeekly.value = errState.copy(bucketId = AntigravityQuotaBucketId.GEMINI_WEEKLY)
            _thirdPartyFiveHour.value = errState.copy(bucketId = AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR)
            _thirdPartyWeekly.value = errState.copy(bucketId = AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY)
            return false
        }

        val cacheKey = buildCacheKey(accountKey, token, targetModelId)
        lastCacheKey = cacheKey

        if (!force && isCacheFresh(cacheKey)) {
            accountCache[cacheKey]?.let { cached ->
                _geminiFiveHour.value = cached.gemini5h
                _geminiWeekly.value = cached.geminiWeekly
                _thirdPartyFiveHour.value = cached.thirdParty5h
                _thirdPartyWeekly.value = cached.thirdPartyWeekly
                lastSuccessfulSyncMs = cached.syncTimeMs
                lastDiagnosticHint = cached.diagnosticHint
            }
            Log.d(TAG, "[QUOTA_CACHE] Cache hit for $cacheKey. Skipping request.")
            return true
        }

        return refreshMutex.withLock {
            if (!force && isCacheFresh(cacheKey)) {
                accountCache[cacheKey]?.let { cached ->
                    _geminiFiveHour.value = cached.gemini5h
                    _geminiWeekly.value = cached.geminiWeekly
                    _thirdPartyFiveHour.value = cached.thirdParty5h
                    _thirdPartyWeekly.value = cached.thirdPartyWeekly
                    lastSuccessfulSyncMs = cached.syncTimeMs
                    lastDiagnosticHint = cached.diagnosticHint
                }
                return@withLock true
            }

            // Do not display previous account's data when switching keys
            val existingCached = accountCache[cacheKey]
            if (existingCached == null) {
                _geminiFiveHour.value = AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_FIVE_HOUR)
                _geminiWeekly.value = AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_WEEKLY)
                _thirdPartyFiveHour.value = AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR)
                _thirdPartyWeekly.value = AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY)
            }

            val apiResult = apiClient.fetchQuotaSummary(token, projectId)
            val now = System.currentTimeMillis()

            when (apiResult) {
                is QuotaApiResponse.Success -> {
                    val root = apiResult.json
                    Log.d(TAG, "[QUOTA_PARSE] Quota request succeeded (${apiResult.durationMs}ms) via ${apiResult.endpointUsed}.")

                    // 1. Weekly Gemini
                    val weeklyState = geminiWeeklyParser.parse(root, now, targetModelId)
                    _geminiWeekly.value = weeklyState

                    // Determine if weekly Gemini is exhausted (so 5h doesn't show fake reset)
                    val isWeeklyExhausted = (weeklyState as? AntigravityQuotaState.Fresh)?.fraction?.let { it <= 0.0 } ?: false

                    // 2. 5-Hour Gemini
                    val fiveHourState = gemini5hParser.parse(root, now, isWeeklyExhausted, targetModelId)
                    _geminiFiveHour.value = fiveHourState

                    // 3. Weekly Third-Party
                    val tpWeeklyState = thirdPartyWeeklyParser.parse(root, now, targetModelId)
                    _thirdPartyWeekly.value = tpWeeklyState

                    val isTpWeeklyExhausted = (tpWeeklyState as? AntigravityQuotaState.Fresh)?.fraction?.let { it <= 0.0 } ?: false

                    // 4. 5-Hour Third-Party
                    val tp5hState = thirdParty5hParser.parse(root, now, isTpWeeklyExhausted, targetModelId)
                    _thirdPartyFiveHour.value = tp5hState

                    lastSuccessfulSyncMs = now
                    val diagHint = apiResult.diagnosticHint.takeIf { it.isNotBlank() }
                        ?: apiResult.endpointUsed.takeIf { it.isNotBlank() }
                    lastDiagnosticHint = diagHint
                    accountCache[cacheKey] = CachedAccountQuota(
                        gemini5h = fiveHourState,
                        geminiWeekly = weeklyState,
                        thirdParty5h = tp5hState,
                        thirdPartyWeekly = tpWeeklyState,
                        syncTimeMs = now,
                        diagnosticHint = diagHint
                    )
                    true
                }
                is QuotaApiResponse.Failure -> {
                    Log.w(TAG, "[QUOTA_FAIL] Fetch failed: ${apiResult.message} (HTTP ${apiResult.httpStatus}).")
                    lastDiagnosticHint = buildString {
                        if (apiResult.httpStatus != null) append("HTTP ${apiResult.httpStatus}")
                        if (apiResult.endpointUsed.isNotBlank()) {
                            val host = apiResult.endpointUsed.removePrefix("https://").substringBefore("/")
                            if (isNotEmpty()) append(" • ")
                            append(host)
                        } else if (apiResult.message.isNotBlank()) {
                            if (isNotEmpty()) append(" • ")
                            append(apiResult.message.take(64))
                        }
                    }.takeIf { it.isNotBlank() }

                    fun makeStaleOrError(current: AntigravityQuotaState, bucketId: String): AntigravityQuotaState {
                        return when (current) {
                            is AntigravityQuotaState.Fresh -> {
                                AntigravityQuotaState.Stale(
                                    bucketId = bucketId,
                                    fraction = current.fraction,
                                    percentage = current.percentage,
                                    resetTimeIso = current.resetTimeIso,
                                    countdown = current.countdown,
                                    lastSyncTimeMs = current.lastSyncTimeMs,
                                    group = current.group,
                                    reason = apiResult.message
                                )
                            }
                            is AntigravityQuotaState.Stale -> current
                            else -> AntigravityQuotaState.Error(
                                bucketId = bucketId,
                                error = apiResult.exception,
                                httpStatus = apiResult.httpStatus,
                                message = apiResult.message
                            )
                        }
                    }

                    val baseG5h = existingCached?.gemini5h ?: AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_FIVE_HOUR)
                    val baseGW = existingCached?.geminiWeekly ?: AntigravityQuotaState.Loading(AntigravityQuotaBucketId.GEMINI_WEEKLY)
                    val baseTp5h = existingCached?.thirdParty5h ?: AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR)
                    val baseTpW = existingCached?.thirdPartyWeekly ?: AntigravityQuotaState.Loading(AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY)

                    _geminiFiveHour.value = makeStaleOrError(baseG5h, AntigravityQuotaBucketId.GEMINI_FIVE_HOUR)
                    _geminiWeekly.value = makeStaleOrError(baseGW, AntigravityQuotaBucketId.GEMINI_WEEKLY)
                    _thirdPartyFiveHour.value = makeStaleOrError(baseTp5h, AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR)
                    _thirdPartyWeekly.value = makeStaleOrError(baseTpW, AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY)

                    false
                }
            }
        }
    }

    /**
     * Helper to get snapshot UI model of all 4 buckets at this moment.
     */
    fun getUiModelSnapshot(): AntigravityQuotaUiModel {
        val g5hUi = AntigravityQuotaMapper.mapToUi(_geminiFiveHour.value, "Gemini 5-Hour", "#22C55E")
        val gWeeklyUi = AntigravityQuotaMapper.mapToUi(_geminiWeekly.value, "Gemini Weekly (7-Day)", "#3B82F6")
        val c5hUi = AntigravityQuotaMapper.mapToUi(_thirdPartyFiveHour.value, "Third-Party 5-Hour", "#F59E0B")
        val cWeeklyUi = AntigravityQuotaMapper.mapToUi(_thirdPartyWeekly.value, "Third-Party Weekly", "#A855F7")

        val isAnyLoading = g5hUi.isLoading || gWeeklyUi.isLoading || c5hUi.isLoading || cWeeklyUi.isLoading
        val lastUpdatedStr = if (lastSuccessfulSyncMs > 0L) {
            val mins = (System.currentTimeMillis() - lastSuccessfulSyncMs) / 60_000L
            if (mins < 1) "Updated just now" else "Updated ${mins}m ago"
        } else {
            "Never updated"
        }

        return AntigravityQuotaUiModel(
            gemini5h = g5hUi,
            geminiWeekly = gWeeklyUi,
            thirdParty5h = c5hUi,
            thirdPartyWeekly = cWeeklyUi,
            lastUpdatedSummary = lastUpdatedStr,
            isAnyLoading = isAnyLoading,
            diagnosticHint = lastDiagnosticHint
        )
    }
}
