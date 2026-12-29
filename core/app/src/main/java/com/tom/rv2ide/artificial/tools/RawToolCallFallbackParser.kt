package com.tom.rv2ide.artificial.tools

import com.tom.rv2ide.artificial.transport.ToolCall
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Fallback parser that extracts structured [ToolCall]s when models (notably DeepSeek free tiers,
 * OpenRouter free models, Qwen/Hermes-style endpoints, or rules-heavy prompts) emit raw DSML / XML /
 * `<tool_call>` markup directly inside assistant `content` instead of JSON `tool_calls`.
 */
object RawToolCallFallbackParser {

    data class ParseResult(
        val cleanedText: String,
        val toolCalls: List<ToolCall>,
        val hadRawMarkup: Boolean
    )

    // Matches any pipe variant models emit inside DSML delimiters (ASCII, escaped, fullwidth, box drawing, broken bar)
    private const val PIPE_CLASS = """(?:\\?[|\uFF5C\u2502\u2503\u00A6])"""

    // Matches opening/closing DSML wrapper tags like:
    //   < | DSML | calls>, <｜DSML｜function_calls>, </ | DSML | calls>, <|DSML|function_calls>
    private val DSML_WRAPPER_REGEX = Regex(
        """<\s*/?\s*$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*(?:function_)?calls\s*>""",
        setOf(RegexOption.IGNORE_CASE)
    )

