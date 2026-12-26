package com.tom.rv2ide.artificial.auth

import android.content.Context
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class OAuthAccountStatus {
    HEALTHY,
    RATE_LIMITED,
    EXHAUSTED,
    EXPIRED,
    UNKNOWN
}

data class OAuthAccount(
    val id: String = UUID.randomUUID().toString(),
    val provider: String, // "chatgpt", "claude", "grok", "kimi", "gemini"
    val email: String = "",
    val plan: String = "",
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    var isQuotaExhausted: Boolean = false,
    var quotaExhaustedAt: Long = 0L,
    var usageSummary: String = "",
    var usedPercent: Float? = null,
    var quotaResetAtMs: Long = 0L,
    var status: OAuthAccountStatus = OAuthAccountStatus.HEALTHY,
    var cooldownUntilMs: Long = 0L,
    var isActive: Boolean = false,
    val accountId: String? = null,
    val organizationId: String? = null,
    val projectId: String? = null
) {
    val encryptedAccessToken: String get() = "ks:oauth_acc_access_$id"
    val encryptedRefreshToken: String get() = if (refreshToken.isNotBlank()) "ks:oauth_acc_refresh_$id" else ""

    fun toJson(encryptedAccessRef: String = "", encryptedRefreshRef: String = ""): JSONObject = JSONObject().apply {
        put("id", id)
        put("provider", provider)
        put("email", email)
        put("plan", plan)
        put("encryptedAccessToken", encryptedAccessRef.ifBlank { encryptedAccessToken })
        put("encryptedRefreshToken", encryptedRefreshRef.ifBlank { encryptedRefreshToken })
        put("expiresAt", expiresAt)
        put("isQuotaExhausted", isQuotaExhausted)
        put("quotaExhaustedAt", quotaExhaustedAt)
        put("usageSummary", usageSummary)
        usedPercent?.let { put("usedPercent", it.toDouble()) }
        put("quotaResetAtMs", quotaResetAtMs)
        put("status", status.name)
        put("cooldownUntilMs", cooldownUntilMs)
        put("isActive", isActive)
        put("accountId", accountId ?: "")
        put("organizationId", organizationId ?: "")
        put("projectId", projectId ?: "")
    }

    companion object {
        fun fromJson(obj: JSONObject, context: Context? = null): OAuthAccount {
            val id = obj.optString("id", UUID.randomUUID().toString())
            val rawAccess = obj.optString("accessToken", "")
            val rawRefresh = obj.optString("refreshToken", "")
            val resolvedAccess = if (rawAccess.isNotBlank()) {
                SecureKeyStore.putEncryptedSecret("oauth_acc_access_$id", rawAccess, context)
                rawAccess
            } else {
                SecureKeyStore.getEncryptedSecret("oauth_acc_access_$id", context).orEmpty()
            }
            val resolvedRefresh = if (rawRefresh.isNotBlank()) {
                SecureKeyStore.putEncryptedSecret("oauth_acc_refresh_$id", rawRefresh, context)
                rawRefresh
            } else {
                SecureKeyStore.getEncryptedSecret("oauth_acc_refresh_$id", context).orEmpty()
            }
            val isExhausted = obj.optBoolean("isQuotaExhausted", false)
            val statusStr = obj.optString("status", "")
            val parsedStatus = OAuthAccountStatus.entries.firstOrNull {
                it.name.equals(statusStr, ignoreCase = true)
            } ?: if (isExhausted) OAuthAccountStatus.EXHAUSTED else OAuthAccountStatus.HEALTHY
            val usedPct = if (obj.has("usedPercent") && !obj.isNull("usedPercent")) {
                obj.optDouble("usedPercent").toFloat().takeIf { !it.isNaN() }?.coerceIn(0f, 1f)
            } else null

            return OAuthAccount(
                id = id,
                provider = obj.optString("provider", ""),
                email = obj.optString("email", ""),
                plan = obj.optString("plan", ""),
                accessToken = resolvedAccess,
                refreshToken = resolvedRefresh,
                expiresAt = obj.optLong("expiresAt", 0L),
                isQuotaExhausted = isExhausted || parsedStatus == OAuthAccountStatus.EXHAUSTED,
                quotaExhaustedAt = obj.optLong("quotaExhaustedAt", 0L),
                usageSummary = obj.optString("usageSummary", ""),
                usedPercent = usedPct,
                quotaResetAtMs = obj.optLong("quotaResetAtMs", 0L),
                status = parsedStatus,
                cooldownUntilMs = obj.optLong("cooldownUntilMs", 0L),
                isActive = obj.optBoolean("isActive", false),
                accountId = obj.optString("accountId", "").takeIf { it.isNotBlank() },
                organizationId = obj.optString("organizationId", "").takeIf { it.isNotBlank() },
                projectId = obj.optString("projectId", "").takeIf { it.isNotBlank() }
            )
        }
    }
}

