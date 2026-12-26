package com.tom.rv2ide.artificial.models

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import com.tom.rv2ide.artificial.providers.ModelCapabilities
import com.tom.rv2ide.artificial.providers.TriStateCapability
import java.io.BufferedInputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Rich model capability catalog ported from Kelivo's models_dev.json system.
 * Identifies Vision, Tool Calling, Reasoning (Thinking), and Context Limits
 * across hundreds of first-party and aggregator models.
 */
data class CatalogModelInfo(
    val id: String,
    val name: String,
    val family: String?,
    val supportsVision: Boolean,
    val supportsTools: Boolean,
    val supportsReasoning: Boolean,
    val contextLength: Int?,
    val maxOutputTokens: Int?,
    val reasoningEfforts: List<String> = emptyList(),
    val fromLiveApi: Boolean = false
)

class ModelCatalogManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val modelCache = ConcurrentHashMap<String, CatalogModelInfo>()
    private val providerModelCache = ConcurrentHashMap<String, CatalogModelInfo>()
    @Volatile private var isLoaded = false
    private val loadLock = Any()

    private val catalogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var isLoadingStarted = false

    init {
        ensureLoadedAsync()
    }

    private fun ensureLoadedAsync() {
        if (isLoaded || isLoadingStarted) return
        isLoadingStarted = true
        catalogScope.launch {
            ensureLoaded()
        }
    }

    private fun ensureLoaded() {
        if (isLoaded) return
        synchronized(loadLock) {
            if (isLoaded) return
            try {
                appContext.assets.open("model_catalog/models_dev.json").use { stream ->
                    JsonReader(InputStreamReader(BufferedInputStream(stream, 32 * 1024), Charsets.UTF_8)).use { reader ->
                        parseCatalogRoot(reader)
                    }
                }
            } catch (_: Exception) {
                // If asset loading fails or is delayed, pattern heuristics act as complete fallback
            } finally {
                isLoaded = true
            }
        }
    }

    private fun parseCatalogRoot(reader: JsonReader) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext()) {
            val key = reader.nextName()
            if (key == "providers" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                parseProvidersObject(reader)
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun parseProvidersObject(reader: JsonReader) {
        reader.beginObject()
        while (reader.hasNext()) {
            reader.nextName() // provKey
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            reader.beginObject()
            while (reader.hasNext()) {
                val pKey = reader.nextName()
                if (pKey == "models" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                    parseModelsObject(reader)
                } else {
                    reader.skipValue()
                }
            }
            reader.endObject()
        }
        reader.endObject()
    }

    private fun parseModelsObject(reader: JsonReader) {
        reader.beginObject()
        while (reader.hasNext()) {
            val mKey = reader.nextName()
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            var id: String? = null
            var name: String? = null
            var family: String? = null
            var hasVision = false
            var toolCalling = false
            var reasoning = false
            var efforts: MutableList<String>? = null
            var ctxLen: Int? = null
            var maxOut: Int? = null

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> id = nextStringOrNull(reader)
                    "name" -> name = nextStringOrNull(reader)
                    "family" -> family = nextStringOrNull(reader)?.takeIf { it.isNotBlank() }
                    "in" -> {
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (!hasVision && nextStringOrNull(reader).equals("image", ignoreCase = true)) {
                                    hasVision = true
                                } else if (hasVision) {
                                    reader.skipValue()
                                }
                            }
                            reader.endArray()
                        } else {
                            reader.skipValue()
                        }
                    }
                    "tool" -> toolCalling = nextBooleanOrFalse(reader)
                    "rsn" -> reasoning = nextBooleanOrFalse(reader)
                    "ro" -> {
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        if (reader.nextName() == "values" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                                            val list = efforts ?: mutableListOf<String>().also { efforts = it }
                                            reader.beginArray()
                                            while (reader.hasNext()) {
                                                nextStringOrNull(reader)?.let { list.add(it) }
                                            }
                                            reader.endArray()
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endArray()
                        } else {
                            reader.skipValue()
                        }
                    }
                    "limit" -> {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "context" -> ctxLen = nextIntOrNull(reader)?.takeIf { it > 0 }
                                    "output" -> maxOut = nextIntOrNull(reader)?.takeIf { it > 0 }
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            val resolvedId = id ?: mKey
            val resolvedName = name ?: resolvedId
            val info = CatalogModelInfo(
                id = resolvedId,
                name = resolvedName,
                family = family,
                supportsVision = hasVision,
                supportsTools = toolCalling,
                supportsReasoning = reasoning,
                contextLength = ctxLen,
                maxOutputTokens = maxOut,
                reasoningEfforts = efforts ?: emptyList()
            )
            val normId = normalizeId(resolvedId)
            modelCache.putIfAbsent(normId, info)
            if (normId.contains("/")) {
                modelCache.putIfAbsent(normId.substringAfterLast("/"), info)
            }
        }
        reader.endObject()
    }

    private fun nextStringOrNull(reader: JsonReader): String? {
        return when (reader.peek()) {
            JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
            JsonToken.NULL -> {
                reader.nextNull()
                null
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun nextBooleanOrFalse(reader: JsonReader): Boolean {
        return when (reader.peek()) {
            JsonToken.BOOLEAN -> reader.nextBoolean()
            JsonToken.NULL -> {
                reader.nextNull()
                false
            }
            else -> {
                reader.skipValue()
                false
            }
        }
    }

    private fun nextIntOrNull(reader: JsonReader): Int? {
        return when (reader.peek()) {
            JsonToken.NUMBER -> try {
                reader.nextInt()
            } catch (_: NumberFormatException) {
                try { reader.nextDouble().toInt() } catch (_: Throwable) { null }
            }
            JsonToken.STRING -> reader.nextString().toIntOrNull()
            JsonToken.NULL -> {
                reader.nextNull()
                null
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun normalizeProviderId(providerId: String?): String {
        return when (providerId?.trim()?.lowercase(Locale.ROOT).orEmpty()) {
            "anthropic" -> "claude"
            "agy" -> "antigravity"
            "openrouter_oauth", "openrouter-oauth" -> "openrouter"
            "opencode_zen", "opencode-zen" -> "opencode"
            "qwen_oauth", "qwen-code", "dashscope" -> "qwen"
            else -> providerId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        }
    }

    private fun normalizeId(rawId: String, providerId: String? = null): String {
        var norm = rawId.trim().lowercase(Locale.ROOT).removePrefix("models/")
        val normProv = normalizeProviderId(providerId)
        if (normProv.isNotBlank() && norm.startsWith("$normProv/")) {
            norm = norm.removePrefix("$normProv/")
        }
        if (norm.startsWith("opencode/") && (normProv.isBlank() || normProv == "opencode")) {
            norm = norm.removePrefix("opencode/")
        }
        return norm
    }

    private fun lookupCatalogEntry(rawModelId: String, providerId: String? = null): CatalogModelInfo? {
        val rawNorm = rawModelId.trim().lowercase(Locale.ROOT).removePrefix("models/")
        val normId = normalizeId(rawModelId, providerId)
        val bareId = if (normId.contains("/")) normId.substringAfterLast("/") else normId
        val normProv = normalizeProviderId(providerId)
        if (normProv.isNotBlank()) {
            providerModelCache["$normProv::$rawNorm"]?.let { return it }
            providerModelCache["$normProv::$normId"]?.let { return it }
            providerModelCache["$normProv::$bareId"]?.let { return it }
        }
        return modelCache[rawNorm] ?: modelCache[normId] ?: modelCache[bareId]
    }

    fun registerModel(
        providerId: String,
        modelId: String,
        displayName: String,
        supportsVision: Boolean? = null,
        supportsReasoning: Boolean = false,
        supportsTools: Boolean = true,
        contextLength: Int = 128000,
        maxOutputTokens: Int? = null
    ) {
        val normProv = normalizeProviderId(providerId)
        val normId = normalizeId(modelId, providerId)
        val bareId = if (normId.contains("/")) normId.substringAfterLast("/") else normId
        val existing = modelCache[normId] ?: modelCache[bareId]
        val textOnly = isExplicitlyTextOnlyModel(normId)
        // Strict priority: Live API metadata ALWAYS wins over catalog and heuristics
        val effectiveVision = when {
            supportsVision != null -> supportsVision
            existing != null -> existing.supportsVision
            textOnly -> false
            else -> checkVisionHeuristics(normId)
        }
        val info = CatalogModelInfo(
            id = modelId,
            name = displayName,
            family = existing?.family ?: providerId,
            supportsVision = effectiveVision,
            supportsTools = supportsTools || existing?.supportsTools == true || checkToolHeuristics(normId),
            supportsReasoning = supportsReasoning || existing?.supportsReasoning == true || checkReasoningHeuristics(normId),
            contextLength = existing?.contextLength ?: contextLength,
            maxOutputTokens = maxOutputTokens ?: existing?.maxOutputTokens ?: estimateMaxOutputTokens(normId),
            reasoningEfforts = existing?.reasoningEfforts ?: emptyList(),
            fromLiveApi = supportsVision != null
        )
        if (normProv.isNotBlank()) {
            providerModelCache["$normProv::$normId"] = info
            providerModelCache["$normProv::$bareId"] = info
        } else {
            modelCache[normId] = info
        }
    }

    /**
     * Looks up capabilities from the catalog with conservative pattern fallbacks.
     */
    fun inferCapabilities(providerId: String?, rawModelId: String): ModelCapabilities {
        return getCapabilities(rawModelId, providerId)
    }

    fun getCapabilities(rawModelId: String, providerId: String? = null): ModelCapabilities {
        val normId = normalizeId(rawModelId, providerId)
        val catalogInfo = lookupCatalogEntry(rawModelId, providerId)
        val textOnly = isExplicitlyTextOnlyModel(normId)

        if (catalogInfo != null) {
            return ModelCapabilities(
                contextLength = catalogInfo.contextLength,
                maxOutputTokens = catalogInfo.maxOutputTokens,
                supportsStreaming = TriStateCapability.SUPPORTED,
                supportsToolCalling = if (catalogInfo.supportsTools) TriStateCapability.SUPPORTED else TriStateCapability.UNSUPPORTED,
                supportsThinking = if (catalogInfo.supportsReasoning) TriStateCapability.SUPPORTED else TriStateCapability.UNSUPPORTED,
                supportsSearchGrounding = if (providerId == "gemini" || normId.contains("gemini")) TriStateCapability.SUPPORTED else TriStateCapability.UNKNOWN,
                inputModalities = if (catalogInfo.supportsVision) listOf("text", "image") else listOf("text")
            )
        }

        val isReasoning = checkReasoningHeuristics(normId)
        val isTools = checkToolHeuristics(normId)
        val estimatedContext = estimateContextLength(normId)
        val estimatedMaxOutput = estimateMaxOutputTokens(normId)
        val heuristicInMods = when {
            textOnly -> listOf("text")
            checkVisionHeuristics(normId) -> listOf("text", "image")
            else -> null
        }

        return ModelCapabilities(
            contextLength = estimatedContext,
            maxOutputTokens = estimatedMaxOutput,
            supportsStreaming = TriStateCapability.SUPPORTED,
            supportsToolCalling = if (isTools) TriStateCapability.SUPPORTED else TriStateCapability.UNKNOWN,
            supportsThinking = if (isReasoning) TriStateCapability.SUPPORTED else TriStateCapability.UNSUPPORTED,
            supportsSearchGrounding = if (providerId == "gemini" || normId.contains("gemini")) TriStateCapability.SUPPORTED else TriStateCapability.UNKNOWN,
            inputModalities = heuristicInMods
        )
    }

    fun isExplicitlyTextOnlyModel(rawModelId: String): Boolean {
        val normId = normalizeId(rawModelId)
        val bareId = if (normId.contains("/")) normId.substringAfterLast("/") else normId
        if (bareId.isBlank()) return true
        // Explicit vision-capable variants override family exclusions
        if (Regex("""(-vl\b|vl-|vision|multimodal|omni|pixtral|llava|minicpm-v|internvl|glm-4v|glm-4\.5v|glm-4\.6v|deepseek-vl)""", RegexOption.IGNORE_CASE).containsMatchIn(bareId)) {
            return false
        }
        val textOnlyMarkers = listOf(
            "deepseek-coder",
            "deepseek-chat",
            "deepseek-reasoner",
            "deepseek-r1",
            "deepseek-v2",
            "deepseek-v3",
            "deepseek-v4",
            "coder",
            "big-pickle",
            "mimo",
            "nemo",
            "nemotron",
            "codestral",
            "devstral",
            "starcoder",
            "codellama",
            "qwq",
            "gpt-oss",
            "gpt-5-nano",
            "minimax-m2",
            "embedding",
            "text-embedding",
            "bge-",
            "rerank",
            "moderation",
            "tts",
            "whisper",
            "dall-e",
            "midjourney"
        )
        if (textOnlyMarkers.any { bareId.contains(it) }) return true
        if (Regex("""(?:^|[-_/])r1(?:$|[-_/.])""", RegexOption.IGNORE_CASE).containsMatchIn(bareId)) return true
        return false
    }

    private val KELIVO_VISION_REGEX = Regex(
        """(gpt-4o|gpt-4\.1|gpt-4\.5|gpt-5(?!(?:-nano))|gpt-6(?!(?:-nano))|\bo[134](?:-|\b)|gemini|claude-3-5|claude-3\.5|claude-3-7|claude-3\.7|claude-4|claude-(?:sonnet|opus|haiku)-4|grok-(?:2-vision|3|4)|kimi-(?:vl|k2\.5|k2\.6|k3)|deepseek-vl|vision|-vl\b|vl-|omni|pixtral|llava|minicpm-v|internvl|phi-3-vision|phi-4-multimodal|qwen-?vl|qwen2\.5-vl|qwen2-vl|qwen3-vl|glm-4v|glm-4\.5v|glm-4\.6v)""",
        RegexOption.IGNORE_CASE
    )

    private val KELIVO_REASONING_REGEX = Regex(
        """(gpt-oss|gpt-5|gpt-6|o\d|gemini-(?:2\.5|3|4)|gemini-(?:flash-latest|pro-latest)|gemini-3-pro|gemma[-_]?4|claude|qwen-?3|doubao|grok(?:-[2-4])?|grok-3-mini|kimi|muse-spark|step-3|intern-s1|glm-4|glm-5|minimax-(?:m2|m3)|deepseek-(?:r1|v3|v4|flash)|deepseek-reasoner|mimo-v2|qwq|thinking|reasoner)""",
        RegexOption.IGNORE_CASE
    )

    private val KELIVO_TOOL_REGEX = Regex(
        """(gpt-4o|gpt-4\.1|gpt-oss|gpt-5|gpt-6|o\d|gemini|claude|qwen-?3|doubao|grok|kimi|muse-spark|step-3|intern-s1|glm-4|glm-5|minimax|deepseek|mimo-v2|sensenova)""",
        RegexOption.IGNORE_CASE
    )

    fun isVisionSupported(rawModelId: String, providerId: String? = null): Boolean {
        val normId = normalizeId(rawModelId, providerId)
        val catalogInfo = lookupCatalogEntry(rawModelId, providerId)
        if (catalogInfo != null) {
            return catalogInfo.supportsVision
        }
        if (isExplicitlyTextOnlyModel(normId)) return false
        return checkVisionHeuristics(normId)
    }

    fun isReasoningSupported(rawModelId: String): Boolean {
        val normId = normalizeId(rawModelId)
        val bareId = if (normId.contains("/")) normId.substringAfterLast("/") else normId
        val catalogInfo = modelCache[normId] ?: modelCache[bareId]
        if (catalogInfo != null && catalogInfo.supportsReasoning) {
            return true
        }
        return checkReasoningHeuristics(normId)
    }

    fun isToolCallingSupported(rawModelId: String): Boolean {
        val normId = normalizeId(rawModelId)
        val bareId = if (normId.contains("/")) normId.substringAfterLast("/") else normId
        val catalogInfo = modelCache[normId] ?: modelCache[bareId]
        if (catalogInfo != null && catalogInfo.supportsTools) {
            return true
        }
        return checkToolHeuristics(normId)
    }

    private fun checkVisionHeuristics(normId: String): Boolean {
        if (isExplicitlyTextOnlyModel(normId)) return false
        return KELIVO_VISION_REGEX.containsMatchIn(normId)
    }

    private fun checkReasoningHeuristics(normId: String): Boolean {
        val nonReasoning = listOf("embedding", "moderation", "tts", "whisper", "dall-e")
        if (nonReasoning.any { normId.contains(it) }) return false
        return KELIVO_REASONING_REGEX.containsMatchIn(normId)
    }

    private fun checkToolHeuristics(normId: String): Boolean {
        val nonTool = listOf("embedding", "moderation", "tts", "whisper", "dall-e")
        if (nonTool.any { normId.contains(it) }) return false
        return KELIVO_TOOL_REGEX.containsMatchIn(normId)
    }

    private fun estimateContextLength(normId: String): Int {
        return when {
            normId.contains("1m") || normId.contains("gemini") -> 1048576
            normId.contains("200k") || normId.contains("claude") -> 200000
            normId.contains("gpt-oss") -> 131072
            normId.contains("128k") || normId.contains("gpt-4o") || normId.contains("deepseek") || normId.contains("llama-3") -> 128000
            normId.contains("64k") -> 64000
            normId.contains("32k") -> 32000
            else -> 128000
        }
    }

    private fun estimateMaxOutputTokens(normId: String): Int {
        return when {
            normId.contains("gemini-2.5") || normId.contains("gemini-2.0") || normId.contains("gemini-3") -> 65536
            normId.contains("gemini") -> 65536
            normId.contains("claude-3-5") || normId.contains("claude-3-7") || normId.contains("claude") -> 64000
            normId.contains("gpt-4o") || normId.contains("gpt-5") || normId.contains("gpt-6") -> 16384
            normId.contains("gpt-oss") -> 16384
            else -> 8192
        }
    }

    companion object {
        @Volatile private var instance: ModelCatalogManager? = null

        fun getInstance(context: Context? = null): ModelCatalogManager {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val ctx = context?.applicationContext
                        ?: try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Exception) { null }
                    if (ctx != null) {
                        ModelCatalogManager(ctx).also { instance = it }
                    } else {
                        throw IllegalStateException("Context required to initialize ModelCatalogManager")
                    }
                }
            }
        }
    }
}
