/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Independent Parser for Third-Party Models (Claude & GPT) 5-Hour Quota.
 */

package com.tom.rv2ide.artificial.quota

import org.json.JSONObject

class ThirdPartyFiveHourQuotaParser {

    val bucketId: String = AntigravityQuotaBucketId.THIRD_PARTY_FIVE_HOUR

    fun parse(root: JSONObject, syncTimeMs: Long, isWeeklyExhausted: Boolean = false, targetModelId: String? = null): AntigravityQuotaState {
        try {
            val respObj = root.optJSONObject("response")
                ?: root.optJSONObject("userQuota")
                ?: root.optJSONObject("quotaSummary")
                ?: root

            var foundThirdPartyGroup = false

            // 1. Search in grouped structure
            val groupsArr = respObj.optJSONArray("groups")
            if (groupsArr != null && groupsArr.length() > 0) {
                for (i in 0 until groupsArr.length()) {
                    val grp = groupsArr.optJSONObject(i) ?: continue
                    val dName = grp.optString("displayName", grp.optString("display_name", grp.optString("groupName", "")))
                    val gId = grp.optString("groupId", grp.optString("group_id", grp.optString("id", "")))

                    if (!AntigravityQuotaParserUtils.isThirdPartyGroup(dName, gId)) continue

                    foundThirdPartyGroup = true
                    val buckets = grp.optJSONArray("buckets")
                    if (buckets != null) {
                        for (j in 0 until buckets.length()) {
                            val b = buckets.optJSONObject(j) ?: continue
                            val w = b.optString("window", b.optString("windowDuration", b.optString("window_duration", ""))).lowercase()
                            val bName = b.optString("displayName", b.optString("display_name", "")).lowercase()
                            val bId = b.optString("bucketId", b.optString("bucket_id", "")).lowercase()
                            val bDesc = b.optString("description", "").lowercase()
                            val durationSec = b.optLong("durationSeconds", b.optLong("duration_seconds", b.optLong("windowSeconds", 0L))).takeIf { it > 0 }

                            val isWeekly = AntigravityQuotaParserUtils.isWeeklyBucket(w, bName, bId, bDesc, durationSec)
                            val is5h = AntigravityQuotaParserUtils.is5hBucket(w, bName, bId, bDesc, durationSec) || (!isWeekly && buckets.length() == 2 && j == 0)

                            if (is5h) {
                                if (b.optBoolean("disabled", false)) {
                                    return AntigravityQuotaState.NotApplicable(bucketId, "Third-party 5-hour quota disabled for account tier")
                                }
                                val frac = AntigravityQuotaParserUtils.extractRemainingFraction(b)
                                val rTime = AntigravityQuotaParserUtils.parseResetTime(b)
                                    ?: b.optJSONObject("remaining")?.let { AntigravityQuotaParserUtils.parseResetTime(it) }

                                if (frac != null) {
                                    val finalRTime = if (isWeeklyExhausted && frac <= 0.0) null else rTime
                                    val countdown = if (finalRTime != null) AntigravityQuotaParserUtils.formatCountdown(finalRTime) else ""
                                    return AntigravityQuotaState.Fresh(
                                        bucketId = bucketId,
                                        fraction = frac,
                                        percentage = frac * 100.0,
                                        resetTimeIso = finalRTime,
                                        countdown = countdown,
                                        lastSyncTimeMs = syncTimeMs,
                                        group = "claude_gpt"
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 2. Search root-level buckets specifically labeled for third-party / claude / gpt
            val rootBuckets = respObj.optJSONArray("buckets")
            if (rootBuckets != null && rootBuckets.length() > 0) {
                for (i in 0 until rootBuckets.length()) {
                    val b = rootBuckets.optJSONObject(i) ?: continue
                    val bName = b.optString("displayName", b.optString("display_name", "")).lowercase()
                    val bId = b.optString("bucketId", b.optString("bucket_id", "")).lowercase()
                    val bDesc = b.optString("description", "").lowercase()
                    val w = b.optString("window", b.optString("windowDuration", "")).lowercase()
                    val durationSec = b.optLong("durationSeconds", 0L).takeIf { it > 0 }

                    if (!AntigravityQuotaParserUtils.isThirdPartyGroup(bName, bId)) continue

                    foundThirdPartyGroup = true
                    val isWeekly = AntigravityQuotaParserUtils.isWeeklyBucket(w, bName, bId, bDesc, durationSec)
                    val is5h = AntigravityQuotaParserUtils.is5hBucket(w, bName, bId, bDesc, durationSec) || (!isWeekly && rootBuckets.length() == 2 && i == 0)

                    if (is5h) {
                        if (b.optBoolean("disabled", false)) {
                            return AntigravityQuotaState.NotApplicable(bucketId, "Third-party 5-hour quota disabled for account tier")
                        }
                        val frac = AntigravityQuotaParserUtils.extractRemainingFraction(b)
                        val rTime = AntigravityQuotaParserUtils.parseResetTime(b)
                        if (frac != null) {
                            val finalRTime = if (isWeeklyExhausted && frac <= 0.0) null else rTime
                            val countdown = if (finalRTime != null) AntigravityQuotaParserUtils.formatCountdown(finalRTime) else ""
                            return AntigravityQuotaState.Fresh(
                                bucketId = bucketId,
                                fraction = frac,
                                percentage = frac * 100.0,
                                resetTimeIso = finalRTime,
                                countdown = countdown,
                                lastSyncTimeMs = syncTimeMs,
                                group = "claude_gpt"
                            )
                        }
                    }
                }
            }

            // 3. Fallback: models object/array from fetchAvailableModels for claude/3p models
            val modelsObj = root.optJSONObject("models") ?: respObj.optJSONObject("models")
            val modelsArr = root.optJSONArray("models") ?: respObj.optJSONArray("models")
            val sortedEntries = AntigravityQuotaParserUtils.selectModelQuotaEntries(
                modelsObj = modelsObj,
                modelsArr = modelsArr,
                targetModelId = targetModelId,
                isThirdParty = true
            )
            if (sortedEntries.isNotEmpty()) {
                foundThirdPartyGroup = true
            }
            for ((_, mObj) in sortedEntries) {
                val qInfo = mObj.optJSONObject("quotaInfo") ?: mObj.optJSONObject("quota") ?: mObj
                val rTime = AntigravityQuotaParserUtils.parseResetTime(qInfo)
                    ?: AntigravityQuotaParserUtils.parseResetTime(mObj)
                val extracted = AntigravityQuotaParserUtils.extractRemainingFraction(qInfo)
                    ?: AntigravityQuotaParserUtils.extractRemainingFraction(mObj)
                    ?: continue
                val validFrac = extracted.coerceIn(0.0, 1.0)
                val finalRTime = if (isWeeklyExhausted && validFrac <= 0.0) null else rTime
                val countdown = if (finalRTime != null) AntigravityQuotaParserUtils.formatCountdown(finalRTime) else ""
                return AntigravityQuotaState.Fresh(
                    bucketId = bucketId,
                    fraction = validFrac,
                    percentage = validFrac * 100.0,
                    resetTimeIso = finalRTime,
                    countdown = countdown,
                    lastSyncTimeMs = syncTimeMs,
                    group = "claude_gpt"
                )
            }

            if (!foundThirdPartyGroup) {
                return AntigravityQuotaState.NotApplicable(bucketId, "Third-party models quota group not present in account tier")
            }

            return AntigravityQuotaState.Unavailable(bucketId, "Third-party 5-hour quota bucket not available in response")
        } catch (e: Exception) {
            return AntigravityQuotaState.Error(bucketId, e, message = "Failed to parse Third-Party 5-hour quota: ${e.message}")
        }
    }
}