class OAuthAccountRegistry private constructor(private val appContext: Context) {

    private val accountsFile = File(appContext.filesDir, "oauth_accounts.json")
    private val globalActivePrefs = appContext.getSharedPreferences("cursed_global_active_account_v1", Context.MODE_PRIVATE)
    private val accounts = mutableListOf<OAuthAccount>()
    private var lastDiskCheck = 0L

    fun setGlobalActiveTarget(providerId: String, targetKey: String) {
        val canonical = canonicalProvider(providerId)
        globalActivePrefs.edit()
            .putString("global_active_provider", canonical)
            .putString("global_active_target_key", targetKey)
            .apply()
    }

    fun getGlobalActiveProvider(): String =
        globalActivePrefs.getString("global_active_provider", "")?.trim().orEmpty()

    fun getGlobalActiveTargetKey(): String =
        globalActivePrefs.getString("global_active_target_key", "")?.trim().orEmpty()

    init {
        SecureKeyStore.init(appContext)
        loadFromDisk()
        migrateSingleKeyStoreAccountsIfNeeded()
        lastDiskCheck = accountsFile.lastModified()
    }

    companion object {
        const val ANTIGRAVITY_READY_SUMMARY = "Ready · Switches only on HTTP 429"

        @Volatile
        private var instance: OAuthAccountRegistry? = null

        fun getInstance(context: Context): OAuthAccountRegistry {
            return instance ?: synchronized(this) {
                instance ?: OAuthAccountRegistry(context.applicationContext ?: context).also {
                    instance = it
                }
            }
        }

        fun getInstance(): OAuthAccountRegistry? {
            instance?.let { return it }
            val app = try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
            return app?.let { getInstance(it) }
        }

        fun isConfirmedQuotaExhaustion(message: String?): Boolean {
            if (message.isNullOrBlank()) return false
            val lower = message.lowercase(java.util.Locale.ROOT)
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

        fun canonicalProvider(provider: String): String {
            val p = provider.lowercase().trim()
            return when {
                p.contains("antigravity") || p == "agy" -> "antigravity"
                p == "chatgpt" || p == "openai" -> "openai"
                p == "openrouter" || p == "openrouter_oauth" || p == "openrouter-oauth" -> "openrouter"
                p == "claude" || p == "anthropic" -> "claude"
                p == "grok" || p == "xai" -> "grok"
                p == "kimi" || p == "kimi code" || p == "moonshot" -> "kimi"
                p == "gemini" || p == "google" -> "gemini"
                p.contains("opencode") -> "opencode"
                p.contains("qwen") || p == "dashscope" -> "qwen"
                else -> p
            }
        }

        fun providerAliases(provider: String): List<String> {
            return when (canonicalProvider(provider)) {
                "openai" -> listOf("openai", "chatgpt")
                "openrouter" -> listOf("openrouter", "openrouter_oauth", "openrouter-oauth")
                "claude" -> listOf("claude", "anthropic")
                "grok" -> listOf("grok", "xai")
                "kimi" -> listOf("kimi", "moonshot")
                "gemini" -> listOf("gemini", "google")
                "opencode" -> listOf("opencode", "opencode_zen", "opencode-zen")
                "qwen" -> listOf("qwen", "qwen_oauth", "qwen-code", "dashscope")
                "antigravity" -> listOf("antigravity", "agy", "google-antigravity", "google_antigravity")
                else -> listOf(provider.lowercase().trim())
            }
        }
    }

    private fun syncActiveAccountWithKeyStore(account: OAuthAccount) {
        val aliases = providerAliases(account.provider)
        for (alias in aliases) {
            SecureKeyStore.putProviderApiKey(appContext, alias, account.accessToken)
        }
    }

    @Synchronized
    fun getAllAccounts(): List<OAuthAccount> {
        return accounts.toList()
    }

    @Synchronized
    fun getAccounts(provider: String): List<OAuthAccount> {
        val fileMod = try { accountsFile.lastModified() } catch (_: Throwable) { 0L }
        if (accountsFile.exists() && (accounts.isEmpty() || fileMod > lastDiskCheck)) {
            loadFromDisk()
            lastDiskCheck = fileMod
        }
        val target = canonicalProvider(provider)
        val now = System.currentTimeMillis()
        var changed = false
        for (i in accounts.indices) {
            val acc = accounts[i]
            if (canonicalProvider(acc.provider) != target) continue
            if (target == "antigravity") {
                val cooldownExpired = acc.status == OAuthAccountStatus.RATE_LIMITED &&
                    (acc.cooldownUntilMs <= 0L || now >= acc.cooldownUntilMs)
                val staleQuotaFlag = acc.isQuotaExhausted ||
                    acc.status == OAuthAccountStatus.EXHAUSTED ||
                    acc.status == OAuthAccountStatus.UNKNOWN ||
                    acc.usedPercent != null
                if (cooldownExpired || staleQuotaFlag) {
                    accounts[i] = acc.copy(
                        status = OAuthAccountStatus.HEALTHY,
                        cooldownUntilMs = 0L,
                        isQuotaExhausted = false,
                        quotaExhaustedAt = 0L,
                        quotaResetAtMs = 0L,
                        usedPercent = null,
                        usageSummary = ANTIGRAVITY_READY_SUMMARY
                    )
                    changed = true
                }
            } else if (acc.status == OAuthAccountStatus.RATE_LIMITED &&
                acc.cooldownUntilMs > 0L &&
                now >= acc.cooldownUntilMs
            ) {
                accounts[i] = acc.copy(
                    status = OAuthAccountStatus.HEALTHY,
                    cooldownUntilMs = 0L,
                    isQuotaExhausted = false
                )
                changed = true
            }
        }
        if (changed) saveToDisk()
        return accounts.filter { canonicalProvider(it.provider) == target }
    }

    @Synchronized
    fun getActiveAccount(provider: String): OAuthAccount? {
        val list = getAccounts(provider)
        var acc = list.firstOrNull { it.isActive } ?: list.firstOrNull()
        if (acc != null && canonicalProvider(acc.provider) == "antigravity") {
            if (acc.isQuotaExhausted) {
                acc = acc.copy(isQuotaExhausted = false, quotaExhaustedAt = 0L)
                saveAccount(acc)
            }
            if (acc.refreshToken.isNotBlank()) {
                val now = System.currentTimeMillis()
                if (acc.expiresAt <= 0 || now >= (acc.expiresAt - 120_000L)) {
                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                            val refreshed = ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken)
                            if (refreshed != null) {
                                val updated = acc.copy(
                                    accessToken = refreshed.first,
                                    expiresAt = System.currentTimeMillis() + (refreshed.second * 1000L),
                                    isQuotaExhausted = false,
                                    quotaExhaustedAt = 0L
                                )
                                saveAccount(updated)
                            }
                        }
                    } else {
                        val refreshed = ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken)
                        if (refreshed != null) {
                            val updated = acc.copy(
                                accessToken = refreshed.first,
                                expiresAt = now + (refreshed.second * 1000L),
                                isQuotaExhausted = false,
                                quotaExhaustedAt = 0L
                            )
                            saveAccount(updated)
                            return updated
                        }
                    }
                }
            }
        }
        return acc
    }

    @Synchronized
    @JvmOverloads
    fun setActiveAccount(provider: String, accountId: String, clearOtherProviders: Boolean = false) {
        val target = canonicalProvider(provider)
        for (i in accounts.indices) {
            val acc = accounts[i]
            val sameProvider = canonicalProvider(acc.provider) == target
            if (sameProvider) {
                val selected = (acc.id == accountId)
                accounts[i] = if (target == "antigravity" && selected) {
                    acc.copy(
                        isActive = true,
                        status = OAuthAccountStatus.HEALTHY,
                        cooldownUntilMs = 0L,
                        isQuotaExhausted = false,
                        quotaExhaustedAt = 0L,
                        quotaResetAtMs = 0L,
                        usedPercent = null,
                        usageSummary = ANTIGRAVITY_READY_SUMMARY
                    )
                } else {
                    acc.copy(isActive = selected)
                }
            } else if (clearOtherProviders && acc.isActive) {
                accounts[i] = acc.copy(isActive = false)
            }
        }
        val active = accounts.firstOrNull { it.id == accountId }
        if (active != null) {
            syncActiveAccountWithKeyStore(active)
        }
        if (clearOtherProviders) {
            setGlobalActiveTarget(target, accountId)
        }
        saveToDisk()
    }

    @Synchronized
    fun resetAntigravityAccountsToReady(): Int {
        var count = 0
        for (i in accounts.indices) {
            val acc = accounts[i]
            if (canonicalProvider(acc.provider) == "antigravity") {
                accounts[i] = acc.copy(
                    status = if (acc.status == OAuthAccountStatus.EXPIRED && acc.refreshToken.isBlank()) OAuthAccountStatus.EXPIRED else OAuthAccountStatus.HEALTHY,
                    cooldownUntilMs = 0L,
                    isQuotaExhausted = false,
                    quotaExhaustedAt = 0L,
                    quotaResetAtMs = 0L,
                    usedPercent = null,
                    usageSummary = ANTIGRAVITY_READY_SUMMARY
                )
                count++
            }
        }
        if (count > 0) saveToDisk()
        return count
    }

    @Synchronized
    fun saveAccount(account: OAuthAccount) {
        val canonical = canonicalProvider(account.provider)
        val normalized = account.copy(provider = canonical)
        if (normalized.accessToken.isNotBlank()) {
            SecureKeyStore.putEncryptedSecret("oauth_acc_access_${normalized.id}", normalized.accessToken, appContext)
        }
        if (normalized.refreshToken.isNotBlank()) {
            SecureKeyStore.putEncryptedSecret("oauth_acc_refresh_${normalized.id}", normalized.refreshToken, appContext)
        }
        val existingIndex = accounts.indexOfFirst { it.id == normalized.id }
        if (existingIndex >= 0) {
            accounts[existingIndex] = normalized
        } else {
            // If this is the first account for this provider, mark as active
            val hasActive = accounts.any { canonicalProvider(it.provider) == canonical && it.isActive }
            val toAdd = if (!hasActive) normalized.copy(isActive = true) else normalized
            accounts.add(toAdd)
        }
        val active = getActiveAccount(canonical)
        if (active != null) {
            syncActiveAccountWithKeyStore(active)
        }
        saveToDisk()
    }

    @Synchronized
    fun removeAccount(accountId: String) {
        val removed = accounts.find { it.id == accountId }
        accounts.removeAll { it.id == accountId }
        SecureKeyStore.removeEncryptedSecret("oauth_acc_access_$accountId", appContext)
        SecureKeyStore.removeEncryptedSecret("oauth_acc_refresh_$accountId", appContext)
        if (removed != null) {
            val canonical = canonicalProvider(removed.provider)
            val next = accounts.firstOrNull { canonicalProvider(it.provider) == canonical }
            if (next != null) {
                setActiveAccount(canonical, next.id)
            } else {
                for (alias in providerAliases(canonical)) {
                    SecureKeyStore.clearProviderApiKey(alias)
                }
            }
        }
        saveToDisk()
    }

    @Synchronized
    fun markQuotaExhausted(accountId: String, resetDurationMs: Long = 3600_000L, summary: String? = null) {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            val now = System.currentTimeMillis()
            accounts[idx] = acc.copy(
                isQuotaExhausted = true,
                quotaExhaustedAt = now,
                quotaResetAtMs = if (resetDurationMs > 0L) now + resetDurationMs else acc.quotaResetAtMs,
                usedPercent = 1f,
                usageSummary = summary ?: acc.usageSummary.ifBlank { "Quota exhausted" },
                status = OAuthAccountStatus.EXHAUSTED
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun markAccountRateLimited(accountId: String, cooldownSeconds: Long = 120L, summary: String? = null) {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            val now = System.currentTimeMillis()
            accounts[idx] = acc.copy(
                status = OAuthAccountStatus.RATE_LIMITED,
                cooldownUntilMs = now + (cooldownSeconds.coerceAtLeast(10L) * 1000L),
                usageSummary = summary ?: acc.usageSummary
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun markAccountExpired(accountId: String, summary: String? = null) {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            accounts[idx] = acc.copy(
                status = OAuthAccountStatus.EXPIRED,
                usageSummary = summary ?: "Session expired"
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun updateAccountQuota(
        accountId: String,
        usedPercent: Float?,
        usageSummary: String? = null,
        resetAtMs: Long = 0L,
        isExhausted: Boolean = false,
        clearRateLimitCooldown: Boolean = true
    ) {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            val now = System.currentTimeMillis()
            val hasRemainingQuota = !isExhausted && (usedPercent == null || usedPercent < 0.99f)
            val nextStatus = when {
                isExhausted -> OAuthAccountStatus.EXHAUSTED
                hasRemainingQuota && clearRateLimitCooldown -> OAuthAccountStatus.HEALTHY
                acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > now -> OAuthAccountStatus.RATE_LIMITED
                else -> OAuthAccountStatus.HEALTHY
            }
            accounts[idx] = acc.copy(
                usedPercent = usedPercent?.coerceIn(0f, 1f) ?: (if (isExhausted) 1f else acc.usedPercent),
                usageSummary = usageSummary ?: acc.usageSummary,
                quotaResetAtMs = if (resetAtMs > 0L) resetAtMs else acc.quotaResetAtMs,
                isQuotaExhausted = isExhausted,
                quotaExhaustedAt = if (isExhausted) now else 0L,
                cooldownUntilMs = if (nextStatus == OAuthAccountStatus.HEALTHY) 0L else acc.cooldownUntilMs,
                status = nextStatus
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun markQuotaUnknown(accountId: String, summary: String = "Quota unavailable · Tap Refresh") {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            accounts[idx] = acc.copy(
                isQuotaExhausted = false,
                quotaExhaustedAt = 0L,
                usedPercent = null,
                usageSummary = summary,
                status = if (acc.status == OAuthAccountStatus.EXPIRED) OAuthAccountStatus.EXPIRED else OAuthAccountStatus.UNKNOWN
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun unmarkQuotaExhausted(accountId: String) {
        val idx = accounts.indexOfFirst { it.id == accountId }
        if (idx >= 0) {
            val acc = accounts[idx]
            accounts[idx] = acc.copy(
                isQuotaExhausted = false,
                quotaExhaustedAt = 0L,
                cooldownUntilMs = 0L,
                status = OAuthAccountStatus.HEALTHY
            )
            saveToDisk()
        }
    }

    @Synchronized
    fun rotateToNextHealthyAccount(
        provider: String,
        failingAccountId: String?,
        isExhausted: Boolean,
        isExpired: Boolean = false,
        cooldownSeconds: Long = 60L,
        summary: String? = null,
        excludedAccountIds: Set<String> = emptySet(),
        confirmedExhaustion: Boolean = false
    ): Pair<OAuthAccount?, OAuthAccount?> {
        val target = canonicalProvider(provider)
        val now = System.currentTimeMillis()
        // For Antigravity, never pre-judge or lock accounts as EXHAUSTED; only mark RATE_LIMITED on an actual HTTP 429.
        val effectiveExhausted = if (target == "antigravity") {
            false
        } else {
            isExhausted && (
                confirmedExhaustion ||
                    (!summary.isNullOrBlank() && (summary == "Quota exhausted" || isConfirmedQuotaExhaustion(summary)))
                )
        }
        val effectiveCooldownSec = if (target == "antigravity") {
            (if (cooldownSeconds > 0L) cooldownSeconds else 300L).coerceIn(30L, 3600L)
        } else {
            cooldownSeconds.coerceIn(45L, 90L)
        }
        var failing: OAuthAccount? = null
        if (!failingAccountId.isNullOrBlank()) {
            val fIdx = accounts.indexOfFirst { it.id == failingAccountId }
            if (fIdx >= 0) {
                val cur = accounts[fIdx]
                val updated = when {
                    isExpired -> cur.copy(status = OAuthAccountStatus.EXPIRED, usageSummary = summary ?: "Token expired", isActive = false)
                    effectiveExhausted -> cur.copy(
                        isQuotaExhausted = true,
                        quotaExhaustedAt = now,
                        usedPercent = 1f,
                        status = OAuthAccountStatus.EXHAUSTED,
                        usageSummary = summary ?: "Quota exhausted",
                        isActive = false
                    )
                    else -> {
                        val cooldownLabel = when {
                            effectiveCooldownSec >= 3600L -> "${effectiveCooldownSec / 3600L}h ${(effectiveCooldownSec % 3600L) / 60L}m"
                            effectiveCooldownSec >= 60L -> "${effectiveCooldownSec / 60L}m"
                            else -> "${effectiveCooldownSec}s"
                        }
                        val defaultSummary = if (target == "antigravity") {
                            "Rate limited · Cooldown $cooldownLabel"
                        } else {
                            "429 Cooldown (${effectiveCooldownSec}s)"
                        }
                        cur.copy(
                            isQuotaExhausted = false,
                            quotaExhaustedAt = 0L,
                            usedPercent = if (target == "antigravity") null else cur.usedPercent,
                            status = OAuthAccountStatus.RATE_LIMITED,
                            cooldownUntilMs = now + (effectiveCooldownSec * 1000L),
                            usageSummary = summary ?: defaultSummary,
                            isActive = false
                        )
                    }
                }
                accounts[fIdx] = updated
                failing = updated
            }
        }

        val providerList = accounts.withIndex().filter { canonicalProvider(it.value.provider) == target }
        val failPos = providerList.indexOfFirst { it.value.id == failingAccountId }
        val ordered = if (failPos >= 0) {
            providerList.drop(failPos + 1) + providerList.take(failPos)
        } else {
            providerList
        }

        var chosen: OAuthAccount? = null
        for ((origIdx, acc) in ordered) {
            if (acc.id in excludedAccountIds) continue
            val cooldownExpired = acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > 0L && now >= acc.cooldownUntilMs
            val exhaustionExpired = acc.isQuotaExhausted &&
                ((acc.quotaResetAtMs > 0L && now >= acc.quotaResetAtMs) || (acc.quotaResetAtMs <= 0L && now - acc.quotaExhaustedAt > 3600_000L))
            if (cooldownExpired || exhaustionExpired) {
                accounts[origIdx] = acc.copy(
                    status = OAuthAccountStatus.HEALTHY,
                    cooldownUntilMs = 0L,
                    isQuotaExhausted = false,
                    quotaExhaustedAt = 0L
                )
            }
            val currentState = accounts[origIdx]
            if ((currentState.status == OAuthAccountStatus.HEALTHY || currentState.status == OAuthAccountStatus.UNKNOWN) &&
                !currentState.isQuotaExhausted &&
                currentState.accessToken.isNotBlank()
            ) {
                chosen = currentState
                break
            }
        }

        if (chosen != null) {
            setActiveAccount(target, chosen.id)
            chosen = accounts.firstOrNull { it.id == chosen.id }
        } else {
            if (failing != null && providerList.none { accounts[it.index].isActive }) {
                val restoreIdx = accounts.indexOfFirst { it.id == failing.id }
                if (restoreIdx >= 0) accounts[restoreIdx] = accounts[restoreIdx].copy(isActive = true)
            }
            saveToDisk()
        }
        return Pair(failing, chosen)
    }

    @Synchronized
    fun getNextAvailableAccount(provider: String): OAuthAccount? {
        val target = canonicalProvider(provider)
        val now = System.currentTimeMillis()

        // Reset quota for accounts that have passed the cooldown window (e.g. 1 hour)
        for (i in accounts.indices) {
            val acc = accounts[i]
            if (canonicalProvider(acc.provider) == target && acc.isQuotaExhausted) {
                // If it's Antigravity and was marked with stale or null project, auto-recover immediately
                val isStaleAntigravityExhaustion = target == "antigravity" && (acc.projectId == null || acc.projectId == AntigravityManager.FALLBACK_PROJECT)
                if (isStaleAntigravityExhaustion || (now - acc.quotaExhaustedAt > 3600_000L)) {
                    accounts[i] = acc.copy(
                        isQuotaExhausted = false,
                        quotaExhaustedAt = 0L
                    )
                }
            }
        }

        var available = accounts.firstOrNull { 
            canonicalProvider(it.provider) == target && !it.isQuotaExhausted 
        }

        // If target is antigravity and all accounts were marked exhausted, allow testing the active account
        if (available == null && target == "antigravity") {
            val fallback = accounts.firstOrNull { canonicalProvider(it.provider) == target && it.isActive }
                ?: accounts.firstOrNull { canonicalProvider(it.provider) == target }
            if (fallback != null) {
                available = fallback.copy(isQuotaExhausted = false, quotaExhaustedAt = 0L)
                val fIdx = accounts.indexOfFirst { it.id == fallback.id }
                if (fIdx >= 0) accounts[fIdx] = available
                saveToDisk()
            }
        }

        if (available != null && !available.isActive) {
            setActiveAccount(target, available.id)
        }
        return available
    }

    private fun migrateSingleKeyStoreAccountsIfNeeded() {
        val oauthCandidates = listOf("antigravity", "openai")
        var migrated = false
        for (prov in oauthCandidates) {
            if (accounts.any { canonicalProvider(it.provider) == prov }) continue
            val token = SecureKeyStore.getProviderApiKey(appContext, prov)?.trim().orEmpty()
            if (token.isBlank()) continue
            val isLikelyOAuth = when (prov) {
                "openai" -> token.startsWith("ey") || token.length > 120
                else -> true
            }
            if (isLikelyOAuth) {
                val acc = OAuthAccount(
                    provider = prov,
                    email = "Account 1",
                    plan = "Connected",
                    accessToken = token,
                    isActive = true
                )
                SecureKeyStore.putEncryptedSecret("oauth_acc_access_${acc.id}", token, appContext)
                accounts.add(acc)
                migrated = true
            }
        }
        if (migrated) {
            saveToDisk()
        }
    }

    private fun loadFromDisk() {
        accounts.clear()
        // Auto-cleanup any stale dummy "public" OpenCode free key left in SecureKeyStore
        for (alias in providerAliases("opencode")) {
            val saved = SecureKeyStore.getProviderApiKey(appContext, alias)?.trim().orEmpty()
            if (saved.equals("public", ignoreCase = true)) {
                SecureKeyStore.clearProviderApiKey(alias)
            }
        }
        if (!accountsFile.exists()) return
        try {
            val text = accountsFile.readText()
            val arr = JSONArray(text)
            var migrated = false
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.has("accessToken") || obj.has("refreshToken")) {
                    migrated = true
                }
                var acc = OAuthAccount.fromJson(obj, appContext)
                val canonProv = canonicalProvider(acc.provider)
                // Remove non-OAuth / broken OpenRouter or Qwen entries from the Accounts Hub (keep OpenCode!)
                if (canonProv == "openrouter" || canonProv == "qwen") {
                    SecureKeyStore.removeEncryptedSecret("oauth_acc_access_${acc.id}", appContext)
                    SecureKeyStore.removeEncryptedSecret("oauth_acc_refresh_${acc.id}", appContext)
                    migrated = true
                    continue
                }
                // Auto-recover OpenCode accounts from any stale local cooldown/error traps (429-only switching)
                if (canonProv == "opencode") {
                    val now = System.currentTimeMillis()
                    if (acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED ||
                        (acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs <= now)
                    ) {
                        acc = acc.copy(
                            isQuotaExhausted = false,
                            quotaExhaustedAt = 0L,
                            cooldownUntilMs = 0L,
                            status = OAuthAccountStatus.HEALTHY,
                            usageSummary = "Ready · Switches only on HTTP 429"
                        )
                        migrated = true
                    }
                }
                // Auto-recover Antigravity accounts from any stale persisted quota/exhausted/unknown/0% state
                if (canonProv == "antigravity") {
                    val now = System.currentTimeMillis()
                    var needsUpdate = false
                    var updated = acc
                    val activeCooldown = updated.status == OAuthAccountStatus.RATE_LIMITED && updated.cooldownUntilMs > now
                    val staleSummary = updated.usageSummary.isBlank() ||
                        updated.usageSummary.contains("Quota", ignoreCase = true) ||
                        updated.usageSummary.contains("Tap Refresh", ignoreCase = true) ||
                        updated.usageSummary.contains("0%")
                    if (!activeCooldown && (
                        updated.isQuotaExhausted ||
                            updated.status == OAuthAccountStatus.EXHAUSTED ||
                            updated.status == OAuthAccountStatus.UNKNOWN ||
                            updated.status == OAuthAccountStatus.RATE_LIMITED ||
                            updated.usedPercent != null ||
                            staleSummary
                        )
                    ) {
                        updated = updated.copy(
                            isQuotaExhausted = false,
                            quotaExhaustedAt = 0L,
                            quotaResetAtMs = 0L,
                            usedPercent = null,
                            cooldownUntilMs = 0L,
                            status = OAuthAccountStatus.HEALTHY,
                            usageSummary = ANTIGRAVITY_READY_SUMMARY
                        )
                        needsUpdate = true
                    }
                    if (updated.projectId == "rising-fact-p41fc" || updated.projectId.isNullOrBlank()) {
                        updated = updated.copy(projectId = "aicode-consumers")
                        needsUpdate = true
                    }
                    if (needsUpdate) {
                        acc = updated
                        migrated = true
                    }
                }
                accounts.add(acc)
            }
            if (migrated) {
                saveToDisk()
            }
            // Sync all active accounts into SecureKeyStore immediately
            for (acc in accounts.filter { it.isActive }) {
                syncActiveAccountWithKeyStore(acc)
            }
        } catch (_: Exception) {}
    }

    private fun saveToDisk() {
        try {
            val arr = JSONArray()
            for (acc in accounts) {
                val encAccess = SecureKeyStore.getEncryptedCiphertext("oauth_acc_access_${acc.id}", appContext)
                    ?: acc.encryptedAccessToken
                val encRefresh = if (acc.refreshToken.isNotBlank()) {
                    SecureKeyStore.getEncryptedCiphertext("oauth_acc_refresh_${acc.id}", appContext)
                        ?: acc.encryptedRefreshToken
                } else ""
                arr.put(acc.toJson(encAccess, encRefresh))
            }
            accountsFile.writeText(arr.toString(2))
        } catch (_: Exception) {}
    }

    @Synchronized
    fun expireRateLimitCooldowns(): Int {
        val now = System.currentTimeMillis()
        var cleared = 0
        for (i in accounts.indices) {
            val acc = accounts[i]
            if (acc.status == OAuthAccountStatus.RATE_LIMITED && (acc.cooldownUntilMs <= 0L || now >= acc.cooldownUntilMs)) {
                accounts[i] = acc.copy(
                    status = OAuthAccountStatus.HEALTHY,
                    cooldownUntilMs = 0L
                )
                cleared++
            }
        }
        if (cleared > 0) saveToDisk()
        return cleared
    }
}
