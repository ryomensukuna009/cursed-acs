package com.tom.rv2ide.artificial.transport

import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.AgentCompletionReport
import com.tom.rv2ide.artificial.providers.ProviderProfile
import org.json.JSONArray
import org.json.JSONObject

enum class ChatRole(val wireName: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool")
}

data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val thoughtSignature: String? = null
) {
    fun parseArgumentsObject(): JSONObject {
        return try {
            if (argumentsJson.isBlank()) JSONObject() else JSONObject(argumentsJson)
        } catch (_: Exception) {
            JSONObject()
        }
    }
}

enum class ToolExecutionStatus {
    SUCCESS,
    EXECUTION_FAILURE,
    AUTHORIZATION_DENIED,
    CANCELLED,
    TIMED_OUT,
    INVALID_ARGUMENTS,
    SKIPPED_POLICY_LIMIT
}

data class ToolResultMessage(
    val toolCallId: String,
    val toolName: String,
    val content: String,
    val isError: Boolean = false,
    val status: ToolExecutionStatus = if (isError) ToolExecutionStatus.EXECUTION_FAILURE else ToolExecutionStatus.SUCCESS,
    val executionStarted: Boolean = true,
    val mutationOccurred: Boolean = false,
    val isRecoverable: Boolean = true,
    val exitCode: Int? = null
)

data class UnifiedChatMessage(
    val role: ChatRole,
    val content: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val toolResult: ToolResultMessage? = null,
    val imageBase64: String? = null,
    val imageMimeType: String? = null,
    val reasoningText: String? = null,
    val thoughtSignature: String? = null
)

