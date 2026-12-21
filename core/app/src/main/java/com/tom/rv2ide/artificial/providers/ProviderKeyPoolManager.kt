package com.tom.rv2ide.artificial.providers

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.tom.rv2ide.artificial.secrets.SecretRedactor
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

enum class KeyEntryStatus {
    HEALTHY,
    RATE_LIMITED,
    EXHAUSTED,
    INVALID
}

data class ProviderApiKeyEntry(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val encryptedKey: String,
    val maskedPreview: String,
    val usedAmount: Double? = null,
    val limitAmount: Double? = null,
    val remainingAmount: Double? = null,
    val usedPercent: Float? = null,
    val quotaSummary: String? = null,
    val status: KeyEntryStatus = KeyEntryStatus.HEALTHY,
    val cooldownUntilMs: Long = 0L,
    val requestsUsedToday: Int = 0,
    val tokensUsedToday: Long = 0L,
    val lastRequestDayKey: String = "",
    val resetAtMs: Long = 0L,
    val lastCheckedMs: Long = 0L,
    val isActive: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("encryptedKey", encryptedKey)
        put("maskedPreview", maskedPreview)
        usedAmount?.let { put("usedAmount", it) }
        limitAmount?.let { put("limitAmount", it) }
        remainingAmount?.let { put("remainingAmount", it) }
        usedPercent?.let { put("usedPercent", it.toDouble()) }
        quotaSummary?.let { put("quotaSummary", it) }
        put("status", status.name)
        put("cooldownUntilMs", cooldownUntilMs)
        put("requestsUsedToday", requestsUsedToday)
        put("tokensUsedToday", tokensUsedToday)
        put("lastRequestDayKey", lastRequestDayKey)
        put("resetAtMs", resetAtMs)
        put("lastCheckedMs", lastCheckedMs)
        put("isActive", isActive)
    }

    companion object {
        fun fromJson(obj: JSONObject): ProviderApiKeyEntry {
            val statusStr = obj.optString("status", KeyEntryStatus.HEALTHY.name)
            val parsedStatus = KeyEntryStatus.entries.firstOrNull {
                it.name.equals(statusStr, ignoreCase = true)
            } ?: KeyEntryStatus.HEALTHY
            val usedAmt = if (obj.has("usedAmount") && !obj.isNull("usedAmount")) obj.optDouble("usedAmount") else null
            val limitAmt = if (obj.has("limitAmount") && !obj.isNull("limitAmount")) obj.optDouble("limitAmount") else null
            val remAmt = if (obj.has("remainingAmount") && !obj.isNull("remainingAmount")) obj.optDouble("remainingAmount") else null
            val usedPct = if (obj.has("usedPercent") && !obj.isNull("usedPercent")) obj.optDouble("usedPercent").toFloat() else null
            return ProviderApiKeyEntry(
                id = obj.optString("id", UUID.randomUUID().toString()),
                label = obj.optString("label", "Key"),
                encryptedKey = obj.optString("encryptedKey", ""),
                maskedPreview = obj.optString("maskedPreview", "****"),
                usedAmount = usedAmt?.takeIf { !it.isNaN() },
                limitAmount = limitAmt?.takeIf { !it.isNaN() },
                remainingAmount = remAmt?.takeIf { !it.isNaN() },
                usedPercent = usedPct?.takeIf { !it.isNaN() }?.coerceIn(0f, 1f),
                quotaSummary = obj.optString("quotaSummary", "").takeIf { it.isNotBlank() },
                status = parsedStatus,
                cooldownUntilMs = obj.optLong("cooldownUntilMs", 0L),
                requestsUsedToday = obj.optInt("requestsUsedToday", 0),
                tokensUsedToday = obj.optLong("tokensUsedToday", 0L),
                lastRequestDayKey = obj.optString("lastRequestDayKey", ""),
                resetAtMs = obj.optLong("resetAtMs", 0L),
                lastCheckedMs = obj.optLong("lastCheckedMs", 0L),
                isActive = obj.optBoolean("isActive", false)
            )
        }
    }
}

