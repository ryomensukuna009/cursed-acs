package com.tom.rv2ide.artificial.hermes

import com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.ToolCall
import com.tom.rv2ide.artificial.transport.ToolDefinition
import com.tom.rv2ide.artificial.transport.ToolResultMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Antigravity / Gemini adaptation layer for [LocalAgentLlmProxy]:
 * - System prompt slimming (`slimSystemPromptForAntigravity`, fast greeting compaction)
 * - Bidirectional tool-name aliasing (`terminal`<->`run_terminal_command`, `*android_host_build`, `*get_ide_diagnostics`)
 * - Gemini/Antigravity JSON schema sanitizer
 * - OpenAI <-> UnifiedChatMessage translation
 * - Tool argument normalization & raw DSML/XML tool-call fallback parser hook
 */
internal class ProxyAntigravityAdapter(
    private val thoughtSignaturesByCallId: ConcurrentHashMap<String, String> = ConcurrentHashMap()
) {
    private val agyToOriginalToolName = ConcurrentHashMap<String, String>()

    fun recordThoughtSignatures(toolCalls: List<ToolCall>, responseSignature: String?) {
        if (toolCalls.isEmpty()) return
        if (thoughtSignaturesByCallId.size > 200) {
            thoughtSignaturesByCallId.clear()
        }
        for (tc in toolCalls) {
            val sig = tc.thoughtSignature?.takeIf { it.isNotBlank() }
                ?: responseSignature?.takeIf { it.isNotBlank() }
            if (tc.id.isNotBlank() && sig != null) {
                thoughtSignaturesByCallId[tc.id] = sig
            }
        }
    }

    /**
     * Fallback hook: extracts raw DSML/XML/`<tool_call>` calls from assistant text when upstream
     * models leak markup inside `content` instead of structured JSON `tool_calls`.
     */
    fun recoverRawToolCallsIfNeeded(
        text: String,
        existingToolCalls: List<ToolCall>,
        mapFromAntigravity: Boolean
    ): RawToolCallFallbackParser.ParseResult {
        if (existingToolCalls.isNotEmpty() || text.isBlank() || !text.contains('<')) {
            return RawToolCallFallbackParser.ParseResult(
                cleanedText = text,
                toolCalls = existingToolCalls,
                hadRawMarkup = false
            )
        }
        val parsed = RawToolCallFallbackParser.parse(text) { rawName ->
            if (mapFromAntigravity) fromAntigravityToolName(rawName) else rawName
        }
        return if (parsed.hadRawMarkup) {
            parsed
        } else {
            RawToolCallFallbackParser.ParseResult(
                cleanedText = text,
                toolCalls = existingToolCalls,
                hadRawMarkup = false
            )
        }
    }

    fun parseOpenAiMessages(
        arr: JSONArray?,
        mapToolNamesForAntigravity: Boolean = false
    ): Pair<String?, List<UnifiedChatMessage>> {
        if (arr == null) return null to emptyList()
        val sysParts = mutableListOf<String>()
        val msgs = mutableListOf<UnifiedChatMessage>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val roleStr = obj.optString("role", "user").lowercase(Locale.ROOT)
            val rawContent = obj.opt("content")
            val contentText = extractContentText(rawContent)
            val (extractedImgB64, extractedImgMime) = extractFirstImageFromContent(rawContent)
            when (roleStr) {
                "system", "developer" -> if (contentText.isNotBlank()) sysParts.add(contentText)
                "user" -> msgs.add(
                    UnifiedChatMessage(
                        role = ChatRole.USER,
                        content = contentText,
                        imageBase64 = extractedImgB64,
                        imageMimeType = extractedImgMime
                    )
                )
                "assistant" -> {
                    val tcArr = obj.optJSONArray("tool_calls")
                    val tcs = mutableListOf<ToolCall>()
                    if (tcArr != null) {
                        for (j in 0 until tcArr.length()) {
                            val tcObj = tcArr.optJSONObject(j) ?: continue
                            val fn = tcObj.optJSONObject("function") ?: continue
                            val tcId = tcObj.optString("id", "call_$j")
                            val rawToolName = fn.optString("name", "")
                            val mappedName = if (mapToolNamesForAntigravity) toAntigravityToolName(rawToolName) else rawToolName
                            tcs.add(
                                ToolCall(
                                    id = tcId,
                                    name = mappedName,
                                    argumentsJson = fn.optString("arguments", "{}"),
                                    thoughtSignature = thoughtSignaturesByCallId[tcId]
                                )
                            )
                        }
                    }
                    msgs.add(
                        UnifiedChatMessage(
                            role = ChatRole.ASSISTANT,
                            content = contentText,
                            toolCalls = tcs
                        )
                    )
                }
                "tool" -> {
                    val tcId = obj.optString("tool_call_id", "call_0")
                    val rawName = obj.optString("name", "")
                    val mappedName = if (mapToolNamesForAntigravity) toAntigravityToolName(rawName) else rawName
                    msgs.add(
                        UnifiedChatMessage(
                            role = ChatRole.TOOL,
                            content = contentText,
                            toolResult = ToolResultMessage(
                                toolCallId = tcId,
                                toolName = mappedName,
                                content = contentText,
                                isError = false
                            )
                        )
                    )
                }
            }
        }
        val sys = sysParts.joinToString("\n\n").takeIf { it.isNotBlank() }
        return sys to msgs
    }

    private fun extractFirstImageFromContent(raw: Any?): Pair<String?, String?> {
        val arr = raw as? JSONArray ?: return null to null
        for (i in 0 until arr.length()) {
            val part = arr.optJSONObject(i) ?: continue
            val pType = part.optString("type", "").lowercase(Locale.ROOT)
            val dataUri = when (pType) {
                "image_url", "input_image" -> {
                    part.optJSONObject("image_url")?.optString("url", "")
                        ?.ifBlank { part.optString("image_url", "") }
                        ?.ifBlank { part.optString("url", "") }
                }
                "image" -> {
                    val src = part.optJSONObject("source")
                    if (src != null) {
                        val b64 = src.optString("data", "")
                        val mime = src.optString("media_type", "image/jpeg")
                        if (b64.isNotBlank()) return b64 to mime
                    }
                    val b64 = part.optString("data", "")
                    if (b64.isNotBlank()) return b64 to part.optString("mimeType", "image/jpeg")
                    part.optString("url", "")
                }
                "file" -> {
                    val mime = part.optString("mime", "")
                    if (mime.startsWith("image/", ignoreCase = true)) {
                        part.optString("url", "")
                    } else null
                }
                else -> null
            }.orEmpty().trim()
            if (dataUri.startsWith("data:", ignoreCase = true) && dataUri.contains(";base64,", ignoreCase = true)) {
                val mime = dataUri.substringAfter("data:").substringBefore(";").ifBlank { "image/jpeg" }
                val b64 = dataUri.substringAfter(";base64,").trim()
                if (b64.isNotBlank()) return b64 to mime
            }
        }
        return null to null
    }

    fun extractContentText(raw: Any?): String {
        return when (raw) {
            is String -> raw
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i)
                    if (part != null) {
                        val pType = part.optString("type", "")
                        if (pType == "text" || pType == "input_text" || pType == "output_text" || pType.isBlank()) {
                            val txt = part.optString("text", "")
                            if (txt.isNotEmpty()) append(txt)
                        }
                    } else if (raw.opt(i) is String) {
                        append(raw.optString(i))
                    }
                }
            }
            else -> ""
        }
    }

    fun isSimpleConversationalTurn(prompt: String): Boolean {
        val raw = prompt.trim()
        if (raw.isEmpty() || raw.length > 60) return false
        if (raw.contains("```") || raw.contains("@") || raw.startsWith("/") || raw.contains("http")) return false
        if (raw.contains("/") || raw.contains("\\")) return false
        if (Regex("""\b[A-Za-z0-9_-]+\.[A-Za-z0-9]{1,8}\b""").containsMatchIn(raw)) return false

        val clean = raw.lowercase(Locale.ROOT).trimEnd('.', '!', '?', ',', ' ')
        val exactConversational = setOf(
            "hi", "hii", "hiii", "hello", "helo", "hey", "heyy", "hola", "namaste",
            "yo", "sup", "ok", "okay", "k", "kk", "thanks", "thank you", "thx", "ty",
            "test", "testing", "ping", "gm", "gn", "bye", "goodbye", "cya",
            "good morning", "good evening", "good afternoon", "good night",
            "how are you", "who are you", "what are you", "what can you do", "help",
            "which model are you", "what model are you", "what model is this",
            "which model is this", "what is your name", "who made you", "who built you",
            "which model", "what model", "are you claude", "are you gemini", "are you gpt"
        )
        if (clean in exactConversational) return true

        val codeOrTaskKeywords = setOf(
            "file", "folder", "project", "code", "build", "compile", "error", "fix", "bug",
            "issue", "crash", "app", "apk", "xml", "kt", "kotlin", "java", "cpp", "c++",
            "jni", "ndk", "imgui", "gradle", "manifest", "smali", "dex", "run", "edit",
            "create", "delete", "update", "modify", "write", "add", "remove", "find",
            "search", "show", "inspect", "explain", "check", "debug", "refactor", "read",
            "logcat", "git", "sql", "sqlite", "mcp", "skill", "plugin", "hermes", "proot"
        )
        val tokens = clean.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (tokens.any { it in codeOrTaskKeywords }) return false

        val casualPrefixes = listOf(
            "hi ", "hello ", "hey ", "good morning", "good afternoon", "good evening",
            "thanks", "thank you", "how are you", "who are you",
            "which model", "what model", "what is your name", "who made you", "are you "
        )
        return casualPrefixes.any { clean.startsWith(it) } || (tokens.size <= 3 && !clean.contains("?"))
    }

    fun compactGreetingSystemPromptForAntigravity(raw: String?): String {
        val base = "You are \"Cursed AI\" (Hermes Agent) in CURSED ACS. Reply directly, concisely, and naturally to greetings or casual queries. No tools are attached on this turn."
        if (raw.isNullOrBlank()) return base
        val rulesMarkers = listOf("MANDATORY USER", "=== GLOBAL", "=== PROJECT", "AGENTS.md", "agent.md", ".acsrules", "Layer ")
        val extraRules = raw.split(Regex("\n{2,}"))
            .map { it.trim() }
            .filter { blk -> blk.isNotEmpty() && rulesMarkers.any { m -> blk.contains(m, ignoreCase = true) } }
            .joinToString("\n\n")
        val combined = if (extraRules.isNotBlank()) "${extraRules.take(2400)}\n\n$base" else base
        return if (combined.length > 2800) combined.take(2780).trimEnd() + "..." else combined
    }

    fun slimSystemPromptForAntigravity(
        raw: String?,
        activeProjectRoot: File?,
        maxChars: Int = 6000
    ): String {
        val cursedHeader = "You are \"Cursed AI\", the expert Android software engineering & reverse-engineering assistant in CURSED ACS. Use the provided tools directly to inspect, read, edit, search, and run commands in the active workspace. Verify comment-only or single-line edits with read_file only (never run compilers, ndk-build, or /tmp scripts), and give one concise final summary."
        val executionPolicy = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY
        val workspaceLine = activeProjectRoot?.absolutePath?.let { "Active workspace root: $it" }.orEmpty()
        if (raw.isNullOrBlank()) {
            return listOf(cursedHeader, executionPolicy, workspaceLine).filter { it.isNotBlank() }.joinToString("\n\n")
        }
        val blocks = raw.split(Regex("\n{2,}"))
        val mandatoryRuleBlocks = ArrayList<String>()
        val priorityBlocks = ArrayList<String>()
        val otherBlocks = ArrayList<String>()
        val seen = HashSet<String>()
        for (block in blocks) {
            val trimmed = block.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase(Locale.ROOT)
            val isMandatoryUserRule = lower.contains("mandatory user") ||
                lower.contains("layer 1") ||
                lower.contains("layer 2") ||
                lower.contains("layer 3") ||
                lower.contains("layer 4") ||
                lower.contains(".acsrules") ||
                lower.contains("agent.md") ||
                lower.contains("agents.md") ||
                lower.contains("critical directive")
            if (!isMandatoryUserRule && (
                lower.contains("hermes agent") ||
                lower.contains("nous research") ||
                lower.contains("hermes-agent.nousresearch.com") ||
                lower.startsWith("# finishing the job") ||
                lower.startsWith("# parallel tool calls") ||
                lower.startsWith("<available_skills>") ||
                (lower.contains("cronjob") && lower.contains("schedule")) ||
                lower.contains("## tools") ||
                lower.contains("### tool") ||
                lower.contains("you have access to the following tools") ||
                lower.contains("skills_list") ||
                lower.contains("delegate_task") ||
                lower.contains("mixture_of_agents") ||
                lower.contains("hermes-verify-") ||
                lower.contains("ad-hoc verification")
            )) {
                continue
            }
            val normKey = trimmed.replace(Regex("\\s+"), " ")
            if (seen.add(normKey)) {
                val isPriority = lower.contains("cursed acs") ||
                    lower.contains("android_host_build") ||
                    lower.contains("offline_ndk") ||
                    lower.contains("execution & build rules")
                when {
                    isMandatoryUserRule -> mandatoryRuleBlocks.add(trimmed)
                    isPriority -> priorityBlocks.add(trimmed)
                    else -> otherBlocks.add(trimmed)
                }
            }
        }
        val kept = mandatoryRuleBlocks + priorityBlocks + otherBlocks
        val body = buildString {
            if (mandatoryRuleBlocks.isNotEmpty()) {
                append(mandatoryRuleBlocks.joinToString("\n\n")).append("\n\n")
            }
            append(cursedHeader)
            append("\n").append(executionPolicy)
            if (workspaceLine.isNotBlank()) append("\n").append(workspaceLine)
            val nonRuleBlocks = priorityBlocks + otherBlocks
            if (nonRuleBlocks.isNotEmpty()) {
                append("\n\n")
                append(nonRuleBlocks.joinToString("\n\n"))
            }
        }.trim()
        return if (body.length > maxChars) {
            body.take((maxChars - 16).coerceAtLeast(120)).trimEnd()
        } else {
            body
        }
    }

    fun toAntigravityToolName(hermesName: String): String {
        val raw = hermesName.trim()
        val lower = raw.lowercase(Locale.ROOT)
        val mapped = when {
            raw == "terminal" -> "run_terminal_command"
            raw == "read_file" -> "read_project_file"
            raw == "search_files" -> "search_project"
            raw == "write_file" -> "write_project_file"
            raw == "patch" -> "patch_project_file"
            raw == "list_dir" || raw == "list_files" -> "list_directory"
            lower.endsWith("android_host_build") -> "android_host_build"
            lower.endsWith("ide_build_apk") -> "ide_build_apk"
            lower.endsWith("get_ide_diagnostics") -> "get_ide_diagnostics"
            lower.endsWith("launch_android_app") -> "launch_android_app"
            lower.endsWith("read_device_logcat") -> "read_device_logcat"
            lower.endsWith("run_host_shell") -> "run_host_shell"
            else -> sanitizeGeminiToolName(raw)
        }
        if (raw.isNotBlank() && mapped != raw) {
            agyToOriginalToolName[mapped] = raw
        }
        return mapped
    }

    fun fromAntigravityToolName(agyName: String): String {
        val clean = agyName.trim()
        agyToOriginalToolName[clean]?.let { return it }
        return when (clean) {
            "run_terminal_command" -> "terminal"
            "read_project_file" -> "read_file"
            "search_project" -> "search_files"
            "write_project_file" -> "write_file"
            "patch_project_file" -> "patch"
            else -> clean
        }
    }

    fun sanitizeGeminiToolName(rawName: String): String {
        val cleaned = rawName.trim().replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        val validStart = if (cleaned.isEmpty() || (!cleaned[0].isLetter() && cleaned[0] != '_')) {
            "t_$cleaned"
        } else {
            cleaned
        }
        return validStart.take(64)
    }

    fun parseOpenAiTools(
        arr: JSONArray?,
        sanitizeForGemini: Boolean = false,
        compactForAntigravity: Boolean = false,
        promptHint: String = ""
    ): List<ToolDefinition> {
        if (arr == null) return emptyList()
        val hasRelevantMcpHint = compactForAntigravity && promptHint.isNotBlank()
        val maxTools = if (compactForAntigravity) (if (hasRelevantMcpHint) 12 else 10) else Int.MAX_VALUE
        val maxToolDesc = if (compactForAntigravity) 70 else if (sanitizeForGemini) 280 else Int.MAX_VALUE
        val maxParamDesc = if (compactForAntigravity) 50 else 180

        val rawItems = mutableListOf<Triple<Int, Int, JSONObject>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fn = obj.optJSONObject("function") ?: obj
            val name = fn.optString("name", "").trim()
            if (name.isBlank()) continue
            val prio = if (compactForAntigravity) antigravityToolPriority(name, promptHint) else 0
            if (compactForAntigravity && prio >= 3) continue
            rawItems.add(Triple(prio, i, fn))
        }

        val selected = if (compactForAntigravity) {
            val core = rawItems.filter { it.first == 0 }.sortedBy { it.second }.take(5)
            val mcpOrExtra = rawItems.filter { it.first in 1..2 }
                .sortedWith(compareBy<Triple<Int, Int, JSONObject>> { it.first }.thenBy { it.second })
                .take((maxTools - core.size).coerceAtLeast(0))
            core + mcpOrExtra
        } else {
            rawItems
        }

        val list = mutableListOf<ToolDefinition>()
        for ((_, _, fn) in selected) {
            val rawName = fn.optString("name", "").trim()
            val name = if (compactForAntigravity) {
                toAntigravityToolName(rawName)
            } else if (sanitizeForGemini) {
                sanitizeGeminiToolName(rawName)
            } else {
                rawName
            }
            val rawDesc = fn.optString("description", "")
            val desc = if (sanitizeForGemini || compactForAntigravity) compactText(rawDesc, maxToolDesc) else rawDesc
            val rawParams = fn.optJSONObject("parameters")
            val sanitizedObj = if (sanitizeForGemini || compactForAntigravity) {
                sanitizeGeminiToolSchema(rawParams, maxDescChars = maxParamDesc)
            } else {
                rawParams ?: JSONObject().put("type", "object").put("properties", JSONObject())
            }
            val propsObj = sanitizedObj.optJSONObject("properties")
            val hasNonEmptyProps = propsObj != null && propsObj.length() > 0
            if (compactForAntigravity && !hasNonEmptyProps) {
                val fallbackProps = JSONObject().put(
                    "input",
                    JSONObject().put("type", "string").put("description", "Optional input")
                )
                sanitizedObj.put("properties", fallbackProps)
            }
            list.add(
                ToolDefinition(
                    name = name,
                    description = desc,
                    parameters = emptyList(),
                    rawInputSchemaJson = sanitizedObj.toString()
                )
            )
        }
        return list
    }

    fun normalizeToolArgumentsJson(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "{}"
        if (runCatching { JSONObject(trimmed) }.isSuccess) return trimmed
        val unfenced = trimmed
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        if (unfenced.startsWith("{") && runCatching { JSONObject(unfenced) }.isSuccess) {
            return unfenced
        }
        val cleaned = unfenced.replace(Regex(",\\s*([}\\]])"), "$1")
        if (cleaned.startsWith("{") && runCatching { JSONObject(cleaned) }.isSuccess) {
            return cleaned
        }
        return "{}"
    }

    private fun compactText(raw: String, maxChars: Int): String {
        val collapsed = raw.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= maxChars) return collapsed
        val slice = collapsed.take(maxChars)
        val lastSpace = slice.lastIndexOf(' ')
        return if (lastSpace > maxChars / 2) slice.substring(0, lastSpace).trimEnd('.', ',', ';') + "." else slice
    }

    fun sanitizeGeminiToolSchema(schema: JSONObject?, maxDescChars: Int = 180): JSONObject {
        if (schema == null) {
            return JSONObject().put("type", "object").put("properties", JSONObject())
        }
        val defs = schema.optJSONObject("\$defs") ?: schema.optJSONObject("definitions")
        val out = sanitizeGeminiSchemaNode(schema, defs, emptySet(), 0, isRoot = true, maxDescChars = maxDescChars)
        out.put("type", "object")
        if (out.optJSONObject("properties") == null) {
            out.put("properties", JSONObject())
        }
        return out
    }

    private fun sanitizeGeminiSchemaNode(
        node: JSONObject,
        defs: JSONObject?,
        visitedRefs: Set<String>,
        depth: Int,
        isRoot: Boolean = false,
        maxDescChars: Int = 180
    ): JSONObject {
        if (depth > 8) return JSONObject().put("type", "string")

        val ref = node.optString("\$ref", "").trim()
        if (ref.isNotEmpty() && defs != null && ref !in visitedRefs) {
            val refName = ref.substringAfterLast('/')
            val resolved = defs.optJSONObject(refName)
            if (resolved != null) {
                val merged = sanitizeGeminiSchemaNode(resolved, defs, visitedRefs + ref, depth + 1, isRoot, maxDescChars)
                node.optString("description", "").takeIf { it.isNotBlank() }?.let { d ->
                    if (!merged.has("description")) merged.put("description", compactText(d, maxDescChars))
                }
                return merged
            }
        }

        val unionArr = node.optJSONArray("anyOf") ?: node.optJSONArray("oneOf")
        if (unionArr != null && unionArr.length() > 0 && !node.has("properties")) {
            val candidates = mutableListOf<JSONObject>()
            for (i in 0 until unionArr.length()) {
                val cand = unionArr.optJSONObject(i) ?: continue
                if (!cand.optString("type", "").equals("null", ignoreCase = true)) {
                    candidates.add(cand)
                }
            }
            if (candidates.isNotEmpty()) {
                val preferred = candidates.firstOrNull { it.optString("type").equals("object", ignoreCase = true) || it.has("properties") }
                    ?: candidates.firstOrNull { it.optString("type").equals("array", ignoreCase = true) || it.has("items") }
                    ?: candidates.firstOrNull { it.optString("type").equals("string", ignoreCase = true) }
                    ?: candidates.first()
                val sanitized = sanitizeGeminiSchemaNode(preferred, defs, visitedRefs, depth + 1, isRoot, maxDescChars)
                node.optString("description", "").takeIf { it.isNotBlank() }?.let { d ->
                    if (!sanitized.has("description")) sanitized.put("description", compactText(d, maxDescChars))
                }
                return sanitized
            }
        }

        val out = JSONObject()
        val rawType = node.opt("type")
        val resolvedType = when (rawType) {
            is JSONArray -> {
                (0 until rawType.length())
                    .map { rawType.optString(it, "").trim().lowercase(Locale.ROOT) }
                    .firstOrNull { it.isNotBlank() && it != "null" }
                    ?: "string"
            }
            is String -> rawType.trim().lowercase(Locale.ROOT).ifBlank {
                when {
                    node.has("properties") -> "object"
                    node.has("items") -> "array"
                    isRoot -> "object"
                    else -> "string"
                }
            }
            else -> when {
                node.has("properties") -> "object"
                node.has("items") -> "array"
                isRoot -> "object"
                else -> "string"
            }
        }.let { t ->
            when (t) {
                "string", "integer", "number", "boolean", "array", "object" -> t
                "int" -> "integer"
                "float", "double" -> "number"
                "bool" -> "boolean"
                else -> if (isRoot || node.has("properties")) "object" else "string"
            }
        }
        out.put("type", resolvedType)

        node.optString("description", "").takeIf { it.isNotBlank() }?.let { desc ->
            out.put("description", compactText(desc, maxDescChars))
        }

        val enumArr = node.optJSONArray("enum")
        if (enumArr != null && enumArr.length() > 0) {
            val cleanEnum = JSONArray()
            for (i in 0 until enumArr.length()) {
                val v = enumArr.opt(i)
                if (v != null && v != JSONObject.NULL) cleanEnum.put(v)
            }
            if (cleanEnum.length() > 0) out.put("enum", cleanEnum)
        }

        if (resolvedType == "object") {
            val propsObj = node.optJSONObject("properties")
            val cleanProps = JSONObject()
            if (propsObj != null) {
                val keys = propsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val propNode = propsObj.optJSONObject(key) ?: continue
                    val sanitizedChild = sanitizeGeminiSchemaNode(propNode, defs, visitedRefs, depth + 1, isRoot = false, maxDescChars = maxDescChars)
                    if (sanitizedChild.optString("type") == "object" &&
                        (sanitizedChild.optJSONObject("properties")?.length() ?: 0) == 0
                    ) {
                        val fallbackChild = JSONObject().put("type", "string")
                        sanitizedChild.optString("description", "").takeIf { it.isNotBlank() }?.let {
                            fallbackChild.put("description", it)
                        }
                        cleanProps.put(key, fallbackChild)
                    } else {
                        cleanProps.put(key, sanitizedChild)
                    }
                }
            }
            if (cleanProps.length() > 0 || isRoot) {
                out.put("properties", cleanProps)
            }

            val reqArr = node.optJSONArray("required")
            if (reqArr != null && reqArr.length() > 0) {
                val cleanReq = JSONArray()
                for (i in 0 until reqArr.length()) {
                    val reqKey = reqArr.optString(i, "").trim()
                    if (reqKey.isNotEmpty() && cleanProps.has(reqKey)) {
                        cleanReq.put(reqKey)
                    }
                }
                if (cleanReq.length() > 0) out.put("required", cleanReq)
            }
        } else if (resolvedType == "array") {
            val itemsObj = node.optJSONObject("items")
                ?: node.optJSONArray("items")?.optJSONObject(0)
            val sanitizedItems = if (itemsObj != null) {
                sanitizeGeminiSchemaNode(itemsObj, defs, visitedRefs, depth + 1, isRoot = false, maxDescChars = maxDescChars)
            } else {
                JSONObject().put("type", "string")
            }
            if (sanitizedItems.optString("type") == "object" &&
                (sanitizedItems.optJSONObject("properties")?.length() ?: 0) == 0
            ) {
                out.put("items", JSONObject().put("type", "string"))
            } else {
                out.put("items", sanitizedItems)
            }
        }

        return out
    }

    private fun antigravityToolPriority(name: String, promptHint: String = ""): Int {
        val n = name.lowercase(Locale.ROOT)
        if (n in setOf(
                "read_file", "search_files", "patch", "write_file", "terminal",
                "execute_command", "run_command", "bash", "shell",
                "edit_file", "replace_in_file", "grep", "glob", "find_files",
                "list_files", "list_dir", "list_directory"
            )
        ) return 0

        val hint = promptHint.lowercase(Locale.ROOT)
        val wantsRe = hint.contains("apk") || hint.contains("dex") || hint.contains(".so") ||
            hint.contains("elf") || hint.contains("il2cpp") || hint.contains("dump.cs") ||
            hint.contains("offset") || hint.contains("hook") || hint.contains("reverse") ||
            hint.contains("symbol") || hint.contains("manifest") || hint.contains("arm64")
        val wantsGit = hint.contains("git") || hint.contains("diff") || hint.contains("commit")
        val wantsDb = hint.contains("sqlite") || hint.contains(".db") || hint.contains("database") || hint.contains("room")
        val wantsWeb = hint.contains("http") || hint.contains("docs") || hint.contains("context7") || hint.contains("fetch")
        val wantsMem = hint.contains("memory") || hint.contains("remember") || hint.contains("note")
        val wantsBuild = hint.contains("build") || hint.contains("compile") || hint.contains("ndk") ||
            hint.contains("gradle") || hint.contains("assemble") || hint.contains("android.mk") ||
            hint.contains("application.mk") || hint.contains("cmake") || hint.contains("apk") ||
            hint.contains("rebuild") || hint.contains("android_host_build") || hint.contains("offline")
        val wantsDiag = hint.contains("error") || hint.contains("fix") || hint.contains("diagnostic") ||
            hint.contains("crash") || hint.contains("log") || hint.contains("warning") ||
            hint.contains("problem") || hint.contains("fail") || hint.contains("undefined") ||
            hint.contains("unresolved") || hint.contains("get_ide_diagnostics") || hint.contains("logcat")
        val wantsLaunch = hint.contains("launch") || hint.contains("open app") || hint.contains("start app") ||
            hint.contains("run app") || hint.contains("package") || hint.contains("activity") ||
            hint.contains("com.")
        val wantsHostShell = hint.contains("shell") || hint.contains("adb") || hint.contains("rish") ||
            hint.contains("shizuku") || hint.contains("termux") || hint.contains("am ") ||
            hint.contains("pm ") || hint.contains("host") || hint.contains("command") ||
            hint.contains("execute") || hint.contains("run ")
        val wantsMcpExplicit = hint.contains("mcp")

        val isCoreHostTool = n.contains("android_host_build") || n.contains("ide_build_apk") ||
            n.contains("get_ide_diagnostics") || n.contains("launch_android_app") ||
            n.contains("read_device_logcat") || n.contains("run_host_shell")
        val isRelevantMcp = when {
            (wantsBuild || wantsDiag || wantsMcpExplicit) && (n.contains("android_host_build") || n.contains("ide_build_apk")) -> true
            (wantsBuild || wantsDiag || wantsMcpExplicit) && n.contains("get_ide_diagnostics") -> true
            (wantsLaunch || wantsMcpExplicit) && n.contains("launch_android_app") -> true
            (wantsDiag || wantsLaunch || wantsMcpExplicit) && n.contains("read_device_logcat") -> true
            (wantsHostShell || wantsLaunch || wantsBuild || wantsMcpExplicit) && n.contains("run_host_shell") -> true
            (wantsRe || wantsMcpExplicit) && (n.contains("apk_") || n.contains("dex_") || n.contains("elf_") || n.contains("il2cpp_") || n.contains("arm_patch")) -> true
            (wantsGit || wantsMcpExplicit) && n.contains("git_") -> true
            (wantsDb || wantsMcpExplicit) && n.contains("sqlite_") -> true
            (wantsWeb || wantsMcpExplicit) && (n.contains("web_fetch") || n.contains("resolve-library") || n.contains("get-library")) -> true
            (wantsMem || wantsMcpExplicit) && n.contains("memory_") -> true
            wantsMcpExplicit && (n.contains("mcp_") || n.contains("android_")) -> true
            else -> false
        }
        return when {
            isRelevantMcp -> 1
            isCoreHostTool -> 2
            n.startsWith("file_") || n.startsWith("project_") || n.startsWith("build_") || n.startsWith("acs_") -> 2
            else -> 3
        }
    }
}
