package com.tom.rv2ide.artificial.opencode

import android.content.Context
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
import com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy
import com.tom.rv2ide.artificial.plugins.PluginHookEvent
import com.tom.rv2ide.artificial.plugins.PluginManager
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.ActionType
import com.tom.rv2ide.artificial.policy.AgentExecutionMode
import com.tom.rv2ide.artificial.policy.ApprovalManager
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.policy.UserApprovalResult
import com.tom.rv2ide.artificial.rules.RulesManager
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
import com.tom.rv2ide.editor.sync.EditorSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class OpenCodeTurnResult(
    val success: Boolean,
    val finalText: String,
    val modifiedFiles: List<AIAgentManager.ModificationResult>,
    val rollbackSessionId: String?,
    val hookWarnings: List<String> = emptyList(),
    val errorMessage: String? = null,
    val nativeImageFailed: Boolean = false,
    val promptCharCount: Int = 0
)

/**
 * Native OpenCode v2 HTTP/SSE client wired cleanly into CURSED ACS:
 * - Routes LLM calls through [LocalAgentLlmProxy] (`127.0.0.1:<port>/v1`) so OpenCode shares
 *   Antigravity OAuth, OpenAI OAuth, OpenCode rotating keys, and all 321 API providers.
 * - Registers `/mcp` host bridge (`cursed_acs_mcp`) for `android_host_build`, `get_ide_diagnostics`,
 *   Android RE MCPs, and user-enabled MCP servers.
 * - Routes permission requests through [ActionPolicyGate] (`Turbo` / `Approve` / `Plan` + Ask-Before-Build).
 * - Captures pre-edit [AutonomousRollbackManager] snapshots, reloads open tabs via [EditorSyncManager],
 *   runs `ON_POST_EDIT` plugin hooks, and supports `⚡ Steer` interruption via `/api/session/{id}/interrupt`.
 */
class OpenCodeClient(private val context: Context) {

    private val appContext = context.applicationContext ?: context
    private val engineMgr = OpenCodeEngineManager.getInstance(appContext)
    private val sessionPrefs = appContext.getSharedPreferences("opencode_session_map_v1", Context.MODE_PRIVATE)
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val cancelled = AtomicBoolean(false)
    // Independent background scope so Turbo permission auto-replies never cancel on Activity/Fragment lifecycle
    private val permissionReplyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun isTurboMode(): Boolean = ActionPolicyGate.isTurboModeActive(appContext)

    private fun isValidOpenCodeSessionId(id: String?): Boolean =
        !id.isNullOrBlank() && id.startsWith("ses_")

    private fun workspaceMapKey(chatSessionId: String, projectRoot: File?): String =
        "map_${engineMgr.computeWorkspaceHash(projectRoot)}_$chatSessionId"

    private fun getMappedServerSessionId(chatSessionId: String, projectRoot: File?): String? {
        val mapped = sessionPrefs.getString(workspaceMapKey(chatSessionId, projectRoot), null)
            ?.takeIf { isValidOpenCodeSessionId(it) } ?: return null
        val expectedCanon = engineMgr.canonicalProjectPath(projectRoot)
        if (expectedCanon.isNotBlank()) {
            val savedProj = sessionPrefs.getString("proj_of_server_$mapped", null)
            if (savedProj != expectedCanon) {
                clearMappedServerSessionId(chatSessionId, projectRoot)
                return null
            }
        }
        return mapped
    }

    private fun saveMappedServerSessionId(chatSessionId: String, projectRoot: File?, serverSessionId: String) {
        if (isValidOpenCodeSessionId(serverSessionId)) {
            val canon = engineMgr.canonicalProjectPath(projectRoot)
            sessionPrefs.edit()
                .putString(workspaceMapKey(chatSessionId, projectRoot), serverSessionId)
                .apply {
                    if (canon.isNotBlank()) putString("proj_of_server_$serverSessionId", canon)
                }
                .apply()
        }
    }

    private fun clearMappedServerSessionId(chatSessionId: String, projectRoot: File?) {
        val key = workspaceMapKey(chatSessionId, projectRoot)
        val existing = sessionPrefs.getString(key, null)
        sessionPrefs.edit()
            .remove(key)
            .apply {
                if (!existing.isNullOrBlank()) remove("proj_of_server_$existing")
            }
            .apply()
    }

    private fun normalizeOpenCodeModelSlug(modelId: String): String {
        val clean = modelId.trim().ifBlank { "default" }
        return when {
            clean.startsWith("opencode/", ignoreCase = true) ->
                clean.substringAfter('/').trim().ifBlank { clean }
            clean.startsWith("cursed-proxy/", ignoreCase = true) ->
                clean.substringAfter('/').trim().ifBlank { clean }
            else -> clean
        }
    }

    private fun resolveOpenCodeTargetModel(
        providerId: String,
        modelId: String,
        forceLegacyProxy: Boolean = false
    ): Pair<String, String> {
        val cleanModel = modelId.trim().ifBlank { "default" }
        val isOpenCodeProv = OpenCodeAuthClient.isOpenCodeProviderOrModel(providerId, cleanModel)
        if (forceLegacyProxy) {
            val proxyModel = if (isOpenCodeProv) normalizeOpenCodeModelSlug(cleanModel) else cleanModel.removePrefix("cursed-proxy/")
            return Pair("cursed-proxy", proxyModel)
        }
        if (isOpenCodeProv) {
            if (cleanModel.contains('/')) {
                val targetProv = cleanModel.substringBefore('/').trim()
                val targetModel = cleanModel.substringAfter('/').trim().ifBlank { cleanModel }
                if (targetProv.isNotBlank() && !targetProv.equals("cursed-proxy", ignoreCase = true)) {
                    return Pair(targetProv, targetModel)
                }
                if (targetProv.equals("cursed-proxy", ignoreCase = true)) {
                    return Pair("cursed-proxy", targetModel)
                }
            }
            // Primary path: Direct Native Bun connection to opencode.ai with synced auth.json
            return Pair("opencode", cleanModel)
        }
        return Pair("cursed-proxy", cleanModel.removePrefix("cursed-proxy/"))
    }

    private fun buildFreeOpenCodeFallbackModels(currentModelId: String): List<String> {
        val normCurrent = currentModelId.trim().removePrefix("opencode/").lowercase(java.util.Locale.ROOT)
        val priority = listOf("deepseek-v4.1-flash-free", "mimo-v2.6-flash-free", "big-pickle")
        val discovered = runCatching {
            com.tom.rv2ide.artificial.providers.ProviderRegistryManager.getInstance(appContext)
                .getCachedModels("opencode")
                .map { it.id.trim().removePrefix("opencode/") }
                .filter { isFreeOpenCodeModel(it) }
        }.getOrDefault(emptyList())
        return (priority + discovered)
            .distinctBy { it.lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotBlank() && it.lowercase(java.util.Locale.ROOT) != normCurrent }
    }

    private fun isFreeOpenCodeModel(modelId: String): Boolean {
        val m = modelId.trim().lowercase().removePrefix("opencode/")
        return m.endsWith("-free") || m == "big-pickle" || m == "gpt-5-nano" || m.contains("free")
    }

    private fun clearAllMappedSessionsForSwitch() {
        sessionPrefs.edit().clear().apply()
    }

    private fun isOpenCodeRotatableError(errMsg: String?): Boolean {
        return OpenCodeAuthClient.isFreeTierOrQuotaLimitError(errMsg, isOpenCodeContext = true)
    }

    private fun isDirectNativeFallbackEligibleError(
        errMsg: String?,
        nativeImageFailed: Boolean = false
    ): Boolean {
        if (nativeImageFailed) return true
        if (errMsg.isNullOrBlank()) return true
        val l = errMsg.trim().lowercase(java.util.Locale.ROOT)
        if (l == "cancelled") return false
        return isOpenCodeRotatableError(errMsg) ||
            l.contains("http ") ||
            l.contains("status ") ||
            l.contains("provider") ||
            l.contains("credential") ||
            l.contains("auth") ||
            l.contains("freeusagelimit") ||
            l.contains("free usage limit") ||
            l.contains("tls") ||
            l.contains("ssl") ||
            l.contains("cert") ||
            l.contains("connect") ||
            l.contains("socket") ||
            l.contains("reset by peer") ||
            l.contains("broken pipe") ||
            l.contains("eof") ||
            l.contains("timeout") ||
            l.contains("timed out") ||
            l.contains("unreachable") ||
            l.contains("dns") ||
            l.contains("fetch") ||
            l.contains("empty") ||
            l.contains("stream") ||
            l.contains("not found") ||
            l.contains("400") ||
            l.contains("404") ||
            l.contains("500") ||
            l.contains("502") ||
            l.contains("503") ||
            l.contains("504") ||
            l.contains("failed") ||
            l.contains("error")
    }

    private fun isPayloadOrContextLimitError(errMsg: String?): Boolean {
        if (errMsg.isNullOrBlank()) return false
        val l = errMsg.lowercase(java.util.Locale.ROOT)
        return l.contains("context") ||
            l.contains("too large") ||
            l.contains("payload") ||
            l.contains("max_tokens") ||
            l.contains("token limit") ||
            l.contains("413")
    }

    private fun isSessionRejectedError(errMsg: String?): Boolean {
        if (errMsg.isNullOrBlank()) return false
        val l = errMsg.lowercase(java.util.Locale.ROOT)
        return l.contains("invalid session") ||
            l.contains("session not found") ||
            l.contains("sessionid") ||
            l.contains("session_id") ||
            (l.contains("session") && (l.contains("not found") || l.contains("expired") || l.contains("404") || l.contains("410"))) ||
            (l.contains("notfound") && !l.contains("model"))
    }

    private fun extractCooldownSecondsFromError(errMsg: String?): Long {
        if (errMsg.isNullOrBlank()) return 60L
        val m = Regex("""(?:retry[-_\s]*(?:after|in)\s*:?\s*)(\d+)\s*(s|sec|seconds|m|min)?""", RegexOption.IGNORE_CASE).find(errMsg)
        if (m != null) {
            val v = m.groupValues[1].toLongOrNull() ?: return 60L
            val unit = m.groupValues[2].lowercase()
            return (if (unit.startsWith("m")) v * 60L else v).coerceIn(15L, 3600L)
        }
        return 60L
    }

    @Volatile
    private var activeServer: OpenCodeEngineManager.RunningServer? = null

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeChatSessionId: String? = null

    @Volatile
    private var activeProjectRoot: File? = null

    @Volatile
    private var activeStreamCall: Call? = null

    private fun interruptedFlagKey(chatSessionId: String, projectRoot: File?): String =
        "interrupted_${workspaceMapKey(chatSessionId, projectRoot)}"

    private fun markSessionInterrupted(chatSessionId: String?, projectRoot: File?, interrupted: Boolean) {
        val sid = chatSessionId?.takeIf { it.isNotBlank() } ?: return
        sessionPrefs.edit().putBoolean(interruptedFlagKey(sid, projectRoot), interrupted).apply()
    }

    private fun wasSessionInterrupted(chatSessionId: String, projectRoot: File?): Boolean =
        sessionPrefs.getBoolean(interruptedFlagKey(chatSessionId, projectRoot), false)

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private val sseClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private data class OpenCodeToolCallState(
        val id: String,
        var toolName: String = "",
        val inputBuf: StringBuilder = StringBuilder(),
        var inputObj: JSONObject? = null,
        val outputBuf: StringBuilder = StringBuilder(),
        var errorText: String = "",
        var subtitle: String = "",
        var startedAtMs: Long = System.currentTimeMillis(),
        var status: ActivityEventStatus = ActivityEventStatus.RUNNING,
        var preEditCaptured: Boolean = false,
        var preEditContent: String? = null,
        var linesAdded: Int = 0,
        var linesRemoved: Int = 0,
        var unifiedDiff: String? = null
    )

    private fun extractOpenCodeErrorMessage(obj: JSONObject?): String {
        if (obj == null) return ""
        val errObj = obj.optJSONObject("error")
        val direct = errObj?.optString("message", "")?.trim().orEmpty()
            .ifBlank { obj.optString("message", "").trim() }
        val cause = errObj?.optString("cause", "")?.trim().orEmpty()
            .ifBlank { obj.optString("cause", "").trim() }
        if (direct.isNotBlank()) {
            return if (cause.isNotBlank() && !direct.contains(cause)) "$direct ($cause)" else direct
        }
        val respBody = errObj?.optJSONObject("response")?.optString("body", "")?.trim().orEmpty()
        if (respBody.isNotBlank()) {
            val nested = runCatching {
                val bJson = JSONObject(respBody)
                bJson.optJSONObject("error")?.optString("message", "")?.trim()
                    ?.ifBlank { bJson.optString("message", "").trim() }
            }.getOrNull()
            if (!nested.isNullOrBlank()) return nested
            return respBody.take(260)
        }
        return cause
    }