data class BulkAddKeyResult(
    val added: List<ProviderApiKeyEntry>,
    val duplicateCount: Int,
    val totalCount: Int
)

data class KeyRotationResult(
    val previousEntry: ProviderApiKeyEntry?,
    val nextEntry: ProviderApiKeyEntry?,
    val nextPlaintextKey: String?
)

/**
 * Multi-API key pool manager per provider (built-in and custom).
 * All plaintext keys are encrypted at rest via [SecureKeyStore] (Android Keystore AES-256-GCM).
 */
class ProviderKeyPoolManager private constructor(private val appContext: Context) {

    private val prefs: SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(appContext)

    init {
        SecureKeyStore.init(appContext)
    }

    companion object {
        private const val POOL_PREFS_PREFIX = "roxum_ai_key_pool_v1_"
        private const val SECRET_ALIAS_PREFIX = "keypool_"
        private const val DEFAULT_COOLDOWN_MS = 60_000L
        const val OPENROUTER_FREE_DAILY_LIMIT = 50

        fun isConfirmedQuotaExhaustion(statusCode: Int?, message: String?): Boolean {
            if (statusCode == 402) return true
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase(Locale.ROOT)
            return lower.contains("free-models-per-day") ||
                lower.contains("insufficient_quota") ||
                lower.contains("insufficient_credits") ||
                lower.contains("402 payment required") ||
                lower.contains("http 402") ||
                lower.contains("credit_limit") ||
                lower.contains("credits exhausted") ||
                lower.contains("daily limit") ||
                lower.contains("daily quota") ||
                lower.contains("quota_depleted") ||
                lower.contains("billing_not_active")
        }

        @Volatile
        private var instance: ProviderKeyPoolManager? = null

        fun getInstance(context: Context): ProviderKeyPoolManager {
            return instance ?: synchronized(this) {
                instance ?: ProviderKeyPoolManager(context.applicationContext ?: context).also {
                    instance = it
                }
            }
        }

        fun canonicalProviderId(providerId: String): String {
            return when (val p = providerId.trim().lowercase(Locale.ROOT)) {
                "anthropic" -> "claude"
                "xkrio" -> "xkiro"
                "agy" -> "antigravity"
                else -> p
            }
        }

        fun currentUtcDayKey(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }

        fun nextUtcMidnightMs(): Long {
            val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
            cal.set(java.util.Calendar.MINUTE, 0)
            cal.set(java.util.Calendar.SECOND, 0)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
            return cal.timeInMillis
        }

        fun formatCompactTokens(tokens: Long): String = when {
            tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
            tokens >= 1_000L -> String.format(Locale.US, "%.1fk", tokens / 1_000.0).replace(".0k", "k")
            else -> tokens.toString()
        }

        fun buildMaskedPreview(rawKey: String): String {
            val trimmed = rawKey.trim()
            if (trimmed.length <= 10) return SecretRedactor.maskKey(trimmed)
            val prefixLen = when {
                trimmed.startsWith("sk-or-v1-") -> 9
                trimmed.startsWith("sk-or-") -> 6
                trimmed.startsWith("sk-") -> 6
                trimmed.startsWith("AIza") -> 6
                else -> 5
            }.coerceAtMost(trimmed.length - 4)
            return "${trimmed.take(prefixLen)}...${trimmed.takeLast(4)}"
        }
    }

    private fun secretAlias(canonicalId: String, keyId: String): String =
        "${SECRET_ALIAS_PREFIX}${canonicalId}_$keyId"

    private fun poolPrefKey(canonicalId: String): String = "$POOL_PREFS_PREFIX$canonicalId"