    // Matches a complete DSML or generic XML <invoke name="...">...</invoke> block:
    //   < | DSML | invoke name="foo"> ... </ | DSML | invoke>
    //   <invoke name="foo"> ... </invoke>
    private val INVOKE_BLOCK_REGEX = Regex(
        """<\s*(?:$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*)?invoke\s+[^>]*?name\s*=\s*["']([^"']+)["'][^>]*>(.*?)</\s*(?:$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*)?invoke\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    // Matches an unclosed/truncated trailing < | DSML | invoke name="foo"> ... (end of text or next invoke)
    private val UNCLOSED_DSML_INVOKE_REGEX = Regex(
        """<\s*$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*invoke\s+[^>]*?name\s*=\s*["']([^"']+)["'][^>]*>(.*?)(?=<\s*$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*(?:invoke\b|/\s*(?:function_)?calls)|$)""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    // Matches < | DSML | parameter name="x" string="true">val</ | DSML | parameter>
    // or <parameter name="x">val</parameter>
    private val PARAMETER_REGEX = Regex(
        """<\s*(?:$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*)?parameter\s+([^>]*)>(.*?)</\s*(?:$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*)?parameter\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    // Matches self-closing parameter tags like < | DSML | parameter name="x" value="y" />
    private val SELF_CLOSING_PARAM_REGEX = Regex(
        """<\s*(?:$PIPE_CLASS\s*DSML\s*$PIPE_CLASS\s*)?parameter\s+([^>]*)/\s*>""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val NAME_ATTR_REGEX = Regex("""\bname\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val VALUE_ATTR_REGEX = Regex("""\bvalue\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val STRING_ATTR_REGEX = Regex("""\bstring\s*=\s*["'](true|false)["']""", RegexOption.IGNORE_CASE)

    private val GENERIC_FUNCTION_CALLS_WRAPPER_REGEX = Regex(
        """</?\s*(?:antml:)?function_calls\s*>""",
        setOf(RegexOption.IGNORE_CASE)
    )

    // Matches <tool_call>{...}</tool_call> (Qwen / Hermes / vLLM style)
    private val TOOL_CALL_JSON_BLOCK_REGEX = Regex(
        """<\s*tool_call\s*>\s*(.*?)\s*</\s*tool_call\s*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    // Detects partial/unclosed trailing markup during streaming so UI never flashes raw DSML/XML
    private val PARTIAL_MARKUP_START_REGEX = Regex(
        """<\s*(?:/?\s*$PIPE_CLASS\s*DSML|/?\s*tool_call\b|/?\s*tool_calls\b|/?\s*(?:antml:)?function_calls\b|invoke\s+[^>]*?name\s*=)""",
        RegexOption.IGNORE_CASE
    )

    private val STRAY_DSML_TAG_REGEX = Regex(
        """<\s*/?\s*$PIPE_CLASS\s*DSML\s*$PIPE_CLASS[^>]*>?""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private val STRAY_INVOKE_PARAM_REGEX = Regex(
        """<\s*/?\s*(?:invoke|parameter|tool_call|tool_calls|function_calls)\b[^>]*>?""",
        setOf(RegexOption.IGNORE_CASE)
    )

    private fun normalizePossibleEscapedMarkup(text: String): String {
        if (!text.contains("&lt;", ignoreCase = true) && !text.contains("&#124;") && !text.contains("&#xFF5C;", ignoreCase = true)) {
            return text
        }
        return if (text.contains("DSML", ignoreCase = true) || text.contains("tool_call", ignoreCase = true) || text.contains("invoke", ignoreCase = true)) {
            text.replace("&lt;", "<", ignoreCase = true)
                .replace("&gt;", ">", ignoreCase = true)
                .replace("&#124;", "|")
                .replace("&#xFF5C;", "|", ignoreCase = true)
        } else text
    }

    fun hasPotentialMarkup(text: String): Boolean {
        if (text.isEmpty()) return false
        val normalized = normalizePossibleEscapedMarkup(text)
        if (!normalized.contains('<')) return false
        return PARTIAL_MARKUP_START_REGEX.containsMatchIn(normalized)
    }

    /**
     * Returns the index where a raw tool-call block starts in [text], or -1 if none is present.
     * Used during live streaming to withhold raw DSML/XML from chat deltas.
     */
    fun findMarkupStartIndex(text: String): Int {
        if (!text.contains('<')) return -1
        return PARTIAL_MARKUP_START_REGEX.find(text)?.range?.first ?: -1
    }

    /**
     * Parses raw DSML, XML `<invoke>`, and `<tool_call>` JSON blocks out of assistant [rawText].
     */
    fun parse(
        rawText: String,
        mapToolName: (String) -> String = { it }
    ): ParseResult {
        if (rawText.isBlank()) {
            return ParseResult(cleanedText = rawText, toolCalls = emptyList(), hadRawMarkup = false)
        }
        val normalizedInput = normalizePossibleEscapedMarkup(rawText)
        if (!normalizedInput.contains('<')) {
            return ParseResult(cleanedText = rawText, toolCalls = emptyList(), hadRawMarkup = false)
        }

        val extracted = mutableListOf<ToolCall>()
        var working = normalizedInput
        var hadMarkup = false

        // 1. Parse DSML / XML <invoke name="...">...</invoke> blocks (and any truncated/unclosed DSML invoke blocks)
        fun extractArgsFromBody(body: String): JSONObject {
            val argsObj = JSONObject()
            for (pm in PARAMETER_REGEX.findAll(body)) {
                val attrs = pm.groupValues[1]
                val paramName = NAME_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
                if (paramName.isEmpty()) continue
                val forceString = STRING_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.equals("true", ignoreCase = true)
                val rawValue = unescapeXml(pm.groupValues[2])
                putCoercedArg(argsObj, paramName, rawValue, forceString)
            }
            for (spm in SELF_CLOSING_PARAM_REGEX.findAll(body)) {
                val attrs = spm.groupValues[1]
                val paramName = NAME_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.trim().orEmpty()
                if (paramName.isEmpty() || argsObj.has(paramName)) continue
                val forceString = STRING_ATTR_REGEX.find(attrs)?.groupValues?.get(1)?.equals("true", ignoreCase = true)
                val attrVal = VALUE_ATTR_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
                putCoercedArg(argsObj, paramName, unescapeXml(attrVal), forceString)
            }
            return argsObj
        }

        val invokeMatches = INVOKE_BLOCK_REGEX.findAll(working).toList()
        if (invokeMatches.isNotEmpty()) {
            hadMarkup = true
            for (match in invokeMatches) {
                val rawName = match.groupValues[1].trim()
                val body = match.groupValues[2]
                if (rawName.isBlank()) continue
                val finalName = mapToolName(rawName)
                if (finalName.isNotBlank()) {
                    extracted.add(
                        ToolCall(
                            id = "call_raw_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                            name = finalName,
                            argumentsJson = extractArgsFromBody(body).toString()
                        )
                    )
                }
            }
            working = INVOKE_BLOCK_REGEX.replace(working, "")
        }

        // 1b. Handle truncated/unclosed DSML invoke blocks where output stopped before </ | DSML | invoke>
        val unclosedMatches = UNCLOSED_DSML_INVOKE_REGEX.findAll(working).toList()
        if (unclosedMatches.isNotEmpty()) {
            hadMarkup = true
            for (match in unclosedMatches) {
                val rawName = match.groupValues[1].trim()
                val body = match.groupValues[2]
                if (rawName.isBlank()) continue
                val finalName = mapToolName(rawName)
                if (finalName.isNotBlank()) {
                    val argsObj = extractArgsFromBody(body)
                    if (argsObj.length() > 0 || !body.contains('<')) {
                        extracted.add(
                            ToolCall(
                                id = "call_raw_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                                name = finalName,
                                argumentsJson = argsObj.toString()
                            )
                        )
                    }
                }
            }
            working = UNCLOSED_DSML_INVOKE_REGEX.replace(working, "")
        }

        // 2. Parse <tool_call>{...}</tool_call> blocks
        val toolCallMatches = TOOL_CALL_JSON_BLOCK_REGEX.findAll(working).toList()
        if (toolCallMatches.isNotEmpty()) {
            hadMarkup = true
            for (match in toolCallMatches) {
                val inner = match.groupValues[1].trim()
                    .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
                    .removeSuffix("```").trim()
                val obj = runCatching { JSONObject(inner) }.getOrNull() ?: continue
                val rawName = obj.optString("name", "").ifBlank {
                    obj.optJSONObject("function")?.optString("name", "").orEmpty()
                }.trim()
                if (rawName.isBlank()) continue
                val argsAny = obj.opt("arguments") ?: obj.opt("parameters") ?: obj.optJSONObject("function")?.opt("arguments")
                val argsJson = when (argsAny) {
                    is JSONObject -> argsAny.toString()
                    is String -> argsAny.trim().ifBlank { "{}" }
                    else -> "{}"
                }
                extracted.add(
                    ToolCall(
                        id = "call_raw_${UUID.randomUUID().toString().replace("-", "").take(12)}",
                        name = mapToolName(rawName),
                        argumentsJson = argsJson
                    )
                )
            }
            working = TOOL_CALL_JSON_BLOCK_REGEX.replace(working, "")
        }

        // 3. Strip wrapper/stray DSML/XML tags even if incomplete/malformed
        val beforeStrip = working
        if (DSML_WRAPPER_REGEX.containsMatchIn(working)) {
            working = DSML_WRAPPER_REGEX.replace(working, "")
            hadMarkup = true
        }
        if (GENERIC_FUNCTION_CALLS_WRAPPER_REGEX.containsMatchIn(working)) {
            working = GENERIC_FUNCTION_CALLS_WRAPPER_REGEX.replace(working, "")
            hadMarkup = true
        }
        if (hadMarkup || STRAY_DSML_TAG_REGEX.containsMatchIn(working)) {
            working = STRAY_DSML_TAG_REGEX.replace(working, "")
            if (working != beforeStrip) hadMarkup = true
        }

        val cleaned = if (hadMarkup) {
            working.replace(Regex("\n{3,}"), "\n\n").trim()
        } else {
            rawText
        }

        return ParseResult(
            cleanedText = cleaned,
            toolCalls = extracted,
            hadRawMarkup = hadMarkup
        )
    }

    /**
     * Strips any raw DSML / XML tool-call markup from text before showing it to the user.
     */
    fun stripRawToolMarkupForDisplay(text: String): String {
        var workingText = if (text.contains("updated]", ignoreCase = true)) {
            text.replace(Regex("""\[(?:MAHI|MAIN)[_-]UPDATED\]""", RegexOption.IGNORE_CASE), "")
        } else {
            text
        }
        val hasCandidateMarkup = workingText.contains('<') && (
            workingText.contains("DSML", ignoreCase = true) ||
                workingText.contains("tool_call", ignoreCase = true) ||
                workingText.contains("function_calls", ignoreCase = true) ||
                workingText.contains("<invoke", ignoreCase = true)
            )
        val hasEscapedMarkup = workingText.contains("&lt;", ignoreCase = true) && (
            workingText.contains("DSML", ignoreCase = true) ||
                workingText.contains("tool_call", ignoreCase = true) ||
                workingText.contains("invoke", ignoreCase = true)
            )
        if (!hasCandidateMarkup && !hasEscapedMarkup) return workingText.trim()
        if (!hasPotentialMarkup(workingText)) return workingText.trim()
        val parsed = parse(workingText)
        var cleaned = parsed.cleanedText
        if (STRAY_INVOKE_PARAM_REGEX.containsMatchIn(cleaned) && parsed.hadRawMarkup) {
            cleaned = STRAY_INVOKE_PARAM_REGEX.replace(cleaned, "")
        }
        return cleaned.replace(Regex("\n{3,}"), "\n\n").trim()
    }

    private fun putCoercedArg(
        target: JSONObject,
        name: String,
        rawValue: String,
        forceString: Boolean?
    ) {
        if (forceString == true) {
            target.put(name, rawValue)
            return
        }
        val trimmed = rawValue.trim()
        if (forceString == false) {
            when {
                trimmed.equals("true", ignoreCase = true) -> { target.put(name, true); return }
                trimmed.equals("false", ignoreCase = true) -> { target.put(name, false); return }
                trimmed.equals("null", ignoreCase = true) -> { target.put(name, JSONObject.NULL); return }
                trimmed.startsWith("{") -> {
                    val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                    if (obj != null) { target.put(name, obj); return }
                }
                trimmed.startsWith("[") -> {
                    val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                    if (arr != null) { target.put(name, arr); return }
                }
                else -> {
                    trimmed.toLongOrNull()?.let { target.put(name, it); return }
                    trimmed.toDoubleOrNull()?.let {
                        if (!it.isNaN() && !it.isInfinite()) { target.put(name, it); return }
                    }
                }
            }
        }
        // Heuristic for untyped parameters
        when {
            trimmed.startsWith("{") && trimmed.endsWith("}") -> {
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                if (obj != null) { target.put(name, obj); return }
            }
            trimmed.startsWith("[") && trimmed.endsWith("]") -> {
                val arr = runCatching { JSONArray(trimmed) }.getOrNull()
                if (arr != null) { target.put(name, arr); return }
            }
        }
        target.put(name, rawValue)
    }

    private fun unescapeXml(value: String): String {
        if (!value.contains('&')) return value
        return value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
