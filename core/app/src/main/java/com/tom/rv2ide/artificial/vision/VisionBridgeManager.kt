package com.tom.rv2ide.artificial.vision

import android.content.Context
import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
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
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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

    fun isVisionCapable(providerId: String, modelId: String): Boolean {
        if (modelId.isBlank()) return false
        if (modelCatalog.isExplicitlyTextOnlyModel(modelId)) return false
        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)
        return when (caps.supportsVision) {
            TriStateCapability.SUPPORTED -> true
            TriStateCapability.UNSUPPORTED -> false
            TriStateCapability.UNKNOWN -> modelCatalog.isVisionSupported(modelId)
        }
    }

    private fun resolveCredentialForProfile(profile: ProviderProfile): String? {
        if (profile.authStyle == AuthStyle.NONE) return ""
        val oauthToken = oauthRegistry.getActiveAccount(profile.id)?.accessToken?.takeIf { it.isNotBlank() }
        if (oauthToken != null) return oauthToken
        val poolKey = keyPool.getActiveHealthyKey(profile.id)?.second?.takeIf { it.isNotBlank() }
            ?: keyPool.getActiveEntry(profile.id)?.let { e -> keyPool.getPlaintextKey(profile.id, e.id) }?.takeIf { it.isNotBlank() }
        if (poolKey != null) return poolKey
        return SecureKeyStore.getProviderApiKey(appContext, profile.id)?.takeIf { it.isNotBlank() }
    }

    fun findBestCandidate(): VisionBridgeCandidate? {
        // 1. User-pinned Vision Bridge model in AI Settings
        val pinned = AIAgentPreferences.getVisionBridgeModel(appContext)
        if (pinned != null) {
            val profile = registryManager.getProfile(pinned.first)
            if (profile != null && profile.enabled) {
                val key = resolveCredentialForProfile(profile)
                if (key != null && isVisionCapable(profile.id, pinned.second)) {
                    return VisionBridgeCandidate(profile, pinned.second, key.takeIf { it.isNotBlank() })
                }
            }
        }

        // 2. Auto-select fast vision model from configured accounts / key pool / API keys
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
            return VisionBridgeCandidate(
                profile = profile,
                modelId = chosenModel,
                apiKey = key.takeIf { it.isNotBlank() }
            )
        }
        return null
    }

    private fun pickFastVisionModelForProfile(profile: ProviderProfile): String? {
        val cached = registryManager.getCachedModels(profile.id).map { it.id }
        val candidates = buildList {
            if (profile.selectedModelId.isNotBlank()) add(profile.selectedModelId)
            addAll(cached)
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

        val visionModels = candidates.filter { isVisionCapable(profile.id, it) }
        if (visionModels.isEmpty()) return null

        // Prefer fast lightweight vision models (flash / mini / haiku) to minimize latency
        val fastHints = listOf("flash", "mini", "haiku", "4o", "vision", "vl")
        for (hint in fastHints) {
            visionModels.firstOrNull { it.contains(hint, ignoreCase = true) }?.let { return it }
        }
        return visionModels.first()
    }

    suspend fun analyzeImage(
        imageBase64: String,
        imageMimeType: String?,
        userQuestion: String? = null
    ): VisionBridgeResult = withContext(Dispatchers.IO) {
        val candidate = findBestCandidate()
            ?: return@withContext VisionBridgeResult(
                success = false,
                errorMessage = "No vision-capable model or API key/account is available for Vision Bridge. Add a Gemini, Antigravity, OpenAI, or Claude account/key in AI Settings, or switch to a vision model."
            )

        val (optB64, optMime) = ImageShrinker.optimizeForVision(
            base64 = imageBase64,
            mimeType = imageMimeType,
            maxDimensionPx = 1024,
            initialQuality = 78,
            targetMaxBytes = 175 * 1024
        )

        val systemPrompt = """
            You are a fast, high-precision Vision Bridge for an Android coding IDE.
            Inspect the attached image and produce a concise, structured report:
            1. Extract exact visible text, error messages, stack traces, log lines, file paths, and line numbers verbatim.
            2. Describe visible UI layout, widgets, visual bugs, or state accurately.
            3. Include any visible code, commands, or configuration values.
            Keep the report concise and factual (under 350 words). Never invent unseen details.
        """.trimIndent()

        val promptText = buildString {
            append("Analyze the attached image for the coding assistant.")
            val q = userQuestion?.trim().orEmpty()
            if (q.isNotBlank()) {
                append("\nUser's request context: ")
                append(q.take(300))
            }
        }

        val baseReq = UnifiedChatRequest(
            profile = candidate.profile,
            modelId = candidate.modelId,
            messages = listOf(
                UnifiedChatMessage(
                    role = ChatRole.USER,
                    content = promptText,
                    imageBase64 = optB64,
                    imageMimeType = optMime
                )
            ),
            systemPrompt = systemPrompt,
            tools = emptyList(),
            enableGeminiNativeGrounding = false,
            stream = false,
            temperature = 0.1,
            maxTokens = 800
        )

        val isAgy = candidate.profile.id.equals("antigravity", ignoreCase = true) ||
            candidate.profile.id.equals("agy", ignoreCase = true) ||
            candidate.profile.baseUrl.contains("cloudcode-pa", ignoreCase = true)
        val effectiveReq = if (isAgy) {
            AntigravityManager.normalizeAntigravityChatRequest(baseReq, appContext)
        } else {
            baseReq
        }

        return@withContext try {
            UnifiedTransportClient.attachAppContext(appContext)
            val transport = UnifiedTransportClient(callerTag = "VISION_BRIDGE")
            val resp = withTimeoutOrNull(18_000L) {
                transport.executeChat(request = effectiveReq, apiKey = candidate.apiKey)
            }
            val text = resp?.text?.trim().orEmpty()
            if (text.isNotBlank()) {
                VisionBridgeResult(
                    success = true,
                    analysisText = text,
                    providerName = candidate.profile.displayName,
                    modelId = candidate.modelId
                )
            } else {
                VisionBridgeResult(
                    success = false,
                    providerName = candidate.profile.displayName,
                    modelId = candidate.modelId,
                    errorMessage = "Vision Bridge (${candidate.modelId}) timed out or returned empty analysis."
                )
            }
        } catch (t: Throwable) {
            VisionBridgeResult(
                success = false,
                providerName = candidate.profile.displayName,
                modelId = candidate.modelId,
                errorMessage = "Vision Bridge (${candidate.modelId}) failed: ${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    companion object {
        @Volatile
        private var instance: VisionBridgeManager? = null

        fun getInstance(context: Context): VisionBridgeManager {
            return instance ?: synchronized(this) {
                instance ?: VisionBridgeManager(context).also { instance = it }
            }
        }
    }
}