    @Synchronized
    fun getKeys(providerId: String): List<ProviderApiKeyEntry> {
        val canonical = canonicalProviderId(providerId)
        val raw = prefs.getString(poolPrefKey(canonical), null)
        val list = if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optJSONObject(idx)?.let { ProviderApiKeyEntry.fromJson(it) }
                }.toMutableList()
            } catch (_: Exception) {
                mutableListOf()
            }
        } else {
            mutableListOf()
        }

        // Auto-migrate existing single key from SecureKeyStore (never migrate placeholder "public")
        if (list.isEmpty()) {
            val legacyKey = SecureKeyStore.getProviderApiKey(appContext, canonical).orEmpty().trim()
            if (legacyKey.isNotBlank() && !legacyKey.equals("public", ignoreCase = true)) {
                val id = UUID.randomUUID().toString()
                val alias = secretAlias(canonical, id)
                SecureKeyStore.putEncryptedSecret(alias, legacyKey, appContext)
                val cipherRef = SecureKeyStore.getEncryptedCiphertext(alias, appContext) ?: "ks:$alias"
                val entry = ProviderApiKeyEntry(
                    id = id,
                    label = "Key 1",
                    encryptedKey = cipherRef,
                    maskedPreview = buildMaskedPreview(legacyKey),
                    status = KeyEntryStatus.HEALTHY,
                    lastRequestDayKey = currentUtcDayKey(),
                    isActive = true
                )
                list.add(entry)
                saveKeysLocked(canonical, list)
            }
        }

        // Purge any fake/stale "public" placeholder entry from OpenCode or any pool
        val removedDummy = list.removeAll { entry ->
            val raw = runCatching { getPlaintextKey(canonical, entry.id) }.getOrNull().orEmpty().trim()
            raw.equals("public", ignoreCase = true) ||
                entry.maskedPreview.equals("public", ignoreCase = true) ||
                entry.maskedPreview.equals("pu••••ic", ignoreCase = true) ||
                entry.maskedPreview.equals("pu****ic", ignoreCase = true)
        }
        var mutated = removedDummy
        if (removedDummy && list.isNotEmpty() && list.none { it.isActive }) {
            list[0] = list[0].copy(isActive = true)
        }

        // Refresh expired cooldowns and daily free-tier counters
        val now = System.currentTimeMillis()
        val today = currentUtcDayKey()
        for (i in list.indices) {
            var item = list[i]
            val resetElapsed = item.resetAtMs > 0L && now >= item.resetAtMs
            if (item.lastRequestDayKey != today && (item.requestsUsedToday > 0 || item.tokensUsedToday > 0L || item.lastRequestDayKey.isNotBlank())) {
                val canResetDailyExhaustion = item.status == KeyEntryStatus.EXHAUSTED &&
                    (resetElapsed || (item.resetAtMs <= 0L && item.quotaSummary?.contains("Daily", ignoreCase = true) == true))
                val resetStatus = if (canResetDailyExhaustion) KeyEntryStatus.HEALTHY else item.status
                val resetSummary = if (resetStatus == KeyEntryStatus.HEALTHY &&
                    item.quotaSummary?.contains("Free Tier", ignoreCase = true) == true
                ) {
                    "Free Tier · 0/$OPENROUTER_FREE_DAILY_LIMIT req today"
                } else if (resetStatus == KeyEntryStatus.HEALTHY && item.quotaSummary?.contains("req", ignoreCase = true) == true) {
                    "0 req today"
                } else {
                    item.quotaSummary
                }
                item = item.copy(
                    requestsUsedToday = 0,
                    tokensUsedToday = 0L,
                    lastRequestDayKey = today,
                    resetAtMs = if (resetStatus == KeyEntryStatus.HEALTHY) 0L else item.resetAtMs,
                    status = resetStatus,
                    usedPercent = if (resetStatus == KeyEntryStatus.HEALTHY && item.limitAmount == null) 0f else item.usedPercent,
                    quotaSummary = resetSummary
                )
                mutated = true
            } else if (item.status == KeyEntryStatus.EXHAUSTED && resetElapsed) {
                item = item.copy(
                    status = KeyEntryStatus.HEALTHY,
                    resetAtMs = 0L,
                    usedPercent = 0f,
                    quotaSummary = if (item.quotaSummary?.contains("Free", ignoreCase = true) == true) {
                        "Free Tier · 0/$OPENROUTER_FREE_DAILY_LIMIT req today"
                    } else {
                        "Quota reset"
                    }
                )
                mutated = true
            }
            if (item.status == KeyEntryStatus.RATE_LIMITED && item.cooldownUntilMs > 0L && now >= item.cooldownUntilMs) {
                item = item.copy(
                    status = KeyEntryStatus.HEALTHY,
                    cooldownUntilMs = 0L
                )
                mutated = true
            }
            list[i] = item
        }

        if (list.isNotEmpty() && list.none { it.isActive }) {
            list[0] = list[0].copy(isActive = true)
            mutated = true
        }
        if (mutated) {
            saveKeysLocked(canonical, list)
        }
        return list
    }

    @Synchronized
    fun getPlaintextKey(providerId: String, keyId: String): String? {
        val canonical = canonicalProviderId(providerId)
        val alias = secretAlias(canonical, keyId)
        val decrypted = SecureKeyStore.getEncryptedSecret(alias, appContext)?.takeIf { it.isNotBlank() }
        if (decrypted != null) return decrypted
        val keys = getKeys(canonical)
        val entry = keys.firstOrNull { it.id == keyId }
        if (entry != null && entry.isActive) {
            return SecureKeyStore.getProviderApiKey(appContext, canonical)?.takeIf { it.isNotBlank() }
        }
        return null
    }

    @Synchronized
    fun getActiveEntry(providerId: String): ProviderApiKeyEntry? {
        val list = getKeys(providerId)
        return list.firstOrNull { it.isActive } ?: list.firstOrNull()
    }

    @Synchronized
    fun getActiveHealthyKey(
        providerId: String,
        excludedKeyIds: Set<String> = emptySet()
    ): Pair<ProviderApiKeyEntry, String>? {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        if (list.isEmpty()) {
            val direct = SecureKeyStore.getProviderApiKey(appContext, canonical)?.takeIf { it.isNotBlank() }
            return null
        }

        val currentActive = list.firstOrNull { it.isActive && it.id !in excludedKeyIds && it.status == KeyEntryStatus.HEALTHY }
        val chosen = currentActive
            ?: list.firstOrNull { it.id !in excludedKeyIds && it.status == KeyEntryStatus.HEALTHY }
            ?: return null

        if (!chosen.isActive) {
            for (i in list.indices) {
                list[i] = list[i].copy(isActive = list[i].id == chosen.id)
            }
            saveKeysLocked(canonical, list)
        }

        val plaintext = getPlaintextKey(canonical, chosen.id) ?: return null
        syncPrimaryKeyStore(canonical, plaintext)
        return Pair(chosen, plaintext)
    }

    @Synchronized
    fun addKeysBulk(providerId: String, rawInput: String): BulkAddKeyResult {
        val canonical = canonicalProviderId(providerId)
        val tokens = rawInput.split('\n', '\r', ',', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("public", ignoreCase = true) }

        val existing = getKeys(canonical).toMutableList()
        val existingPlaintexts = existing.mapNotNull { entry ->
            getPlaintextKey(canonical, entry.id)?.trim()
        }.toMutableSet()

        val added = mutableListOf<ProviderApiKeyEntry>()
        var duplicates = 0
        var nextIndex = existing.size + 1

        for (rawKey in tokens) {
            if (rawKey in existingPlaintexts) {
                duplicates++
                continue
            }
            existingPlaintexts.add(rawKey)
            val id = UUID.randomUUID().toString()
            val alias = secretAlias(canonical, id)
            SecureKeyStore.putEncryptedSecret(alias, rawKey, appContext)
            val cipherRef = SecureKeyStore.getEncryptedCiphertext(alias, appContext) ?: "ks:$alias"
            val makeActive = existing.none { it.isActive } && added.isEmpty()
            val entry = ProviderApiKeyEntry(
                id = id,
                label = "Key ${nextIndex++}",
                encryptedKey = cipherRef,
                maskedPreview = buildMaskedPreview(rawKey),
                status = KeyEntryStatus.HEALTHY,
                lastRequestDayKey = currentUtcDayKey(),
                isActive = makeActive
            )
            existing.add(entry)
            added.add(entry)
            if (makeActive) {
                syncPrimaryKeyStore(canonical, rawKey)
            }
        }

        if (added.isNotEmpty()) {
            saveKeysLocked(canonical, existing)
        }
        return BulkAddKeyResult(added = added, duplicateCount = duplicates, totalCount = existing.size)
    }

    @Synchronized
    fun replaceSingleKey(providerId: String, plaintextKey: String) {
        val canonical = canonicalProviderId(providerId)
        val trimmed = plaintextKey.trim()
        if (trimmed.isEmpty() || trimmed.equals("public", ignoreCase = true)) return
        val existing = getKeys(canonical).toMutableList()
        val alreadyMatches = existing.firstOrNull { getPlaintextKey(canonical, it.id) == trimmed }
        if (alreadyMatches != null) {
            setActiveKey(canonical, alreadyMatches.id)
            return
        }
        addKeysBulk(canonical, trimmed).added.firstOrNull()?.let { newEntry ->
            setActiveKey(canonical, newEntry.id)
        }
    }

    @Synchronized
    fun setActiveKey(providerId: String, keyId: String): Boolean {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        val target = list.firstOrNull { it.id == keyId } ?: return false
        for (i in list.indices) {
            list[i] = list[i].copy(isActive = list[i].id == keyId)
        }
        saveKeysLocked(canonical, list)
        getPlaintextKey(canonical, target.id)?.let { syncPrimaryKeyStore(canonical, it) }
        return true
    }

    @Synchronized
    fun removeKey(providerId: String, keyId: String) {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        val removed = list.firstOrNull { it.id == keyId } ?: return
        list.removeAll { it.id == keyId }
        SecureKeyStore.removeEncryptedSecret(secretAlias(canonical, keyId), appContext)

        if (list.isEmpty()) {
            saveKeysLocked(canonical, emptyList())
            clearPrimaryKeyStore(canonical)
            return
        }

        if (removed.isActive || list.none { it.isActive }) {
            val promoted = list.firstOrNull { it.status == KeyEntryStatus.HEALTHY } ?: list.first()
            for (i in list.indices) {
                list[i] = list[i].copy(isActive = list[i].id == promoted.id)
            }
            getPlaintextKey(canonical, promoted.id)?.let { syncPrimaryKeyStore(canonical, it) }
        }
        saveKeysLocked(canonical, list)
    }

    @Synchronized
    fun clearAllKeys(providerId: String) {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical)
        for (item in list) {
            SecureKeyStore.removeEncryptedSecret(secretAlias(canonical, item.id), appContext)
        }
        saveKeysLocked(canonical, emptyList())
        clearPrimaryKeyStore(canonical)
    }

    @Synchronized
    fun findEntryByPlaintext(providerId: String, plaintextKey: String?): ProviderApiKeyEntry? {
        if (plaintextKey.isNullOrBlank()) return null
        val trimmed = plaintextKey.trim()
        val canonical = canonicalProviderId(providerId)
        return getKeys(canonical).firstOrNull { getPlaintextKey(canonical, it.id)?.trim() == trimmed }
    }

    @Synchronized
    fun recordRequestAttempt(providerId: String, plaintextKey: String?) {
        if (plaintextKey.isNullOrBlank()) return
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        val matchIdx = list.indexOfFirst { getPlaintextKey(canonical, it.id)?.trim() == plaintextKey.trim() }
        if (matchIdx < 0) return
        val today = currentUtcDayKey()
        val cur = list[matchIdx]
        val nextCount = if (cur.lastRequestDayKey == today) cur.requestsUsedToday + 1 else 1
        val nextTok = if (cur.lastRequestDayKey == today) cur.tokensUsedToday else 0L
        val isOpenRouter = canonical == "openrouter" || canonical.contains("openrouter")
        val hasLiveBalanceOrHeader = cur.quotaSummary?.let {
            it.contains("Req:", ignoreCase = true) ||
                it.contains("Tok:", ignoreCase = true) ||
                it.contains("Balance:", ignoreCase = true)
        } == true

        val updatedSummary = when {
            isOpenRouter && cur.limitAmount == null &&
                (cur.quotaSummary == null || cur.quotaSummary.contains("Free", ignoreCase = true)) ->
                "Free Tier · $nextCount/$OPENROUTER_FREE_DAILY_LIMIT req today"
            !isOpenRouter && cur.limitAmount == null && !hasLiveBalanceOrHeader &&
                cur.status != KeyEntryStatus.EXHAUSTED -> {
                if (nextTok > 0L) "$nextCount req · ${formatCompactTokens(nextTok)} tok today"
                else "$nextCount req today"
            }
            else -> cur.quotaSummary
        }
        val updatedPct = when {
            cur.status == KeyEntryStatus.EXHAUSTED -> 1f
            isOpenRouter && cur.limitAmount == null &&
                (cur.quotaSummary == null || cur.quotaSummary.contains("Free", ignoreCase = true)) ->
                (nextCount.toFloat() / OPENROUTER_FREE_DAILY_LIMIT.toFloat()).coerceIn(0f, 1f)
            !isOpenRouter && cur.limitAmount == null && !hasLiveBalanceOrHeader ->
                (nextCount.toFloat() / 200f).coerceIn(0.01f, 0.95f)
            else -> cur.usedPercent
        }
        list[matchIdx] = cur.copy(
            requestsUsedToday = nextCount,
            tokensUsedToday = nextTok,
            lastRequestDayKey = today,
            quotaSummary = updatedSummary,
            usedPercent = updatedPct
        )
        saveKeysLocked(canonical, list)
    }

    @Synchronized
    fun recordTokenUsage(providerId: String, plaintextKey: String?, tokensDelta: Long) {
        if (plaintextKey.isNullOrBlank() || tokensDelta <= 0L) return
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        val matchIdx = list.indexOfFirst { getPlaintextKey(canonical, it.id)?.trim() == plaintextKey.trim() }
        if (matchIdx < 0) return
        val today = currentUtcDayKey()
        val cur = list[matchIdx]
        val baseReqs = if (cur.lastRequestDayKey == today) cur.requestsUsedToday else 0
        val nextTok = (if (cur.lastRequestDayKey == today) cur.tokensUsedToday else 0L) + tokensDelta
        val hasLiveBalanceOrHeader = cur.quotaSummary?.let {
            it.contains("Req:", ignoreCase = true) ||
                it.contains("Tok:", ignoreCase = true) ||
                it.contains("Balance:", ignoreCase = true) ||
                it.contains("Free", ignoreCase = true)
        } == true
        val updatedSummary = if (cur.limitAmount == null && !hasLiveBalanceOrHeader && cur.status != KeyEntryStatus.EXHAUSTED) {
            "$baseReqs req · ${formatCompactTokens(nextTok)} tok today"
        } else {
            cur.quotaSummary
        }
        list[matchIdx] = cur.copy(
            tokensUsedToday = nextTok,
            lastRequestDayKey = today,
            quotaSummary = updatedSummary
        )
        saveKeysLocked(canonical, list)
    }

    @Synchronized
    fun updateKeyQuota(
        providerId: String,
        keyId: String,
        usedAmount: Double? = null,
        limitAmount: Double? = null,
        remainingAmount: Double? = null,
        usedPercent: Float? = null,
        quotaSummary: String? = null,
        isExhausted: Boolean = false,
        isInvalid: Boolean = false,
        resetAtMs: Long? = null,
        forceClearExhaustion: Boolean = false,
        forceClearRateLimitCooldown: Boolean = false
    ) {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        val idx = list.indexOfFirst { it.id == keyId }
        if (idx < 0) return
        val cur = list[idx]
        val now = System.currentTimeMillis()
        val today = currentUtcDayKey()
        val stickyExhausted = !forceClearExhaustion && cur.status == KeyEntryStatus.EXHAUSTED && (
            (cur.resetAtMs > now) ||
                (cur.resetAtMs <= 0L && cur.lastRequestDayKey == today &&
                    cur.quotaSummary?.contains("Daily", ignoreCase = true) == true)
            )
        val effectiveExhausted = isExhausted || stickyExhausted
        val nextStatus = when {
            isInvalid -> KeyEntryStatus.INVALID
            effectiveExhausted -> KeyEntryStatus.EXHAUSTED
            !forceClearRateLimitCooldown && cur.status == KeyEntryStatus.RATE_LIMITED && cur.cooldownUntilMs > now -> KeyEntryStatus.RATE_LIMITED
            else -> KeyEntryStatus.HEALTHY
        }
        val nextSummary = if (stickyExhausted && !isExhausted) cur.quotaSummary else (quotaSummary ?: cur.quotaSummary)
        val nextUsedPct = if (effectiveExhausted) 1f else (usedPercent?.coerceIn(0f, 1f) ?: cur.usedPercent)
        list[idx] = cur.copy(
            usedAmount = usedAmount ?: cur.usedAmount,
            limitAmount = limitAmount ?: cur.limitAmount,
            remainingAmount = remainingAmount ?: cur.remainingAmount,
            usedPercent = nextUsedPct,
            quotaSummary = nextSummary,
            status = nextStatus,
            cooldownUntilMs = if (nextStatus == KeyEntryStatus.HEALTHY) 0L else cur.cooldownUntilMs,
            resetAtMs = resetAtMs ?: if (nextStatus == KeyEntryStatus.HEALTHY) 0L else cur.resetAtMs,
            lastCheckedMs = now
        )
        saveKeysLocked(canonical, list)
    }

    @Synchronized
    fun rotateToNextHealthyKey(
        providerId: String,
        failingKeyPlaintext: String?,
        newStatus: KeyEntryStatus,
        cooldownSeconds: Long? = null,
        summary: String? = null,
        excludedKeyIds: Set<String> = emptySet(),
        resetAtMs: Long = 0L
    ): KeyRotationResult {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        if (list.isEmpty()) return KeyRotationResult(null, null, null)

        val trimmedFail = failingKeyPlaintext?.trim()
        val failIdx = if (!trimmedFail.isNullOrBlank()) {
            list.indexOfFirst { getPlaintextKey(canonical, it.id)?.trim() == trimmedFail }
        } else {
            list.indexOfFirst { it.isActive }
        }

        val now = System.currentTimeMillis()
        var failingEntry: ProviderApiKeyEntry? = null
        val effectiveStatus = if (
            newStatus == KeyEntryStatus.EXHAUSTED &&
            !summary.isNullOrBlank() &&
            summary != "Exhausted" &&
            !isConfirmedQuotaExhaustion(null, summary)
        ) {
            KeyEntryStatus.RATE_LIMITED
        } else {
            newStatus
        }
        if (failIdx >= 0) {
            val cur = list[failIdx]
            val cooldownUntil = if (effectiveStatus == KeyEntryStatus.RATE_LIMITED) {
                now + ((cooldownSeconds ?: 60L).coerceIn(15L, 300L) * 1000L)
            } else {
                0L
            }
            val effectiveResetAt = if (effectiveStatus == KeyEntryStatus.EXHAUSTED) {
                if (resetAtMs > 0L) resetAtMs else nextUtcMidnightMs()
            } else {
                cur.resetAtMs
            }
            val updated = cur.copy(
                status = effectiveStatus,
                cooldownUntilMs = cooldownUntil,
                resetAtMs = effectiveResetAt,
                usedPercent = if (effectiveStatus == KeyEntryStatus.EXHAUSTED) 1f else cur.usedPercent,
                quotaSummary = summary ?: cur.quotaSummary,
                isActive = false,
                lastCheckedMs = now
            )
            list[failIdx] = updated
            failingEntry = updated
        }

        // Search round-robin starting after failIdx
        val orderedIndices = if (failIdx >= 0) {
            ((failIdx + 1 until list.size) + (0 until failIdx)).toList()
        } else {
            list.indices.toList()
        }

        var chosenIdx = -1
        for (idx in orderedIndices) {
            val cand = list[idx]
            if (cand.id in excludedKeyIds) continue
            if (cand.status == KeyEntryStatus.HEALTHY ||
                (cand.status == KeyEntryStatus.RATE_LIMITED && cand.cooldownUntilMs > 0L && now >= cand.cooldownUntilMs)
            ) {
                val plain = getPlaintextKey(canonical, cand.id)
                if (!plain.isNullOrBlank()) {
                    chosenIdx = idx
                    break
                }
            }
        }

        if (chosenIdx < 0) {
            // Keep failIdx inactive or restore first entry as display fallback, no healthy key available
            if (failIdx >= 0 && list.none { it.isActive }) {
                list[failIdx] = list[failIdx].copy(isActive = true)
            }
            saveKeysLocked(canonical, list)
            return KeyRotationResult(failingEntry, null, null)
        }

        for (i in list.indices) {
            val item = list[i]
            val resetRateLimit = item.status == KeyEntryStatus.RATE_LIMITED && item.cooldownUntilMs > 0L && now >= item.cooldownUntilMs
            list[i] = item.copy(
                status = if (resetRateLimit) KeyEntryStatus.HEALTHY else item.status,
                cooldownUntilMs = if (resetRateLimit) 0L else item.cooldownUntilMs,
                isActive = i == chosenIdx
            )
        }
        saveKeysLocked(canonical, list)

        val nextEntry = list[chosenIdx]
        val nextPlain = getPlaintextKey(canonical, nextEntry.id)
        if (!nextPlain.isNullOrBlank()) {
            syncPrimaryKeyStore(canonical, nextPlain)
        }
        return KeyRotationResult(failingEntry, nextEntry, nextPlain)
    }

    @Synchronized
    fun clearCooldownIfHealthy(providerId: String, plaintextKey: String? = null): Int {
        val canonical = canonicalProviderId(providerId)
        val list = getKeys(canonical).toMutableList()
        if (list.isEmpty()) return 0
        val trimmedKey = plaintextKey?.trim()
        var cleared = 0
        for (i in list.indices) {
            val item = list[i]
            if (item.status != KeyEntryStatus.RATE_LIMITED) continue
            if (!trimmedKey.isNullOrBlank() && getPlaintextKey(canonical, item.id)?.trim() != trimmedKey) continue
            list[i] = item.copy(status = KeyEntryStatus.HEALTHY, cooldownUntilMs = 0L)
            cleared++
        }
        if (cleared > 0) {
            saveKeysLocked(canonical, list)
        }
        return cleared
    }

    fun formatCooldownRemaining(cooldownUntilMs: Long): String {
        val remMs = (cooldownUntilMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (remMs <= 0L) return "ready"
        val totalSec = (remMs / 1000L).toInt()
        val mins = totalSec / 60
        val secs = totalSec % 60
        return if (mins > 0) "${mins}m" else "${secs}s"
    }

    private fun syncPrimaryKeyStore(canonicalId: String, plaintext: String) {
        SecureKeyStore.putProviderApiKey(appContext, canonicalId, plaintext)
        if (canonicalId == "claude") {
            SecureKeyStore.putProviderApiKey(appContext, "anthropic", plaintext)
        } else if (canonicalId == "xkiro") {
            SecureKeyStore.putProviderApiKey(appContext, "xkrio", plaintext)
        }
    }

    private fun clearPrimaryKeyStore(canonicalId: String) {
        SecureKeyStore.removeProviderApiKey(appContext, canonicalId)
        if (canonicalId == "claude") {
            SecureKeyStore.removeProviderApiKey(appContext, "anthropic")
        } else if (canonicalId == "xkiro") {
            SecureKeyStore.removeProviderApiKey(appContext, "xkrio")
        }
    }

    private fun saveKeysLocked(canonicalId: String, keys: List<ProviderApiKeyEntry>) {
        val arr = JSONArray()
        keys.forEach { arr.put(it.toJson()) }
        prefs.edit().putString(poolPrefKey(canonicalId), arr.toString()).apply()
    }
}
