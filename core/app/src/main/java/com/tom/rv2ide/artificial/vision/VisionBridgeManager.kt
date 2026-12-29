package com.tom.rv2ide.artificial.vision

import android.content.Context
import android.util.Base64
import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.ProviderOAuthManager
import com.tom.rv2ide.artificial.chat.ImageShrinker
import com.tom.rv2ide.artificial.models.ModelCatalogManager
import com.tom.rv2ide.artificial.preferences.AIAgentPreferences
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.TransportCancellationToken
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

data class VisionBridgeCandidate(
    val profile: ProviderProfile,
    val modelId: String,
    val apiKey: String?
)

data class VisionBridgeResult(
    val success: Boolean,
    val analysisText: String = "",
    val providerName: String = "",
    val modelId: String = "",
    val errorMessage: String? = null
)

/**
 * Lightweight Vision Bridge that inspects attached images using an available vision-capable
 * account/key when the active OpenCode / Hermes / CURSED model is text-only or when native
 * OpenCode image submission fails/times out.
 */
class VisionBridgeManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val registryManager = ProviderRegistryManager.getInstance(appContext)
    private val modelCatalog = ModelCatalogManager.getInstance(appContext)
    private val oauthRegistry = OAuthAccountRegistry.getInstance(appContext)
    private val keyPool = ProviderKeyPoolManager.getInstance(appContext)

    @Volatile
    private var cachedCandidatesSnapshot: List<VisionBridgeCandidate>? = null

    private val bridgeHttp = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
            }
        })
        .connectTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .readTimeout(28, TimeUnit.SECONDS)
        .build()

    fun isVisionCapable(providerId: String, modelId: String): Boolean {
        if (modelId.isBlank()) return false
        val normalizedModel = if (providerId.equals("opencode", ignoreCase = true)) {
            modelId.trim().removePrefix("opencode/").removePrefix("OPENCODE/")
        } else {
            modelId.trim()
        }
        val caps = registryManager.getEffectiveModelCapabilities(providerId, normalizedModel)
        return when (caps.supportsVision) {
            TriStateCapability.SUPPORTED -> true
            TriStateCapability.UNSUPPORTED -> false
            TriStateCapability.UNKNOWN -> modelCatalog.isVisionSupported(normalizedModel, providerId)
        }
    }

    fun getCachedBestCandidateOrNull(): VisionBridgeCandidate? = cachedCandidatesSnapshot?.firstOrNull()

    suspend fun findBestCandidateAsync(): VisionBridgeCandidate? = withContext(Dispatchers.IO) {
        findBestCandidate()
    }

    suspend fun refreshCandidatesCache(): List<VisionBridgeCandidate> = withContext(Dispatchers.IO) {
        findAllCandidates()
    }

    fun invalidateCandidatesCache() {
        cachedCandidatesSnapshot = null
    }

    private fun resolveOAuthAlias(providerId: String): String {
        return when (providerId.trim().lowercase()) {
            "agy" -> "antigravity"
            "anthropic" -> "claude"
            else -> providerId.trim().lowercase()
        }
    }

    private fun resolveCredentialForProfile(profile: ProviderProfile): String? {
        if (profile.authStyle == AuthStyle.NONE) return ""
        val oauthAlias = resolveOAuthAlias(profile.id)
        val oauthToken = (oauthRegistry.getActiveAccount(profile.id)
            ?: oauthRegistry.getActiveAccount(oauthAlias))
            ?.accessToken?.takeIf { it.isNotBlank() }
        if (oauthToken != null) return oauthToken
        val poolKey = keyPool.getActiveHealthyKey(profile.id)?.second?.takeIf { it.isNotBlank() }
            ?: keyPool.getActiveEntry(profile.id)?.let { e -> keyPool.getPlaintextKey(profile.id, e.id) }?.takeIf { it.isNotBlank() }
        if (poolKey != null) return poolKey
        return SecureKeyStore.getProviderApiKey(appContext, profile.id)?.takeIf { it.isNotBlank() }
            ?: SecureKeyStore.getProviderApiKey(appContext, oauthAlias)?.takeIf { it.isNotBlank() }
    }

    private suspend fun resolveFreshCredentialForExecution(candidate: VisionBridgeCandidate): String? {
        val profile = candidate.profile
        if (profile.authStyle == AuthStyle.NONE) return ""
        val oauthAlias = resolveOAuthAlias(profile.id)
        val isAgy = profile.id.equals("antigravity", ignoreCase = true) ||
            profile.id.equals("agy", ignoreCase = true) ||
            profile.baseUrl.contains("cloudcode-pa", ignoreCase = true)
        if (isAgy) {
            val resolved = runCatching {
                AntigravityManager.resolveValidTokenSync(candidate.apiKey.orEmpty(), appContext)
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (resolved != null) return resolved
        } else {
            val acc = oauthRegistry.getActiveAccount(profile.id) ?: oauthRegistry.getActiveAccount(oauthAlias)
            if (acc != null && (candidate.apiKey.isNullOrBlank() || candidate.apiKey == acc.accessToken || candidate.apiKey.startsWith("ey"))) {
                val refreshed = runCatching {
                    ProviderOAuthManager.refreshOAuthTokenIfNeeded(appContext, acc)
                }.getOrNull()
                if (refreshed != null && refreshed.accessToken.isNotBlank()) {
                    return refreshed.accessToken
                }
            }
        }
        return candidate.apiKey ?: resolveCredentialForProfile(profile)?.takeIf { it.isNotBlank() }
    }

    fun isMasterEnabled(): Boolean {
        return AIAgentPreferences.isVisionBridgeEnabled(appContext)
    }

    fun findAllCandidates(): List<VisionBridgeCandidate> {
        if (!isMasterEnabled()) {
            cachedCandidatesSnapshot = emptyList()
            return emptyList()
        }
        val result = mutableListOf<VisionBridgeCandidate>()
        val seen = HashSet<String>()
        fun addIfUnique(candidate: VisionBridgeCandidate) {
            val key = "${candidate.profile.id.lowercase()}::${candidate.modelId.lowercase()}"
            if (seen.add(key)) result.add(candidate)
        }

        // 1. User-pinned Vision Bridge model in AI Settings
        val pinned = AIAgentPreferences.getVisionBridgeModel(appContext)
        if (pinned != null) {
            val profile = registryManager.getProfile(pinned.first)
            if (profile != null && profile.enabled) {
                val key = resolveCredentialForProfile(profile)
                val notExplicitlyTextOnly = !modelCatalog.isExplicitlyTextOnlyModel(pinned.second)
                if (key != null && (isVisionCapable(profile.id, pinned.second) || notExplicitlyTextOnly)) {
                    addIfUnique(VisionBridgeCandidate(profile, pinned.second, key.takeIf { it.isNotBlank() }))
                }
            }
        }

        // 2. Configured Backup / Failover model if vision-capable
        val backup = AIAgentPreferences.getBackupModel(appContext)
        if (backup != null) {
            val profile = registryManager.getProfile(backup.first)
            if (profile != null && profile.enabled) {
                val key = resolveCredentialForProfile(profile)
                if (key != null && isVisionCapable(profile.id, backup.second)) {
                    addIfUnique(VisionBridgeCandidate(profile, backup.second, key.takeIf { it.isNotBlank() }))
                }
            }
        }

        // 3. Auto-select fast vision model from configured accounts / key pool / API keys
        val enabledProfiles = registryManager.getAllProfiles().filter { it.enabled }
        val priorityProviderPrefixes = listOf(
            "antigravity",
            "agy",
            "google",
            "gemini",
            "openai",
            "anthropic",
            "claude",
            "openrouter",
            "xai",
            "grok",
            "opencode"
        )
        val sortedProfiles = enabledProfiles.sortedBy { p ->
            val idx = priorityProviderPrefixes.indexOfFirst { p.id.contains(it, ignoreCase = true) }
            if (idx >= 0) idx else priorityProviderPrefixes.size
        }

        for (profile in sortedProfiles) {
            val key = resolveCredentialForProfile(profile) ?: continue
            val chosenModel = pickFastVisionModelForProfile(profile) ?: continue
            addIfUnique(
                VisionBridgeCandidate(
                    profile = profile,
                    modelId = chosenModel,
                    apiKey = key.takeIf { it.isNotBlank() }
                )
            )
        }
        cachedCandidatesSnapshot = result.toList()
        return result
    }

    fun findBestCandidate(): VisionBridgeCandidate? = findAllCandidates().firstOrNull()

    private fun pickFastVisionModelForProfile(profile: ProviderProfile): String? {
        val cachedModels = registryManager.getCachedModels(profile.id)
        val cachedCapsByNorm = HashMap<String, TriStateCapability>(cachedModels.size * 2)
        for (m in cachedModels) {
            val norm = m.id.trim().lowercase().removePrefix("models/").removePrefix("${profile.id.lowercase()}/").removePrefix("opencode/")
            val v = m.capabilities.supportsVision
            cachedCapsByNorm[m.id.trim().lowercase()] = v
            cachedCapsByNorm[norm] = v
            cachedCapsByNorm[norm.substringAfterLast('/')] = v
        }

        val candidates = buildList {
            if (profile.selectedModelId.isNotBlank()) add(profile.selectedModelId)
            for (m in cachedModels) add(m.id)
            when {
                profile.id.contains("antigravity", ignoreCase = true) ||
                    profile.id.contains("agy", ignoreCase = true) ||
                    profile.id.contains("google", ignoreCase = true) ||
                    profile.id.contains("gemini", ignoreCase = true) -> {
                    add("gemini-2.5-flash")
                    add("gemini-3-flash")
                    add("gemini-2.0-flash")
                    add("gemini-2.5-pro")
                }
                profile.id.contains("openai", ignoreCase = true) -> {
                    add("gpt-4o-mini")
                    add("gpt-4.1-mini")
                    add("gpt-4o")
                }
                profile.id.contains("anthropic", ignoreCase = true) ||
                    profile.id.contains("claude", ignoreCase = true) -> {
                    add("claude-3-5-haiku-latest")
                    add("claude-3-5-sonnet-latest")
                }
            }
        }.distinct()

        fun isCandidateVisionFast(modelId: String): Boolean {
            val norm = modelId.trim().lowercase().removePrefix("models/").removePrefix("${profile.id.lowercase()}/").removePrefix("opencode/")
            val apiVision = cachedCapsByNorm[modelId.trim().lowercase()]
                ?: cachedCapsByNorm[norm]
                ?: cachedCapsByNorm[norm.substringAfterLast('/')]
                ?: TriStateCapability.UNKNOWN
            return when (apiVision) {
                TriStateCapability.SUPPORTED -> true
                TriStateCapability.UNSUPPORTED -> false
                TriStateCapability.UNKNOWN -> modelCatalog.isVisionSupported(norm, profile.id)
            }
        }

        val visionModels = candidates.filter { isCandidateVisionFast(it) }
        if (visionModels.isEmpty()) return null

        // Prefer fast lightweight vision models (flash / mini / haiku) to minimize latency
        val fastHints = listOf("flash", "mini", "haiku", "4o", "vision", "vl")
        for (hint in fastHints) {
            visionModels.firstOrNull { it.contains(hint, ignoreCase = true) }?.let { return it }
        }
        return visionModels.first()
    }

    private fun isChatGptOAuthCandidate(profile: ProviderProfile, apiKey: String?): Boolean {
        val cleanKey = apiKey?.trim().orEmpty()
        val isOpenAiProfile = profile.id.equals("openai", ignoreCase = true) ||
            profile.id.equals("chatgpt", ignoreCase = true) ||
            profile.baseUrl.contains("openai.com", ignoreCase = true) ||
            profile.baseUrl.contains("chatgpt.com", ignoreCase = true)
        return isOpenAiProfile && (cleanKey.startsWith("ey") || cleanKey.length > 150)
    }

    private fun executeChatGptOAuthVision(
        profile: ProviderProfile,
        modelId: String,
        accessToken: String,
        systemPrompt: String,
        promptText: String,
        images: List<EncodedImagePart>,
        activeCallRef: java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>
    ): String {
        val cleanKey = accessToken.trim()
        val sessId = UUID.randomUUID().toString()
        val contentArr = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "input_text")
                put("text", promptText)
            })
            for (img in images) {
                put(JSONObject().apply {
                    put("type", "input_image")
                    put("image_url", "data:${img.mimeType};base64,${img.base64}")
                })
            }
        }
        val inputArr = JSONArray().put(
            JSONObject().apply {
                put("type", "message")
                put("role", "user")
                put("content", contentArr)
            }
        )
        val bodyJson = JSONObject().apply {
            put("model", modelId)
            put("instructions", systemPrompt)
            put("input", inputArr)
            put("stream", true)
            put("store", false)
            put("prompt_cache_key", sessId)
        }

        val reqBuilder = Request.Builder()
            .url("https://chatgpt.com/backend-api/codex/responses")
            .header("Authorization", "Bearer $cleanKey")
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .header("originator", "kelivo")
            .header("version", "0.159.0")
            .header("User-Agent", "Kelivo")
            .header("OpenAI-Beta", "responses=experimental")
            .header("x-codex-routing-hint", "model=$modelId")
            .header("session_id", sessId)
            .header("conversation_id", sessId)
            .header("x-client-request-id", sessId)
            .post(bodyJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

        val oauthAcc = oauthRegistry.getActiveAccount(profile.id) ?: oauthRegistry.getActiveAccount("openai")
        var acctId = oauthAcc?.accountId?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
        var residency: String? = null
        runCatching {
            val parts = cleanKey.split(".")
            if (parts.size >= 2) {
                val decoded = String(
                    Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_PADDING),
                    StandardCharsets.UTF_8
                )
                val jwt = JSONObject(decoded)
                val authObj = jwt.optJSONObject("https://api.openai.com/auth")
                val profObj = jwt.optJSONObject("https://api.openai.com/profile")
                if (acctId.isNullOrBlank()) {
                    acctId = authObj?.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
                        ?: profObj?.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
                        ?: jwt.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
                }
                residency = authObj?.optString("chatgpt_data_residency")?.takeIf { it.isNotBlank() }
                    ?: authObj?.optString("chatgpt_compute_residency")?.takeIf { it.isNotBlank() }
            }
        }
        if (!acctId.isNullOrBlank()) reqBuilder.header("chatgpt-account-id", acctId!!)
        if (!residency.isNullOrBlank()) reqBuilder.header("x-openai-internal-codex-residency", residency!!)

        val call = bridgeHttp.newCall(reqBuilder.build())
        activeCallRef.set(call)
        call.execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                val parsedMsg = runCatching {
                    val obj = JSONObject(errBody)
                    obj.optJSONObject("error")?.optString("message").orEmpty()
                        .ifBlank { obj.optString("message", "") }
                }.getOrDefault("").ifBlank { errBody.take(260) }
                error("HTTP ${resp.code}: ${parsedMsg.ifBlank { resp.message }}")
            }

            val bodyStream = resp.body?.byteStream() ?: error("Empty response stream")
            val reader = BufferedReader(InputStreamReader(bodyStream, StandardCharsets.UTF_8))
            val outText = StringBuilder()
            var completedText: String? = null
            val dataBuf = StringBuilder()

            fun processSseEvent(raw: String) {
                if (raw.isBlank() || raw == "[DONE]") return
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
                val evType = obj.optString("type", "")
                when (evType) {
                    "response.output_text.delta", "response.text.delta" -> {
                        val delta = obj.optString("delta", "")
                        if (delta.isNotEmpty()) outText.append(delta)
                    }
                    "response.completed", "response.done" -> {
                        val outputArr = obj.optJSONObject("response")?.optJSONArray("output")
                        if (outputArr != null && outText.isEmpty()) {
                            val sb = StringBuilder()
                            for (i in 0 until outputArr.length()) {
                                val item = outputArr.optJSONObject(i) ?: continue
                                val cArr = item.optJSONArray("content") ?: continue
                                for (j in 0 until cArr.length()) {
                                    val cObj = cArr.optJSONObject(j) ?: continue
                                    val txt = cObj.optString("text", "")
                                    if (txt.isNotBlank()) sb.append(txt)
                                }
                            }
                            if (sb.isNotEmpty()) completedText = sb.toString()
                        }
                    }
                    "error", "response.failed" -> {
                        val msg = obj.optJSONObject("error")?.optString("message").orEmpty()
                            .ifBlank { obj.optJSONObject("response")?.optJSONObject("error")?.optString("message").orEmpty() }
                            .ifBlank { obj.optString("message", "Codex Responses API error") }
                        error(msg)
                    }
                }
            }

            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) {
                    if (dataBuf.isNotEmpty()) {
                        processSseEvent(dataBuf.toString())
                        dataBuf.setLength(0)
                    }
                } else if (line.startsWith("data:")) {
                    if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                    dataBuf.append(line.removePrefix("data:").removePrefix(" "))
                }
            }
            if (dataBuf.isNotEmpty()) processSseEvent(dataBuf.toString())
            return (outText.toString().ifBlank { completedText.orEmpty() }).trim()
        }
    }

    suspend fun analyzeImage(
        imageBase64: String,
        imageMimeType: String?,
        userQuestion: String? = null
    ): VisionBridgeResult = analyzeImages(
        images = listOf(EncodedImagePart(imageBase64, imageMimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg")),
        userQuestion = userQuestion
    )

    private suspend fun analyzeWithCandidate(
        candidate: VisionBridgeCandidate,
        images: List<EncodedImagePart>,
        systemPrompt: String,
        promptText: String,
        timeoutMs: Long
    ): Result<String> {
        val freshKey = resolveFreshCredentialForExecution(candidate)
        val isChatGptOAuth = isChatGptOAuthCandidate(candidate.profile, freshKey)

        return if (isChatGptOAuth && !freshKey.isNullOrBlank()) {
            val activeCallRef = java.util.concurrent.atomic.AtomicReference<okhttp3.Call?>(null)
            try {
                val out = withTimeoutOrNull(timeoutMs.coerceAtMost(28_000L)) {
                    executeChatGptOAuthVision(
                        profile = candidate.profile,
                        modelId = candidate.modelId,
                        accessToken = freshKey,
                        systemPrompt = systemPrompt,
                        promptText = promptText,
                        images = images,
                        activeCallRef = activeCallRef
                    )
                }
                if (out == null) {
                    runCatching { activeCallRef.getAndSet(null)?.cancel() }
                    Result.failure(IllegalStateException("Timed out after 28s"))
                } else if (out.isBlank()) {
                    Result.failure(IllegalStateException("Returned empty analysis"))
                } else {
                    Result.success(out)
                }
            } catch (t: Throwable) {
                runCatching { activeCallRef.getAndSet(null)?.cancel() }
                Result.failure(t)
            }
        } else {
            val unpackedMessages = if (images.size == 1) {
                listOf(
                    UnifiedChatMessage(
                        role = ChatRole.USER,
                        content = promptText,
                        imageBase64 = images[0].base64,
                        imageMimeType = images[0].mimeType
                    )
                )
            } else {
                images.mapIndexed { idx, img ->
                    UnifiedChatMessage(
                        role = ChatRole.USER,
                        content = if (idx == images.lastIndex) promptText else "[Image ${idx + 1}/${images.size}]",
                        imageBase64 = img.base64,
                        imageMimeType = img.mimeType
                    )
                }
            }
            val baseReq = UnifiedChatRequest(
                profile = candidate.profile,
                modelId = candidate.modelId,
                messages = unpackedMessages,
                systemPrompt = systemPrompt,
                tools = emptyList(),
                enableGeminiNativeGrounding = false,
                stream = false,
                temperature = 0.1,
                maxTokens = if (images.size > 1) 1400 else 800
            )
            val isAgy = candidate.profile.id.equals("antigravity", ignoreCase = true) ||
                candidate.profile.id.equals("agy", ignoreCase = true) ||
                candidate.profile.baseUrl.contains("cloudcode-pa", ignoreCase = true)
            val effectiveReq = if (isAgy) {
                AntigravityManager.normalizeAntigravityChatRequest(baseReq, appContext)
            } else {
                baseReq
            }
            val cancelTok = TransportCancellationToken()
            try {
                UnifiedTransportClient.attachAppContext(appContext)
                val transport = UnifiedTransportClient(callerTag = "VISION_BRIDGE")
                val resp = withTimeoutOrNull(timeoutMs.coerceAtMost(28_000L)) {
                    transport.executeChat(
                        request = effectiveReq,
                        apiKey = freshKey,
                        cancellationToken = cancelTok,
                        maxRetries = 0
                    )
                }
                if (resp == null) {
                    cancelTok.cancel()
                    Result.failure(IllegalStateException("Timed out after 28s"))
                } else {
                    val text = resp.text.trim()
                    if (text.isBlank()) Result.failure(IllegalStateException("Returned empty analysis"))
                    else Result.success(text)
                }
            } catch (t: Throwable) {
                cancelTok.cancel()
                Result.failure(t)
            }
        }
    }

    suspend fun analyzeImages(
        images: List<EncodedImagePart>,
        userQuestion: String? = null
    ): VisionBridgeResult = withContext(Dispatchers.IO) {
        if (!isMasterEnabled()) {
            return@withContext VisionBridgeResult(
                success = false,
                errorMessage = "Vision Bridge is disabled in AI Settings."
            )
        }
        val cleanImages = images.filter { it.base64.isNotBlank() }.take(MAX_MULTI_IMAGES)
        if (cleanImages.isEmpty()) {
            return@withContext VisionBridgeResult(
                success = false,
                errorMessage = "No image provided to Vision Bridge."
            )
        }
        val candidates = findAllCandidates()
        if (candidates.isEmpty()) {
            return@withContext VisionBridgeResult(
                success = false,
                errorMessage = "No vision-capable model or API key/account is available for Vision Bridge. Add a Gemini, Antigravity, OpenAI, or Claude account/key in AI Settings, or switch to a vision model."
            )
        }

        val perImgMaxBytes = if (cleanImages.size > 3) 120 * 1024 else 175 * 1024
        val optimizedImages = cleanImages.map { part ->
            val (optB64, optMime) = ImageShrinker.optimizeForVision(
                base64 = part.base64,
                mimeType = part.mimeType,
                maxDimensionPx = 1024,
                initialQuality = 78,
                targetMaxBytes = perImgMaxBytes
            )
            EncodedImagePart(optB64, optMime)
        }

        val systemPrompt = if (optimizedImages.size > 1) {
            """
            You are a fast, high-precision Vision Bridge for an Android coding IDE.
            Inspect ALL ${optimizedImages.size} attached images and produce a concise, structured report labeled [Image 1], [Image 2], ...:
            1. Extract exact visible text, error messages, stack traces, log lines, file paths, and line numbers verbatim per image.
            2. Describe visible UI layout, widgets, visual bugs, or state accurately per image.
            3. Include any visible code, commands, or configuration values.
            Keep the report factual and concise. Never invent unseen details.
            """.trimIndent()
        } else {
            """
            You are a fast, high-precision Vision Bridge for an Android coding IDE.
            Inspect the attached image and produce a concise, structured report:
            1. Extract exact visible text, error messages, stack traces, log lines, file paths, and line numbers verbatim.
            2. Describe visible UI layout, widgets, visual bugs, or state accurately.
            3. Include any visible code, commands, or configuration values.
            Keep the report concise and factual (under 350 words). Never invent unseen details.
            """.trimIndent()
        }

        val promptText = buildString {
            if (optimizedImages.size > 1) {
                append("Analyze all ${optimizedImages.size} attached images ([Image 1] through [Image ${optimizedImages.size}]) for the coding assistant.")
            } else {
                append("Analyze the attached image for the coding assistant.")
            }
            val q = userQuestion?.trim().orEmpty()
            if (q.isNotBlank()) {
                append("\nUser's request context: ")
                append(q.take(300))
            }
        }

        val deadlineMs = System.currentTimeMillis() + if (optimizedImages.size > 1) 45_000L else 28_000L
        val errors = mutableListOf<String>()

        for (candidate in candidates.take(3)) {
            val remainingMs = (deadlineMs - System.currentTimeMillis())
            if (remainingMs <= 1_000L) break
            val attemptRes = analyzeWithCandidate(
                candidate = candidate,
                images = optimizedImages,
                systemPrompt = systemPrompt,
                promptText = promptText,
                timeoutMs = remainingMs
            )
            val text = attemptRes.getOrNull()
            if (!text.isNullOrBlank()) {
                return@withContext VisionBridgeResult(
                    success = true,
                    analysisText = text,
                    providerName = candidate.profile.displayName,
                    modelId = candidate.modelId
                )
            }
            val errMsg = attemptRes.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "Failed"
            errors.add("${candidate.profile.displayName} (${candidate.modelId}): $errMsg")
        }

        if (optimizedImages.size > 1) {
            val bestCandidate = candidates.first()
            val merged = StringBuilder()
            var anyOk = false
            for ((idx, imgPart) in optimizedImages.withIndex()) {
                val singlePrompt = buildString {
                    append("Analyze [Image ${idx + 1} of ${optimizedImages.size}] for the coding assistant.")
                    userQuestion?.trim()?.takeIf { it.isNotBlank() }?.let {
                        append("\nUser context: ").append(it.take(240))
                    }
                }
                val singleRes = analyzeWithCandidate(bestCandidate, listOf(imgPart), systemPrompt, singlePrompt, 20_000L)
                val singleTxt = singleRes.getOrNull()
                if (!singleTxt.isNullOrBlank()) {
                    anyOk = true
                    if (merged.isNotEmpty()) merged.append("\n\n")
                    merged.appendLine("[Image ${idx + 1}]:")
                    merged.append(singleTxt.trim())
                }
            }
            if (anyOk && merged.isNotBlank()) {
                return@withContext VisionBridgeResult(
                    success = true,
                    analysisText = merged.toString().trim(),
                    providerName = bestCandidate.profile.displayName,
                    modelId = bestCandidate.modelId
                )
            }
        }

        return@withContext VisionBridgeResult(
            success = false,
            providerName = candidates.first().profile.displayName,
            modelId = candidates.first().modelId,
            errorMessage = errors.joinToString(" | ")
        )
    }

    data class EncodedImagePart(
        val base64: String,
        val mimeType: String
    )

    companion object {
        const val MULTI_IMAGE_PREFIX = "__ACS_MULTI_IMG_V1__:"
        const val MAX_MULTI_IMAGES = 6

        fun encodeMultiImagePayload(images: List<EncodedImagePart>): Pair<String?, String?> {
            val clean = images.filter { it.base64.isNotBlank() }.take(MAX_MULTI_IMAGES)
            if (clean.isEmpty()) return null to null
            if (clean.size == 1) return clean[0].base64 to clean[0].mimeType.ifBlank { "image/jpeg" }
            val arr = JSONArray()
            for (img in clean) {
                arr.put(
                    JSONObject()
                        .put("b64", img.base64)
                        .put("mime", img.mimeType.ifBlank { "image/jpeg" })
                )
            }
            return (MULTI_IMAGE_PREFIX + arr.toString()) to (clean[0].mimeType.ifBlank { "image/jpeg" })
        }

        fun decodeMultiImagePayload(rawBase64: String?, defaultMime: String? = null): List<EncodedImagePart> {
            val trimmed = rawBase64?.trim().orEmpty()
            if (trimmed.isEmpty()) return emptyList()
            if (trimmed.startsWith(MULTI_IMAGE_PREFIX)) {
                val jsonStr = trimmed.removePrefix(MULTI_IMAGE_PREFIX)
                return runCatching {
                    val arr = JSONArray(jsonStr)
                    buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val b64 = obj.optString("b64", "").trim()
                            val mime = obj.optString("mime", "").trim().ifBlank { defaultMime ?: "image/jpeg" }
                            if (b64.isNotBlank()) add(EncodedImagePart(b64, mime))
                        }
                    }
                }.getOrDefault(emptyList())
            }
            return listOf(EncodedImagePart(trimmed, defaultMime?.takeIf { it.isNotBlank() } ?: "image/jpeg"))
        }

        @Volatile
        private var instance: VisionBridgeManager? = null

        fun getInstance(context: Context): VisionBridgeManager {
            return instance ?: synchronized(this) {
                instance ?: VisionBridgeManager(context).also { instance = it }
            }
        }
    }
}
