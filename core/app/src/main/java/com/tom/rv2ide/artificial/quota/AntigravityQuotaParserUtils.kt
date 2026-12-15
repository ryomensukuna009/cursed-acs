/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Utility functions for Antigravity Quota Parsing.
 */

package com.tom.rv2ide.artificial.quota

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object AntigravityQuotaParserUtils {

    val ISO_FORMAT = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /**
     * Parses reset timestamp from various JSON structures (timestamp object, string, or numeric epoch).
     */
    fun parseResetTime(obj: JSONObject?, customKeys: List<String> = listOf("resetTime", "reset_time", "resetsAt", "reset_at")): String? {
        if (obj == null) return null
        for (key in customKeys) {
            if (!obj.has(key)) continue
            val v = obj.opt(key)
            if (v is JSONObject) {
                val sec = when {
                    v.has("seconds") -> v.optLong("seconds", 0L)
                    v.has("seconds_") -> v.optLong("seconds_", 0L)
                    else -> 0L
                }
                val nanos = when {
                    v.has("nanos") -> v.optLong("nanos", 0L)
                    v.has("nanos_") -> v.optLong("nanos_", 0L)
                    else -> 0L
                }
                if (sec > 0L) {
                    val epochMs = sec * 1000L + (nanos / 1_000_000L)
                    return ISO_FORMAT.format(Date(epochMs))
                }
            } else if (v is String) {
                val s = v.trim()
                if (s.isNotBlank() && !s.startsWith("{")) return s
            } else if (v is Number) {
                val num = v.toLong()
                if (num > 1_000_000_000_000L) {
                    return ISO_FORMAT.format(Date(num))
                } else if (num > 1_000_000_000L) {
                    return ISO_FORMAT.format(Date(num * 1000L))
                }
            }
        }
        return null
    }

    /**
     * Formats a human-readable countdown string from an ISO timestamp.
     */
    fun formatCountdown(isoString: String?): String {
        if (isoString.isNullOrBlank()) return ""
        return try {
            val cleanIso = if (isoString.length > 19) isoString.substring(0, 19) else isoString
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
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

    private fun optFiniteDouble(obj: JSONObject?, vararg keys: String): Double? {
        if (obj == null) return null
        for (k in keys) {
            if (!obj.has(k) || obj.isNull(k)) continue
            val raw = obj.opt(k)
            val d = when (raw) {
                is Number -> raw.toDouble()
                is String -> raw.trim().removeSuffix("%").toDoubleOrNull() ?: Double.NaN
                else -> Double.NaN
            }
            if (!d.isNaN() && d.isFinite()) return d
        }
        return null
    }

    /**
     * Accurately extracts and validates the remaining fraction (0.0 .. 1.0).
     * Distinguishes real explicit 0.0 from missing/unparsed fields (returns null when absent).
     */
    fun extractRemainingFraction(b: JSONObject): Double? {
        val remainingObj = b.optJSONObject("remaining")
        val nestedQuota = b.optJSONObject("quotaInfo") ?: b.optJSONObject("quota")

        val rawRem = optFiniteDouble(
            remainingObj,
            "remainingFraction", "remaining_fraction", "fraction", "quotaRemainingFraction", "quota_remaining_fraction"
        ) ?: optFiniteDouble(
            b,
            "remainingFraction", "remaining_fraction", "fraction", "quotaRemainingFraction", "quota_remaining_fraction"
        ) ?: optFiniteDouble(
            nestedQuota,
            "remainingFraction", "remaining_fraction", "fraction"
        )

        if (rawRem != null) {
            val normalized = if (rawRem > 1.0 && rawRem <= 100.0) rawRem / 100.0 else rawRem
            return normalized.coerceIn(0.0, 1.0)
        }

        // Percentage-based fields (e.g. 85.0 -> 0.85, explicit 0.0 -> 0.0)
        val rawPct = optFiniteDouble(
            remainingObj,
            "remainingPercent", "remaining_percent", "remainingPercentage", "remaining_percentage", "percentage", "percent"
        ) ?: optFiniteDouble(
            b,
            "remainingPercent", "remaining_percent", "remainingPercentage", "remaining_percentage", "percentage", "percent"
        ) ?: optFiniteDouble(
            nestedQuota,
            "remainingPercent", "remaining_percent", "remainingPercentage", "remaining_percentage", "percentage", "percent"
        )
        if (rawPct != null) {
            return (rawPct / 100.0).coerceIn(0.0, 1.0)
        }

        val remCount = optFiniteDouble(remainingObj, "remaining", "remainingAmount", "remaining_amount", "available")
            ?: optFiniteDouble(b, "remaining", "remainingAmount", "remaining_amount", "available")
        val limitCount = optFiniteDouble(remainingObj, "limit", "total", "quotaLimit", "quota_limit")
            ?: optFiniteDouble(b, "limit", "total", "quotaLimit", "quota_limit")

        if (remCount != null && limitCount != null && limitCount > 0.0) {
            return (remCount / limitCount).coerceIn(0.0, 1.0)
        }
        if (remCount != null && remCount in 0.0..1.0) {
            return remCount
        }

        // Check explicit consumed/used fields (never coerce null/invalid to 0.0)
        val consumedFrac = optFiniteDouble(b, "consumedFraction", "consumed_fraction", "usedFraction", "used_fraction")
            ?: optFiniteDouble(remainingObj, "consumedFraction", "consumed_fraction", "usedFraction", "used_fraction")
        if (consumedFrac != null) {
            val normalized = if (consumedFrac > 1.0 && consumedFrac <= 100.0) consumedFrac / 100.0 else consumedFrac
            return (1.0 - normalized).coerceIn(0.0, 1.0)
        }

        val usedPct = optFiniteDouble(b, "usedPercent", "used_percent", "usedPercentage", "used_percentage")
            ?: optFiniteDouble(remainingObj, "usedPercent", "used_percent", "usedPercentage", "used_percentage")
        if (usedPct != null) {
            return (1.0 - (usedPct / 100.0)).coerceIn(0.0, 1.0)
        }

        return null
    }

    fun isGeminiGroup(groupName: String, groupId: String): Boolean {
        if (isThirdPartyGroup(groupName, groupId)) return false
        val lowerName = groupName.lowercase()
        val lowerId = groupId.lowercase()
        return lowerName.contains("gemini") || lowerId.contains("gemini") ||
                lowerName.contains("google") || lowerId.contains("google") ||
                lowerName.contains("1p") || lowerId.contains("1p") ||
                lowerName.contains("first_party") || lowerId.contains("first_party") ||
                lowerName.contains("cloudcode") || lowerId.contains("cloudcode") ||
                lowerName.contains("core") || lowerId.contains("core") ||
                lowerName.contains("default") || lowerId.contains("default") ||
                lowerName.contains("chat") || lowerId.contains("chat") ||
                (lowerName.isBlank() && lowerId.isBlank())
    }

    fun isThirdPartyGroup(groupName: String, groupId: String): Boolean {
        val lowerName = groupName.lowercase()
        val lowerId = groupId.lowercase()
        return lowerName.contains("claude") || lowerName.contains("gpt") ||
                lowerName.contains("anthropic") || lowerName.contains("3p") ||
                lowerName.contains("third_party") || lowerId.contains("claude") ||
                lowerId.contains("gpt") || lowerId.contains("3p") || lowerId.contains("third_party")
    }

    fun is5hBucket(w: String, bName: String, bId: String, bDesc: String, durationSec: Long?): Boolean {
        return (durationSec != null && durationSec in 3600L..86400L) ||
                w.contains("5h") || w.contains("hour") || w == "18000s" || w == "18000" ||
                bName.contains("5h") || bName.contains("5-hour") || bName.contains("5 hour") || bName.contains("session") ||
                bId.contains("5h") || bId.contains("hour") || bId.contains("session") ||
                bDesc.contains("5h") || bDesc.contains("5-hour") || bDesc.contains("5 hour") || bDesc.contains("session")
    }

    fun isThirdPartyModelId(modelId: String, mObj: JSONObject? = null): Boolean {
        val haystacks = buildString {
            append(modelId.lowercase(Locale.ROOT))
            if (mObj != null) {
                append(' ')
                append(mObj.optString("displayName", "").lowercase(Locale.ROOT))
                append(' ')
                append(mObj.optString("model", "").lowercase(Locale.ROOT))
                append(' ')
                append(mObj.optString("provider", "").lowercase(Locale.ROOT))
                append(' ')
                append(mObj.optString("family", "").lowercase(Locale.ROOT))
            }
        }
        return haystacks.contains("claude") ||
            haystacks.contains("anthropic") ||
            haystacks.contains("gpt") ||
            haystacks.contains("openai") ||
            haystacks.contains("3p") ||
            haystacks.contains("third_party")
    }

    fun selectModelQuotaEntries(
        modelsObj: JSONObject?,
        modelsArr: JSONArray?,
        targetModelId: String?,
        isThirdParty: Boolean
    ): List<Pair<String, JSONObject>> {
        val entries = mutableListOf<Pair<String, JSONObject>>()
        if (modelsObj != null) {
            val keys = modelsObj.keys()
            while (keys.hasNext()) {
                val mId = keys.next()
                val mObj = modelsObj.optJSONObject(mId) ?: continue
                if (isThirdPartyModelId(mId, mObj) != isThirdParty) continue
                entries.add(mId to mObj)
            }
        } else if (modelsArr != null) {
            for (i in 0 until modelsArr.length()) {
                val mObj = modelsArr.optJSONObject(i) ?: continue
                val mId = mObj.optString("name", mObj.optString("model", mObj.optString("id", ""))).trim()
                if (mId.isEmpty()) continue
                if (isThirdPartyModelId(mId, mObj) != isThirdParty) continue
                entries.add(mId to mObj)
            }
        }

        if (entries.isEmpty()) return entries

        val rawTarget = targetModelId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val resolvedTarget = if (rawTarget.isNotEmpty()) {
            try {
                com.tom.rv2ide.artificial.auth.AntigravityManager.resolveAntigravityModel(targetModelId!!).lowercase(Locale.ROOT)
            } catch (_: Throwable) {
                rawTarget
            }
        } else ""

        return entries.sortedByDescending { (id, obj) ->
            val lower = id.lowercase(Locale.ROOT)
            val qInfo = obj.optJSONObject("quotaInfo") ?: obj.optJSONObject("quota") ?: obj
            val hasExplicitFrac = extractRemainingFraction(qInfo) != null
            val targetScore = if (rawTarget.isEmpty()) {
                when {
                    lower.startsWith("gemini-4") || lower.startsWith("gemini-3") -> 20
                    lower.startsWith("claude") || lower.startsWith("gpt") -> 15
                    else -> 5
                }
            } else {
                when {
                    lower == rawTarget -> 100
                    lower == resolvedTarget -> 90
                    lower.contains(rawTarget) || rawTarget.contains(lower) -> 70
                    lower.contains(resolvedTarget) || resolvedTarget.contains(lower) -> 60
                    else -> 0
                }
            }
            targetScore + (if (hasExplicitFrac) 1000 else 0)
        }
    }

    fun isWeeklyBucket(w: String, bName: String, bId: String, bDesc: String, durationSec: Long?): Boolean {
        return (durationSec != null && durationSec >= 172800L) ||
                w.contains("week") || w.contains("7d") || w == "604800s" || w == "604800" ||
                bName.contains("week") || bName.contains("7d") || bName.contains("7-day") || bName.contains("weekly") ||
                bId.contains("week") || bId.contains("7d") || bId.contains("weekly") ||
                bDesc.contains("week") || bDesc.contains("7-day") || bDesc.contains("weekly")
    }
}
