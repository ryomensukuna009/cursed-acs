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
        val email: String = ""
    )

    private val appContext = context.applicationContext ?: context
    private val engineMgr = OpenCodeEngineManager.getInstance(appContext)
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
                "complete" -> OAuthAttemptStatus.Complete
                "failed" -> OAuthAttemptStatus.Failed(d.optString("message").ifBlank { "Sign-in failed" })
                else -> OAuthAttemptStatus.Pending
            }
        }
    }

    suspend fun completeOAuth(integrationId: String, attemptId: String, code: String): Result<Unit> {
        val body = JSONObject().put("code", code.trim())
        return requestJson("POST", "/integration/${encodePath(integrationId)}/connect/oauth/${encodePath(attemptId)}/complete", body).map { }
    }

    suspend fun cancelOAuth(integrationId: String, attemptId: String): Result<Unit> {
        return requestJson("DELETE", "/integration/${encodePath(integrationId)}/connect/oauth/${encodePath(attemptId)}").map { }
    }

    suspend fun connectApiKey(integrationId: String, apiKey: String, label: String? = null): Result<Unit> {
        val body = JSONObject().apply {
            put("key", apiKey.trim())
            label?.trim()?.takeIf { it.isNotEmpty() }?.let { put("label", it) }
        }
        return requestJson("POST", "/integration/${encodePath(integrationId)}/connect/key", body).map { }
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
                out.add(
                    SavedCredential(
                        id = id,
                        integrationId = c.optString("integrationID").trim(),
                        label = c.optString("label").ifBlank { "Account" },
                        active = c.optBoolean("active", false),
                        type = credType,
                        email = credEmail
                    )
                )
            }
            out
        }
    }

    suspend fun activateCredential(id: String): Result<Unit> =
        requestJson("POST", "/credential/${encodePath(id)}/activate").map { }

    suspend fun removeCredential(id: String): Result<Unit> =
        requestJson("DELETE", "/credential/${encodePath(id)}").map { }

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
            val nowMs = System.currentTimeMillis()
            val catalog = runCatching { ModelCatalogManager.getInstance(appContext) }.getOrNull()
            val out = mutableListOf<DiscoveredModel>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val provId = m.optString("providerID").trim()
                if (provId.isNotBlank() && !provId.equals("opencode", ignoreCase = true)) continue
                val rawModelId = m.optString("modelID").ifBlank { m.optString("id") }.trim()
                if (rawModelId.isEmpty()) continue

                // Keep built-in opencode models clean as bare IDs (or provider/model for 3rd-party integrations)
                val fullId = if (provId.isBlank() || provId.equals("opencode", ignoreCase = true)) {
                    rawModelId
                } else {
                    "$provId/$rawModelId"
                }
                val name = m.optString("name").ifBlank { rawModelId }
                val capsObj = m.optJSONObject("capabilities")
                val limitObj = m.optJSONObject("limit")
                val costArr = m.optJSONArray("cost")
                val firstCost = costArr?.optJSONObject(0)
                val inputCost = firstCost?.optDouble("input", -1.0)
                val outputCost = firstCost?.optDouble("output", -1.0)
                val isFree = (inputCost != null && inputCost == 0.0 && outputCost != null && outputCost == 0.0) ||
                    rawModelId.endsWith("-free", ignoreCase = true) ||
                    rawModelId == "big-pickle" ||
                    rawModelId == "gpt-5-nano"
                val ctxLen = limitObj?.optInt("context", 0)?.takeIf { it > 0 }
                val maxOut = limitObj?.optInt("output", 0)?.takeIf { it > 0 }
                val inArr = capsObj?.optJSONArray("input")
                val inMods = if (inArr != null) {
                    (0 until inArr.length()).mapNotNull { idx -> inArr.optString(idx).takeIf { it.isNotBlank() } }
                } else null
                val supportsTools = capsObj?.optBoolean("tools", true) ?: true

                val baseCaps = catalog?.inferCapabilities("opencode", fullId)
                val finalCaps = ModelCapabilities(
                    contextLength = ctxLen ?: baseCaps?.contextLength,
                    maxOutputTokens = maxOut ?: baseCaps?.maxOutputTokens,
                    inputModalities = inMods ?: baseCaps?.inputModalities,
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = if (supportsTools) TriStateCapability.SUPPORTED else TriStateCapability.UNSUPPORTED,
                    supportsThinking = baseCaps?.supportsThinking ?: TriStateCapability.UNKNOWN,
                    pricingPromptPerToken = if (isFree) "0" else baseCaps?.pricingPromptPerToken,
                    pricingCompletionPerToken = if (isFree) "0" else baseCaps?.pricingCompletionPerToken
                )
                catalog?.registerModel(
                    providerId = "opencode",
                    modelId = fullId,
                    displayName = if (provId.isNotBlank() && !provId.equals("opencode", ignoreCase = true)) "$name ($provId)" else name,
                    supportsVision = inMods?.any { it.contains("image", ignoreCase = true) } ?: false,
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