    private fun parseToolInputObject(container: JSONObject?): Pair<JSONObject?, String> {
        if (container == null) return null to ""
        val candidateKeys = listOf("input", "args", "arguments", "parameters", "rawInput")
        for (k in candidateKeys) {
            val raw = container.opt(k) ?: continue
            if (raw === JSONObject.NULL) continue
            when (raw) {
                is JSONObject -> if (raw.length() > 0) return raw to raw.toString(2)
                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.isNotEmpty()) {
                        val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
                        if (parsed != null) return parsed to parsed.toString(2)
                        return null to trimmed
                    }
                }
            }
        }
        return null to ""
    }

    private fun resolveToolNameFromPayload(props: JSONObject, existingName: String = ""): String {
        val candidates = listOf(
            props.optString("name", ""),
            props.optString("tool", ""),
            props.optString("toolName", ""),
            props.optJSONObject("call")?.optString("name", "").orEmpty(),
            props.optJSONObject("call")?.optString("tool", "").orEmpty(),
            props.optJSONObject("part")?.optString("tool", "").orEmpty(),
            props.optJSONObject("part")?.optString("name", "").orEmpty(),
            props.optJSONObject("metadata")?.optString("tool", "").orEmpty(),
            props.optJSONObject("metadata")?.optString("name", "").orEmpty(),
            existingName
        )
        for (c in candidates) {
            val t = c.trim()
            if (t.isNotBlank() && !t.equals("tool", ignoreCase = true) && !t.equals("step", ignoreCase = true)) {
                return t
            }
        }
        return existingName.takeIf { it.isNotBlank() } ?: ""
    }

    private fun inferToolNameFromInput(inputObj: JSONObject?, rawInput: String): String {
        if (inputObj != null) {
            return when {
                inputObj.has("command") || inputObj.has("cmd") -> "bash"
                inputObj.has("patch") || inputObj.has("oldString") || inputObj.has("old_string") || inputObj.has("newString") -> "edit"
                inputObj.has("content") && (inputObj.has("filePath") || inputObj.has("path")) -> "write"
                inputObj.has("pattern") || inputObj.has("query") -> "grep"
                inputObj.has("url") -> "webfetch"
                inputObj.has("todos") -> "todowrite"
                inputObj.has("filePath") || inputObj.has("path") || inputObj.has("file") -> "read"
                else -> "action"
            }
        }
        return if (rawInput.isNotBlank()) "action" else "tool"
    }

    private fun extractReadLineRange(
        inp: JSONObject?,
        metaObj: JSONObject?,
        outputText: String,
        absFilePath: String?,
        status: ActivityEventStatus
    ): String? {
        val startKeys = listOf("offset", "startLine", "start_line", "StartLine", "from", "line")
        val endKeys = listOf("endLine", "end_line", "EndLine", "to")
        val limitKeys = listOf("limit", "lines", "count", "numLines", "linesRead")

        fun optPositiveInt(obj: JSONObject?, keys: List<String>): Int? {
            if (obj == null) return null
            for (k in keys) {
                val v = obj.optInt(k, -1)
                if (v > 0) return v
            }
            return null
        }

        val explicitStart = optPositiveInt(inp, startKeys) ?: optPositiveInt(metaObj, startKeys)
        val explicitEnd = optPositiveInt(inp, endKeys) ?: optPositiveInt(metaObj, endKeys)
        val explicitLimit = optPositiveInt(inp, limitKeys) ?: optPositiveInt(metaObj, limitKeys)

        if (explicitStart != null && explicitEnd != null && explicitEnd >= explicitStart) {
            return "$explicitStart-$explicitEnd"
        }

        // Parse OpenCode numbered output lines (e.g. `00001| ...` or `1: ...`) or compute returned line count
        var minOutLine: Int? = null
        var maxOutLine: Int? = null
        var contentLineCount = 0
        if (outputText.isNotBlank()) {
            val numberedLineRegex = Regex("""^\s*(\d{1,6})[|:\t]""")
            var inWrapperTag = false
            for (rawLine in outputText.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.equals("<file>", ignoreCase = true) ||
                    trimmed.equals("<content>", ignoreCase = true) ||
                    trimmed.startsWith("<path>", ignoreCase = true)
                ) {
                    inWrapperTag = true
                    continue
                }
                if (trimmed.equals("</file>", ignoreCase = true) ||
                    trimmed.equals("</content>", ignoreCase = true) ||
                    trimmed.startsWith("(End of file", ignoreCase = true) ||
                    trimmed.startsWith("(File has more lines", ignoreCase = true)
                ) {
                    continue
                }
                if (inWrapperTag && trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length < 32) {
                    continue
                }
                contentLineCount++
                val m = numberedLineRegex.find(rawLine)
                val num = m?.groupValues?.get(1)?.toIntOrNull()
                if (num != null && num > 0) {
                    minOutLine = if (minOutLine == null) num else minOf(minOutLine, num)
                    maxOutLine = if (maxOutLine == null) num else maxOf(maxOutLine, num)
                }
            }
        }

        if (minOutLine != null && maxOutLine != null && maxOutLine >= minOutLine) {
            val start = explicitStart ?: minOutLine
            val end = maxOf(start, maxOutLine)
            return "$start-$end"
        }

        if (explicitStart != null && explicitLimit != null) {
            return "$explicitStart-${explicitStart + explicitLimit - 1}"
        }
        if (explicitStart != null && contentLineCount > 0) {
            return "$explicitStart-${explicitStart + contentLineCount - 1}"
        }
        if (explicitStart == null && explicitLimit != null) {
            val endBound = if (contentLineCount in 1..explicitLimit) contentLineCount else explicitLimit
            return "1-$endBound"
        }
        if (contentLineCount > 0) {
            val start = explicitStart ?: 1
            return "$start-${start + contentLineCount - 1}"
        }
        if (status == ActivityEventStatus.COMPLETED && !absFilePath.isNullOrBlank()) {
            val f = File(absFilePath)
            if (f.exists() && f.isFile && f.length() in 1L..1_048_576L) {
                val diskLines = runCatching {
                    f.bufferedReader(Charsets.UTF_8).use { r ->
                        var c = 0
                        while (r.readLine() != null) c++
                        c
                    }
                }.getOrDefault(0)
                if (diskLines > 0) {
                    val start = explicitStart ?: 1
                    return "$start-$diskLines"
                }
            }
        }
        return explicitStart?.let { "$it-$it" }
    }

    private data class ShellFileInspection(
        val absPath: String,
        val range: String?
    )

    private fun parseShellFileInspection(
        command: String?,
        projectRoot: File?,
        outputText: String,
        status: ActivityEventStatus
    ): ShellFileInspection? {
        val raw = command?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        // Never reclassify commands that chain mutations, redirection, or non-read scripts
        if (raw.contains('>') || raw.contains(';') || raw.contains("&&") || raw.contains("||") ||
            raw.contains("sed -i", ignoreCase = true)
        ) {
            return null
        }
        val firstSeg = raw.substringBefore('|').trim()
        val lower = firstSeg.lowercase()
        val isReadCmd = lower.startsWith("sed ") || lower.startsWith("head ") ||
            lower.startsWith("tail ") || lower.startsWith("cat ") || lower.startsWith("nl ")
        if (!isReadCmd) return null

        // Tokenize command preserving quoted paths
        val tokens = Regex("""'([^']*)'|"([^"]*)"|(\S+)""").findAll(raw).map { m ->
            m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } }
        }.toList()
        if (tokens.isEmpty()) return null

        // Extract candidate file path (last non-flag token before any pipe, or last file-like token)
        val pipeIdx = tokens.indexOf("|")
        val prePipeTokens = if (pipeIdx >= 0) tokens.subList(0, pipeIdx) else tokens
        val cmdName = prePipeTokens.firstOrNull()?.lowercase() ?: return null

        var candidatePath: String? = null
        var i = 1
        while (i < prePipeTokens.size) {
            val tok = prePipeTokens[i]
            if (tok == "-n" || tok == "-e" || tok == "-c" || tok == "-b" || tok == "-f") {
                if (cmdName == "sed" || cmdName == "head" || cmdName == "tail") {
                    i += 2
                    continue
                }
            }
            if (tok.startsWith("-")) {
                i++
                continue
            }
            if (cmdName == "sed" && Regex("""^\d+(?:,\d+)?p$""").matches(tok)) {
                i++
                continue
            }
            candidatePath = tok
            i++
        }
        val cleanTarget = candidatePath?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("-") } ?: return null
        val resolvedFile = File(cleanTarget).let { f ->
            if (f.isAbsolute || projectRoot == null) f else File(projectRoot, cleanTarget)
        }
        if (resolvedFile.isDirectory) return null
        if (!resolvedFile.exists() && !cleanTarget.contains('.') && !cleanTarget.contains('/')) return null

        // Extract explicit range from sed/head/nl flags
        var range: String? = null
        val sedMatch = Regex("""sed\s+-n\s+['"]?(\d+)(?:,(\d+))?p['"]?""").find(raw)
        if (sedMatch != null) {
            val s = sedMatch.groupValues[1].toIntOrNull()
            val e = sedMatch.groupValues[2].toIntOrNull() ?: s
            if (s != null && e != null && e >= s) range = "$s-$e"
        }
        if (range == null && cmdName == "head") {
            val hm = Regex("""head\s+(?:-n\s*|-)?(\d+)""").find(firstSeg)
            val n = hm?.groupValues?.get(1)?.toIntOrNull() ?: 10
            if (n > 0) range = "1-$n"
        }
        if (range == null) {
            range = extractReadLineRange(null, null, outputText, resolvedFile.absolutePath, status)
        }
        return ShellFileInspection(resolvedFile.absolutePath, range)
    }

    private fun buildOpenCodeActivityEvent(
        state: OpenCodeToolCallState,
        props: JSONObject?,
        projectRoot: File?,
        durationMs: Long
    ): AgentActivityEvent {
        val metaObj = props?.optJSONObject("metadata")
        val parsedFromBuf = if (state.inputObj != null) state.inputObj else {
            val bufStr = state.inputBuf.toString().trim()
            if (bufStr.startsWith("{")) runCatching { JSONObject(bufStr) }.getOrNull() else null
        }
        val inp = parsedFromBuf
        val rawInputText = when {
            inp != null && inp.length() > 0 -> runCatching { inp.toString(2) }.getOrDefault(inp.toString())
            state.inputBuf.isNotBlank() -> state.inputBuf.toString().trim()
            else -> ""
        }
        val effectiveToolName = state.toolName.takeIf {
            it.isNotBlank() && !it.equals("tool", ignoreCase = true)
        } ?: inferToolNameFromInput(inp, rawInputText)
        state.toolName = effectiveToolName

        val rawFilePath = sequenceOf(
            inp?.optString("filePath", ""),
            inp?.optString("path", ""),
            inp?.optString("file", ""),
            metaObj?.optString("filePath", ""),
            metaObj?.optString("filepath", ""),
            metaObj?.optString("path", "")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        var resolvedAbsFilePath = rawFilePath?.let { p ->
            val f = File(p)
            if (f.isAbsolute || projectRoot == null) f.absolutePath else File(projectRoot, p).absolutePath
        }

        val rawCommand = sequenceOf(
            inp?.optString("command", ""),
            inp?.optString("cmd", ""),
            metaObj?.optString("command", "")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val rawQuery = sequenceOf(
            inp?.optString("pattern", ""),
            inp?.optString("query", ""),
            inp?.optString("url", ""),
            inp?.optString("glob", ""),
            metaObj?.optString("pattern", "")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()

        val metaTitle = sequenceOf(
            metaObj?.optString("title", ""),
            props?.optString("title", ""),
            state.subtitle
        ).firstOrNull { !it.isNullOrBlank() }?.trim().orEmpty()

        val formattedCodeModeTitle = com.tom.rv2ide.artificial.hermes.AcpAgentClient
            .describeCodeModeToolCall(effectiveToolName, rawInputText)
            .takeIf { it.isNotBlank() && !it.equals(effectiveToolName, ignoreCase = true) }

        val metaMap = mutableMapOf("openCodeTool" to "true")
        val lower = effectiveToolName.lowercase()
        val isListToolName = lower == "ls" || lower == "list" || lower == "list_directory" ||
            lower == "list_dir" || lower == "list_files" || lower == "list_project_files" ||
            lower == "readdir" || lower == "dir" || lower == "tree"
        val isDirectoryTarget = resolvedAbsFilePath?.let { File(it).isDirectory } == true ||
            metaObj?.optString("type", "").equals("directory", ignoreCase = true) ||
            state.outputBuf.toString().trimStart().startsWith("<directory>", ignoreCase = true)

        var evType = when {
            formattedCodeModeTitle != null && formattedCodeModeTitle.startsWith("Read ") -> ActivityEventType.FILE_READ
            formattedCodeModeTitle != null && formattedCodeModeTitle.startsWith("Edit ") -> ActivityEventType.FILE_WRITE
            formattedCodeModeTitle != null && formattedCodeModeTitle.startsWith("Search ") -> ActivityEventType.SEARCH
            formattedCodeModeTitle != null && formattedCodeModeTitle.startsWith("Ran ") -> ActivityEventType.TERMINAL_COMMAND
            formattedCodeModeTitle != null -> ActivityEventType.TOOL_CALL
            else -> mapToolEventType(effectiveToolName)
        }
        if (evType == ActivityEventType.TERMINAL_COMMAND && !rawCommand.isNullOrBlank()) {
            val shellInspection = parseShellFileInspection(
                command = rawCommand,
                projectRoot = projectRoot,
                outputText = state.outputBuf.toString(),
                status = state.status
            )
            if (shellInspection != null) {
                evType = ActivityEventType.FILE_READ
                resolvedAbsFilePath = shellInspection.absPath
                shellInspection.range?.let { metaMap["range"] = it }
            }
        }

        if (isListToolName || (evType == ActivityEventType.FILE_READ && isDirectoryTarget)) {
            metaMap["canonicalTool"] = "list_directory"
            evType = ActivityEventType.TOOL_CALL
        } else if (lower == "webfetch" || lower == "websearch" || lower == "web_search") {
            metaMap["canonicalTool"] = "web_search"
        } else if (lower.startsWith("cursed_acs_mcp_") || lower.contains("mcp")) {
            metaMap["mcpServer"] = "cursed_acs_mcp"
            metaMap["mcpTool"] = effectiveToolName.removePrefix("cursed_acs_mcp_")
        }

        val primaryTarget = sequenceOf(
            resolvedAbsFilePath?.let { File(it).name.ifBlank { it } },
            rawFilePath?.let { File(it).name.ifBlank { it } },
            rawCommand,
            rawQuery,
            metaTitle
        ).firstOrNull { !it.isNullOrBlank() }?.take(72).orEmpty()

        if (evType == ActivityEventType.FILE_READ && !isDirectoryTarget && !metaMap.containsKey("range")) {
            extractReadLineRange(
                inp = inp,
                metaObj = metaObj,
                outputText = state.outputBuf.toString(),
                absFilePath = resolvedAbsFilePath,
                status = state.status
            )?.let { metaMap["range"] = it }
        }
        if (evType == ActivityEventType.FILE_WRITE && !resolvedAbsFilePath.isNullOrBlank()) {
            val targetFile = File(resolvedAbsFilePath)
            if (!state.preEditCaptured && state.status == ActivityEventStatus.RUNNING) {
                state.preEditCaptured = true
                if (targetFile.exists() && targetFile.isFile && targetFile.length() <= 512_000L &&
                    !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(resolvedAbsFilePath)
                ) {
                    state.preEditContent = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull()
                }
            }
            // Extract diff counts from SSE metadata (`filediff` / `diff`), `oldString`/`newString`, `patch`, or file snapshot
            val fileDiffObj = metaObj?.optJSONObject("filediff")
                ?: props?.optJSONObject("filediff")
                ?: props?.optJSONObject("state")?.optJSONObject("metadata")?.optJSONObject("filediff")
            val sseDiffStr = sequenceOf(
                fileDiffObj?.optString("diff", ""),
                metaObj?.optString("diff", ""),
                props?.optString("diff", ""),
                props?.optJSONObject("state")?.optJSONObject("metadata")?.optString("diff", "").orEmpty(),
                inp?.optString("patch", ""),
                inp?.optString("patchText", "")
            ).firstOrNull { !it.isNullOrBlank() }
            if (fileDiffObj != null && (fileDiffObj.has("additions") || fileDiffObj.has("deletions"))) {
                val add = fileDiffObj.optInt("additions", 0).coerceAtLeast(0)
                val del = fileDiffObj.optInt("deletions", 0).coerceAtLeast(0)
                if (add > 0 || del > 0) {
                    state.linesAdded = add
                    state.linesRemoved = del
                }
            }
            val metaAdd = metaObj?.optInt("additions", -1)?.takeIf { it >= 0 }
                ?: metaObj?.optInt("linesAdded", -1)?.takeIf { it >= 0 }
            val metaDel = metaObj?.optInt("deletions", -1)?.takeIf { it >= 0 }
                ?: metaObj?.optInt("linesRemoved", -1)?.takeIf { it >= 0 }
            if (metaAdd != null && metaDel != null && (metaAdd > 0 || metaDel > 0)) {
                state.linesAdded = metaAdd
                state.linesRemoved = metaDel
            }
            if (!sseDiffStr.isNullOrBlank()) {
                state.unifiedDiff = sseDiffStr.take(12_000)
                if (state.linesAdded == 0 && state.linesRemoved == 0) {
                    var a = 0
                    var r = 0
                    for (dl in sseDiffStr.lineSequence()) {
                        when {
                            dl.startsWith("+") && !dl.startsWith("+++") -> a++
                            dl.startsWith("-") && !dl.startsWith("---") -> r++
                        }
                    }
                    state.linesAdded = a
                    state.linesRemoved = r
                }
            }
            if (state.linesAdded == 0 && state.linesRemoved == 0) {
                val beforeTxt = fileDiffObj?.optString("before", null)?.takeIf { !it.isNullOrEmpty() }
                    ?: inp?.optString("oldString", "")?.takeIf { it.isNotEmpty() }
                    ?: inp?.optString("old_string", "")?.takeIf { it.isNotEmpty() }
                val afterTxt = fileDiffObj?.optString("after", null)?.takeIf { !it.isNullOrEmpty() }
                    ?: inp?.optString("newString", "")?.takeIf { it.isNotEmpty() }
                    ?: inp?.optString("new_string", "")?.takeIf { it.isNotEmpty() }
                    ?: inp?.optString("content", "")?.takeIf { it.isNotEmpty() }
                if (beforeTxt != null && afterTxt != null) {
                    val computed = com.tom.rv2ide.artificial.diff.DiffEngine.computeDiff(
                        relativePath = rawFilePath ?: targetFile.name,
                        originalContent = beforeTxt,
                        newContent = afterTxt
                    )
                    state.linesAdded = computed.linesAdded
                    state.linesRemoved = computed.linesRemoved
                    if (state.unifiedDiff.isNullOrBlank()) {
                        state.unifiedDiff = computed.toUnifiedDiff().take(12_000)
                    }
                } else if (state.status == ActivityEventStatus.COMPLETED &&
                    targetFile.exists() && targetFile.isFile && targetFile.length() <= 512_000L &&
                    !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(resolvedAbsFilePath)
                ) {
                    val currentTxt = runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull()
                    if (currentTxt != null) {
                        val computed = com.tom.rv2ide.artificial.diff.DiffEngine.computeDiff(
                            relativePath = rawFilePath ?: targetFile.name,
                            originalContent = state.preEditContent,
                            newContent = currentTxt
                        )
                        state.linesAdded = computed.linesAdded
                        state.linesRemoved = computed.linesRemoved
                        if (state.unifiedDiff.isNullOrBlank()) {
                            state.unifiedDiff = computed.toUnifiedDiff().take(12_000)
                        }
                    }
                }
            }
            if (!state.unifiedDiff.isNullOrBlank()) {
                metaMap["unifiedDiff"] = state.unifiedDiff!!
            }
        }
        val displayTitle = when {
            !formattedCodeModeTitle.isNullOrBlank() -> formattedCodeModeTitle
            metaMap["canonicalTool"] == "list_directory" -> {
                val dirName = resolvedAbsFilePath?.let { File(it).name.ifBlank { it } }
                    ?: rawFilePath?.let { File(it).name.ifBlank { it } }
                    ?: primaryTarget.ifBlank { "." }
                "List $dirName"
            }
            evType == ActivityEventType.FILE_READ -> {
                val fName = resolvedAbsFilePath?.let { File(it).name } ?: rawFilePath?.let { File(it).name }
                fName?.let { "Read $it" } ?: effectiveToolName
            }
            evType == ActivityEventType.FILE_WRITE -> rawFilePath?.let { "Edit ${File(it).name}" } ?: effectiveToolName
            evType == ActivityEventType.TERMINAL_COMMAND -> rawCommand?.let { "Run ${it.take(40)}" } ?: effectiveToolName
            evType == ActivityEventType.SEARCH -> rawQuery?.let { "Search ${it.take(40)}" } ?: effectiveToolName
            else -> if (primaryTarget.isNotBlank()) "$effectiveToolName $primaryTarget" else effectiveToolName
        }

        val outCombined = when {
            state.status == ActivityEventStatus.FAILED && state.errorText.isNotBlank() -> {
                if (state.outputBuf.isNotBlank()) "${state.errorText}\n\n${state.outputBuf}" else state.errorText
            }
            state.outputBuf.isNotBlank() -> state.outputBuf.toString()
            else -> ""
        }.trim()

        return AgentActivityEvent(
            id = state.id,
            eventType = evType,
            title = displayTitle,
            subtitle = primaryTarget.ifBlank { null },
            toolCallId = state.id,
            toolName = effectiveToolName,
            filePath = resolvedAbsFilePath,
            command = rawCommand,
            input = rawInputText.takeIf { it.isNotBlank() }?.take(2000),
            output = outCombined.takeIf { it.isNotBlank() }?.take(2500),
            error = state.errorText.takeIf { it.isNotBlank() },
            durationMs = durationMs.coerceAtLeast(0L),
            status = state.status,
            isNewFile = state.preEditCaptured && state.preEditContent == null && evType == ActivityEventType.FILE_WRITE,
            linesAdded = state.linesAdded,
            linesRemoved = state.linesRemoved,
            metadata = metaMap
        )
    }

    private fun extractContentText(contentArr: JSONArray?): String {
        if (contentArr == null) return ""
        val sb = StringBuilder()
        for (i in 0 until contentArr.length()) {
            val item = contentArr.optJSONObject(i) ?: continue
            val t = item.optString("text", "")
            if (t.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(t)
            }
        }
        return sb.toString()
    }

    private fun pollSessionCompletionSnapshot(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        sessionId: String,
        promptMsgId: String
    ): FallbackPollResult {
        val isActive = runCatching {
            val req = Request.Builder()
                .url("${srv.baseUrl}/api/session/active")
                .header("Authorization", auth)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else {
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val dataObj = root.optJSONObject("data")
                    dataObj?.has(sessionId) == true
                }
            }
        }.getOrNull()

        val msgData = runCatching {
            val req = Request.Builder()
                .url("${srv.baseUrl}/api/session/$sessionId/message?limit=40&order=desc")
                .header("Authorization", auth)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
            }
        }.getOrNull() ?: return FallbackPollResult(finished = false)

        val newerThanPrompt = mutableListOf<JSONObject>()
        var foundPrompt = false
        for (i in 0 until msgData.length()) {
            val item = msgData.optJSONObject(i) ?: continue
            if (item.optString("id", "") == promptMsgId) {
                foundPrompt = true
                break
            }
            newerThanPrompt.add(item)
        }
        if (!foundPrompt && newerThanPrompt.isEmpty()) {
            return FallbackPollResult(finished = false)
        }

        val chrono = newerThanPrompt.asReversed()
        val idleMsg = chrono.lastOrNull { it.optString("type") == "idle" }
        val textSb = StringBuilder()
        var tools = 0
        var totalTokens = 0L
        var assistantCompleted = false
        var assistantError = ""

        for (m in chrono) {
            if (m.optString("type") != "assistant") continue
            val finish = m.optString("finish", "")
            val completedTs = m.optJSONObject("time")?.optLong("completed", 0L) ?: 0L
            if (finish.isNotBlank() || completedTs > 0L) {
                assistantCompleted = true
            }
            val tokObj = m.optJSONObject("tokens")
            if (tokObj != null) {
                val inpT = tokObj.optLong("input", 0L).coerceAtLeast(0L)
                val outT = tokObj.optLong("output", 0L).coerceAtLeast(0L)
                val reasT = tokObj.optLong("reasoning", 0L).coerceAtLeast(0L)
                totalTokens += tokObj.optLong("total", inpT + outT + reasT).coerceAtLeast(inpT + outT + reasT)
            }
            val mErr = extractOpenCodeErrorMessage(m)
            if (mErr.isNotBlank()) assistantError = mErr
            val contentArr = m.optJSONArray("content") ?: continue
            for (j in 0 until contentArr.length()) {
                val part = contentArr.optJSONObject(j) ?: continue
                when (part.optString("type")) {
                    "text" -> {
                        val txt = part.optString("text", "")
                        if (txt.isNotBlank()) {
                            if (textSb.isNotEmpty()) textSb.append("\n\n")
                            textSb.append(txt)
                        }
                    }
                    "tool" -> tools++
                }
            }
        }

        if (idleMsg != null) {
            val outcome = idleMsg.optString("outcome", "")
            if (outcome == "failed") {
                val err = extractOpenCodeErrorMessage(idleMsg).ifBlank { assistantError }.ifBlank { "OpenCode execution failed" }
                return FallbackPollResult(finished = true, errorMessage = err, recoveredText = textSb.toString(), toolCount = tools, totalTokens = totalTokens)
            }
            return FallbackPollResult(finished = true, recoveredText = textSb.toString(), toolCount = tools, totalTokens = totalTokens)
        }

        if (isActive == false && (assistantCompleted || assistantError.isNotBlank())) {
            return FallbackPollResult(
                finished = true,
                errorMessage = assistantError.takeIf { it.isNotBlank() },
                recoveredText = textSb.toString(),
                toolCount = tools,
                totalTokens = totalTokens
            )
        }
        return FallbackPollResult(finished = false, recoveredText = textSb.toString(), toolCount = tools, totalTokens = totalTokens)
    }

    private data class FallbackPollResult(
        val finished: Boolean,
        val errorMessage: String? = null,
        val recoveredText: String = "",
        val toolCount: Int = 0,
        val totalTokens: Long = 0L
    )

    private fun abortServerSession(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        serverSessionId: String
    ) {
        val abortClient = client.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .build()
        val body = "{}".toRequestBody(jsonType)
        val abortCode = runCatching {
            val req = Request.Builder()
                .url("${srv.baseUrl}/api/session/$serverSessionId/abort")
                .header("Authorization", auth)
                .post(body)
                .build()
            abortClient.newCall(req).execute().use { it.code }
        }.getOrDefault(0)
        if (abortCode !in 200..299) {
            runCatching {
                val req = Request.Builder()
                    .url("${srv.baseUrl}/api/session/$serverSessionId/interrupt")
                    .header("Authorization", auth)
                    .post("{}".toRequestBody(jsonType))
                    .build()
                abortClient.newCall(req).execute().close()
            }
        }
    }

    private fun isServerSessionActive(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        serverSessionId: String
    ): Boolean {
        return runCatching {
            val probeClient = client.newBuilder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url("${srv.baseUrl}/api/session/active")
                .header("Authorization", auth)
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) false
                else {
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val dataObj = root.optJSONObject("data")
                    dataObj?.has(serverSessionId) == true
                }
            }
        }.getOrDefault(false)
    }

    fun cancel() {
        cancelled.set(true)
        markSessionInterrupted(activeChatSessionId, activeProjectRoot, true)
        val srv = activeServer
        val sid = activeSessionId
        if (srv != null && !sid.isNullOrBlank()) {
            val auth = Credentials.basic("opencode", srv.password)
            Thread({ abortServerSession(srv, auth, sid) }, "opencode-abort").apply {
                isDaemon = true
                start()
            }
        }
        runCatching { activeStreamCall?.cancel() }
    }

    @Volatile private var lastStreamEventAtMs: Long = System.currentTimeMillis()

    fun getLastStreamActivityMs(): Long = lastStreamEventAtMs

    fun probeOrRecoverAfterResume(): Boolean {
        if (cancelled.get()) return true
        val activeCall = activeStreamCall
        val sid = activeSessionId
        val srv = OpenCodeEngineManager.getInstance(appContext).getRunningServerIfAlive()
        if (srv == null) {
            activeCall?.cancel()
            return false
        }
        val alive = runCatching {
            val probeUrl = if (!sid.isNullOrBlank()) "${srv.baseUrl}/api/session/$sid" else "${srv.baseUrl}/global/health"
            val req = Request.Builder()
                .url(probeUrl)
                .header("Authorization", Credentials.basic("opencode", srv.password))
                .get()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
        if (!alive) {
            activeCall?.cancel()
            return false
        }
        return true
    }

    fun cancelAndAbortSync(timeoutMs: Long = 700L) {
        cancelled.set(true)
        markSessionInterrupted(activeChatSessionId, activeProjectRoot, true)
        runCatching { activeStreamCall?.cancel() }
        val srv = activeServer
        val sid = activeSessionId
        if (srv != null && !sid.isNullOrBlank()) {
            val auth = Credentials.basic("opencode", srv.password)
            val t = Thread({ abortServerSession(srv, auth, sid) }, "opencode-abort-sync").apply {
                isDaemon = true
                start()
            }
            runCatching { t.join(timeoutMs.coerceIn(150L, 1500L)) }
        }
    }

    suspend fun executePrompt(
        userPrompt: String,
        attachmentContext: String?,
        projectRoot: File?,
        chatSessionId: String,
        providerId: String,
        modelId: String,
        callback: AIAgentManager.AIAgentCallback,
        imageBase64: String? = null,
        imageMimeType: String? = null
    ): OpenCodeTurnResult = withContext(Dispatchers.IO) {
        val isOpenCodeProvider = OpenCodeAuthClient.isOpenCodeProviderOrModel(providerId, modelId)

        if (!isOpenCodeProvider) {
            return@withContext executeSinglePromptAttempt(
                userPrompt = userPrompt,
                attachmentContext = attachmentContext,
                projectRoot = projectRoot,
                chatSessionId = chatSessionId,
                providerId = providerId,
                modelId = modelId,
                callback = callback,
                imageBase64 = imageBase64,
                imageMimeType = imageMimeType,
                forceBuiltinFreeProxy = false
            )
        }

        val authClient = OpenCodeAuthClient.getInstance(appContext)
        val excludedCredIds = mutableSetOf<String>()
        val triedFreeModels = mutableSetOf<String>()
        val triedProxyForKeys = mutableSetOf<String>()
        var currentModelId = modelId
        var useLegacyProxyForCurrentModel = false
        var useBuiltinFreeFallback = false
        var forceFreshSessionRecovery = false
        var compactSessionNext = false
        var retriedRejectedSessionOnce = false
        var compactedOnce = false
        val autoSwitchEnabled = runCatching {
            com.tom.rv2ide.artificial.dialogs.ProviderSwitchDialog(appContext).isAutoSwitchEnabled()
        }.getOrDefault(true)
        val poolSize = authClient.getOpenCodePoolSize().coerceAtLeast(1)
        val maxAttempts = (poolSize * 2 + 10).coerceIn(10, 24)

        for (attempt in 0 until maxAttempts) {
            val res = executeSinglePromptAttempt(
                userPrompt = userPrompt,
                attachmentContext = attachmentContext,
                projectRoot = projectRoot,
                chatSessionId = chatSessionId,
                providerId = providerId,
                modelId = currentModelId,
                callback = callback,
                imageBase64 = imageBase64,
                imageMimeType = imageMimeType,
                forceBuiltinFreeProxy = useBuiltinFreeFallback,
                forceLegacyProxy = useLegacyProxyForCurrentModel,
                forceCreateFreshSession = forceFreshSessionRecovery,
                compactSessionMode = compactSessionNext
            )
            forceFreshSessionRecovery = false
            compactSessionNext = false
            if (res.success || cancelled.get() || res.modifiedFiles.isNotEmpty() || res.finalText.isNotBlank()) {
                return@withContext res
            }
            val errMsg = res.errorMessage
            if (isSessionRejectedError(errMsg) && !retriedRejectedSessionOnce) {
                retriedRejectedSessionOnce = true
                clearMappedServerSessionId(chatSessionId, projectRoot)
                engineMgr.refreshConfigAndReloadIfAlive(modelId = currentModelId, workspaceDir = projectRoot, providerId = providerId)
                forceFreshSessionRecovery = true
                callback.onProcessing("Session reset detected — recreating OpenCode session with project rules...")
                continue
            }

            // Smart session compaction only on explicit payload/context-length refusals (> 20k chars)
            if (!compactedOnce && res.promptCharCount > 20_000 && isPayloadOrContextLimitError(errMsg)) {
                compactedOnce = true
                clearMappedServerSessionId(chatSessionId, projectRoot)
                engineMgr.refreshConfigAndReloadIfAlive(modelId = currentModelId, workspaceDir = projectRoot, providerId = providerId)
                forceFreshSessionRecovery = true
                compactSessionNext = true
                callback.onProcessing("Large session detected (${res.promptCharCount} chars) — compacting session & retrying...")
                continue
            }

            // Automatic fallback from Direct Native Bun (`opencode/<model>`) to legacy `cursed-proxy/<model>`
            val normModelKey = normalizeOpenCodeModelSlug(currentModelId).lowercase(java.util.Locale.ROOT)
            val proxyTryKey = "${if (useBuiltinFreeFallback) "free" else "auth"}:$normModelKey"
            if (!useLegacyProxyForCurrentModel &&
                proxyTryKey !in triedProxyForKeys &&
                isDirectNativeFallbackEligibleError(errMsg, res.nativeImageFailed)
            ) {
                triedProxyForKeys.add(proxyTryKey)
                useLegacyProxyForCurrentModel = true
                clearMappedServerSessionId(chatSessionId, projectRoot)
                engineMgr.refreshConfigAndReloadIfAlive(modelId = currentModelId, workspaceDir = projectRoot, providerId = providerId)
                forceFreshSessionRecovery = true
                val proxyFallbackTitle = "Direct OpenCode failed · falling back to ACS Proxy…"
                callback.onProcessing(proxyFallbackTitle)
                callback.onActivityEvent(
                    AgentActivityEvent(
                        id = "oc_proxy_fallback_${System.currentTimeMillis()}",
                        eventType = ActivityEventType.TASK_PROGRESS,
                        title = proxyFallbackTitle,
                        subtitle = errMsg?.take(120),
                        status = ActivityEventStatus.COMPLETED
                    )
                )
                continue
            }

            if (!isOpenCodeRotatableError(errMsg)) {
                return@withContext res
            }

            val lowerErr = errMsg.orEmpty().lowercase(java.util.Locale.ROOT)
            val isPureAuthErr = (
                lowerErr.contains("401") || lowerErr.contains("403") ||
                    lowerErr.contains("unauthorized") || lowerErr.contains("token expired") ||
                    lowerErr.contains("invalid api key")
                ) && !lowerErr.contains("429") && !lowerErr.contains("limit") && !lowerErr.contains("quota")

            if (!useBuiltinFreeFallback) {
                val (prevCred, nextCred) = authClient.rotateToNextHealthyCredential(
                    failingCredId = null,
                    isExhausted = false,
                    isAuthError = isPureAuthErr,
                    cooldownSeconds = 0L,
                    summary = if (isPureAuthErr) "Session expired" else null,
                    resetAtMs = 0L,
                    excludedIds = excludedCredIds,
                    modelId = currentModelId,
                    workspaceDir = projectRoot
                )
                if (prevCred != null) excludedCredIds.add(prevCred.id)

                if (nextCred != null) {
                    val prevLabel = prevCred?.email?.ifBlank { prevCred.label } ?: "OpenCode account"
                    val rawNextEmail = nextCred.email.ifBlank { nextCred.label }
                    val maskedNext = if (rawNextEmail.contains("@")) {
                        com.tom.rv2ide.artificial.auth.EmailMasker.maskEmail(rawNextEmail, hidden = true)
                    } else {
                        rawNextEmail
                    }
                    val rotTitle = "Switched OpenCode account to $maskedNext"
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        runCatching {
                            android.widget.Toast.makeText(appContext, rotTitle, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                    callback.onProcessing(rotTitle)
                    callback.onActivityEvent(
                        AgentActivityEvent(
                            id = "oc_rotate_${System.currentTimeMillis()}",
                            eventType = ActivityEventType.TASK_PROGRESS,
                            title = rotTitle,
                            subtitle = "Failover from $prevLabel",
                            status = ActivityEventStatus.COMPLETED
                        )
                    )
                    useLegacyProxyForCurrentModel = false
                    triedProxyForKeys.remove("auth:$normModelKey")
                    clearMappedServerSessionId(chatSessionId, projectRoot)
                    engineMgr.refreshConfigAndReloadIfAlive(modelId = currentModelId, workspaceDir = projectRoot, providerId = providerId)
                    forceFreshSessionRecovery = true
                    continue
                }

                val hasConfiguredOpenCodeAuth = authClient.getOpenCodePoolSize() > 0 ||
                    runCatching {
                        com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext).getAccounts("opencode").isNotEmpty() ||
                            com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext).getKeys("opencode").isNotEmpty()
                    }.getOrDefault(false)
                if (isFreeOpenCodeModel(currentModelId) && hasConfiguredOpenCodeAuth) {
                    useBuiltinFreeFallback = true
                    useLegacyProxyForCurrentModel = false
                    callback.onProcessing("Trying keyless OpenCode Free mode...")
                    clearMappedServerSessionId(chatSessionId, projectRoot)
                    forceFreshSessionRecovery = true
                    continue
                }
            }

            // Only after BOTH Direct Native Bun AND legacy cursed-proxy fail, attempt free-model failover
            if (autoSwitchEnabled && isFreeOpenCodeModel(currentModelId)) {
                triedFreeModels.add(normModelKey)
                val nextFreeModel = buildFreeOpenCodeFallbackModels(currentModelId).firstOrNull { cand ->
                    cand.lowercase(java.util.Locale.ROOT) !in triedFreeModels
                }
                if (nextFreeModel != null) {
                    val switchMsg = "Model busy · switching to $nextFreeModel…"
                    currentModelId = nextFreeModel
                    useLegacyProxyForCurrentModel = false
                    callback.onProcessing(switchMsg)
                    callback.onActivityEvent(
                        AgentActivityEvent(
                            id = "oc_modelfailover_${System.currentTimeMillis()}",
                            eventType = ActivityEventType.TASK_PROGRESS,
                            title = switchMsg,
                            subtitle = "OpenCode Free Model Failover",
                            status = ActivityEventStatus.COMPLETED
                        )
                    )
                    clearMappedServerSessionId(chatSessionId, projectRoot)
                    engineMgr.refreshConfigAndReloadIfAlive(modelId = currentModelId, workspaceDir = projectRoot, providerId = providerId)
                    forceFreshSessionRecovery = true
                    continue
                }
            }

            return@withContext res.copy(errorMessage = errMsg)
        }

        return@withContext OpenCodeTurnResult(
            success = false,
            finalText = "",
            modifiedFiles = emptyList(),
            rollbackSessionId = null,
            errorMessage = "OpenCode request failed across available credentials."
        )
    }

    private suspend fun executeSinglePromptAttempt(
        userPrompt: String,
        attachmentContext: String?,
        projectRoot: File?,
        chatSessionId: String,
        providerId: String,
        modelId: String,
        callback: AIAgentManager.AIAgentCallback,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        forceBuiltinFreeProxy: Boolean = false,
        forceLegacyProxy: Boolean = false,
        forceCreateFreshSession: Boolean = false,
        compactSessionMode: Boolean = false
    ): OpenCodeTurnResult = withContext(Dispatchers.IO) {
        cancelled.set(false)
        val rollbackSessionId = "oc_${UUID.randomUUID().toString().take(12)}"
        if (projectRoot != null && projectRoot.exists()) {
            runCatching { AutonomousRollbackManager.startSession(rollbackSessionId, projectRoot) }
        }

        val incomingImages = com.tom.rv2ide.artificial.vision.VisionBridgeManager
            .decodeMultiImagePayload(imageBase64, imageMimeType)
        val hasIncomingImage = incomingImages.isNotEmpty()
        val perImageMaxBytes = if (incomingImages.size > 3) 120 * 1024 else 175 * 1024
        val optimizedImages = if (hasIncomingImage) {
            incomingImages.map { part ->
                val (b64, mime) = com.tom.rv2ide.artificial.chat.ImageShrinker.optimizeForVision(
                    base64 = part.base64,
                    mimeType = part.mimeType,
                    maxDimensionPx = 1024,
                    initialQuality = 78,
                    targetMaxBytes = perImageMaxBytes
                )
                com.tom.rv2ide.artificial.vision.VisionBridgeManager.EncodedImagePart(b64, mime)
            }
        } else {
            emptyList()
        }
        val (optimizedImgB64, optimizedImgMime) = com.tom.rv2ide.artificial.vision.VisionBridgeManager
            .encodeMultiImagePayload(optimizedImages)

        val isOpenCodeProv = OpenCodeAuthClient.isOpenCodeProviderOrModel(providerId, modelId)
        val proxyRouteModelId = if (isOpenCodeProv) normalizeOpenCodeModelSlug(modelId) else modelId.trim().removePrefix("cursed-proxy/")

        val llmProxy = LocalAgentLlmProxy.getInstance(appContext)
        llmProxy.activeProjectRoot = projectRoot
        llmProxy.setActiveTurnRoute(
            providerId = providerId,
            modelId = proxyRouteModelId,
            chatSessionId = chatSessionId,
            imageBase64 = optimizedImgB64,
            imageMimeType = optimizedImgMime,
            forceAnonymousFree = forceBuiltinFreeProxy,
            isOpenCodeEngine = true
        )

        val preSnapshot = if (projectRoot != null && projectRoot.exists()) snapshotFileTimestamps(projectRoot) else emptyMap()
        val modifiedFiles = mutableListOf<AIAgentManager.ModificationResult>()
        val hookWarnings = mutableListOf<String>()
        var toolCount = 0
        val accumulatedText = StringBuilder()
        var composedPromptLen = 0

        try {
            activeChatSessionId = chatSessionId
            activeProjectRoot = projectRoot
            if (isOpenCodeProv) {
                runCatching {
                    OpenCodeAuthClient.getInstance(appContext).syncAuthStoreForActiveTarget(
                        forceAnonymousFree = forceBuiltinFreeProxy,
                        modelId = modelId,
                        workspaceDir = projectRoot
                    )
                }
            }
            val (ocProviderId, ocModelId) = resolveOpenCodeTargetModel(providerId, modelId, forceLegacyProxy)
            callback.onProcessing(
                if (forceLegacyProxy) "Starting OpenCode via ACS Proxy ($ocModelId)..."
                else "Starting native OpenCode server..."
            )
            val srv = engineMgr.ensureServerRunning(modelId = modelId, workspaceDir = projectRoot, providerId = providerId)
            activeServer = srv
            val auth = Credentials.basic("opencode", srv.password)

            val wasInterruptedBefore = wasSessionInterrupted(chatSessionId, projectRoot)
            var (sessionId, createdFreshSession) = ensureOpenCodeSession(
                srv = srv,
                auth = auth,
                chatSessionId = chatSessionId,
                ocProviderId = ocProviderId,
                ocModelId = ocModelId,
                projectRoot = projectRoot,
                forceCreate = forceCreateFreshSession
            )
            activeSessionId = sessionId
            markSessionInterrupted(chatSessionId, projectRoot, true)

            val recoveryContextBlock = if (createdFreshSession || wasInterruptedBefore) {
                buildSessionRecoveryContextBlock(chatSessionId, userPrompt, compact = compactSessionMode)
            } else ""

            // Expand /skill-name trigger if used in composer; enforce explicit-only skills otherwise
            val skillMgr = SkillManager.getInstance(appContext)
            val skillRes = skillMgr.resolveSlashSkillInvocation(userPrompt, projectRoot)
            val effectiveUserPrompt = skillRes?.cleanedUserPrompt ?: userPrompt
            val explicitSkillAsk = com.tom.rv2ide.artificial.hermes.AcpAgentClient.isExplicitSkillQuestion(userPrompt)
            val skillsIndexBlock = if (skillRes == null && explicitSkillAsk) {
                skillMgr.buildAvailableSkillsPromptBlock(projectRoot)
            } else ""

            // Strip raw filesystem paths to cached/local image attachments when an image or Vision Bridge analysis is already attached
            val hasVisionBridgeAnalysis = attachmentContext?.contains("[Attached Image Analysis (via Vision Bridge)]") == true
            val rawPathRegex = Regex("""(?im)^.*(?:attachments/images/img_\d+\.(?:jpg|jpeg|png|webp)|(?:/storage/emulated/\d+|/sdcard)/[^\s"'<>]+?\.(?:jpg|jpeg|png|webp)).*$""")
            val sanitizedAttachmentCtx = attachmentContext?.let {
                if (hasIncomingImage) rawPathRegex.replace(it, "").trim() else it.trim()
            }
            val sanitizedPrompt = if (hasIncomingImage || hasVisionBridgeAnalysis) {
                rawPathRegex.replace(effectiveUserPrompt, "").trim()
                    .ifBlank { effectiveUserPrompt.trim() }
            } else {
                effectiveUserPrompt.trim()
            }

            // Build prompt enriched with active workspace, rules, skills, and attachments
            val rulesPrompt = runCatching {
                RulesManager.getInstance(appContext).resolveActiveRules(projectRoot, emptyList()).promptBlock
            }.getOrDefault("")
            val composedPrompt = buildString {
                if (rulesPrompt.isNotBlank()) {
                    appendLine(rulesPrompt)
                    appendLine()
                }
                if (createdFreshSession) {
                    val activeRulesFile = engineMgr.getActiveRulesFile()
                    val fileRules = if (activeRulesFile.isFile) {
                        runCatching { activeRulesFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
                    } else ""
                    if (fileRules.isNotBlank() && rulesPrompt.isBlank()) {
                        appendLine(fileRules)
                        appendLine()
                    } else {
                        appendLine("[Android Execution & Persistence Policy]")
                        appendLine(com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY)
                        appendLine()
                    }
                }
                if (!skillRes?.systemDirective.isNullOrBlank()) {
                    appendLine(skillRes!!.systemDirective)
                    appendLine()
                } else if (skillsIndexBlock.isNotBlank()) {
                    appendLine(skillsIndexBlock)
                    appendLine()
                } else {
                    appendLine("[EXPLICIT-ONLY SKILLS]: No `/<skill>` command was invoked. NEVER call `skill`, `skill_view`, `skills_list`, or read any skill file on this turn.")
                    appendLine()
                }
                if (!sanitizedAttachmentCtx.isNullOrBlank()) {
                    val effectiveAttach = if (compactSessionMode && sanitizedAttachmentCtx.length > 4_000) {
                        sanitizedAttachmentCtx.take(4_000) + "\n...[compacted]"
                    } else {
                        sanitizedAttachmentCtx
                    }
                    appendLine(effectiveAttach)
                    appendLine()
                }
                if (recoveryContextBlock.isNotBlank()) {
                    appendLine(recoveryContextBlock)
                    appendLine()
                }
                if (hasIncomingImage && isVerifiedVisionForPrompt(providerId, modelId)) {
                    val imgCountNote = if (optimizedImages.size > 1) "${optimizedImages.size} images are" else "An image is"
                    appendLine("[Image Attachment: $imgCountNote attached directly in this message. Inspect the visual content directly; do NOT call read, ls, or bash to look for image files on disk.]")
                    appendLine()
                }
                append(sanitizedPrompt)
            }
            composedPromptLen = composedPrompt.length

            // Open SSE event stream before sending prompt so we never miss fast tokens/tool calls
            val promptMsgId = "msg_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val turnStartMs = System.currentTimeMillis()
            val turnSseClient = if (hasIncomingImage) {
                sseClient.newBuilder()
                    .readTimeout(35, TimeUnit.SECONDS)
                    .build()
            } else {
                sseClient
            }
            val sseReq = Request.Builder()
                .url("${srv.baseUrl}/api/event")
                .header("Authorization", auth)
                .header("Accept", "text/event-stream")
                .get()
                .build()
            val sseCall = turnSseClient.newCall(sseReq)
            activeStreamCall = sseCall

            val promptErrRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val promptSent = AtomicBoolean(false)
            val textParts = LinkedHashMap<String, StringBuilder>()
            val reasoningParts = LinkedHashMap<String, StringBuilder>()
            val reasoningStartMs = HashMap<String, Long>()
            val lastReasoningEmitMs = HashMap<String, Long>()
            var lastTextEmitMs = 0L
            val pendingTextDeltaBuf = StringBuilder()
            val toolStates = LinkedHashMap<String, OpenCodeToolCallState>()
            val seenToolIds = HashSet<String>()
            val anonymousToolSeq = java.util.concurrent.atomic.AtomicInteger(0)
            val activeAnonymousTools = HashMap<String, String>()
            var turnTokensAccum = 0L
            var activeAssistantMsgId = ""
            var lastStepError: String? = null
            var turnDone = false

            fun flushTextDeltaIfPending(force: Boolean = false) {
                if (pendingTextDeltaBuf.isEmpty()) return
                val now = System.currentTimeMillis()
                if (!force && accumulatedText.length > 512 && (now - lastTextEmitMs) < 90L) return
                val deltaOut = pendingTextDeltaBuf.toString()
                pendingTextDeltaBuf.setLength(0)
                lastTextEmitMs = now
                val safe = RawToolCallFallbackParser.stripRawToolMarkupForDisplay(accumulatedText.toString())
                callback.onStreamTextDelta(deltaOut, safe)
            }

            fun finalizeRunningEvents(
                terminalStatus: ActivityEventStatus = ActivityEventStatus.COMPLETED,
                errorReason: String? = null
            ) {
                flushTextDeltaIfPending(force = true)
                val now = System.currentTimeMillis()
                for ((rKey, rBuf) in reasoningParts) {
                    val txt = rBuf.toString().trim()
                    if (txt.isNotBlank()) {
                        val dur = now - (reasoningStartMs[rKey] ?: now)
                        callback.onActivityEvent(
                            AgentActivityEvent(
                                id = "oc_think_$rKey",
                                eventType = ActivityEventType.THINKING,
                                title = "Thought",
                                content = txt,
                                durationMs = dur.coerceAtLeast(0L),
                                status = if (terminalStatus == ActivityEventStatus.CANCELLED) ActivityEventStatus.CANCELLED else ActivityEventStatus.COMPLETED
                            )
                        )
                    }
                }
                for (st in toolStates.values) {
                    if (st.status == ActivityEventStatus.RUNNING) {
                        st.status = terminalStatus
                        if (terminalStatus == ActivityEventStatus.FAILED && st.errorText.isBlank() && !errorReason.isNullOrBlank()) {
                            st.errorText = errorReason
                        }
                        val dur = (now - st.startedAtMs).coerceAtLeast(0L)
                        callback.onActivityEvent(buildOpenCodeActivityEvent(st, null, projectRoot, dur))
                    }
                }
            }

            fun finalizeStaleReadToolsBeforeNextStep(reason: String) {
                val now = System.currentTimeMillis()
                for (st in toolStates.values) {
                    if (st.status == ActivityEventStatus.RUNNING) {
                        val tLower = st.toolName.lowercase()
                        val isReadOrImage = tLower == "read" || tLower == "view" || tLower == "cat" ||
                            isBinaryImagePath(st.inputBuf.toString())
                        if (isReadOrImage || (now - st.startedAtMs) > 250L) {
                            st.status = if (st.outputBuf.isNotBlank()) ActivityEventStatus.COMPLETED else ActivityEventStatus.FAILED
                            if (st.status == ActivityEventStatus.FAILED && st.errorText.isBlank()) {
                                st.errorText = reason
                            }
                            val dur = (now - st.startedAtMs).coerceAtLeast(0L)
                            callback.onActivityEvent(buildOpenCodeActivityEvent(st, null, projectRoot, dur))
                        }
                    }
                }
            }

            fun rebuildAccumulatedFromParts() {
                accumulatedText.setLength(0)
                for (sb in textParts.values) {
                    if (sb.isEmpty()) continue
                    if (accumulatedText.isNotEmpty()) accumulatedText.append("\n\n")
                    accumulatedText.append(sb)
                }
            }

            fun appendTextDeltaForKey(partKey: String, deltaChunk: String, flushNow: Boolean = false) {
                lastStreamEventAtMs = System.currentTimeMillis()
                if (deltaChunk.isEmpty()) {
                    if (flushNow) flushTextDeltaIfPending(force = true)
                    return
                }
                val existed = textParts[partKey]
                val partBuf = existed ?: StringBuilder().also { textParts[partKey] = it }
                if (textParts.size == 1 && existed != null) {
                    partBuf.append(deltaChunk)
                    accumulatedText.append(deltaChunk)
                } else {
                    partBuf.append(deltaChunk)
                    rebuildAccumulatedFromParts()
                }
                pendingTextDeltaBuf.append(deltaChunk)
                flushTextDeltaIfPending(force = flushNow)
            }

            try {
                sseCall.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext OpenCodeTurnResult(
                            success = false,
                            finalText = "",
                            modifiedFiles = emptyList(),
                            rollbackSessionId = null,
                            errorMessage = "OpenCode event stream failed (HTTP ${resp.code})"
                        )
                    }

                    val promptClient = if (hasIncomingImage) {
                        client.newBuilder()
                            .connectTimeout(10, TimeUnit.SECONDS)
                            .writeTimeout(20, TimeUnit.SECONDS)
                            .readTimeout(35, TimeUnit.SECONDS)
                            .callTimeout(40, TimeUnit.SECONDS)
                            .build()
                    } else {
                        client
                    }

                    // Dispatch prompt asynchronously while listening on SSE (auto-recover on Invalid session ID)
                    Thread({
                        try {
                            var attemptSessionId = sessionId
                            var retriedSession = false
                            while (true) {
                                val hasImage = optimizedImages.isNotEmpty() && isVerifiedVisionForPrompt(providerId, modelId)

                                fun postPromptJson(urlPath: String, jsonBody: String): Pair<Int, String> {
                                    val pReq = Request.Builder()
                                        .url("${srv.baseUrl}$urlPath")
                                        .header("Authorization", auth)
                                        .post(jsonBody.toRequestBody(jsonType))
                                        .build()
                                    return promptClient.newCall(pReq).execute().use { pResp ->
                                        pResp.code to pResp.body?.string().orEmpty()
                                    }
                                }

                                val (respCode, respBody) = if (hasImage) {
                                    val partsArray = JSONArray()
                                    optimizedImages.forEachIndexed { imgIdx, imgPart ->
                                        val imgMime = imgPart.mimeType.ifBlank { "image/jpeg" }
                                        val imgExt = if (imgMime.contains("png", ignoreCase = true)) "png" else "jpg"
                                        val dataUrl = "data:$imgMime;base64,${imgPart.base64}"
                                        partsArray.put(
                                            JSONObject().apply {
                                                put("type", "file")
                                                put("mime", imgMime)
                                                put("filename", if (optimizedImages.size == 1) "attached_image.$imgExt" else "attached_image_${imgIdx + 1}.$imgExt")
                                                put("url", dataUrl)
                                            }
                                        )
                                    }
                                    // Primary: exact OpenCode /api/session/{id}/prompt with FilePartInput array in parts[]
                                    val promptWithParts = JSONObject().apply {
                                        put("id", promptMsgId)
                                        put("text", composedPrompt)
                                        put("parts", partsArray)
                                    }.toString()
                                    val primaryRes = postPromptJson("/api/session/$attemptSessionId/prompt", promptWithParts)
                                    if (primaryRes.first in 200..299) {
                                        primaryRes
                                    } else {
                                        // Fallback: OpenCode /api/session/{id}/prompt with files[]
                                        val promptWithFiles = JSONObject().apply {
                                            put("id", promptMsgId)
                                            put("text", composedPrompt)
                                            put("files", partsArray)
                                        }.toString()
                                        postPromptJson("/api/session/$attemptSessionId/prompt", promptWithFiles)
                                    }
                                } else {
                                    val body = JSONObject().apply {
                                        put("id", promptMsgId)
                                        put("text", composedPrompt)
                                    }.toString()
                                    postPromptJson("/api/session/$attemptSessionId/prompt", body)
                                }

                                val outcome = if (respCode in 200..299) {
                                    "ok" to ""
                                } else {
                                    val isInvalidSession = (respCode == 400 || respCode == 404) &&
                                        (respBody.contains("Invalid session", ignoreCase = true) ||
                                            respBody.contains("sessionID", ignoreCase = true) ||
                                            respBody.contains("NotFound", ignoreCase = true))
                                    if (isInvalidSession && !retriedSession) {
                                        "retry" to ""
                                    } else {
                                        "err" to "OpenCode prompt rejected (HTTP $respCode): ${respBody.take(600)}"
                                    }
                                }
                                when (outcome.first) {
                                    "ok" -> return@Thread
                                    "retry" -> {
                                        retriedSession = true
                                        clearMappedServerSessionId(chatSessionId, projectRoot)
                                        val (freshId, _) = ensureOpenCodeSession(
                                            srv = srv,
                                            auth = auth,
                                            chatSessionId = chatSessionId,
                                            ocProviderId = ocProviderId,
                                            ocModelId = ocModelId,
                                            projectRoot = projectRoot,
                                            forceCreate = true
                                        )
                                        attemptSessionId = freshId
                                        sessionId = freshId
                                        activeSessionId = freshId
                                        continue
                                    }
                                    else -> {
                                        promptErrRef.set(outcome.second)
                                        promptSent.set(true)
                                        runCatching { sseCall.cancel() }
                                        return@Thread
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            promptErrRef.set(t.message ?: "Failed to send prompt to OpenCode")
                            promptSent.set(true)
                            runCatching { sseCall.cancel() }
                        } finally {
                            promptSent.set(true)
                        }
                    }, "opencode-prompt-send").apply {
                        isDaemon = true
                        start()
                    }

                    callback.onProcessing(if (forceLegacyProxy) "OpenCode working (ACS Proxy)..." else "OpenCode working...")
                    val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream()))
                    val dataBuf = StringBuilder()

                    while (!cancelled.get() && !turnDone) {
                        if (promptSent.get() && promptErrRef.get() != null) {
                            error(promptErrRef.get()!!)
                        }
                        if (hasIncomingImage &&
                            accumulatedText.isEmpty() &&
                            reasoningParts.isEmpty() &&
                            toolCount == 0 &&
                            (System.currentTimeMillis() - turnStartMs) > 40_000L
                        ) {
                            val timeoutMsg = "Native vision timed out after 40s with no response from model"
                            abortServerSession(srv, auth, sessionId)
                            finalizeRunningEvents(ActivityEventStatus.FAILED, timeoutMsg)
                            return@withContext OpenCodeTurnResult(
                                success = false,
                                finalText = "",
                                modifiedFiles = modifiedFiles,
                                rollbackSessionId = null,
                                errorMessage = timeoutMsg,
                                nativeImageFailed = true
                            )
                        }
                        val line = reader.readLine() ?: break
                        when {
                            line.isEmpty() -> {
                                if (dataBuf.isNotEmpty()) {
                                    val rawJson = dataBuf.toString()
                                    dataBuf.setLength(0)
                                    val ev = runCatching { JSONObject(rawJson) }.getOrNull() ?: continue
                                    val evType = ev.optString("type", "")
                                    // OpenCode v2.6.6 emits event payloads under `data`; keep `properties` fallback for older servers
                                    val props = ev.optJSONObject("data") ?: ev.optJSONObject("properties") ?: ev
                                    val evSid = props.optString("sessionID", "").ifBlank {
                                        props.optJSONObject("part")?.optString("sessionID", "").orEmpty()
                                    }.ifBlank {
                                        ev.optJSONObject("durable")?.optString("aggregateID", "").orEmpty()
                                    }.ifBlank { ev.optString("sessionID", "") }
                                    if (evSid.isNotBlank() && evSid != sessionId) continue

                                    when {
                                        evType == "session.execution.started" -> {
                                            callback.onProcessing(if (forceLegacyProxy) "OpenCode working (ACS Proxy)..." else "OpenCode working...")
                                        }
                                        evType == "session.step.started" -> {
                                            finalizeStaleReadToolsBeforeNextStep("Previous tool step did not complete")
                                            activeAssistantMsgId = props.optString("assistantMessageID", activeAssistantMsgId)
                                            callback.onProcessing("OpenCode thinking...")
                                        }
                                        evType == "session.text.started" -> {
                                            finalizeStaleReadToolsBeforeNextStep("Tool step ended before assistant response")
                                            val msgKey = props.optString("assistantMessageID", activeAssistantMsgId).ifBlank { "default" }
                                            val ord = props.optLong("ordinal", 0L)
                                            textParts.getOrPut("$msgKey:text:$ord") { StringBuilder() }
                                        }
                                        evType == "session.text.delta" -> {
                                            finalizeStaleReadToolsBeforeNextStep("Tool step ended before assistant response")
                                            val msgKey = props.optString("assistantMessageID", activeAssistantMsgId).ifBlank { "default" }
                                            val ord = props.optLong("ordinal", 0L)
                                            val delta = props.optString("delta", "")
                                            appendTextDeltaForKey("$msgKey:text:$ord", delta)
                                        }
                                        evType == "session.text.ended" -> {
                                            val msgKey = props.optString("assistantMessageID", activeAssistantMsgId).ifBlank { "default" }
                                            val ord = props.optLong("ordinal", 0L)
                                            val key = "$msgKey:text:$ord"
                                            val fullPart = props.optString("text", "")
                                            val curLen = textParts[key]?.length ?: 0
                                            if (fullPart.length > curLen) {
                                                appendTextDeltaForKey(key, fullPart.substring(curLen), flushNow = true)
                                            } else {
                                                flushTextDeltaIfPending(force = true)
                                            }
                                        }
                                        evType == "session.reasoning.started" ||
                                            evType == "session.reasoning.delta" ||
                                            evType == "session.reasoning.ended" -> {
                                            val msgKey = props.optString("assistantMessageID", activeAssistantMsgId).ifBlank { "default" }
                                            val ord = props.optLong("ordinal", 0L)
                                            val rKey = "$msgKey:reasoning:$ord"
                                            val startTs = reasoningStartMs.getOrPut(rKey) { System.currentTimeMillis() }
                                            val rBuf = reasoningParts.getOrPut(rKey) { StringBuilder() }
                                            when {
                                                evType.endsWith(".delta") -> rBuf.append(props.optString("delta", ""))
                                                evType.endsWith(".ended") -> {
                                                    val fullR = props.optString("text", "")
                                                    if (fullR.isNotEmpty()) {
                                                        rBuf.setLength(0)
                                                        rBuf.append(fullR)
                                                    }
                                                }
                                            }
                                            val isEnded = evType.endsWith(".ended")
                                            val nowTs = System.currentTimeMillis()
                                            val lastEmit = lastReasoningEmitMs[rKey] ?: 0L
                                            val shouldEmit = isEnded ||
                                                evType.endsWith(".started") ||
                                                rBuf.length <= 512 ||
                                                (nowTs - lastEmit) >= 120L
                                            if (shouldEmit) {
                                                val thinkStr = rBuf.toString()
                                                if (thinkStr.isNotBlank() || isEnded) {
                                                    lastReasoningEmitMs[rKey] = nowTs
                                                    val dur = (nowTs - startTs).coerceAtLeast(0L)
                                                    callback.onActivityEvent(
                                                        AgentActivityEvent(
                                                            id = "oc_think_$rKey",
                                                            eventType = ActivityEventType.THINKING,
                                                            title = if (isEnded) "Thought" else "Thinking...",
                                                            content = thinkStr,
                                                            durationMs = dur,
                                                            status = if (isEnded) ActivityEventStatus.COMPLETED else ActivityEventStatus.RUNNING
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                        evType == "session.step.ended" || evType == "session.step.completed" -> {
                                            val tokObj = props.optJSONObject("tokens")
                                                ?: props.optJSONObject("usage")
                                            if (tokObj != null) {
                                                val inpT = tokObj.optLong("input", tokObj.optLong("prompt_tokens", 0L)).coerceAtLeast(0L)
                                                val outT = tokObj.optLong("output", tokObj.optLong("completion_tokens", 0L)).coerceAtLeast(0L)
                                                val reasT = tokObj.optLong("reasoning", 0L).coerceAtLeast(0L)
                                                val totT = tokObj.optLong("total", tokObj.optLong("total_tokens", inpT + outT + reasT)).coerceAtLeast(inpT + outT + reasT)
                                                if (totT > 0L) turnTokensAccum += totT
                                            }
                                        }
                                        evType == "session.tool.input.started" ||
                                            evType == "session.tool.input.delta" ||
                                            evType == "session.tool.input.ended" ||
                                            evType == "session.tool.called" ||
                                            evType == "session.tool.progress" ||
                                            evType == "session.tool.success" ||
                                            evType == "session.tool.completed" ||
                                            evType == "session.tool.ended" ||
                                            evType == "session.tool.failed" ||
                                            evType == "session.tool.error" ||
                                            evType == "session.tool.cancelled" ||
                                            evType == "session.tool.aborted" ||
                                            evType == "session.tool.denied" ||
                                            evType == "session.tool.rejected" -> {
                                            val explicitTid = sequenceOf(
                                                props.optString("callID", ""),
                                                props.optString("callId", ""),
                                                props.optString("toolCallID", ""),
                                                props.optString("toolCallId", ""),
                                                props.optString("call_id", ""),
                                                props.optString("tool_call_id", ""),
                                                props.optString("id", ""),
                                                props.optString("partID", ""),
                                                props.optString("partId", ""),
                                                props.optJSONObject("call")?.optString("id", "").orEmpty(),
                                                props.optJSONObject("call")?.optString("callID", "").orEmpty(),
                                                props.optJSONObject("part")?.optString("callID", "").orEmpty(),
                                                props.optJSONObject("part")?.optString("id", "").orEmpty(),
                                                props.optJSONObject("metadata")?.optString("callID", "").orEmpty()
                                            ).firstOrNull { it.isNotBlank() }

                                            val hintName = resolveToolNameFromPayload(props, "").lowercase()
                                            val isStartEvent = evType == "session.tool.input.started" || evType == "session.tool.called"
                                            val tid = if (explicitTid != null) {
                                                explicitTid
                                            } else if (isStartEvent) {
                                                val fresh = "tool_${anonymousToolSeq.incrementAndGet()}"
                                                if (hintName.isNotBlank()) activeAnonymousTools[hintName] = fresh
                                                fresh
                                            } else {
                                                activeAnonymousTools[hintName]
                                                    ?: toolStates.values.lastOrNull { it.status == ActivityEventStatus.RUNNING }?.id
                                                    ?: "tool_${anonymousToolSeq.incrementAndGet()}"
                                            }

                                            val state = toolStates.getOrPut(tid) {
                                                OpenCodeToolCallState(id = tid, startedAtMs = System.currentTimeMillis())
                                            }
                                            val resolvedName = resolveToolNameFromPayload(props, state.toolName)
                                            if (resolvedName.isNotBlank()) state.toolName = resolvedName
                                            if (seenToolIds.add(tid)) toolCount++

                                            if (evType == "session.tool.input.delta") {
                                                val deltaChunk = props.optString("delta", "")
                                                    .ifEmpty { props.optString("inputTextDelta", "") }
                                                if (deltaChunk.isNotEmpty()) {
                                                    state.inputBuf.append(deltaChunk)
                                                }
                                            } else {
                                                val (parsedObj, rawText) = parseToolInputObject(props)
                                                if (parsedObj != null) state.inputObj = parsedObj
                                                if (rawText.isNotBlank()) {
                                                    state.inputBuf.setLength(0)
                                                    state.inputBuf.append(rawText)
                                                }
                                            }

                                            when (evType) {
                                                "session.tool.progress" -> {
                                                    val md = props.optJSONObject("metadata")
                                                    val chunk = md?.optString("output", "").orEmpty()
                                                        .ifBlank { md?.optString("stdout", "").orEmpty() }
                                                        .ifBlank { props.optString("output", "") }
                                                    if (chunk.isNotBlank()) {
                                                        state.outputBuf.setLength(0)
                                                        state.outputBuf.append(chunk)
                                                    }
                                                }
                                                "session.tool.success", "session.tool.completed", "session.tool.ended" -> {
                                                    state.status = ActivityEventStatus.COMPLETED
                                                    activeAnonymousTools.remove(state.toolName.lowercase())
                                                    val outContent = extractContentText(props.optJSONArray("content"))
                                                        .ifBlank { props.optString("output", "") }
                                                        .ifBlank { props.optJSONObject("metadata")?.optString("output", "").orEmpty() }
                                                    if (outContent.isNotBlank()) {
                                                        state.outputBuf.setLength(0)
                                                        state.outputBuf.append(outContent)
                                                    }
                                                }
                                                "session.tool.failed", "session.tool.error", "session.tool.cancelled",
                                                "session.tool.aborted", "session.tool.denied", "session.tool.rejected" -> {
                                                    state.status = if (evType == "session.tool.cancelled" || evType == "session.tool.aborted") {
                                                        ActivityEventStatus.CANCELLED
                                                    } else {
                                                        ActivityEventStatus.FAILED
                                                    }
                                                    activeAnonymousTools.remove(state.toolName.lowercase())
                                                    val errTxt = extractOpenCodeErrorMessage(props)
                                                        .ifBlank { extractContentText(props.optJSONArray("content")) }
                                                        .ifBlank { props.optString("error", "") }
                                                        .ifBlank {
                                                            when (evType) {
                                                                "session.tool.denied", "session.tool.rejected" -> "Permission denied"
                                                                "session.tool.cancelled", "session.tool.aborted" -> "Cancelled"
                                                                else -> "Tool failed"
                                                            }
                                                        }
                                                    if (errTxt.isNotBlank()) state.errorText = errTxt
                                                }
                                            }

                                            val durMs = if (state.status == ActivityEventStatus.RUNNING) {
                                                0L
                                            } else {
                                                (System.currentTimeMillis() - state.startedAtMs).coerceAtLeast(0L)
                                            }
                                            val actEv = buildOpenCodeActivityEvent(state, props, projectRoot, durMs)
                                            // If another tool (e.g. bash/edit/grep) progresses/completes while an earlier binary image read is still stuck RUNNING, fail that stale read immediately
                                            val curToolLower = (actEv.toolName ?: "").lowercase()
                                            if (curToolLower != "read" && curToolLower != "view" && curToolLower != "cat") {
                                                val nowMs = System.currentTimeMillis()
                                                for (other in toolStates.values) {
                                                    if (other.id != state.id && other.status == ActivityEventStatus.RUNNING) {
                                                        val oLower = other.toolName.lowercase()
                                                        if ((oLower == "read" || oLower == "view" || oLower == "cat") &&
                                                            (isBinaryImagePath(other.inputBuf.toString()) || isBinaryImagePath(other.inputObj?.optString("filePath")) || isBinaryImagePath(other.inputObj?.optString("path")))
                                                        ) {
                                                            other.status = ActivityEventStatus.FAILED
                                                            if (other.errorText.isBlank()) other.errorText = "Skipped binary image read"
                                                            callback.onActivityEvent(buildOpenCodeActivityEvent(other, null, projectRoot, (nowMs - other.startedAtMs).coerceAtLeast(0L)))
                                                        }
                                                    }
                                                }
                                            }
                                            if (hasIncomingImage && accumulatedText.isEmpty() &&
                                                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)
                                            ) {
                                                val tLower = (actEv.toolName ?: "").lowercase()
                                                val targetLower = (actEv.filePath ?: actEv.subtitle ?: actEv.input ?: "").lowercase()
                                                val isDiskImageReadLoop = (tLower == "read" || tLower == "view" || tLower == "cat") &&
                                                    (targetLower.contains("attached_image") ||
                                                        targetLower.contains("attachments/images") ||
                                                        isBinaryImagePath(targetLower))
                                                if (isDiskImageReadLoop) {
                                                    state.status = ActivityEventStatus.FAILED
                                                    state.errorText = "Redirecting image to Vision Bridge"
                                                    callback.onActivityEvent(buildOpenCodeActivityEvent(state, props, projectRoot, durMs))
                                                    cancel()
                                                    return@withContext OpenCodeTurnResult(
                                                        success = false,
                                                        finalText = "",
                                                        modifiedFiles = modifiedFiles,
                                                        rollbackSessionId = null,
                                                        errorMessage = "OpenCode attempted disk read on attached image",
                                                        nativeImageFailed = true
                                                    )
                                                }
                                            }
                                            val liveBannerTitle =
                                                if (!actEv.toolName.isNullOrBlank() &&
                                                    actEv.toolName.lowercase() !in setOf("execute", "execute_code", "code_execution", "run_code") &&
                                                    !actEv.toolName.startsWith("functions.", ignoreCase = true) &&
                                                    !actEv.toolName.startsWith("mcp__", ignoreCase = true)
                                                ) {
                                                    actEv.toolName
                                                } else {
                                                    actEv.title
                                                }
                                            val statusBanner = if (!actEv.subtitle.isNullOrBlank() && actEv.subtitle != liveBannerTitle) {
                                                "OpenCode · $liveBannerTitle (${actEv.subtitle})"
                                            } else {
                                                "OpenCode · $liveBannerTitle"
                                            }
                                            callback.onToolStatus(statusBanner)
                                            callback.onActivityEvent(actEv)
                                        }
                                        evType == "session.retry.scheduled" -> {
                                            val attempt = props.optLong("attempt", 2L).toInt()
                                            val why = extractOpenCodeErrorMessage(props).ifBlank { "Provider busy, retrying..." }
                                            if (accumulatedText.isEmpty() && (isOpenCodeRotatableError(why) || (!forceLegacyProxy && isOpenCodeProv && isDirectNativeFallbackEligibleError(why, false)))) {
                                                abortServerSession(srv, auth, sessionId)
                                                finalizeRunningEvents(ActivityEventStatus.FAILED, why)
                                                return@withContext OpenCodeTurnResult(
                                                    success = false,
                                                    finalText = "",
                                                    modifiedFiles = modifiedFiles,
                                                    rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                                    errorMessage = why,
                                                    nativeImageFailed = hasIncomingImage,
                                                    promptCharCount = composedPromptLen
                                                )
                                            }
                                            callback.onRetry(attempt, why)
                                            callback.onProcessing("OpenCode retrying (#$attempt): ${why.take(60)}")
                                        }
                                        evType == "session.step.failed" -> {
                                            val msg = extractOpenCodeErrorMessage(props)
                                            if (msg.isNotBlank()) lastStepError = msg
                                            finalizeStaleReadToolsBeforeNextStep(msg.ifBlank { "Step failed" })
                                            if (accumulatedText.isEmpty() && (isOpenCodeRotatableError(msg) || (!forceLegacyProxy && isOpenCodeProv && isDirectNativeFallbackEligibleError(msg, false)))) {
                                                abortServerSession(srv, auth, sessionId)
                                                finalizeRunningEvents(ActivityEventStatus.FAILED, msg)
                                                return@withContext OpenCodeTurnResult(
                                                    success = false,
                                                    finalText = "",
                                                    modifiedFiles = modifiedFiles,
                                                    rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                                    errorMessage = msg,
                                                    nativeImageFailed = hasIncomingImage,
                                                    promptCharCount = composedPromptLen
                                                )
                                            }
                                        }
                                        evType == "message.updated" -> {
                                            val infoObj = props.optJSONObject("info") ?: props
                                            val errMsg = extractOpenCodeErrorMessage(infoObj)
                                                .ifBlank { extractOpenCodeErrorMessage(props) }
                                            if (errMsg.isNotBlank()) {
                                                lastStepError = errMsg
                                                if (accumulatedText.isEmpty() && (isOpenCodeRotatableError(errMsg) || (!forceLegacyProxy && isOpenCodeProv && isDirectNativeFallbackEligibleError(errMsg, false)))) {
                                                    abortServerSession(srv, auth, sessionId)
                                                    finalizeRunningEvents(ActivityEventStatus.FAILED, errMsg)
                                                    return@withContext OpenCodeTurnResult(
                                                        success = false,
                                                        finalText = "",
                                                        modifiedFiles = modifiedFiles,
                                                        rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                                        errorMessage = errMsg,
                                                        nativeImageFailed = hasIncomingImage,
                                                        promptCharCount = composedPromptLen
                                                    )
                                                }
                                            }
                                        }
                                        evType == "session.execution.failed" || evType == "session.error" -> {
                                            val errMsg = extractOpenCodeErrorMessage(props)
                                                .ifBlank { lastStepError.orEmpty() }
                                                .ifBlank { "OpenCode session error" }
                                            finalizeRunningEvents(ActivityEventStatus.FAILED, errMsg)
                                            return@withContext OpenCodeTurnResult(
                                                success = false,
                                                finalText = accumulatedText.toString(),
                                                modifiedFiles = modifiedFiles,
                                                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                                errorMessage = errMsg,
                                                nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty(),
                                                promptCharCount = composedPromptLen
                                            )
                                        }
                                        evType == "session.execution.succeeded" ||
                                            evType == "session.execution.interrupted" ||
                                            evType == "session.idle" -> {
                                            val execTok = props.optJSONObject("tokens")
                                                ?: props.optJSONObject("usage")
                                            if (execTok != null) {
                                                val inpT = execTok.optLong("input", execTok.optLong("prompt_tokens", 0L)).coerceAtLeast(0L)
                                                val outT = execTok.optLong("output", execTok.optLong("completion_tokens", 0L)).coerceAtLeast(0L)
                                                val reasT = execTok.optLong("reasoning", 0L).coerceAtLeast(0L)
                                                val totT = execTok.optLong("total", execTok.optLong("total_tokens", inpT + outT + reasT)).coerceAtLeast(inpT + outT + reasT)
                                                if (totT > turnTokensAccum) turnTokensAccum = totT
                                            }
                                            finalizeRunningEvents(
                                                if (evType == "session.execution.interrupted" || cancelled.get()) ActivityEventStatus.CANCELLED
                                                else ActivityEventStatus.COMPLETED
                                            )
                                            turnDone = true
                                            break
                                        }
                                        evType == "permission.asked" ||
                                            evType == "permission.requested" ||
                                            evType == "permission.updated" ||
                                            (evType.contains("permission", ignoreCase = true) && evType.contains("ask", ignoreCase = true)) -> {
                                            // Dispatch permission handling asynchronously on independent background scope
                                            val permPropsCopy = JSONObject(props.toString())
                                            val currentSid = sessionId
                                            permissionReplyScope.launch {
                                                val permApproved = handlePermissionEvent(
                                                    srv = srv,
                                                    auth = auth,
                                                    sessionId = currentSid,
                                                    props = permPropsCopy,
                                                    projectRoot = projectRoot,
                                                    providerId = providerId,
                                                    modelId = modelId,
                                                    callback = callback
                                                )
                                                if (!permApproved) {
                                                    val nowMs = System.currentTimeMillis()
                                                    for (st in toolStates.values) {
                                                        if (st.status == ActivityEventStatus.RUNNING) {
                                                            st.status = ActivityEventStatus.FAILED
                                                            if (st.errorText.isBlank()) st.errorText = "Access denied or timed out"
                                                            callback.onActivityEvent(buildOpenCodeActivityEvent(st, null, projectRoot, (nowMs - st.startedAtMs).coerceAtLeast(0L)))
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        // Legacy fallback if an older OpenCode event schema is encountered
                                        evType == "message.part.updated" -> {
                                            val part = props.optJSONObject("part") ?: continue
                                            val pType = part.optString("type", "")
                                            val delta = props.optString("delta", "")
                                            when (pType) {
                                                "text" -> {
                                                    val chunk = delta.ifEmpty {
                                                        val full = part.optString("text", "")
                                                        if (full.length > accumulatedText.length) full.substring(accumulatedText.length) else ""
                                                    }
                                                    if (chunk.isNotEmpty()) {
                                                        appendTextDeltaForKey("legacy:text", chunk)
                                                    }
                                                }
                                                "reasoning" -> {
                                                    val think = part.optString("text", "")
                                                    if (think.isNotBlank()) {
                                                        callback.onActivityEvent(
                                                            AgentActivityEvent(
                                                                id = part.optString("id", "oc_think"),
                                                                eventType = ActivityEventType.THINKING,
                                                                title = "Thinking...",
                                                                content = think,
                                                                status = ActivityEventStatus.RUNNING
                                                            )
                                                        )
                                                    }
                                                }
                                                "tool" -> {
                                                    val tid = part.optString("callID", "").ifBlank { part.optString("id", "tool_$toolCount") }
                                                    val stateObj = part.optJSONObject("state")
                                                    val st = toolStates.getOrPut(tid) { OpenCodeToolCallState(id = tid) }
                                                    val tName = resolveToolNameFromPayload(part, st.toolName)
                                                    if (tName.isNotBlank()) st.toolName = tName
                                                    if (stateObj != null) {
                                                        val (inpObj, inpRaw) = parseToolInputObject(stateObj)
                                                        if (inpObj != null) st.inputObj = inpObj
                                                        if (inpRaw.isNotBlank()) {
                                                            st.inputBuf.setLength(0)
                                                            st.inputBuf.append(inpRaw)
                                                        }
                                                        val outS = stateObj.optString("output", "")
                                                            .ifBlank { stateObj.optJSONObject("metadata")?.optString("output", "").orEmpty() }
                                                        if (outS.isNotBlank()) {
                                                            st.outputBuf.setLength(0)
                                                            st.outputBuf.append(outS)
                                                        }
                                                        val errS = stateObj.optString("error", "")
                                                        if (errS.isNotBlank()) st.errorText = errS
                                                        val titleS = stateObj.optString("title", "")
                                                        if (titleS.isNotBlank()) st.subtitle = titleS
                                                        st.status = when (stateObj.optString("status", "").lowercase()) {
                                                            "completed", "done", "success" -> ActivityEventStatus.COMPLETED
                                                            "error", "failed" -> ActivityEventStatus.FAILED
                                                            else -> ActivityEventStatus.RUNNING
                                                        }
                                                    }
                                                    if (seenToolIds.add(tid)) toolCount++
                                                    val durMs = if (st.status == ActivityEventStatus.RUNNING) 0L else (System.currentTimeMillis() - st.startedAtMs).coerceAtLeast(0L)
                                                    val actEv = buildOpenCodeActivityEvent(st, stateObj ?: part, projectRoot, durMs)
                                                    val liveBannerTitle =
                                                        if (!actEv.toolName.isNullOrBlank() &&
                                                            actEv.toolName.lowercase() !in setOf("execute", "execute_code", "code_execution", "run_code") &&
                                                            !actEv.toolName.startsWith("functions.", ignoreCase = true) &&
                                                            !actEv.toolName.startsWith("mcp__", ignoreCase = true)
                                                        ) {
                                                            actEv.toolName
                                                        } else {
                                                            actEv.title
                                                        }
                                                    callback.onToolStatus("OpenCode · $liveBannerTitle")
                                                    callback.onActivityEvent(actEv)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            line.startsWith("data:") -> {
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(line.removePrefix("data:").removePrefix(" "))
                            }
                        }
                    }
                }
            } catch (streamErr: Throwable) {
                if (cancelled.get()) throw streamErr
                if (promptSent.get() && promptErrRef.get() != null) {
                    error(promptErrRef.get()!!)
                }
                // Fall through to /api/session/{id}/message polling if SSE timed out or dropped mid-turn
            }

            if (!turnDone && !cancelled.get()) {
                if (promptSent.get() && promptErrRef.get() != null) {
                    error(promptErrRef.get()!!)
                }
                val pollBudgetMs = if (hasIncomingImage && accumulatedText.isEmpty() && toolCount == 0) {
                    (45_000L - (System.currentTimeMillis() - turnStartMs)).coerceIn(1_500L, 6_000L)
                } else {
                    90_000L
                }
                val pollDeadlineMs = System.currentTimeMillis() + pollBudgetMs
                while (!cancelled.get() && System.currentTimeMillis() < pollDeadlineMs) {
                    val snap = pollSessionCompletionSnapshot(srv, auth, sessionId, promptMsgId)
                    if (snap.toolCount > toolCount) toolCount = snap.toolCount
                    if (snap.totalTokens > turnTokensAccum) turnTokensAccum = snap.totalTokens
                    if (snap.recoveredText.length > accumulatedText.length) {
                        val delta = snap.recoveredText.substring(accumulatedText.length)
                        accumulatedText.setLength(0)
                        accumulatedText.append(snap.recoveredText)
                        val safe = RawToolCallFallbackParser.stripRawToolMarkupForDisplay(accumulatedText.toString())
                        callback.onStreamTextDelta(delta, safe)
                    }
                    if (snap.finished) {
                        if (!snap.errorMessage.isNullOrBlank()) {
                            finalizeRunningEvents(ActivityEventStatus.FAILED, snap.errorMessage)
                            return@withContext OpenCodeTurnResult(
                                success = false,
                                finalText = accumulatedText.toString(),
                                modifiedFiles = modifiedFiles,
                                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                errorMessage = snap.errorMessage,
                                nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty()
                            )
                        }
                        finalizeRunningEvents(ActivityEventStatus.COMPLETED)
                        turnDone = true
                        break
                    }
                    Thread.sleep(1_500L)
                }
                if (!turnDone && !cancelled.get()) {
                    if (hasIncomingImage && accumulatedText.isEmpty() && toolCount == 0) {
                        abortServerSession(srv, auth, sessionId)
                    }
                    val timeoutMsg = lastStepError ?: if (hasIncomingImage) {
                        "Native vision timed out waiting for OpenCode response"
                    } else {
                        "OpenCode timed out waiting for session completion"
                    }
                    finalizeRunningEvents(ActivityEventStatus.FAILED, timeoutMsg)
                    return@withContext OpenCodeTurnResult(
                        success = false,
                        finalText = accumulatedText.toString(),
                        modifiedFiles = modifiedFiles,
                        rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                        errorMessage = timeoutMsg,
                        nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty()
                    )
                }
            }

            // Detect modified files for EditorSync, Rollback, and Plugin ON_POST_EDIT hooks
            if (projectRoot != null && projectRoot.exists()) {
                val postSnapshot = snapshotFileTimestamps(projectRoot)
                val pluginMgr = runCatching { PluginManager.getInstance(appContext) }.getOrNull()
                for ((path, newMtime) in postSnapshot) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(path)) continue
                    val oldMtime = preSnapshot[path]
                    if (oldMtime == null || newMtime > oldMtime) {
                        val f = File(path)
                        if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(f.absolutePath)) continue
                        if (f.length() <= 262_144L) {
                            val rel = f.relativeToOrNull(projectRoot)?.path?.replace('\\', '/') ?: f.name
                            runCatching {
                                AutonomousRollbackManager.recordFilePostWrite(rollbackSessionId, projectRoot, f, rel, f.readText())
                            }
                        }
                        EditorSyncManager.notifyFileModified(f)
                        callback.onFileModified(f.absolutePath, f.name, true)
                        modifiedFiles.add(
                            AIAgentManager.ModificationResult(
                                filePath = f.absolutePath,
                                content = "",
                                success = true,
                                message = "Modified by OpenCode",
                                isNewFile = oldMtime == null
                            )
                        )
                        pluginMgr?.let { pm ->
                            runCatching { pm.runHooksForEvent(PluginHookEvent.ON_POST_EDIT, projectRoot, f) }
                                .getOrNull()
                                ?.forEach { w -> if (w.isNotBlank()) hookWarnings.add(w.take(160)) }
                        }
                    }
                }
            }

            val cleanedFinal = RawToolCallFallbackParser.stripRawToolMarkupForDisplay(accumulatedText.toString()).trim()
            if (isOpenCodeProv && !cancelled.get() && cleanedFinal.isBlank() && modifiedFiles.isEmpty() && toolCount == 0) {
                val emptyErr = lastStepError?.takeIf { it.isNotBlank() }
                    ?: "Empty response stream from OpenCode ($ocProviderId/$ocModelId)"
                return@withContext OpenCodeTurnResult(
                    success = false,
                    finalText = "",
                    modifiedFiles = modifiedFiles,
                    rollbackSessionId = null,
                    errorMessage = emptyErr,
                    nativeImageFailed = hasIncomingImage,
                    promptCharCount = composedPromptLen
                )
            }
            val finalText = cleanedFinal.ifBlank {
                when {
                    modifiedFiles.isNotEmpty() -> {
                        val names = modifiedFiles.take(6).joinToString(", ") { File(it.filePath).name }
                        "Updated ${modifiedFiles.size} file${if (modifiedFiles.size == 1) "" else "s"}: $names."
                    }
                    toolCount > 0 -> "Completed $toolCount tool step${if (toolCount == 1) "" else "s"}."
                    cancelled.get() -> "Stopped."
                    else -> "No changes applied — model returned an empty response without executing any tool calls."
                }
            }

            if (!cancelled.get() && turnDone) {
                markSessionInterrupted(chatSessionId, projectRoot, false)
                if (isOpenCodeProv) {
                    runCatching {
                        val ocAuth = OpenCodeAuthClient.getInstance(appContext)
                        val credId = if (forceBuiltinFreeProxy) "builtin_free" else ocAuth.resolveActiveCredentialId()
                        ocAuth.recordCredentialTurnUsage(
                            credId = credId,
                            requestsDelta = 1,
                            tokensDelta = turnTokensAccum
                        )
                    }
                }
            }

            OpenCodeTurnResult(
                success = true,
                finalText = finalText,
                modifiedFiles = modifiedFiles,
                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                hookWarnings = hookWarnings
            )
        } catch (t: Throwable) {
            OpenCodeTurnResult(
                success = false,
                finalText = accumulatedText.toString(),
                modifiedFiles = modifiedFiles,
                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                errorMessage = if (cancelled.get()) "Cancelled" else (t.message ?: t.javaClass.simpleName),
                nativeImageFailed = hasIncomingImage && !cancelled.get() && accumulatedText.isEmpty(),
                promptCharCount = composedPromptLen
            )
        } finally {
            activeStreamCall = null
            llmProxy.clearActiveTurnRouteIfSession(chatSessionId)
        }
    }

    private fun isBinaryImagePath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val lower = path.trim().lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
            lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp") || lower.endsWith(".ico")
    }

    private fun isVerifiedVisionForPrompt(providerId: String, modelId: String): Boolean {
        if (!com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)) {
            return true
        }
        return runCatching {
            com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
                .isVisionCapable(providerId, modelId)
        }.getOrDefault(false)
    }

    private fun buildSessionRecoveryContextBlock(
        chatSessionId: String,
        currentPrompt: String,
        compact: Boolean = false
    ): String {
        val conv = runCatching {
            com.tom.rv2ide.artificial.chat.ConversationSessionManager.getInstance(appContext)
                .getConversation(chatSessionId)
        }.getOrNull() ?: return ""

        val completedMsgs = conv.messages.filter {
            !it.isStreaming && it.role != com.tom.rv2ide.artificial.transport.ChatRole.SYSTEM
        }
        val priorMsgs = if (completedMsgs.lastOrNull()?.role == com.tom.rv2ide.artificial.transport.ChatRole.USER &&
            completedMsgs.last().content.trim() == currentPrompt.trim()
        ) {
            completedMsgs.dropLast(1)
        } else {
            completedMsgs
        }
        if (priorMsgs.isEmpty()) return ""

        val recent = priorMsgs.takeLast(if (compact) 3 else 6)
        val userLimit = if (compact) 600 else 1200
        val bodyLimit = if (compact) 700 else 1500
        val hasInterruptedTurn = recent.any { it.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT && it.isCancelled }
        val built = buildString {
            appendLine("[Recovered Conversation Context — New Server Session]")
            if (hasInterruptedTurn) {
                appendLine("The previous turn was interrupted before finishing. Continue seamlessly from the partial progress below.")
            }
            for (m in recent) {
                if (m.role == com.tom.rv2ide.artificial.transport.ChatRole.USER) {
                    appendLine("User: ${m.content.trim().take(userLimit)}")
                } else if (m.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT && !m.isError) {
                    val cleanBody = m.content
                        .replace("*(⏹️ Generation stopped by user)*", "")
                        .trim()
                        .take(bodyLimit)
                    val thought = m.activityTimeline
                        .lastOrNull { it.eventType == ActivityEventType.THINKING && !it.content.isNullOrBlank() }
                        ?.content?.trim()?.takeLast(if (compact) 250 else 500).orEmpty()
                    val toolSteps = m.activityTimeline
                        .filter { it.eventType != ActivityEventType.THINKING }
                        .takeLast(if (compact) 5 else 10)
                        .joinToString("; ") { "${it.title} [${it.status.name.lowercase()}]" }
                    val mods = m.fileModifications.joinToString(", ") { it.fileName }
                    append("Assistant")
                    if (m.isCancelled) append(" (interrupted partial work)")
                    appendLine(":")
                    if (thought.isNotBlank() && cleanBody.isBlank()) {
                        appendLine("  Partial thought: $thought")
                    }
                    if (toolSteps.isNotBlank()) {
                        appendLine("  Tool steps: $toolSteps")
                    }
                    if (mods.isNotBlank()) {
                        appendLine("  Modified files: $mods")
                    }
                    if (cleanBody.isNotBlank()) {
                        appendLine("  Response so far: $cleanBody")
                    }
                }
            }
            append("[/Recovered Conversation Context]")
        }.trim()
        return if (compact && built.length > 4_000) built.take(4_000) + "\n[/Recovered Conversation Context]" else built
    }

    private fun ensureOpenCodeSession(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        chatSessionId: String,
        ocProviderId: String,
        ocModelId: String,
        projectRoot: File?,
        forceCreate: Boolean = false
    ): Pair<String, Boolean> {
        val canonicalProj = engineMgr.canonicalProjectPath(projectRoot)
        val wasInterrupted = wasSessionInterrupted(chatSessionId, projectRoot) || runCatching {
            val conv = com.tom.rv2ide.artificial.chat.ConversationSessionManager.getInstance(appContext)
                .getConversation(chatSessionId)
            conv?.messages?.lastOrNull {
                !it.isStreaming && it.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT
            }?.isCancelled == true
        }.getOrDefault(false)
        val mustForceFresh = forceCreate || engineMgr.consumeFreshSessionRequired(projectRoot)
        val modelObj = JSONObject()
            .put("id", ocModelId.ifBlank { "default" })
            .put("providerID", ocProviderId)
        if (!mustForceFresh) {
            val mapped = getMappedServerSessionId(chatSessionId, projectRoot)
            if (mapped != null) {
                val isBusy = isServerSessionActive(srv, auth, mapped)
                if (isBusy) {
                    abortServerSession(srv, auth, mapped)
                    runCatching { Thread.sleep(250L) }
                }
                val stillBusy = if (isBusy) isServerSessionActive(srv, auth, mapped) else false
                if (!wasInterrupted && !isBusy && !stillBusy) {
                    // Verify session still exists on running server, belongs to this project root, and sync target model
                    val checkReq = Request.Builder()
                        .url("${srv.baseUrl}/api/session/$mapped")
                        .header("Authorization", auth)
                        .get()
                        .build()
                    val valid = runCatching {
                        client.newCall(checkReq).execute().use { resp ->
                            if (!resp.isSuccessful) return@use false
                            if (canonicalProj.isBlank()) return@use true
                            val body = resp.body?.string().orEmpty()
                            val rootJson = runCatching { JSONObject(body) }.getOrNull() ?: return@use false
                            val dataObj = rootJson.optJSONObject("data") ?: rootJson
                            val srvDir = dataObj.optJSONObject("location")?.optString("directory", "").orEmpty()
                                .ifBlank { dataObj.optString("directory", "") }
                            if (srvDir.isBlank()) true else {
                                val srvCanon = runCatching { File(srvDir).canonicalPath }.getOrDefault(srvDir)
                                srvCanon == canonicalProj
                            }
                        }
                    }.getOrDefault(false)
                    if (valid) {
                        runCatching {
                            val syncBody = JSONObject().put("model", modelObj).toString()
                            val syncReq = Request.Builder()
                                .url("${srv.baseUrl}/api/session/$mapped/model")
                                .header("Authorization", auth)
                                .post(syncBody.toRequestBody(jsonType))
                                .build()
                            client.newCall(syncReq).execute().close()
                        }
                        return mapped to false
                    }
                }
                clearMappedServerSessionId(chatSessionId, projectRoot)
            }
        } else {
            clearMappedServerSessionId(chatSessionId, projectRoot)
        }

        val mode = AgentExecutionMode.getSavedMode(appContext)
        val isTurbo = isTurboMode()
        fun permRule(action: String, effect: String, resource: String = "*"): JSONObject =
            JSONObject().put("action", action).put("resource", resource).put("effect", effect)
        val permsArr = JSONArray().apply {
            when {
                mode == AgentExecutionMode.PLAN_MODE -> {
                    put(permRule("*", "allow"))
                    put(permRule("edit", "deny"))
                    put(permRule("shell", "deny"))
                    put(permRule("external_directory", "ask"))
                }
                isTurbo -> {
                    put(permRule("*", "allow"))
                    put(permRule("external_directory", "allow"))
                    put(permRule("edit", "allow"))
                    put(permRule("write", "allow"))
                    put(permRule("bash", "allow"))
                    put(permRule("shell", "allow"))
                    put(permRule("read", "allow"))
                    put(permRule("doom_loop", "allow"))
                }
                mode == AgentExecutionMode.SIDE_AGENT -> {
                    put(permRule("shell", "ask"))
                    put(permRule("edit", "ask"))
                    put(permRule("webfetch", "ask"))
                    put(permRule("websearch", "ask"))
                    put(permRule("external_directory", "ask"))
                }
                else -> {
                    put(permRule("*", "allow"))
                    put(permRule("external_directory", "ask"))
                }
            }
        }
        val body = JSONObject().apply {
            // Never pass CURSED's local UUID as OpenCode's session ID: OpenCode issues its own `ses_...` ID.
            if (projectRoot != null && projectRoot.exists()) {
                put("location", JSONObject().put("directory", canonicalProj.ifBlank { projectRoot.absolutePath }))
            }
            put("model", modelObj)
            put("permissions", permsArr)
        }
        val req = Request.Builder()
            .url("${srv.baseUrl}/api/session")
            .header("Authorization", auth)
            .post(body.toString().toRequestBody(jsonType))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.isSuccessful && raw.isNotBlank()) {
                val root = runCatching { JSONObject(raw) }.getOrNull()
                val createdId = (root?.optJSONObject("data")?.optString("id", "").orEmpty().trim())
                    .ifBlank { root?.optString("id", "").orEmpty().trim() }
                if (isValidOpenCodeSessionId(createdId)) {
                    saveMappedServerSessionId(chatSessionId, projectRoot, createdId)
                    return createdId to true
                }
            }
            error("Failed to create OpenCode session (HTTP ${resp.code}): ${raw.take(200)}")
        }
    }

    private suspend fun handlePermissionEvent(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        sessionId: String,
        props: JSONObject,
        projectRoot: File?,
        providerId: String,
        modelId: String,
        callback: AIAgentManager.AIAgentCallback
    ): Boolean {
        val reqId = props.optString("id", "").ifBlank {
            props.optString("requestID", "").ifBlank { props.optString("permissionID", "") }
        }
        if (reqId.isBlank()) return false
        val permType = props.optString("action", "").ifBlank {
            props.optString("permission", props.optString("type", "action"))
        }.lowercase()
        val resourcesList = props.optJSONArray("resources")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }.orEmpty()
        val resourcesDetail = resourcesList.joinToString(", ")
        val metaObj = props.optJSONObject("metadata")
        val candidatePath = sequenceOf(
            resourcesList.firstOrNull(),
            metaObj?.optString("filepath", ""),
            metaObj?.optString("filePath", ""),
            metaObj?.optString("path", ""),
            metaObj?.optString("parentDir", "")
        ).firstOrNull { !it.isNullOrBlank() }?.trim()
        val detail = props.optString("title", "").ifBlank {
            props.optString("message", "").ifBlank { resourcesDetail.ifBlank { candidatePath ?: permType } }
        }

        var approved = false
        val isTurbo = isTurboMode()
        try {
            if (cancelled.get()) {
                approved = false
            } else if (isTurbo) {
                // #1 short-circuit: Turbo mode never triggers any permission prompts anywhere
                approved = true
            } else if (isBinaryImagePath(candidatePath) && !isVerifiedVisionForPrompt(providerId, modelId)) {
                // Text-only models cannot inspect binary images via Read; fail fast instead of blocking/hanging
                approved = false
            } else if (candidatePath != null && ActionPolicyGate.isExemptUserAttachmentPath(File(candidatePath))) {
                approved = true
            } else {
                val mode = AgentExecutionMode.getSavedMode(appContext)
                val isBuildCmd = permType.contains("build") || detail.contains("android_host_build", true) ||
                    detail.contains("ide_build_apk", true) || detail.contains("gradle", true) ||
                    detail.contains("ndk-build", true)
                val isExternalDirPerm = permType.contains("external_directory") ||
                    (candidatePath != null && ActionPolicyGate.isPathOutsideProject(candidatePath, projectRoot))

                approved = withTimeoutOrNull(90_000L) {
                    when {
                        isExternalDirPerm -> {
                            val targetPath = candidatePath ?: detail
                            val actionLabel = when {
                                permType.contains("edit") || permType.contains("write") -> "Edit / Write File"
                                permType.contains("list") || permType.contains("glob") -> "List Directory"
                                permType.contains("bash") || permType.contains("shell") -> "Terminal Access"
                                else -> "Read / Access Path"
                            }
                            ActionPolicyGate.requestOutOfWorkspaceAccess(
                                actionLabel = actionLabel,
                                targetPath = targetPath,
                                projectRoot = projectRoot,
                                engineLabel = "OpenCode"
                            )
                        }
                        isBuildCmd -> {
                            ActionPolicyGate.requestPreBuildConfirmation(
                                projectName = projectRoot?.name ?: "Project",
                                buildModeLabel = detail.take(64),
                                modifiedFilesCount = 0
                            ) == BuildApprovalDecision.BUILD_AND_FIX_ERRORS
                        }
                        mode == AgentExecutionMode.PLAN_MODE -> false
                        mode == AgentExecutionMode.AUTONOMOUS -> true
                        else -> {
                            val actionType = when {
                                permType.contains("edit") || permType.contains("write") -> ActionType.MODIFY_FILE
                                permType.contains("bash") || permType.contains("shell") || permType.contains("command") -> ActionType.EXECUTE_COMMAND
                                else -> ActionType.EXECUTE_COMMAND
                            }
                            val res = ActionPolicyGate.checkAndRequestApproval(
                                actionType = actionType,
                                targetDetail = detail,
                                projectRoot = projectRoot,
                                engineLabel = "OpenCode"
                            )
                            res == UserApprovalResult.ALLOW_ONCE || res == UserApprovalResult.ALLOW_ALWAYS
                        }
                    }
                } ?: false
            }
        } catch (_: Throwable) {
            approved = false
        } finally {
            val reply = when {
                cancelled.get() -> "reject"
                approved && isTurbo -> "always"
                approved -> "once"
                else -> "reject"
            }
            val replyBody = JSONObject().put("reply", reply).toString()
            val replyCode = runCatching {
                val r = Request.Builder()
                    .url("${srv.baseUrl}/api/session/$sessionId/permission/$reqId/reply")
                    .header("Authorization", auth)
                    .post(replyBody.toRequestBody(jsonType))
                    .build()
                client.newCall(r).execute().use { it.code }
            }.getOrDefault(0)
            if (approved && isTurbo && replyCode !in 200..299) {
                runCatching {
                    val rOnce = Request.Builder()
                        .url("${srv.baseUrl}/api/session/$sessionId/permission/$reqId/reply")
                        .header("Authorization", auth)
                        .post(JSONObject().put("reply", "once").toString().toRequestBody(jsonType))
                        .build()
                    client.newCall(rOnce).execute().close()
                }
            }
            runCatching {
                callback.onToolStatus(if (approved) "Approved · $permType" else "Denied · $permType")
            }
        }
        return approved && !cancelled.get()
    }

    private fun mapToolEventType(toolName: String): ActivityEventType {
        val n = toolName.lowercase()
        return when {
            n.contains("read") || n.contains("view") || n == "cat" -> ActivityEventType.FILE_READ
            n.contains("write") || n.contains("edit") || n.contains("patch") || n == "apply_patch" || n == "multiedit" -> ActivityEventType.FILE_WRITE
            n.contains("grep") || n.contains("search") || n.contains("glob") || n == "find" -> ActivityEventType.SEARCH
            n.contains("bash") || n.contains("shell") || n.contains("term") || n.contains("exec") -> ActivityEventType.TERMINAL_COMMAND
            else -> ActivityEventType.TOOL_CALL
        }
    }

    private fun snapshotFileTimestamps(root: File): Map<String, Long> {
        val out = HashMap<String, Long>()
        val deadlineMs = System.currentTimeMillis() + 1_200L
        fun walk(dir: File, depth: Int) {
            if (depth > 5 || out.size > 400 || System.currentTimeMillis() > deadlineMs) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (System.currentTimeMillis() > deadlineMs || out.size > 400) return
                if (c.isDirectory) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredArtifactDirName(c.name)) continue
                    walk(c, depth + 1)
                } else if (c.isFile && c.length() <= 262_144L) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(c.absolutePath)) continue
                    out[c.absolutePath] = c.lastModified()
                }
            }
        }
        walk(root, 0)
        return out
    }
}
