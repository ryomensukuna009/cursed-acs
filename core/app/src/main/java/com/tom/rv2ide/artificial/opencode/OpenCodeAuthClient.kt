package com.tom.rv2ide.artificial.opencode

import android.content.Context
import com.tom.rv2ide.artificial.models.ModelCatalogManager
import com.tom.rv2ide.artificial.providers.DiscoveredModel
import com.tom.rv2ide.artificial.providers.ModelCapabilities
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Native OpenCode v2 integration/OAuth/credential/model client.
 * Communicates directly with the local OpenCode HTTP API (`/api/integration`,
 * `/api/credential`, `/api/model`) — matching the AntiGem OpenCode integration protocol
 * without embedding any external runtime or requiring a paid API key for free models.
 */
class OpenCodeAuthClient private constructor(context: Context) {

    data class OAuthMethod(
        val id: String,
        val type: String,
        val label: String,
        val hasRequiredFormFields: Boolean = false
    )

    data class IntegrationInfo(
        val id: String,
        val name: String,
        val methods: List<OAuthMethod>,
        val connectedCount: Int
    ) {
        val preferredOAuthMethod: OAuthMethod?
            get() = methods.firstOrNull { it.type.equals("oauth", ignoreCase = true) }
    }

    data class OAuthAttempt(
        val integrationId: String,
        val attemptId: String,
        val url: String,
        val instructions: String,
        val mode: String,
        val paste: Boolean
    )

    sealed class OAuthAttemptStatus {
        object Pending : OAuthAttemptStatus()
        object Complete : OAuthAttemptStatus()
        data class Failed(val message: String) : OAuthAttemptStatus()
    }

    data class SavedCredential(
        val id: String,
        val integrationId: String,
        val label: String,
        val active: Boolean,
        val type: String,
        val email: String = "",
        val plan: String = ""
    )

    data class OpenCodeQuotaInfo(
        val remainingPercent: Int? = null,
        val usedPercent: Float? = null,
        val resetAtMs: Long = 0L,
        val cooldownUntilMs: Long = 0L,
        val isExhausted: Boolean = false,
        val isRateLimited: Boolean = false,
        val isAuthError: Boolean = false,
        val isFreeTierReady: Boolean = false,
        val statusText: String = "0 req today · Ready",
        val plan: String = "",
        val requestsToday: Int = 0,
        val tokensToday: Long = 0L
    )

    private val appContext = context.applicationContext ?: context
    private val engineMgr = OpenCodeEngineManager.getInstance(appContext)
    private val cachePrefs = appContext.getSharedPreferences("opencode_auth_cache_v1", Context.MODE_PRIVATE)
    private val quotaPrefs = appContext.getSharedPreferences("opencode_quota_state_v1", Context.MODE_PRIVATE)
    init {
        clearStaleFreeTierCooldownsOnStartup()
    }