data class ToolParameterProperty(
    val name: String,
    val type: String,
    val description: String,
    val required: Boolean = true,
    val enumValues: List<String> = emptyList()
)

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: List<ToolParameterProperty>,
    val rawInputSchemaJson: String? = null
) {
    fun toJsonSchemaObject(): JSONObject {
        if (!rawInputSchemaJson.isNullOrBlank()) {
            return sanitizeMcpInputSchema(rawInputSchemaJson)
        }
        val properties = JSONObject()
        val requiredArr = JSONArray()
        for (param in parameters) {
            val propObj = JSONObject().apply {
                put("type", param.type)
                put("description", param.description)
                if (param.enumValues.isNotEmpty()) {
                    val enumArr = JSONArray()
                    param.enumValues.forEach { enumArr.put(it) }
                    put("enum", enumArr)
                }
            }
            properties.put(param.name, propObj)
            if (param.required) {
                requiredArr.put(param.name)
            }
        }
        return JSONObject().apply {
            put("type", "object")
            put("properties", properties)
            if (requiredArr.length() > 0) {
                put("required", requiredArr)
            }
        }
    }

    /**
     * Converts to Gemini-compliant OpenAPI schema with recursive sanitization.
     * Strict Gemini API rules:
     * 1. Types are uppercase (STRING, INTEGER, NUMBER, BOOLEAN, ARRAY, OBJECT).
     * 2. No $schema, default, or unsupported keywords.
     * 3. required array must only be included if non-empty (empty required causes HTTP 400).
     * 4. Array parameters must always specify an items schema.
     */
    fun toGeminiSchemaObject(): JSONObject {
        return sanitizeSchemaForGemini(toJsonSchemaObject())
    }

    companion object {
        fun sanitizeMcpInputSchema(rawJson: String): JSONObject {
            val parsed = try {
                JSONObject(rawJson)
            } catch (_: Exception) {
                JSONObject()
            }
            val defs = parsed.optJSONObject("\$defs") ?: parsed.optJSONObject("definitions")
            val sanitized = sanitizeStandardSchemaNode(parsed, defs, depth = 0)
            sanitized.put("type", "object")
            if (sanitized.optJSONObject("properties") == null) {
                sanitized.put("properties", JSONObject())
            }
            return sanitized
        }

        private fun sanitizeStandardSchemaNode(
            node: JSONObject,
            defs: JSONObject?,
            depth: Int
        ): JSONObject {
            if (depth > 8) return JSONObject().put("type", "string")
            var source = node
            val ref = node.optString("\$ref", "").trim()
            if (ref.isNotEmpty() && defs != null) {
                val refName = ref.substringAfterLast('/')
                val resolved = defs.optJSONObject(refName)
                if (resolved != null) source = resolved
            }

            // Unwrap simple anyOf / oneOf if present (pick first non-null branch)
            val unionArr = source.optJSONArray("anyOf") ?: source.optJSONArray("oneOf")
            if (unionArr != null && unionArr.length() > 0 && !source.has("type") && !source.has("properties")) {
                for (i in 0 until unionArr.length()) {
                    val candidate = unionArr.optJSONObject(i) ?: continue
                    if (!candidate.optString("type", "").equals("null", ignoreCase = true)) {
                        val merged = sanitizeStandardSchemaNode(candidate, defs, depth + 1)
                        source.optString("description", "").takeIf { it.isNotBlank() }?.let {
                            if (!merged.has("description")) merged.put("description", it)
                        }
                        return merged
                    }
                }
            }

            val out = JSONObject()
            val rawType = source.opt("type")
            val typeStr = when (rawType) {
                is JSONArray -> {
                    (0 until rawType.length())
                        .map { rawType.optString(it, "") }
                        .firstOrNull { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                        ?: "string"
                }
                is String -> rawType.trim().ifBlank { if (source.has("properties")) "object" else if (source.has("items")) "array" else "string" }
                else -> if (source.has("properties")) "object" else if (source.has("items")) "array" else "object"
            }
            out.put("type", typeStr)

            source.optString("description", "").trim().takeIf { it.isNotEmpty() }?.let {
                out.put("description", it)
            }

            val enumArr = source.optJSONArray("enum")
            if (enumArr != null && enumArr.length() > 0) {
                val cleanEnum = JSONArray()
                for (i in 0 until enumArr.length()) {
                    val v = enumArr.opt(i)
                    if (v != null && v != JSONObject.NULL) cleanEnum.put(v)
                }
                if (cleanEnum.length() > 0) out.put("enum", cleanEnum)
            }

            if (typeStr.equals("object", ignoreCase = true)) {
                val propsObj = source.optJSONObject("properties")
                val cleanProps = JSONObject()
                if (propsObj != null) {
                    val keys = propsObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val propNode = propsObj.optJSONObject(k) ?: continue
                        cleanProps.put(k, sanitizeStandardSchemaNode(propNode, defs, depth + 1))
                    }
                }
                out.put("properties", cleanProps)

                val reqArr = source.optJSONArray("required")
                if (reqArr != null && reqArr.length() > 0) {
                    val cleanReq = JSONArray()
                    for (i in 0 until reqArr.length()) {
                        val r = reqArr.optString(i, "").trim()
                        if (r.isNotEmpty() && cleanProps.has(r)) {
                            cleanReq.put(r)
                        }
                    }
                    if (cleanReq.length() > 0) out.put("required", cleanReq)
                }
            }

            if (typeStr.equals("array", ignoreCase = true)) {
                val itemsObj = source.optJSONObject("items")
                out.put(
                    "items",
                    if (itemsObj != null) sanitizeStandardSchemaNode(itemsObj, defs, depth + 1)
                    else JSONObject().put("type", "string")
                )
            }

            return out
        }

        /**
         * Pure, recursive OpenAPI schema sanitizer for Gemini Native & Antigravity endpoints.
         * Strips unsupported JSON Schema keywords ($schema, $defs, $id, additionalProperties, etc.)
         * and normalizes types to uppercase OpenAPI enums.
         */
        fun sanitizeSchemaForGemini(schema: JSONObject): JSONObject {
            val sanitized = JSONObject()

            // 1. Normalize type
            val rawType = schema.optString("type", "")
            val hasProperties = schema.has("properties")
            val hasItems = schema.has("items")

            val geminiType = when (rawType.lowercase()) {
                "string" -> "STRING"
                "integer", "int" -> "INTEGER"
                "number", "float", "double" -> "NUMBER"
                "boolean", "bool" -> "BOOLEAN"
                "array" -> "ARRAY"
                "object" -> "OBJECT"
                else -> {
                    if (hasProperties) "OBJECT"
                    else if (hasItems) "ARRAY"
                    else if (rawType.isNotBlank()) rawType.uppercase()
                    else "OBJECT"
                }
            }
            sanitized.put("type", geminiType)

            // 2. Title & Description
            if (schema.has("title")) {
                val title = schema.optString("title", "").trim()
                if (title.isNotEmpty()) {
                    sanitized.put("title", title)
                }
            }
            val desc = schema.optString("description", "").trim()
            if (desc.isNotEmpty()) {
                sanitized.put("description", desc)
            }

            // 3. Default value (supported in Gemini OpenAPI Schema)
            if (schema.has("default") && !schema.isNull("default")) {
                sanitized.put("default", schema.get("default"))
            }

            // 4. Nullable & Format
            if (schema.has("nullable")) {
                sanitized.put("nullable", schema.optBoolean("nullable"))
            }
            val format = schema.optString("format", "").trim()
            if (format.isNotEmpty()) {
                sanitized.put("format", format)
            }

            // 5. Validation constraints (Numeric, String, Array, Object)
            if (schema.has("minimum")) sanitized.put("minimum", schema.optDouble("minimum"))
            if (schema.has("maximum")) sanitized.put("maximum", schema.optDouble("maximum"))
            if (schema.has("minLength")) sanitized.put("minLength", schema.get("minLength"))
            if (schema.has("maxLength")) sanitized.put("maxLength", schema.get("maxLength"))
            if (schema.has("pattern")) sanitized.put("pattern", schema.optString("pattern"))
            if (schema.has("minItems")) sanitized.put("minItems", schema.get("minItems"))
            if (schema.has("maxItems")) sanitized.put("maxItems", schema.get("maxItems"))
            if (schema.has("minProperties")) sanitized.put("minProperties", schema.get("minProperties"))
            if (schema.has("maxProperties")) sanitized.put("maxProperties", schema.get("maxProperties"))

            // 6. Enum values
            val enumArr = schema.optJSONArray("enum")
            if (enumArr != null && enumArr.length() > 0) {
                val copyEnum = JSONArray()
                for (i in 0 until enumArr.length()) {
                    copyEnum.put(enumArr.opt(i))
                }
                sanitized.put("enum", copyEnum)
            }

            // 7. Omit additionalProperties / $schema / $defs / $id which break Gemini/Antigravity functionDeclarations

            // 8. Properties (recursive for OBJECT)
            val propsObj = schema.optJSONObject("properties")
            if (propsObj != null) {
                val sanitizedProps = JSONObject()
                val keys = propsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val propVal = propsObj.optJSONObject(key)
                    if (propVal != null) {
                        sanitizedProps.put(key, sanitizeSchemaForGemini(propVal))
                    }
                }
                sanitized.put("properties", sanitizedProps)
            }

            // 9. Items (recursive for ARRAY if specified; avoid corrupting untyped arrays)
            if (geminiType == "ARRAY") {
                val itemsObj = schema.optJSONObject("items")
                if (itemsObj != null) {
                    sanitized.put("items", sanitizeSchemaForGemini(itemsObj))
                }
            }

            // 10. Required array (omitted if empty to prevent HTTP 400)
            val reqArr = schema.optJSONArray("required")
            if (reqArr != null && reqArr.length() > 0) {
                val nonBlankReq = JSONArray()
                for (i in 0 until reqArr.length()) {
                    val r = reqArr.optString(i, "").trim()
                    if (r.isNotEmpty()) {
                        nonBlankReq.put(r)
                    }
                }
                if (nonBlankReq.length() > 0) {
                    sanitized.put("required", nonBlankReq)
                }
            }

            return sanitized
        }
    }
}

