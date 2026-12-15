/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Antigravity Quota UI Presentation Model.
 */

package com.tom.rv2ide.artificial.quota

import java.util.Locale

data class QuotaBucketUiModel(
    val bucketId: String,
    val title: String,
    val valueText: String,
    val progress: Int,              // 0..100
    val indicatorColorInt: Int,
    val resetText: String?,         // null or "Resets in 3h 12m"
    val freshnessText: String,      // "Fresh", "Stale (15m ago)", "Loading..."
    val isAvailable: Boolean,
    val isLoading: Boolean
)

data class AntigravityQuotaUiModel(
    val gemini5h: QuotaBucketUiModel,
    val geminiWeekly: QuotaBucketUiModel,
    val thirdParty5h: QuotaBucketUiModel,
    val thirdPartyWeekly: QuotaBucketUiModel,
    val lastUpdatedSummary: String,
    val isAnyLoading: Boolean,
    val diagnosticHint: String? = null
)

object AntigravityQuotaMapper {

    private fun safeParseColor(colorStr: String): Int {
        val clean = colorStr.removePrefix("#")
        return when (clean.length) {
            6 -> (0xFF shl 24) or clean.toInt(16)
            8 -> clean.toLong(16).toInt()
            else -> 0xFF808A93.toInt()
        }
    }

    private fun formatRelativeTime(epochMs: Long): String {
        if (epochMs <= 0L) return "Never"
        val diffMs = System.currentTimeMillis() - epochMs
        if (diffMs < 60_000L) return "Just now"
        val mins = diffMs / 60_000L
        if (mins < 60) return "${mins}m ago"
        val hours = mins / 60
        return "${hours}h ago"
    }

    fun mapToUi(state: AntigravityQuotaState, defaultTitle: String, defaultColorHex: String): QuotaBucketUiModel {
        val defaultColor = safeParseColor(defaultColorHex)
        val mutedColor = safeParseColor("#64748B")
        val warningColor = safeParseColor("#F59E0B")
        val dangerColor = safeParseColor("#EF4444")

        return when (state) {
            is AntigravityQuotaState.Loading -> {
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = "Fetching...",
                    progress = 0,
                    indicatorColorInt = mutedColor,
                    resetText = null,
                    freshnessText = "Updating...",
                    isAvailable = false,
                    isLoading = true
                )
            }
            is AntigravityQuotaState.Fresh -> {
                val pctInt = (state.percentage).toInt().coerceIn(0, 100)
                val color = if (pctInt > 30) defaultColor else if (pctInt > 10) warningColor else dangerColor
                val resetSuffix = state.countdown.takeIf { it.isNotBlank() }
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = "$pctInt%",
                    progress = pctInt,
                    indicatorColorInt = color,
                    resetText = resetSuffix,
                    freshnessText = "Synchronized just now",
                    isAvailable = true,
                    isLoading = false
                )
            }
            is AntigravityQuotaState.Stale -> {
                val pctInt = (state.percentage).toInt().coerceIn(0, 100)
                val color = if (pctInt > 30) defaultColor else if (pctInt > 10) warningColor else dangerColor
                val relativeTime = formatRelativeTime(state.lastSyncTimeMs)
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = "$pctInt% (Cached)",
                    progress = pctInt,
                    indicatorColorInt = color,
                    resetText = state.countdown.takeIf { it.isNotBlank() },
                    freshnessText = "Stale ($relativeTime)",
                    isAvailable = true,
                    isLoading = false
                )
            }
            is AntigravityQuotaState.Unavailable -> {
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = "Not Available",
                    progress = 0,
                    indicatorColorInt = mutedColor,
                    resetText = null,
                    freshnessText = state.reason,
                    isAvailable = false,
                    isLoading = false
                )
            }
            is AntigravityQuotaState.NotApplicable -> {
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = "Not Included",
                    progress = 0,
                    indicatorColorInt = mutedColor,
                    resetText = null,
                    freshnessText = state.reason,
                    isAvailable = false,
                    isLoading = false
                )
            }
            is AntigravityQuotaState.Error -> {
                val errLabel = when (state.httpStatus) {
                    401 -> "401 Unauthorized"
                    403 -> "403 Forbidden"
                    429 -> "429 Rate Limited"
                    500, 502, 503 -> "Backend Error (${state.httpStatus})"
                    else -> "Connection Error"
                }
                QuotaBucketUiModel(
                    bucketId = state.bucketId,
                    title = defaultTitle,
                    valueText = errLabel,
                    progress = 0,
                    indicatorColorInt = dangerColor,
                    resetText = null,
                    freshnessText = state.message,
                    isAvailable = false,
                    isLoading = false
                )
            }
        }
    }
}
