/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Independent Parser for Third-Party Models (Claude & GPT) Weekly Quota.
 */

package com.tom.rv2ide.artificial.quota

import org.json.JSONObject

class ThirdPartyWeeklyQuotaParser {

    val bucketId: String = AntigravityQuotaBucketId.THIRD_PARTY_WEEKLY

    fun parse(root: JSONObject, syncTimeMs: Long, targetModelId: String? = null): AntigravityQuotaState {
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

                            val isWeekly = AntigravityQuotaParserUtils.isWeeklyBucket(w, bName, bId, bDesc, durationSec) || (buckets.length() == 2 && j == 1)

                            if (isWeekly) {
                                if (b.optBoolean("disabled", false)) {
                                    return AntigravityQuotaState.NotApplicable(bucketId, "Third-party weekly quota disabled for account tier")
                                }
                                val frac = AntigravityQuotaParserUtils.extractRemainingFraction(b)
                                val rTime = AntigravityQuotaParserUtils.parseResetTime(b)
                                    ?: b.optJSONObject("remaining")?.let { AntigravityQuotaParserUtils.parseResetTime(it) }

                                if (frac != null) {
                                    val countdown = if (rTime != null) AntigravityQuotaParserUtils.formatCountdown(rTime) else ""
                                    return AntigravityQuotaState.Fresh(
                                        bucketId = bucketId,
                                        fraction = frac,
                                        percentage = frac * 100.0,
                                        resetTimeIso = rTime,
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

            // 2. Search root-level buckets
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
                    val isWeekly = AntigravityQuotaParserUtils.isWeeklyBucket(w, bName, bId, bDesc, durationSec) || (rootBuckets.length() == 2 && i == 1)

                    if (isWeekly) {
                        if (b.optBoolean("disabled", false)) {
                            return AntigravityQuotaState.NotApplicable(bucketId, "Third-party weekly quota disabled for account tier")
                        }
                        val frac = AntigravityQuotaParserUtils.extractRemainingFraction(b)
                        val rTime = AntigravityQuotaParserUtils.parseResetTime(b)
                        if (frac != null) {
                            val countdown = if (rTime != null) AntigravityQuotaParserUtils.formatCountdown(rTime) else ""
                            return AntigravityQuotaState.Fresh(
                                bucketId = bucketId,
                                fraction = frac,
                                percentage = frac * 100.0,
                                resetTimeIso = rTime,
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
                val weeklyObj = qInfo.optJSONObject("weeklyQuota") ?: qInfo.optJSONObject("weekly_quota")
                    ?: mObj.optJSONObject("weeklyQuota") ?: mObj.optJSONObject("weekly_quota")
                    ?: qInfo.optJSONObject("weekly") ?: mObj.optJSONObject("weekly")

                val weeklyResetTime = if (weeklyObj != null) {
                    AntigravityQuotaParserUtils.parseResetTime(weeklyObj)
                } else {
                    AntigravityQuotaParserUtils.parseResetTime(qInfo, listOf("weeklyResetTime", "weekly_reset_time", "nextWeeklyResetTime"))
                }

                val extractedFrac = weeklyObj?.let { AntigravityQuotaParserUtils.extractRemainingFraction(it) }
                val frac = when {
                    extractedFrac != null -> extractedFrac
                    qInfo.has("weeklyRemainingFraction") && !qInfo.isNull("weeklyRemainingFraction") ->
                        qInfo.optDouble("weeklyRemainingFraction", Double.NaN).takeIf { !it.isNaN() }
                    qInfo.has("weekly_remaining_fraction") && !qInfo.isNull("weekly_remaining_fraction") ->
                        qInfo.optDouble("weekly_remaining_fraction", Double.NaN).takeIf { !it.isNaN() }
                    qInfo.has("weeklyRemainingPercent") && !qInfo.isNull("weeklyRemainingPercent") ->
                        qInfo.optDouble("weeklyRemainingPercent", Double.NaN).takeIf { !it.isNaN() }?.div(100.0)
                    else -> null
                } ?: continue

                val validFrac = frac.coerceIn(0.0, 1.0)
                val countdown = if (weeklyResetTime != null) AntigravityQuotaParserUtils.formatCountdown(weeklyResetTime) else ""
                return AntigravityQuotaState.Fresh(
                    bucketId = bucketId,
                    fraction = validFrac,
                    percentage = validFrac * 100.0,
                    resetTimeIso = weeklyResetTime,
                    countdown = countdown,
                    lastSyncTimeMs = syncTimeMs,
                    group = "claude_gpt"
                )
            }

            if (!foundThirdPartyGroup) {
                return AntigravityQuotaState.NotApplicable(bucketId, "Third-party models quota group not present in account tier")
            }

            return AntigravityQuotaState.Unavailable(bucketId, "Third-party weekly quota bucket not available in response")
        } catch (e: Exception) {
            return AntigravityQuotaState.Error(bucketId, e, message = "Failed to parse Third-Party weekly quota: ${e.message}")
        }
    }
}