data class CitationItem(
    val title: String,
    val url: String,
    val snippet: String = "",
    val sourceType: String = "web"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("title", title)
        put("url", url)
        put("snippet", snippet)
        put("sourceType", sourceType)
    }

    companion object {
        fun fromJson(obj: JSONObject): CitationItem = CitationItem(
            title = obj.optString("title", ""),
            url = obj.optString("url", ""),
            snippet = obj.optString("snippet", ""),
            sourceType = obj.optString("sourceType", "web")
        )
    }
}

data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0,
    val thinkingTokens: Int? = null,
    val cachedPromptTokens: Int? = null,
    val latencyMs: Long = 0L,
    val isEstimated: Boolean = false
) {
    operator fun plus(other: TokenUsage): TokenUsage {
        return TokenUsage(
            promptTokens = this.promptTokens + other.promptTokens,
            completionTokens = this.completionTokens + other.completionTokens,
            totalTokens = this.totalTokens + other.totalTokens,
            thinkingTokens = if (this.thinkingTokens != null || other.thinkingTokens != null) {
                (this.thinkingTokens ?: 0) + (other.thinkingTokens ?: 0)
            } else null,
            cachedPromptTokens = if (this.cachedPromptTokens != null || other.cachedPromptTokens != null) {
                (this.cachedPromptTokens ?: 0) + (other.cachedPromptTokens ?: 0)
            } else null,
            latencyMs = this.latencyMs + other.latencyMs,
            isEstimated = this.isEstimated || other.isEstimated
        )
    }
}