    /**
     * Clears any persisted OpenCode cooldown/exhaustion lockouts on startup and cleans up
     * auto-spawned duplicate `Key 1 · st_...` pool entries copied from OAuth tokens.
     */
    fun clearStaleFreeTierCooldownsOnStartup() {
        runCatching {
            val allEntries = quotaPrefs.all
            if (allEntries.isNotEmpty()) {
                val editor = quotaPrefs.edit()
                var dirty = false
                for ((key, rawVal) in allEntries) {
                    if (!key.startsWith("q_")) continue
                    val raw = rawVal as? String
                    val obj = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
                    val plan = obj?.optString("plan", "")?.trim().orEmpty()
                    val status = obj?.optString("statusText", "").orEmpty()
                    val hasCooldownOrLock = obj == null ||
                        obj.optBoolean("isExhausted", false) ||
                        obj.optBoolean("isRateLimited", false) ||
                        obj.optLong("cooldownUntilMs", 0L) > 0L ||
                        obj.optLong("resetAtMs", 0L) > 0L ||
                        !plan.equals("Go", ignoreCase = true) ||
                        status.contains("Cooldown", ignoreCase = true) ||
                        status.contains("Limit", ignoreCase = true) ||
                        status.contains("auto-skipped", ignoreCase = true)
                    if (hasCooldownOrLock) {
                        editor.remove(key)
                        dirty = true
                    }
                }
                if (dirty) editor.apply()
            }
        }
        runCatching {
            val oauthReg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
            for (acc in oauthReg.getAccounts("opencode")) {
                if (acc.isQuotaExhausted ||
                    acc.cooldownUntilMs > 0L ||
                    acc.status == com.tom.rv2ide.artificial.auth.OAuthAccountStatus.RATE_LIMITED ||
                    acc.status == com.tom.rv2ide.artificial.auth.OAuthAccountStatus.EXHAUSTED
                ) {
                    oauthReg.unmarkQuotaExhausted(acc.id)
                }
            }
        }
        runCatching {
            val keyPool = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext)
            for (entry in keyPool.getKeys("opencode")) {
                val needsReset = entry.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.RATE_LIMITED ||
                    entry.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.EXHAUSTED ||
                    entry.cooldownUntilMs > 0L ||
                    entry.resetAtMs > 0L ||
                    entry.quotaSummary?.contains("Cooldown", ignoreCase = true) == true ||
                    entry.quotaSummary?.contains("Limit", ignoreCase = true) == true
                if (needsReset) {
                    keyPool.updateKeyQuota(
                        providerId = "opencode",
                        keyId = entry.id,
                        usedAmount = null,
                        limitAmount = null,
                        remainingAmount = null,
                        usedPercent = null,
                        quotaSummary = null,
                        isExhausted = false,
                        isInvalid = false,
                        resetAtMs = 0L,
                        forceClearExhaustion = true,
                        forceClearRateLimitCooldown = true
                    )
                }
            }
        }
        cleanupAutoSpawnedOAuthPoolKeys()
    }

    /**
     * Removes duplicate `Key 1 · st_...` pool entries that were auto-migrated from an OpenCode OAuth
     * token rather than added manually by the user. Standalone user-added keys remain untouched.
     */
    fun cleanupAutoSpawnedOAuthPoolKeys() {
        runCatching {
            val ocCreds = getCachedCredentials().filter { it.integrationId.equals("opencode", ignoreCase = true) }
            val oauthTokens = HashSet<String>()
            for (cred in ocCreds) {
                if (cred.type.equals("oauth", ignoreCase = true)) {
                    readOpenCodeAuthTokenFromDisk(cred.id)?.trim()?.takeIf { it.isNotBlank() }?.let { oauthTokens.add(it) }
                }
            }
            val oauthReg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
            for (acc in oauthReg.getAccounts("opencode")) {
                acc.accessToken.trim().takeIf { it.isNotBlank() }?.let { oauthTokens.add(it) }
            }
            val authFile = java.io.File(engineMgr.getEngineRootDir(), "xdg/data/opencode/auth.json")
            if (authFile.exists() && authFile.isFile) {
                runCatching {
                    val root = JSONObject(authFile.readText(Charsets.UTF_8))
                    val oc = root.optJSONObject("opencode")
                    if (oc != null && oc.optString("type", "oauth").equals("oauth", ignoreCase = true)) {
                        oc.optString("access").trim().takeIf { it.isNotBlank() }?.let { oauthTokens.add(it) }
                    }
                }
            }
            val hasOAuthSignIn = ocCreds.any { it.type.equals("oauth", ignoreCase = true) } ||
                oauthReg.getAccounts("opencode").isNotEmpty() ||
                oauthTokens.isNotEmpty()
            if (!hasOAuthSignIn) return@runCatching

            val storedSingle = com.tom.rv2ide.artificial.secrets.SecureKeyStore
                .getProviderApiKey(appContext, "opencode")
                ?.trim()
                .orEmpty()
            if (storedSingle.isNotBlank() && (storedSingle in oauthTokens || storedSingle.startsWith("st_"))) {
                com.tom.rv2ide.artificial.secrets.SecureKeyStore.removeProviderApiKey(appContext, "opencode")
            }

            val keyPool = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext)
            for (entry in keyPool.getKeys("opencode")) {
                val plain = keyPool.getPlaintextKey("opencode", entry.id)?.trim().orEmpty()
                val isAutoSpawnedOAuthCopy = plain.isNotBlank() && (
                    plain in oauthTokens ||
                        (entry.label == "Key 1" && plain.startsWith("st_"))
                    )
                if (isAutoSpawnedOAuthCopy) {
                    keyPool.removeKey("opencode", entry.id)
                }
            }
        }
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }
    private val http = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    companion object {
        @Volatile
        private var instance: OpenCodeAuthClient? = null

        @Synchronized
        fun getInstance(context: Context): OpenCodeAuthClient {
            return instance ?: OpenCodeAuthClient(context).also { instance = it }
        }

        private val OPENCODE_PROVIDER_IDS = setOf(
            "opencode",
            "opencode_zen",
            "opencode-zen",
            "opencode_native",
            "opencode-native",
            "opencode_free",
            "opencode-free",
            "cursed-proxy"
        )

        /**
         * Returns true whenever [providerId] or [modelId] belongs to OpenCode / Zen (including `*-free` models).
         * Used across UI and runtime dispatchers to enforce strict OpenCode-only engine lock.
         */
        fun isOpenCodeProviderOrModel(providerId: String?, modelId: String? = null): Boolean {
            val p = providerId?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (p in OPENCODE_PROVIDER_IDS) return true
            val m = modelId?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
            if (m.isEmpty()) return false
            if (m.startsWith("opencode/") ||
                m.startsWith("opencode_zen/") ||
                m.startsWith("opencode-zen/") ||
                m.startsWith("cursed-proxy/")
            ) {
                return true
            }
            val bare = m.substringAfterLast('/')
            return (!m.contains('/') || m.startsWith("opencode/")) &&
                (bare.endsWith("-free") || bare == "big-pickle" || bare == "gpt-5-nano")
        }

        /**
         * Matches HTTP 429, hosted free-tier usage limits, Go subscription upsells,
         * quota/rate limits, and "Invalid credential" responses returned by hosted OpenCode models.
         */
        fun isFreeTierOrQuotaLimitError(errMsg: String?, isOpenCodeContext: Boolean = true): Boolean {
            if (errMsg.isNullOrBlank()) return false
            val l = errMsg.lowercase(java.util.Locale.ROOT)
            val quotaOrRate =
                l.contains("429") ||
                l.contains("free usage limit reached") ||
                l.contains("freeusagelimit") ||
                l.contains("freetiererror") ||
                l.contains("free_tier") ||
                l.contains("subscribe to opencode go") ||
                l.contains("usage limit reached") ||
                l.contains("quota exceeded") ||
                l.contains("quota_exceeded") ||
                l.contains("insufficient_quota") ||
                l.contains("quota exhausted") ||
                l.contains("quota") ||
                l.contains("rate limit") ||
                l.contains("rate_limit") ||
                l.contains("too many requests") ||
                l.contains("credits exhausted") ||
                l.contains("credits") ||
                l.contains("402")
            val invalidCred = isOpenCodeContext && (
                l.contains("invalid credential") ||
                l.contains("invalid_credential") ||
                l.contains("401") ||
                l.contains("403") ||
                l.contains("unauthorized") ||
                l.contains("token expired") ||
                l.contains("invalid api key")
            )
            return quotaOrRate || invalidCred
        }

        /**
         * Returns true when [errMsg] indicates hosted free-tier or account quota exhaustion that
         * should immediately trigger persisted EXHAUSTED / Limit Reached cooldown + account switch.
         */
        fun isFreeTierExhaustionError(errMsg: String?, isOpenCodeHostedModel: Boolean = true): Boolean {
            if (errMsg.isNullOrBlank()) return false
            val l = errMsg.lowercase(java.util.Locale.ROOT)
            return l.contains("free usage limit reached") ||
                l.contains("freeusagelimit") ||
                l.contains("freetiererror") ||
                l.contains("subscribe to opencode go") ||
                l.contains("usage limit reached") ||
                l.contains("quota exceeded") ||
                l.contains("quota_exceeded") ||
                l.contains("insufficient_quota") ||
                l.contains("quota exhausted") ||
                l.contains("credits exhausted") ||
                l.contains("402") ||
                (isOpenCodeHostedModel && (l.contains("invalid credential") || l.contains("invalid_credential")))
        }

        /**
         * Default persisted cooldown for exhausted OpenCode free-tier accounts:
         * 5 hours rolling or next UTC midnight, whichever is sooner.
         */
        fun computeDefaultExhaustionResetAtMs(nowMs: Long = System.currentTimeMillis()): Long {
            val fiveHoursLater = nowMs + 5L * 3600L * 1000L
            val utcNow = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneOffset.UTC)
            val nextUtcMidnight = utcNow.toLocalDate()
                .plusDays(1)
                .atStartOfDay(java.time.ZoneOffset.UTC)
                .toInstant()
                .toEpochMilli()
            return minOf(fiveHoursLater, nextUtcMidnight)
        }
    }

    private suspend fun serverAuth(): Pair<OpenCodeEngineManager.RunningServer, String> {
        val activeProj = runCatching { SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
        val srv = engineMgr.ensureServerRunning(modelId = "default", workspaceDir = activeProj)
        return Pair(srv, Credentials.basic("opencode", srv.password))
    }

    private fun extractDetailedError(raw: String, code: Int): String {
        val base = runCatching {
            val obj = JSONObject(raw)
            val errObj = obj.optJSONObject("error")
            val msg = errObj?.optString("message", "").orEmpty().ifBlank { obj.optString("message", "") }.trim()
            val cause = errObj?.optString("cause", "").orEmpty()
                .ifBlank { obj.optString("cause", "") }
                .ifBlank { obj.optString("detail", "") }
                .trim()
            when {
                msg.isNotBlank() && cause.isNotBlank() && !msg.contains(cause) -> "$msg ($cause)"
                msg.isNotBlank() -> msg
                cause.isNotBlank() -> cause
                else -> ""
            }
        }.getOrNull().orEmpty().ifBlank {
            raw.trim().take(260).ifBlank { "HTTP $code" }
        }
        val looksTransport = base.contains("transport", ignoreCase = true) ||
            base.contains("connect", ignoreCase = true) ||
            base.contains("tls", ignoreCase = true) ||
            base.contains("ssl", ignoreCase = true) ||
            base.contains("fetch", ignoreCase = true)
        if (looksTransport) {
            val logTail = engineMgr.getRecentServerLogs(6)
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .lastOrNull {
                    it.contains("error", ignoreCase = true) ||
                        it.contains("fail", ignoreCase = true) ||
                        it.contains("ssl", ignoreCase = true) ||
                        it.contains("cert", ignoreCase = true) ||
                        it.contains("dns", ignoreCase = true) ||
                        it.contains("proxy", ignoreCase = true) ||
                        it.contains("opencode.ai", ignoreCase = true)
                }
            if (!logTail.isNullOrBlank() && !base.contains(logTail)) {
                return "$base — $logTail"
            }
        }
        return base
    }

    private suspend fun requestJson(
        method: String,
        path: String,
        bodyJson: JSONObject? = null
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        runCatching {
            val (srv, auth) = serverAuth()
            val rb = when {
                bodyJson != null -> bodyJson.toString().toRequestBody(jsonType)
                method == "POST" || method == "PUT" || method == "PATCH" -> "{}".toRequestBody(jsonType)
                else -> null
            }
            val req = Request.Builder()
                .url("${srv.baseUrl}/api$path")
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .method(method, rb)
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    error(extractDetailedError(raw, resp.code))
                }
                if (raw.isBlank()) JSONObject() else JSONObject(raw)
            }
        }
    }

    suspend fun fetchIntegrations(): Result<List<IntegrationInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            var dataArr = JSONArray()
            for (attempt in 0 until 8) {
                val obj = requestJson("GET", "/integration").getOrThrow()
                val arr = obj.optJSONArray("data")
                if (arr != null && arr.length() > 0) {
                    dataArr = arr
                    break
                }
                if (attempt < 7) delay(450)
            }
            val out = mutableListOf<IntegrationInfo>()
            for (i in 0 until dataArr.length()) {
                val item = dataArr.optJSONObject(i) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty()) continue
                val name = item.optString("name", id).ifBlank { id }
                val methodsArr = item.optJSONArray("methods") ?: JSONArray()
                val methods = mutableListOf<OAuthMethod>()
                for (m in 0 until methodsArr.length()) {
                    val mObj = methodsArr.optJSONObject(m) ?: continue
                    val mType = mObj.optString("type").trim()
                    val mId = mObj.optString("id", mType).ifBlank { mType }
                    val mLabel = mObj.optString("label", mId).ifBlank { mId }
                    val formArr = mObj.optJSONArray("form")
                    var reqFields = false
                    if (formArr != null) {
                        for (f in 0 until formArr.length()) {
                            val fo = formArr.optJSONObject(f) ?: continue
                            if (fo.optBoolean("required", false) && fo.optString("default", "").isBlank()) {
                                reqFields = true
                            }
                        }
                    }
                    methods.add(OAuthMethod(id = mId, type = mType, label = mLabel, hasRequiredFormFields = reqFields))
                }
                val conns = item.optJSONArray("connections")?.length() ?: 0
                out.add(IntegrationInfo(id = id, name = name, methods = methods, connectedCount = conns))
            }
            out.sortedWith(
                compareByDescending<IntegrationInfo> { it.id == "opencode" }
                    .thenByDescending { it.id == "openai" }
                    .thenByDescending { it.id == "github-copilot" }
                    .thenByDescending { it.id == "google-ai-plan" }
                    .thenByDescending { it.id == "xai" }
                    .thenBy { it.name.lowercase() }
            )
        }
    }

    suspend fun startOAuth(
        integrationId: String,
        methodId: String,
        label: String? = null
    ): Result<OAuthAttempt> {
        val body = JSONObject().apply {
            put("methodID", methodId)
            label?.trim()?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
        }
        return requestJson("POST", "/integration/${encodePath(integrationId)}/connect/oauth", body).mapCatching { root ->
            val d = root.optJSONObject("data") ?: root
            val attemptId = d.optString("attemptID").trim()
            if (attemptId.isEmpty()) error("OpenCode did not return an OAuth attemptID")
            OAuthAttempt(
                integrationId = integrationId,
                attemptId = attemptId,
                url = d.optString("url").trim(),
                instructions = d.optString("instructions").trim(),
                mode = d.optString("mode", "auto").ifBlank { "auto" },
                paste = d.optBoolean("paste", false)
            )
        }
    }

    suspend fun pollOAuthStatus(integrationId: String, attemptId: String): Result<OAuthAttemptStatus> {
        return requestJson("GET", "/integration/${encodePath(integrationId)}/connect/oauth/${encodePath(attemptId)}").map { root ->
            val d = root.optJSONObject("data") ?: root
            when (d.optString("status").lowercase()) {
                "complete" -> {
                    runCatching { fetchCredentials() }
                    OAuthAttemptStatus.Complete
                }
                "failed" -> OAuthAttemptStatus.Failed(d.optString("message").ifBlank { "Sign-in failed" })
                else -> OAuthAttemptStatus.Pending
            }
        }
    }

    suspend fun completeOAuth(integrationId: String, attemptId: String, code: String): Result<Unit> {
        val body = JSONObject().put("code", code.trim())
        return requestJson("POST", "/integration/${encodePath(integrationId)}/connect/oauth/${encodePath(attemptId)}/complete", body).map {
            runCatching { fetchCredentials() }
        }
    }

    suspend fun cancelOAuth(integrationId: String, attemptId: String): Result<Unit> {
        return requestJson("DELETE", "/integration/${encodePath(integrationId)}/connect/oauth/${encodePath(attemptId)}").map { }
    }

    suspend fun connectApiKey(integrationId: String, apiKey: String, label: String? = null): Result<Unit> {
        val body = JSONObject().apply {
            put("key", apiKey.trim())
            label?.trim()?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
        }
        return requestJson("POST", "/integration/${encodePath(integrationId)}/connect/key", body).map {
            runCatching { fetchCredentials() }
        }
    }

    fun getCachedCredentials(): List<SavedCredential> {
        val raw = cachePrefs.getString("saved_credentials_json", null)?.trim()
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").trim()
                if (id.isEmpty()) return@mapNotNull null
                SavedCredential(
                    id = id,
                    integrationId = o.optString("integrationId", "opencode"),
                    label = o.optString("label", "Account"),
                    active = o.optBoolean("active", false),
                    type = o.optString("type", "oauth"),
                    email = o.optString("email", ""),
                    plan = o.optString("plan", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveCachedCredentials(creds: List<SavedCredential>) {
        val arr = JSONArray()
        for (c in creds) {
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("integrationId", c.integrationId)
                put("label", c.label)
                put("active", c.active)
                put("type", c.type)
                put("email", c.email)
                put("plan", c.plan)
            })
        }
        cachePrefs.edit().putString("saved_credentials_json", arr.toString()).apply()
    }

    private fun formatDurationShort(msRemaining: Long): String {
        val sec = (msRemaining / 1000L).coerceAtLeast(1L)
        return when {
            sec >= 3600L -> "${sec / 3600L}h ${(sec % 3600L) / 60L}m"
            sec >= 60L -> "${sec / 60L}m"
            else -> "${sec}s"
        }
    }

    private fun currentUtcDayKey(): String {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return sdf.format(java.util.Date())
    }

    private fun startOfUtcDayMs(): Long {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun formatCompactTokens(tokens: Long): String {
        return com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.formatCompactTokens(tokens)
    }

    fun resolveActiveCredentialId(): String {
        val regTarget = runCatching {
            com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext).getGlobalActiveTargetKey()
        }.getOrNull().orEmpty()
        if (regTarget.startsWith("oauth:")) {
            val id = regTarget.removePrefix("oauth:").trim()
            if (id.isNotEmpty()) return id
        }
        if (regTarget.startsWith("key:")) {
            val id = regTarget.removePrefix("key:").trim()
            if (id.isNotEmpty()) return "key_$id"
        }
        val activeCred = getCachedCredentials()
            .firstOrNull { it.integrationId.equals("opencode", ignoreCase = true) && it.active }
            ?: getCachedCredentials().firstOrNull { it.integrationId.equals("opencode", ignoreCase = true) }
        if (activeCred != null && activeCred.id.isNotBlank()) return activeCred.id
        val activeKey = runCatching {
            com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext).getActiveEntry("opencode")
        }.getOrNull()
        if (activeKey != null && activeKey.id.isNotBlank()) return "key_${activeKey.id}"
        return "builtin_free"
    }

    fun recordCredentialTurnUsage(
        credId: String? = null,
        requestsDelta: Int = 1,
        tokensDelta: Long = 0L
    ) {
        val targetId = credId?.takeIf { it.isNotBlank() } ?: resolveActiveCredentialId()
        val day = currentUtcDayKey()
        val dayKey = "usage_day_$targetId"
        val reqKey = "usage_req_$targetId"
        val tokKey = "usage_tok_$targetId"
        val prevDay = quotaPrefs.getString(dayKey, null)
        val prevReq = if (prevDay == day) quotaPrefs.getInt(reqKey, 0) else 0
        val prevTok = if (prevDay == day) quotaPrefs.getLong(tokKey, 0L) else 0L
        val nextReq = (prevReq + requestsDelta.coerceAtLeast(0)).coerceAtLeast(0)
        val nextTok = (prevTok + tokensDelta.coerceAtLeast(0L)).coerceAtLeast(0L)
        quotaPrefs.edit()
            .putString(dayKey, day)
            .putInt(reqKey, nextReq)
            .putLong(tokKey, nextTok)
            .apply()
    }

    private fun readRecordedLocalUsage(credId: String): Pair<Int, Long> {
        val day = currentUtcDayKey()
        val savedDay = quotaPrefs.getString("usage_day_$credId", null)
        if (savedDay != day) return 0 to 0L
        return quotaPrefs.getInt("usage_req_$credId", 0) to quotaPrefs.getLong("usage_tok_$credId", 0L)
    }

    fun readOpenCodeDbTodayUsage(): Pair<Int, Long> {
        val dbFile = java.io.File(engineMgr.getEngineRootDir(), "xdg/data/opencode/opencode.db")
        if (!dbFile.exists() || !dbFile.isFile || dbFile.length() == 0L) return 0 to 0L
        val dayStartMs = startOfUtcDayMs()
        val dayStartSec = dayStartMs / 1000L
        return runCatching {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                val tables = mutableSetOf<String>()
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                    while (c.moveToNext()) tables.add(c.getString(0).lowercase())
                }
                if ("message" !in tables) return@use 0 to 0L
                val cols = mutableSetOf<String>()
                db.rawQuery("PRAGMA table_info(message)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext() && nameIdx >= 0) {
                        cols.add(c.getString(nameIdx).lowercase())
                    }
                }
                val timeCol = listOf("time_created", "created_at", "timestamp", "updated_at")
                    .firstOrNull { it in cols }
                val hasDataCol = "data" in cols
                val selectCols = buildList {
                    if (timeCol != null) add(timeCol)
                    if (hasDataCol) add("data")
                    if ("role" in cols) add("role")
                }.ifEmpty { return@use 0 to 0L }
                val orderClause = if (timeCol != null) " ORDER BY $timeCol DESC LIMIT 400" else " LIMIT 400"
                var reqs = 0
                var toks = 0L
                db.rawQuery("SELECT ${selectCols.joinToString(",")} FROM message$orderClause", null).use { cur ->
                    val tIdx = timeCol?.let { cur.getColumnIndex(it) } ?: -1
                    val dIdx = if (hasDataCol) cur.getColumnIndex("data") else -1
                    val rIdx = cur.getColumnIndex("role")
                    while (cur.moveToNext()) {
                        val rawTime = if (tIdx >= 0 && !cur.isNull(tIdx)) cur.getLong(tIdx) else 0L
                        val tsMs = if (rawTime in 1L..10_000_000_000L) rawTime * 1000L else rawTime
                        if (tsMs > 0L && tsMs < dayStartMs) continue
                        val roleVal = if (rIdx >= 0 && !cur.isNull(rIdx)) cur.getString(rIdx).orEmpty() else ""
                        val dataStr = if (dIdx >= 0 && !cur.isNull(dIdx)) cur.getString(dIdx).orEmpty() else ""
                        val dataObj = if (dataStr.startsWith("{")) runCatching { JSONObject(dataStr) }.getOrNull() else null
                        val effectiveRole = roleVal.ifBlank { dataObj?.optString("role", "").orEmpty() }
                        val createdFromJson = dataObj?.optJSONObject("time")?.optLong("created", 0L) ?: 0L
                        val jsonMs = if (createdFromJson in 1L..10_000_000_000L) createdFromJson * 1000L else createdFromJson
                        if (tsMs == 0L && jsonMs > 0L && jsonMs < dayStartMs) continue
                        if (tsMs == 0L && jsonMs == 0L && rawTime < dayStartSec) continue
                        if (effectiveRole.equals("assistant", ignoreCase = true) || effectiveRole.isBlank()) {
                            val tokObj = dataObj?.optJSONObject("tokens")
                            if (tokObj != null) {
                                val inp = tokObj.optLong("input", 0L).coerceAtLeast(0L)
                                val out = tokObj.optLong("output", 0L).coerceAtLeast(0L)
                                val reas = tokObj.optLong("reasoning", 0L).coerceAtLeast(0L)
                                val total = tokObj.optLong("total", inp + out + reas).coerceAtLeast(inp + out + reas)
                                toks += total
                                if (total > 0L || effectiveRole.equals("assistant", ignoreCase = true)) reqs++
                            } else if (effectiveRole.equals("assistant", ignoreCase = true)) {
                                reqs++
                            }
                        }
                    }
                }
                reqs to toks
            }
        }.getOrDefault(0 to 0L)
    }

    private fun buildLiveUsageStatus(
        credId: String,
        planLabel: String,
        exportReq7d: Int = 0,
        exportTok7d: Long = 0L
    ): OpenCodeQuotaInfo {
        val (recReq, recTok) = readRecordedLocalUsage(credId)
        val isActiveOrFree = credId == "builtin_free" || credId == resolveActiveCredentialId()
        val (dbReq, dbTok) = if (isActiveOrFree) readOpenCodeDbTodayUsage() else (0 to 0L)
        val todayReq = maxOf(recReq, dbReq)
        val todayTok = maxOf(recTok, dbTok)
        val tierLabel = if (planLabel.equals("Go", ignoreCase = true)) "Go" else "Free"
        val status = if (todayReq > 0 || todayTok > 0L) {
            "$tierLabel · $todayReq req · ${formatCompactTokens(todayTok)} tok today"
        } else {
            "$tierLabel · Ready"
        }
        return OpenCodeQuotaInfo(
            remainingPercent = null,
            usedPercent = null,
            isFreeTierReady = true,
            statusText = status,
            plan = tierLabel,
            requestsToday = todayReq,
            tokensToday = todayTok
        )
    }

    /**
     * Formats honest live usage text for OpenCode accounts and keys:
     * - Active / Standby + `Free · X req · Yk tok today` or `Free · Ready`
     * - Preserves Go `5h / Weekly` allowance summary when Go allowance data is present
     */
    fun formatUsageDisplayLine(isActive: Boolean, info: OpenCodeQuotaInfo): String {
        val statePrefix = if (isActive) "Active" else "Standby"
        if (info.isAuthError) {
            return info.statusText.ifBlank { "Session expired" }
        }
        if (info.plan.equals("Go", ignoreCase = true) &&
            (info.remainingPercent != null || info.usedPercent != null) &&
            info.statusText.isNotBlank()
        ) {
            return "$statePrefix · ${info.statusText}"
        }
        return if (info.requestsToday > 0 || info.tokensToday > 0L) {
            "$statePrefix · Free · ${info.requestsToday} req · ${formatCompactTokens(info.tokensToday)} tok today"
        } else {
            "$statePrefix · Free · Ready"
        }
    }

    fun getCredentialQuotaInfo(credId: String): OpenCodeQuotaInfo {
        val raw = quotaPrefs.getString("q_$credId", null)?.trim()
        val (recReq, recTok) = readRecordedLocalUsage(credId)
        val isActiveOrFree = credId == "builtin_free" || credId == resolveActiveCredentialId()
        val (dbReq, dbTok) = if (isActiveOrFree) readOpenCodeDbTodayUsage() else (0 to 0L)
        val todayReq = maxOf(recReq, dbReq)
        val todayTok = maxOf(recTok, dbTok)

        if (raw.isNullOrBlank()) {
            return buildLiveUsageStatus(credId, "Free")
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull()
            ?: return buildLiveUsageStatus(credId, "Free")

        val isAuthError = obj.optBoolean("isAuthError", false)
        val plan = obj.optString("plan", "")
        val baseStatus = obj.optString("statusText", "")
        if (isAuthError) {
            return OpenCodeQuotaInfo(
                isAuthError = true,
                statusText = baseStatus.ifBlank { "Session expired" },
                plan = plan,
                requestsToday = todayReq,
                tokensToday = todayTok
            )
        }

        // Only preserve real OpenCode Go allowance percentages; never return cooldowns or guessed caps for Free tier
        val isGoPlan = plan.equals("Go", ignoreCase = true)
        val remPct = if (isGoPlan && obj.has("remainingPercent") && !obj.isNull("remainingPercent")) obj.optInt("remainingPercent") else null
        val usedPct = if (isGoPlan && obj.has("usedPercent") && !obj.isNull("usedPercent")) obj.optDouble("usedPercent").toFloat().coerceIn(0f, 1f) else null
        val resetAt = if (isGoPlan) obj.optLong("resetAtMs", 0L) else 0L

        if (!isGoPlan || (remPct == null && usedPct == null)) {
            if (obj.optBoolean("isRateLimited", false) ||
                obj.optBoolean("isExhausted", false) ||
                obj.optLong("cooldownUntilMs", 0L) > 0L
            ) {
                clearCredentialCooldown(credId)
            }
            return buildLiveUsageStatus(credId, "Free")
        }

        val now = System.currentTimeMillis()
        val resetNote = if (resetAt > now) " · Resets in ${formatDurationShort(resetAt - now)}" else ""
        val statusText = when {
            baseStatus.isNotBlank() && !baseStatus.contains("Cooldown", ignoreCase = true) && !baseStatus.contains("Limit reached", ignoreCase = true) -> baseStatus
            remPct != null -> "$remPct% Remaining (Go)$resetNote"
            else -> "Go · Ready"
        }
        return OpenCodeQuotaInfo(
            remainingPercent = remPct,
            usedPercent = usedPct,
            resetAtMs = resetAt,
            cooldownUntilMs = 0L,
            isExhausted = false,
            isRateLimited = false,
            isAuthError = false,
            isFreeTierReady = true,
            statusText = statusText,
            plan = "Go",
            requestsToday = todayReq,
            tokensToday = todayTok
        )
    }

    private fun saveCredentialQuotaState(credId: String, info: OpenCodeQuotaInfo) {
        val obj = JSONObject().apply {
            info.remainingPercent?.let { put("remainingPercent", it) }
            info.usedPercent?.let { put("usedPercent", it.toDouble()) }
            put("resetAtMs", info.resetAtMs)
            put("cooldownUntilMs", 0L)
            put("isExhausted", false)
            put("isRateLimited", false)
            put("isAuthError", info.isAuthError)
            put("isFreeTierReady", !info.isAuthError)
            put("statusText", info.statusText)
            put("plan", info.plan)
        }
        quotaPrefs.edit().putString("q_$credId", obj.toString()).apply()
    }

    fun markCredentialRateLimited(credId: String, cooldownSeconds: Long = 60L, summary: String? = null, resetAtMs: Long = 0L) {
        // Cooldown lockouts are disabled for OpenCode accounts; clear any stale state instead.
        clearCredentialCooldown(credId)
    }

    fun onRateLimitHeadersCaptured(
        token: String,
        telemetry: com.tom.rv2ide.artificial.transport.UnifiedTransportClient.RateLimitHeaderTelemetry
    ) {
        // Do not stamp OpenCode accounts with cooldowns or guessed percentages from transient headers.
    }

    fun markCredentialExhausted(credId: String, summary: String? = null, resetAtMs: Long = 0L) {
        // Cooldown lockouts are disabled for OpenCode accounts; clear any stale state instead.
        clearCredentialCooldown(credId)
    }

    fun markCredentialAuthError(credId: String, summary: String? = null) {
        saveCredentialQuotaState(
            credId,
            OpenCodeQuotaInfo(
                isAuthError = true,
                statusText = summary ?: "Session expired"
            )
        )
    }

    fun clearCredentialCooldown(credId: String) {
        quotaPrefs.edit().remove("q_$credId").apply()
    }

    private fun parseResetTimestampMs(rawReset: String?, retryAfterSeconds: Long?): Long? {
        val now = System.currentTimeMillis()
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return now + retryAfterSeconds * 1000L
        }
        val trimmed = rawReset?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val num = trimmed.toLongOrNull()
        if (num != null) {
            return when {
                num > 1_000_000_000_000L -> num
                num > 1_000_000_000L -> num * 1000L
                else -> now + num * 1000L
            }
        }
        runCatching {
            return java.time.Instant.parse(trimmed).toEpochMilli()
        }
        runCatching {
            return java.time.OffsetDateTime.parse(trimmed).toInstant().toEpochMilli()
        }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (pat in patterns) {
            val parsed = runCatching {
                val sdf = java.text.SimpleDateFormat(pat, java.util.Locale.US)
                if (pat.endsWith("'Z'")) sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                sdf.parse(trimmed)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    fun readOpenCodeAuthToken(credId: String? = null): String? = readOpenCodeAuthTokenFromDisk(credId)

    private fun readOpenCodeAuthTokenFromDisk(credId: String? = null): String? {
        if (!credId.isNullOrBlank()) {
            com.tom.rv2ide.artificial.secrets.SecureKeyStore
                .getEncryptedSecret("opencode_cred_access_$credId", appContext)
                ?.takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        val authFile = java.io.File(engineMgr.getEngineRootDir(), "xdg/data/opencode/auth.json")
        if (!authFile.exists() || !authFile.isFile) return null
        return runCatching {
            val root = JSONObject(authFile.readText(Charsets.UTF_8))
            val oc = root.optJSONObject("opencode") ?: return@runCatching null
            oc.optString("access").ifBlank { oc.optString("key") }.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private data class ParsedWindowQuota(
        val usedPercentDouble: Double,
        val resetAtMs: Long,
        val windowLabel: String
    )

    private fun parseOpenCodeUsagePayload(
        obj: JSONObject,
        credPlan: String
    ): OpenCodeQuotaInfo? {
        val data = obj.optJSONObject("data") ?: obj
        val opencodeObj = data.optJSONObject("opencode") ?: obj.optJSONObject("opencode")
        val allowanceObj = opencodeObj?.optJSONObject("allowance")
            ?: data.optJSONObject("allowance")
            ?: obj.optJSONObject("allowance")
        val goObj = data.optJSONObject("go")
            ?: obj.optJSONObject("go")
            ?: opencodeObj?.optJSONObject("go")
            ?: allowanceObj
        val usageRoot = data.optJSONObject("usage")
            ?: data.optJSONObject("quota")
            ?: goObj
            ?: usageOrFallback(allowanceObj, data)

        val detectedPlan = sequenceOf(
            data.optString("plan", ""),
            data.optString("tier", ""),
            data.optString("subscription_tier", ""),
            data.optString("go_tier", ""),
            data.optString("plan_type", ""),
            data.optJSONObject("subscription")?.optString("plan", "").orEmpty(),
            data.optJSONObject("subscription")?.optString("tier", "").orEmpty(),
            data.optJSONObject("workspace")?.optString("plan", "").orEmpty(),
            data.optJSONObject("user")?.optString("plan", "").orEmpty(),
            usageRoot.optString("plan", ""),
            usageRoot.optString("tier", ""),
            if (allowanceObj != null || (goObj != null && (goObj.optJSONObject("rolling") != null || goObj.optJSONObject("weekly") != null || goObj.optJSONObject("monthly") != null))) "Go" else "",
            credPlan
        ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }.orEmpty()

        fun extractResetMsFromObj(wObj: JSONObject): Long {
            val sec = sequenceOf(
                wObj.optLong("reset_after_seconds", -1L),
                wObj.optLong("resetAfterSeconds", -1L),
                wObj.optLong("reset_in_seconds", -1L),
                wObj.optLong("retry_after", -1L)
            ).firstOrNull { it > 0L }
            val rawAt = sequenceOf(
                wObj.optString("resetsAt", ""),
                wObj.optString("resets_at", ""),
                wObj.optString("resetAt", ""),
                wObj.optString("reset_at", "")
            ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
            return parseResetTimestampMs(rawAt, sec) ?: 0L
        }

        fun extractWindow(wObj: JSONObject?, label: String): ParsedWindowQuota? {
            if (wObj == null) return null
            val limitedFlag = wObj.optBoolean("limited", false) ||
                wObj.optBoolean("limit_reached", false) ||
                wObj.optBoolean("exhausted", false)
            val usedPctDirect = listOf("percent", "used_percent", "usedPercent", "usage_percent", "percent_used", "usagePercent")
                .firstNotNullOfOrNull { k ->
                    if (wObj.has(k) && !wObj.isNull(k)) wObj.optDouble(k, Double.NaN).takeIf { !it.isNaN() } else null
                }
            val remPctDirect = listOf("remaining_percent", "remainingPercent", "percent_remaining")
                .firstNotNullOfOrNull { k ->
                    if (wObj.has(k) && !wObj.isNull(k)) wObj.optDouble(k, Double.NaN).takeIf { !it.isNaN() } else null
                }
            val limit = listOf("limit", "quota", "max", "allowance")
                .firstNotNullOfOrNull { k ->
                    if (wObj.has(k) && !wObj.isNull(k)) wObj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it > 0.0 } else null
                }
            val used = listOf("used", "usage", "consumed", "current")
                .firstNotNullOfOrNull { k ->
                    if (wObj.has(k) && !wObj.isNull(k)) wObj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it >= 0.0 } else null
                }
            val remaining = listOf("remaining", "left", "available")
                .firstNotNullOfOrNull { k ->
                    if (wObj.has(k) && !wObj.isNull(k)) wObj.optDouble(k, Double.NaN).takeIf { !it.isNaN() && it >= 0.0 } else null
                }

            val computedUsedPct = when {
                limitedFlag -> 100.0
                usedPctDirect != null -> {
                    val v = if (usedPctDirect in 0.0..1.0 && usedPctDirect > 0.0 && wObj.has("fraction")) usedPctDirect * 100.0 else usedPctDirect
                    v.coerceIn(0.0, 100.0)
                }
                remPctDirect != null -> (100.0 - remPctDirect).coerceIn(0.0, 100.0)
                limit != null && used != null -> ((used / limit) * 100.0).coerceIn(0.0, 100.0)
                limit != null && remaining != null -> (((limit - remaining) / limit) * 100.0).coerceIn(0.0, 100.0)
                else -> null
            } ?: return null

            return ParsedWindowQuota(
                usedPercentDouble = computedUsedPct,
                resetAtMs = extractResetMsFromObj(wObj),
                windowLabel = label
            )
        }

        val windowsContainer = allowanceObj ?: goObj ?: usageRoot.optJSONObject("windows") ?: usageRoot.optJSONObject("rate_limit") ?: usageRoot
        val windowCandidates = listOfNotNull(
            extractWindow(windowsContainer.optJSONObject("rolling")
                ?: windowsContainer.optJSONObject("5h")
                ?: windowsContainer.optJSONObject("five_hour")
                ?: windowsContainer.optJSONObject("fiveHour")
                ?: windowsContainer.optJSONObject("hourly")
                ?: windowsContainer.optJSONObject("primary_window"), "5h"),
            extractWindow(windowsContainer.optJSONObject("weekly")
                ?: windowsContainer.optJSONObject("7d")
                ?: windowsContainer.optJSONObject("seven_day")
                ?: windowsContainer.optJSONObject("sevenDay")
                ?: windowsContainer.optJSONObject("secondary_window"), "Weekly"),
            extractWindow(windowsContainer.optJSONObject("monthly")
                ?: windowsContainer.optJSONObject("30d")
                ?: windowsContainer.optJSONObject("thirty_day")
                ?: windowsContainer.optJSONObject("thirtyDay"), "Monthly")
        )

        val primaryWindow = windowCandidates.maxByOrNull { it.usedPercentDouble }
            ?: allowanceObj?.let { extractWindow(it, "Go") }
            ?: extractWindow(usageRoot, "")
            ?: extractWindow(data, "")

        val limitReached = usageRoot.optBoolean("limit_reached", false) ||
            usageRoot.optBoolean("limited", false) ||
            usageRoot.optBoolean("exhausted", false) ||
            usageRoot.optBoolean("is_exhausted", false) ||
            (allowanceObj?.optBoolean("exhausted", false) == true) ||
            (allowanceObj?.optBoolean("limited", false) == true) ||
            (usageRoot.has("allowed") && !usageRoot.optBoolean("allowed", true))

        if (primaryWindow != null || limitReached) {
            val usedDouble = if (limitReached) 100.0 else (primaryWindow?.usedPercentDouble ?: 0.0)
            val remPct = (100.0 - usedDouble).toInt().coerceIn(0, 100)
            val usedFrac = (usedDouble / 100.0).toFloat().coerceIn(0f, 1f)
            val resetAt = primaryWindow?.resetAtMs?.takeIf { it > 0L } ?: extractResetMsFromObj(usageRoot)
            val now = System.currentTimeMillis()
            val resetSuffix = if (resetAt > now) " · Resets in ${formatDurationShort(resetAt - now)}" else ""
            val multiSummary = if (windowCandidates.isNotEmpty()) {
                windowCandidates.joinToString(" · ") { w ->
                    val r = (100.0 - w.usedPercentDouble).toInt().coerceIn(0, 100)
                    "${w.windowLabel}: $r%"
                }
            } else null
            val isExh = limitReached || remPct == 0
            val statusStr = if (isExh) {
                val cdPart = if (resetAt > now) "Cooldown ${formatDurationShort(resetAt - now)}" else "Cooldown active"
                "Limit reached · $cdPart"
            } else if (multiSummary != null) {
                val tag = detectedPlan.ifBlank { "Go" }
                "$tag · $multiSummary$resetSuffix"
            } else {
                val winTag = primaryWindow?.windowLabel?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
                "$remPct% Remaining ($winTag${detectedPlan.ifBlank { "Go" }})$resetSuffix"
            }
            return OpenCodeQuotaInfo(
                remainingPercent = remPct,
                usedPercent = usedFrac,
                resetAtMs = resetAt,
                cooldownUntilMs = if (isExh) (resetAt.takeIf { it > now } ?: computeDefaultExhaustionResetAtMs(now)) else 0L,
                isExhausted = isExh,
                statusText = statusStr,
                plan = detectedPlan.ifBlank { if (allowanceObj != null || windowCandidates.isNotEmpty()) "Go" else "" }
            )
        }
        return null
    }

    private fun usageOrFallback(first: JSONObject?, fallback: JSONObject): JSONObject = first ?: fallback

    private fun parseUsageExportSummary(raw: String): Pair<Int, Long>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return runCatching {
                val arr = if (trimmed.startsWith("[")) JSONArray(trimmed)
                else {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("data") ?: obj.optJSONArray("rows") ?: obj.optJSONArray("usage") ?: obj.optJSONArray("items")
                }
                if (arr != null) {
                    var reqs = 0
                    var toks = 0L
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val r = row.optInt("requests", row.optInt("count", 1)).coerceAtLeast(0)
                        val t = row.optLong("total_tokens", row.optLong("tokens", row.optLong("input_tokens", 0L) + row.optLong("output_tokens", 0L))).coerceAtLeast(0L)
                        reqs += r
                        toks += t
                    }
                    if (reqs > 0 || toks > 0L) reqs to toks else null
                } else {
                    val obj = JSONObject(trimmed)
                    val d = obj.optJSONObject("data") ?: obj
                    val r = d.optInt("requests", d.optInt("total_requests", 0)).coerceAtLeast(0)
                    val t = d.optLong("total_tokens", d.optLong("tokens", 0L)).coerceAtLeast(0L)
                    if (r > 0 || t > 0L) r to t else null
                }
            }.getOrNull()
        }
        // CSV fallback (header + rows)
        val lines = trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size < 2 || !lines[0].contains(',')) return null
        val headers = lines[0].split(',').map { it.trim().lowercase() }
        val reqIdx = headers.indexOfFirst { it.contains("request") || it == "count" }
        val tokIdx = headers.indexOfFirst { it == "total_tokens" || it == "tokens" }
        val inIdx = headers.indexOfFirst { it.contains("input") && it.contains("token") }
        val outIdx = headers.indexOfFirst { it.contains("output") && it.contains("token") }
        var reqs = 0
        var toks = 0L
        for (i in 1 until lines.size) {
            val cols = lines[i].split(',')
            reqs += if (reqIdx in cols.indices) cols[reqIdx].trim().toIntOrNull() ?: 1 else 1
            toks += when {
                tokIdx in cols.indices -> cols[tokIdx].trim().toLongOrNull() ?: 0L
                inIdx in cols.indices || outIdx in cols.indices -> {
                    (cols.getOrNull(inIdx)?.trim()?.toLongOrNull() ?: 0L) +
                        (cols.getOrNull(outIdx)?.trim()?.toLongOrNull() ?: 0L)
                }
                else -> 0L
            }
        }
        return if (reqs > 0 || toks > 0L) reqs to toks else null
    }

    suspend fun fetchLiveQuotaForCredential(
        cred: SavedCredential,
        manualRefresh: Boolean = false
    ): OpenCodeQuotaInfo = withContext(Dispatchers.IO) {
        val localInfo = getCredentialQuotaInfo(cred.id)
        val token = readOpenCodeAuthTokenFromDisk(cred.id)
        val now = System.currentTimeMillis()

        var saw429 = false
        var saw401 = false
        var saw403Or404 = false
        var sawFreeTierLimitInProbe = false
        var retryAfter429Sec: Long? = null
        var resetAt429Ms = 0L
        var detectedPlan = cred.plan
        var exportSummary7d: Pair<Int, Long>? = null
        var goAllowanceInfo: OpenCodeQuotaInfo? = null

        val shortHttp = http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

        // 1. Probe local running OpenCode V2 server `/api/experimental/usage/limits` (returns go.rolling/weekly/monthly or opencode.allowance)
        val runningInfo = engineMgr.getRunningServerIfAlive()
        if (runningInfo != null) {
            val localLimitsParsed = runCatching {
                val auth = Credentials.basic("opencode", runningInfo.password)
                val req = Request.Builder()
                    .url("${runningInfo.baseUrl}/api/experimental/usage/limits")
                    .header("Authorization", auth)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                shortHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty().trim()
                    if (!body.startsWith("{")) return@use null
                    parseOpenCodeUsagePayload(JSONObject(body), detectedPlan)
                }
            }.getOrNull()
            if (localLimitsParsed != null) {
                goAllowanceInfo = localLimitsParsed
            }
        }

        if (!token.isNullOrBlank()) {
            val usageEndpoints = listOf(
                "https://opencode.ai/inference/go/v1/usage",
                "https://opencode.ai/zen/go/v1/usage",
                "https://opencode.ai/console/api/go/status",
                "https://opencode.ai/console/api/v2/me",
                "https://opencode.ai/console/api/v2/usage/export?range=7d"
            )
            for (url in usageEndpoints) {
                runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $token")
                        .header("Accept", "application/json")
                        .get()
                        .build()
                    shortHttp.newCall(req).execute().use { resp ->
                        com.tom.rv2ide.artificial.transport.UnifiedTransportClient.captureRateLimitHeaders("opencode", resp, token, appContext)
                        when (resp.code) {
                            429 -> {
                                saw429 = true
                                val ra = resp.header("retry-after")?.trim()?.toLongOrNull()
                                if (ra != null && ra > 0L) retryAfter429Sec = ra
                                val rawReset = resp.header("x-ratelimit-reset-requests")
                                    ?: resp.header("x-ratelimit-reset")
                                parseResetTimestampMs(rawReset, ra)?.let { resetAt429Ms = it }
                                return@use
                            }
                            401 -> {
                                saw401 = true
                                return@use
                            }
                            403, 404 -> {
                                saw403Or404 = true
                                return@use
                            }
                        }
                        if (!resp.isSuccessful) return@use
                        val body = resp.body?.string().orEmpty().trim()
                        if (isFreeTierExhaustionError(body, true)) {
                            sawFreeTierLimitInProbe = true
                        }
                        if (url.contains("usage/export")) {
                            exportSummary7d = parseUsageExportSummary(body)
                            return@use
                        }
                        if (!body.startsWith("{")) return@use
                        val obj = JSONObject(body)
                        val dataObj = obj.optJSONObject("data") ?: obj
                        val metaPlan = sequenceOf(
                            dataObj.optString("plan", ""),
                            dataObj.optString("tier", ""),
                            dataObj.optString("plan_type", ""),
                            dataObj.optJSONObject("subscription")?.optString("plan", "").orEmpty(),
                            dataObj.optJSONObject("user")?.optString("plan", "").orEmpty()
                        ).firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                        if (!metaPlan.isNullOrBlank()) detectedPlan = metaPlan
                        if (goAllowanceInfo == null) {
                            goAllowanceInfo = parseOpenCodeUsagePayload(obj, detectedPlan)
                        }
                    }
                }
            }
        }

        val parsedGo = goAllowanceInfo
        if (parsedGo != null && parsedGo.plan.equals("Go", ignoreCase = true)) {
            val exportNote = exportSummary7d?.takeIf { it.first > 0 }?.let { (r7, t7) ->
                " · 7d: $r7 req/${formatCompactTokens(t7)}"
            }.orEmpty()
            val merged = if (exportNote.isNotEmpty()) {
                parsedGo.copy(
                    cooldownUntilMs = 0L,
                    isExhausted = false,
                    isRateLimited = false,
                    statusText = "${parsedGo.statusText}$exportNote"
                )
            } else {
                parsedGo.copy(cooldownUntilMs = 0L, isExhausted = false, isRateLimited = false)
            }
            saveCredentialQuotaState(cred.id, merged)
            return@withContext merged
        }

        if (saw401 && !saw403Or404 && !saw429 && !sawFreeTierLimitInProbe) {
            markCredentialAuthError(cred.id, "Session expired")
            return@withContext getCredentialQuotaInfo(cred.id)
        }

        val liveFreeInfo = buildLiveUsageStatus(
            credId = cred.id,
            planLabel = "Free",
            exportReq7d = exportSummary7d?.first ?: 0,
            exportTok7d = exportSummary7d?.second ?: 0L
        )
        clearCredentialCooldown(cred.id)
        return@withContext liveFreeInfo
    }

    suspend fun fetchBuiltinFreeQuota(): OpenCodeQuotaInfo = withContext(Dispatchers.IO) {
        val runningInfo = engineMgr.getRunningServerIfAlive()
        if (runningInfo != null) {
            val shortHttp = http.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()
            val limitsInfo = runCatching {
                val auth = Credentials.basic("opencode", runningInfo.password)
                val req = Request.Builder()
                    .url("${runningInfo.baseUrl}/api/experimental/usage/limits")
                    .header("Authorization", auth)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                shortHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else {
                        val body = resp.body?.string().orEmpty().trim()
                        if (body.startsWith("{")) parseOpenCodeUsagePayload(JSONObject(body), "Free") else null
                    }
                }
            }.getOrNull()
            if (limitsInfo != null && limitsInfo.plan.equals("Go", ignoreCase = true)) {
                saveCredentialQuotaState("builtin_free", limitsInfo)
                return@withContext limitsInfo
            }
        }
        clearCredentialCooldown("builtin_free")
        buildLiveUsageStatus("builtin_free", "Free")
    }

    fun getActiveCredentialFromPool(): SavedCredential? {
        val creds = getCachedCredentials().filter { it.integrationId.equals("opencode", ignoreCase = true) }
        return creds.firstOrNull { it.active } ?: creds.firstOrNull()
    }

    fun getOpenCodePoolSize(): Int {
        return getCachedCredentials().count { it.integrationId.equals("opencode", ignoreCase = true) }
    }

    private fun writeTokenIntoAuthStore(credId: String, token: String?, authType: String = "oauth") {
        if (token.isNullOrBlank()) return
        val authFile = java.io.File(engineMgr.getEngineRootDir(), "xdg/data/opencode/auth.json")
        runCatching {
            authFile.parentFile?.mkdirs()
            val root = if (authFile.exists() && authFile.isFile) {
                runCatching { JSONObject(authFile.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
            } else JSONObject()
            val existingOc = if (authType == "api") JSONObject() else (root.optJSONObject("opencode") ?: JSONObject())
            existingOc.put("access", token)
            existingOc.put("key", token)
            existingOc.put("type", authType)
            root.put("opencode", existingOc)
            val tmp = java.io.File(authFile.parentFile, "auth.json.tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(authFile)) {
                authFile.writeText(root.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        }
        if (authType == "oauth" && credId.isNotBlank()) {
            runCatching {
                com.tom.rv2ide.artificial.secrets.SecureKeyStore
                    .putEncryptedSecret("opencode_cred_access_$credId", token, appContext)
            }
        }
    }

    fun clearOpenCodeEntryFromAuthStore() {
        val authFile = java.io.File(engineMgr.getEngineRootDir(), "xdg/data/opencode/auth.json")
        if (!authFile.exists() || !authFile.isFile) return
        runCatching {
            val root = runCatching { JSONObject(authFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return
            if (!root.has("opencode")) return
            root.remove("opencode")
            val tmp = java.io.File(authFile.parentFile, "auth.json.tmp")
            tmp.writeText(root.toString(2), Charsets.UTF_8)
            if (!tmp.renameTo(authFile)) {
                authFile.writeText(root.toString(2), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun syncAuthStoreForActiveTarget(
        forceAnonymousFree: Boolean = false,
        modelId: String = "default",
        workspaceDir: java.io.File? = null
    ) {
        if (forceAnonymousFree) {
            clearOpenCodeEntryFromAuthStore()
            return
        }
        val regTarget = runCatching {
            com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext).getGlobalActiveTargetKey()
        }.getOrNull().orEmpty()

        when {
            regTarget == "builtin_free" -> {
                clearOpenCodeEntryFromAuthStore()
            }
            regTarget.startsWith("oauth:") -> {
                val credId = regTarget.removePrefix("oauth:").trim()
                val tok = readOpenCodeAuthTokenFromDisk(credId)
                    ?: runCatching {
                        com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
                            .getAccounts("opencode")
                            .firstOrNull { it.id == credId }
                            ?.accessToken
                    }.getOrNull()
                if (!tok.isNullOrBlank()) {
                    writeTokenIntoAuthStore(credId, tok, authType = "oauth")
                }
            }
            regTarget.startsWith("key:") -> {
                val keyId = regTarget.removePrefix("key:").trim()
                val poolMgr = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext)
                val key = poolMgr.getPlaintextKey("opencode", keyId)
                if (!key.isNullOrBlank()) {
                    writeTokenIntoAuthStore("", key, authType = "api")
                }
            }
            else -> {
                val activeCred = getActiveCredentialFromPool()
                val oauthTok = activeCred?.let { readOpenCodeAuthTokenFromDisk(it.id) }
                if (activeCred != null && !oauthTok.isNullOrBlank()) {
                    writeTokenIntoAuthStore(activeCred.id, oauthTok, authType = "oauth")
                    return
                }
                val regActive = runCatching {
                    com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
                        .getActiveAccount("opencode")
                }.getOrNull()
                if (regActive != null && regActive.accessToken.isNotBlank()) {
                    writeTokenIntoAuthStore(regActive.id, regActive.accessToken, authType = "oauth")
                    return
                }
                val poolPair = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
                    .getInstance(appContext)
                    .getActiveHealthyKey("opencode")
                if (poolPair != null && poolPair.second.isNotBlank()) {
                    writeTokenIntoAuthStore("", poolPair.second, authType = "api")
                    return
                }
                val singleKey = com.tom.rv2ide.artificial.secrets.SecureKeyStore
                    .getProviderApiKey(appContext, "opencode")
                    ?.takeIf { it.isNotBlank() }
                if (!singleKey.isNullOrBlank()) {
                    writeTokenIntoAuthStore("", singleKey, authType = "api")
                } else {
                    clearOpenCodeEntryFromAuthStore()
                }
            }
        }
    }

    fun syncCredentialAuthAndRules(
        credId: String,
        modelId: String = "default",
        workspaceDir: java.io.File? = null,
        reloadServer: Boolean = true
    ) {
        val tok = readOpenCodeAuthTokenFromDisk(credId)
        val cachedCred = getCachedCredentials().firstOrNull { it.id == credId }
        val authType = if (cachedCred?.type.equals("api", ignoreCase = true)) "api" else "oauth"
        writeTokenIntoAuthStore(credId, tok, authType = authType)
        com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
            .setGlobalActiveTarget("opencode", "oauth:$credId")
        val resolvedProj = workspaceDir
            ?: runCatching { SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
            ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
        if (reloadServer) {
            engineMgr.refreshConfigAndReloadIfAlive(modelId = modelId, workspaceDir = resolvedProj, providerId = "opencode")
        }
    }

    suspend fun rotateToNextHealthyCredential(
        failingCredId: String? = null,
        isExhausted: Boolean = false,
        isAuthError: Boolean = false,
        cooldownSeconds: Long = 60L,
        summary: String? = null,
        resetAtMs: Long = 0L,
        excludedIds: Set<String> = emptySet(),
        modelId: String = "default",
        workspaceDir: java.io.File? = null,
        reloadServer: Boolean = true
    ): Pair<SavedCredential?, SavedCredential?> = withContext(Dispatchers.IO) {
        val allCreds = (if (reloadServer) fetchCredentials().getOrNull() else null) ?: getCachedCredentials()
            .filter { it.integrationId.equals("opencode", ignoreCase = true) }
        val ocCreds = allCreds.filter { it.integrationId.equals("opencode", ignoreCase = true) }
        if (ocCreds.isEmpty()) return@withContext null to null

        val failing = if (!failingCredId.isNullOrBlank()) {
            ocCreds.firstOrNull { it.id == failingCredId }
        } else {
            val activeTarget = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
                .getGlobalActiveTargetKey()
            val targetId = activeTarget.removePrefix("oauth:").takeIf { activeTarget.startsWith("oauth:") }
            ocCreds.firstOrNull { it.id == targetId }
                ?: ocCreds.firstOrNull { it.active }
                ?: ocCreds.firstOrNull()
        }
        if (failing != null && isAuthError) {
            markCredentialAuthError(failing.id, summary)
        }

        val failIdx = failing?.let { f -> ocCreds.indexOfFirst { it.id == f.id } } ?: -1
        val ordered = if (failIdx >= 0) {
            ocCreds.drop(failIdx + 1) + ocCreds.take(failIdx)
        } else {
            ocCreds
        }

        // Never skip OpenCode accounts based on cooldowns or exhaustion flags; only skip explicitly excluded/auth-errored IDs.
        val nextHealthy = ordered.firstOrNull { cand ->
            if (cand.id == failing?.id || cand.id in excludedIds) return@firstOrNull false
            !getCredentialQuotaInfo(cand.id).isAuthError
        }
        if (nextHealthy != null) {
            val activated = activateCredential(
                id = nextHealthy.id,
                modelId = modelId,
                workspaceDir = workspaceDir,
                reloadServer = reloadServer
            ).isSuccess
            if (activated) {
                return@withContext failing to nextHealthy.copy(active = true)
            }
        }
        return@withContext failing to null
    }

    suspend fun fetchCredentials(): Result<List<SavedCredential>> = withContext(Dispatchers.IO) {
        requestJson("GET", "/credential").map { root ->
            val arr = root.optJSONArray("data") ?: JSONArray()
            val out = mutableListOf<SavedCredential>()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val id = c.optString("id").trim()
                if (id.isEmpty()) continue
                val valObj = c.optJSONObject("value")
                val metaObj = valObj?.optJSONObject("metadata")
                val credType = valObj?.optString("type").orEmpty().ifBlank { c.optString("type") }.ifBlank { "oauth" }
                val credEmail = metaObj?.optString("email").orEmpty().trim()
                val credPlan = metaObj?.optString("plan").orEmpty().ifBlank { metaObj?.optString("tier").orEmpty() }.trim()
                val token = valObj?.optString("access").orEmpty().ifBlank { valObj?.optString("key").orEmpty() }.trim()
                if (token.isNotBlank()) {
                    com.tom.rv2ide.artificial.secrets.SecureKeyStore
                        .putEncryptedSecret("opencode_cred_access_$id", token, appContext)
                }
                out.add(
                    SavedCredential(
                        id = id,
                        integrationId = c.optString("integrationID").trim(),
                        label = c.optString("label").ifBlank { "Account" },
                        active = c.optBoolean("active", false),
                        type = credType,
                        email = credEmail,
                        plan = credPlan
                    )
                )
            }
            saveCachedCredentials(out)
            cleanupAutoSpawnedOAuthPoolKeys()
            out
        }
    }

    suspend fun activateCredential(
        id: String,
        modelId: String = "default",
        workspaceDir: java.io.File? = null,
        reloadServer: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val serverResult = if (reloadServer && engineMgr.isReady()) {
            requestJson("POST", "/credential/${encodePath(id)}/activate").map { }
        } else {
            Result.success(Unit)
        }
        serverResult.map {
            val cached = getCachedCredentials()
            if (cached.isNotEmpty()) {
                saveCachedCredentials(cached.map { it.copy(active = it.id == id) })
            }
            if (reloadServer && readOpenCodeAuthTokenFromDisk(id).isNullOrBlank() && engineMgr.isReady()) {
                runCatching { fetchCredentials() }
            }
            syncCredentialAuthAndRules(id, modelId = modelId, workspaceDir = workspaceDir, reloadServer = reloadServer)
            val proj = workspaceDir
                ?: runCatching { SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
                ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
            engineMgr.markFreshSessionRequired(proj)
        }
    }

    suspend fun removeCredential(id: String): Result<Unit> =
        requestJson("DELETE", "/credential/${encodePath(id)}").map {
            val cached = getCachedCredentials()
            if (cached.isNotEmpty()) {
                saveCachedCredentials(cached.filterNot { it.id == id })
            }
            clearCredentialCooldown(id)
            com.tom.rv2ide.artificial.secrets.SecureKeyStore
                .removeEncryptedSecret("opencode_cred_access_$id", appContext)
            syncAuthStoreForActiveTarget()
        }

    private suspend fun requestAnyJson(paths: List<String>): JSONObject? = withContext(Dispatchers.IO) {
        for (p in paths) {
            val res = runCatching {
                val (srv, auth) = serverAuth()
                val req = Request.Builder()
                    .url("${srv.baseUrl}$p")
                    .header("Authorization", auth)
                    .header("Accept", "application/json")
                    .get()
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else {
                        val raw = resp.body?.string().orEmpty().trim()
                        when {
                            raw.startsWith("{") -> JSONObject(raw)
                            raw.startsWith("[") -> JSONObject().put("data", JSONArray(raw))
                            else -> null
                        }
                    }
                }
            }.getOrNull()
            if (res != null) return@withContext res
        }
        null
    }

    private fun extractOpenCodeModalities(obj: JSONObject?): List<String>? {
        if (obj == null) return null
        val capsObj = obj.optJSONObject("capabilities")
        val modObj = obj.optJSONObject("modalities")

        fun parseModalityContainer(raw: Any?): List<String>? {
            return when (raw) {
                is JSONArray -> {
                    val list = (0 until raw.length())
                        .mapNotNull { idx -> raw.optString(idx).trim().lowercase().takeIf { it.isNotBlank() } }
                    list.ifEmpty { listOf("text") }
                }
                is JSONObject -> {
                    val enabled = mutableListOf<String>()
                    val keys = raw.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (raw.optBoolean(k, false)) {
                            enabled.add(k.trim().lowercase())
                        }
                    }
                    if (enabled.isNotEmpty()) enabled else listOf("text")
                }
                else -> null
            }
        }

        val parsedModalities = parseModalityContainer(modObj?.opt("input"))
            ?: parseModalityContainer(capsObj?.opt("input"))
            ?: parseModalityContainer(obj.opt("input_modalities"))
            ?: parseModalityContainer(capsObj?.opt("input_modalities"))
            ?: parseModalityContainer(obj.opt("modalities"))
        if (parsedModalities != null) {
            return parsedModalities
        }

        // Never treat `attachment == true` alone as vision support (text-only models often accept file attachments).
        val explicitVision = when {
            capsObj?.has("vision") == true -> capsObj.optBoolean("vision", false)
            capsObj?.has("image") == true -> capsObj.optBoolean("image", false)
            obj.has("supports_vision") -> obj.optBoolean("supports_vision", false)
            obj.has("vision") -> obj.optBoolean("vision", false)
            else -> null
        }
        return when (explicitVision) {
            true -> listOf("text", "image")
            false -> listOf("text")
            null -> null
        }
    }

    private fun collectProviderMetadata(root: JSONObject?, metaByModelKey: MutableMap<String, JSONObject>) {
        if (root == null) return
        val containers = listOfNotNull(
            root.optJSONArray("all"),
            root.optJSONArray("providers"),
            root.optJSONArray("data"),
            root.optJSONObject("data")?.optJSONArray("all"),
            root.optJSONObject("data")?.optJSONArray("providers")
        )
        fun ingestProviderObj(provObj: JSONObject, fallbackProvId: String = "") {
            val pId = provObj.optString("id").ifBlank { provObj.optString("providerID") }.ifBlank { fallbackProvId }.trim().lowercase()
            if (pId.isNotBlank() && pId != "opencode") return
            val modelsObj = provObj.optJSONObject("models")
            if (modelsObj != null) {
                val keys = modelsObj.keys()
                while (keys.hasNext()) {
                    val mKey = keys.next()
                    val mObj = modelsObj.optJSONObject(mKey) ?: continue
                    val cleanKey = mKey.trim().lowercase().removePrefix("opencode/")
                    metaByModelKey[cleanKey] = mObj
                    val mId = mObj.optString("id").trim().lowercase().removePrefix("opencode/")
                    if (mId.isNotBlank()) metaByModelKey[mId] = mObj
                }
            }
            val modelsArr = provObj.optJSONArray("models")
            if (modelsArr != null) {
                for (i in 0 until modelsArr.length()) {
                    val mObj = modelsArr.optJSONObject(i) ?: continue
                    val mId = mObj.optString("id").ifBlank { mObj.optString("modelID") }.trim().lowercase().removePrefix("opencode/")
                    if (mId.isNotBlank()) metaByModelKey[mId] = mObj
                }
            }
        }
        for (arr in containers) {
            for (i in 0 until arr.length()) {
                val pObj = arr.optJSONObject(i) ?: continue
                ingestProviderObj(pObj)
            }
        }
        root.optJSONObject("opencode")?.let { ingestProviderObj(it, "opencode") }
        root.optJSONObject("data")?.optJSONObject("opencode")?.let { ingestProviderObj(it, "opencode") }
    }

    suspend fun fetchLiveModels(): Result<List<DiscoveredModel>> = withContext(Dispatchers.IO) {
        runCatching {
            var arr = JSONArray()
            for (attempt in 0 until 14) {
                val root = requestJson("GET", "/model").getOrThrow()
                val cand = root.optJSONArray("data")
                if (cand != null && cand.length() > 0) {
                    arr = cand
                    break
                }
                if (attempt < 13) delay(500)
            }
            val providerMetaByModel = HashMap<String, JSONObject>()
            val provRoot = requestAnyJson(listOf("/api/provider", "/provider"))
            collectProviderMetadata(provRoot, providerMetaByModel)
            val cfgProvRoot = requestAnyJson(listOf("/api/config/providers", "/config/providers"))
            collectProviderMetadata(cfgProvRoot, providerMetaByModel)

            val nowMs = System.currentTimeMillis()
            val catalog = runCatching { ModelCatalogManager.getInstance(appContext) }.getOrNull()
            val out = mutableListOf<DiscoveredModel>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val provId = m.optString("providerID").trim()
                if (provId.isNotBlank() && !provId.equals("opencode", ignoreCase = true)) continue
                val rawModelId = m.optString("modelID").ifBlank { m.optString("id") }.trim()
                if (rawModelId.isEmpty()) continue

                // Normalize built-in opencode models consistently without redundant `opencode/` prefix
                val fullId = if (provId.isBlank() || provId.equals("opencode", ignoreCase = true)) {
                    rawModelId.removePrefix("opencode/").removePrefix("OPENCODE/")
                } else {
                    "$provId/$rawModelId"
                }
                val normLookup = fullId.lowercase()
                val provMeta = providerMetaByModel[normLookup]
                val name = m.optString("name").ifBlank { provMeta?.optString("name").orEmpty() }.ifBlank { fullId }
                val capsObj = m.optJSONObject("capabilities") ?: provMeta?.optJSONObject("capabilities")
                val limitObj = m.optJSONObject("limit") ?: provMeta?.optJSONObject("limit")
                val costArr = m.optJSONArray("cost")
                val firstCost = costArr?.optJSONObject(0) ?: provMeta?.optJSONObject("cost")
                val inputCost = firstCost?.optDouble("input", -1.0)
                val outputCost = firstCost?.optDouble("output", -1.0)
                val isFree = (inputCost != null && inputCost == 0.0 && outputCost != null && outputCost == 0.0) ||
                    fullId.endsWith("-free", ignoreCase = true) ||
                    fullId == "big-pickle" ||
                    fullId == "gpt-5-nano"
                val ctxLen = limitObj?.optInt("context", 0)?.takeIf { it > 0 }
                val maxOut = limitObj?.optInt("output", 0)?.takeIf { it > 0 }

                // Prefer real provider/config modality metadata over local /api/model fallback
                val inMods = extractOpenCodeModalities(provMeta) ?: extractOpenCodeModalities(m)
                val supportsTools = capsObj?.optBoolean("tools", capsObj.optBoolean("toolcall", true)) ?: true
                val supportsReasoning = capsObj?.optBoolean("reasoning", false) ?: provMeta?.optBoolean("reasoning", false)

                val baseCaps = catalog?.inferCapabilities("opencode", fullId)
                val explicitVision = inMods?.any { it.equals("image", ignoreCase = true) || it.equals("vision", ignoreCase = true) }
                val effectiveInMods = inMods ?: baseCaps?.inputModalities
                val finalCaps = ModelCapabilities(
                    contextLength = ctxLen ?: baseCaps?.contextLength,
                    maxOutputTokens = maxOut ?: baseCaps?.maxOutputTokens,
                    inputModalities = effectiveInMods,
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = if (supportsTools) TriStateCapability.SUPPORTED else TriStateCapability.UNSUPPORTED,
                    supportsThinking = when {
                        supportsReasoning == true -> TriStateCapability.SUPPORTED
                        else -> baseCaps?.supportsThinking ?: TriStateCapability.UNKNOWN
                    },
                    pricingPromptPerToken = if (isFree) "0" else baseCaps?.pricingPromptPerToken,
                    pricingCompletionPerToken = if (isFree) "0" else baseCaps?.pricingCompletionPerToken
                )
                catalog?.registerModel(
                    providerId = "opencode",
                    modelId = fullId,
                    displayName = if (provId.isNotBlank() && !provId.equals("opencode", ignoreCase = true)) "$name ($provId)" else name,
                    supportsVision = explicitVision,
                    supportsReasoning = supportsReasoning == true,
                    supportsTools = supportsTools,
                    contextLength = ctxLen ?: baseCaps?.contextLength ?: 128000,
                    maxOutputTokens = maxOut ?: baseCaps?.maxOutputTokens ?: 32000
                )
                out.add(
                    DiscoveredModel(
                        providerId = "opencode",
                        id = fullId,
                        displayName = if (provId.isNotBlank() && !provId.equals("opencode", ignoreCase = true)) "$name ($provId)" else name,
                        ownedBy = provId.ifBlank { "opencode" },
                        capabilities = finalCaps,
                        discoveredAtMs = nowMs
                    )
                )
            }
            out.distinctBy { it.id }
        }
    }

    private fun encodePath(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
}
