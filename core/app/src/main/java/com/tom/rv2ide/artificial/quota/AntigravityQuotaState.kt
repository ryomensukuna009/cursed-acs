/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Independent Real Antigravity Quota Intelligence Subsystem.
 */

package com.tom.rv2ide.artificial.quota

/**
 * Stable identifiers for the four independent quota buckets.
 */
object AntigravityQuotaBucketId {
    const val GEMINI_FIVE_HOUR = "gemini_5h"
    const val GEMINI_WEEKLY = "gemini_weekly"
    const val THIRD_PARTY_FIVE_HOUR = "third_party_5h"
    const val THIRD_PARTY_WEEKLY = "third_party_weekly"
}

/**
 * Discrete, independent state model for each quota bucket.
 */
sealed class AntigravityQuotaState {
    abstract val bucketId: String

    data class Loading(
        override val bucketId: String,
        val message: String = "Fetching real quota..."
    ) : AntigravityQuotaState()

    data class Fresh(
        override val bucketId: String,
        val fraction: Double,           // 0.0 .. 1.0
        val percentage: Double,         // 0.0 .. 100.0
        val resetTimeIso: String?,      // ISO timestamp if returned by backend
        val countdown: String,          // e.g. "Resets in 3h 15m"
        val lastSyncTimeMs: Long,       // System.currentTimeMillis() of fetch
        val group: String,              // e.g. "gemini" or "claude_gpt"
        val tier: String? = null
    ) : AntigravityQuotaState()

    data class Stale(
        override val bucketId: String,
        val fraction: Double,
        val percentage: Double,
        val resetTimeIso: String?,
        val countdown: String,
        val lastSyncTimeMs: Long,
        val group: String,
        val reason: String
    ) : AntigravityQuotaState()

    data class Unavailable(
        override val bucketId: String,
        val reason: String
    ) : AntigravityQuotaState()

    data class NotApplicable(
        override val bucketId: String,
        val reason: String = "Not included in current account tier"
    ) : AntigravityQuotaState()

    data class Error(
        override val bucketId: String,
        val error: Throwable?,
        val httpStatus: Int? = null,
        val message: String
    ) : AntigravityQuotaState()

    val isAvailable: Boolean
        get() = this is Fresh || this is Stale
}