data class UnifiedChatRequest(
    val profile: ProviderProfile,
    val modelId: String,
    val messages: List<UnifiedChatMessage>,
    val systemPrompt: String? = null,
    val tools: List<ToolDefinition> = emptyList(),
    val enableGeminiNativeGrounding: Boolean = false,
    val stream: Boolean = true,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val reasoningEffort: com.tom.rv2ide.artificial.models.ReasoningEffort? = null
)

data class UnifiedChatResponse(
    val text: String = "",
    val reasoningText: String? = null,
    val toolCalls: List<ToolCall> = emptyList(),
    val citations: List<CitationItem> = emptyList(),
    val finishReason: String? = null,
    val modelUsed: String? = null,
    val modifiedFiles: List<String> = emptyList(),
    val rollbackSessionId: String? = null,
    val usage: TokenUsage? = null,
    val completionReport: AgentCompletionReport? = null,
    val thoughtSignature: String? = null,
    val lastContextPromptTokens: Int = 0,
    val apiRequestsCount: Int = 1
)

sealed class StreamEvent {
    data class ThinkingDelta(val text: String) : StreamEvent()
    data class TextDelta(val text: String) : StreamEvent()
    data class ToolCallCompleted(val toolCall: ToolCall) : StreamEvent()
    data class CitationAdded(val citation: CitationItem) : StreamEvent()
    data class StatusUpdate(val status: String) : StreamEvent()
    data class ActivityEventEmitted(val event: AgentActivityEvent) : StreamEvent()
    data class ActivityEventUpdated(val event: AgentActivityEvent) : StreamEvent()
    data class SteeringApplied(val instructions: List<String>) : StreamEvent()
    data class ContextCompacted(
        val beforePct: Int,
        val afterPct: Int,
        val beforeTokens: Int,
        val afterTokens: Int,
        val notice: String
    ) : StreamEvent()
    data class Completed(val response: UnifiedChatResponse) : StreamEvent()
    data class Error(val exception: Throwable) : StreamEvent()
}
