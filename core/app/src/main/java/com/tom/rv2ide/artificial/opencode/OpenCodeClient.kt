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
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.policy.UserApprovalResult
import com.tom.rv2ide.artificial.rules.RulesManager
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
import com.tom.rv2ide.editor.sync.EditorSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val nativeImageFailed: Boolean = false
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

    private fun resolveOpenCodeTargetModel(providerId: String, modelId: String): Pair<String, String> {
        val cleanModel = modelId.trim().ifBlank { "default" }
        val lowerProv = providerId.trim().lowercase()
        if (lowerProv == "opencode" || lowerProv == "opencode_zen" || lowerProv == "opencode-zen") {
            if (cleanModel.contains('/')) {
                val targetProv = cleanModel.substringBefore('/').trim()
                val targetModel = cleanModel.substringAfter('/').trim().ifBlank { cleanModel }
                if (targetProv.isNotBlank() && !targetProv.equals("cursed-proxy", ignoreCase = true)) {
                    return Pair(targetProv, targetModel)
                }
            }
            val hasPoolKey = runCatching {
                com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext).getKeys("opencode").isNotEmpty()
            }.getOrDefault(false)
            if (!hasPoolKey) {
                return Pair("opencode", cleanModel)
            }
        }
        return Pair("cursed-proxy", cleanModel)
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
        var status: ActivityEventStatus = ActivityEventStatus.RUNNING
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

        val resolvedAbsFilePath = rawFilePath?.let { p ->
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

        val primaryTarget = sequenceOf(
            rawFilePath?.let { File(it).name },
            rawCommand,
            rawQuery,
            metaTitle
        ).firstOrNull { !it.isNullOrBlank() }?.take(72).orEmpty()

        val metaMap = mutableMapOf("openCodeTool" to "true")
        val lower = effectiveToolName.lowercase()
        when {
            lower == "ls" || lower == "list" || lower == "list_directory" || lower == "list_dir" -> {
                metaMap["canonicalTool"] = "list_directory"
            }
            lower == "webfetch" || lower == "websearch" || lower == "web_search" -> {
                metaMap["canonicalTool"] = "web_search"
            }
            lower.startsWith("cursed_acs_mcp_") || lower.contains("mcp") -> {
                metaMap["mcpServer"] = "cursed_acs_mcp"
                metaMap["mcpTool"] = effectiveToolName.removePrefix("cursed_acs_mcp_")
            }
        }
        val offset = inp?.optInt("offset", -1)?.takeIf { it > 0 }
            ?: inp?.optInt("startLine", -1)?.takeIf { it > 0 }
        val limit = inp?.optInt("limit", -1)?.takeIf { it > 0 }
        val endLine = inp?.optInt("endLine", -1)?.takeIf { it > 0 }
        if (offset != null) {
            metaMap["range"] = when {
                endLine != null -> "L$offset-L$endLine"
                limit != null -> "L$offset-L${offset + limit - 1}"
                else -> "L$offset"
            }
        }

        val evType = mapToolEventType(effectiveToolName)
        val displayTitle = when (evType) {
            ActivityEventType.FILE_READ -> rawFilePath?.let { "Read ${File(it).name}" } ?: effectiveToolName
            ActivityEventType.FILE_WRITE -> rawFilePath?.let { "Edit ${File(it).name}" } ?: effectiveToolName
            ActivityEventType.TERMINAL_COMMAND -> rawCommand?.let { "Run ${it.take(40)}" } ?: effectiveToolName
            ActivityEventType.SEARCH -> rawQuery?.let { "Search ${it.take(40)}" } ?: effectiveToolName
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

    private data class FallbackPollResult(
        val finished: Boolean,
        val errorMessage: String? = null,
        val recoveredText: String = "",
        val toolCount: Int = 0
    )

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
        var assistantCompleted = false
        var assistantError = ""

        for (m in chrono) {
            if (m.optString("type") != "assistant") continue
            val finish = m.optString("finish", "")
            val completedTs = m.optJSONObject("time")?.optLong("completed", 0L) ?: 0L
            if (finish.isNotBlank() || completedTs > 0L) {
                assistantCompleted = true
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
                return FallbackPollResult(finished = true, errorMessage = err, recoveredText = textSb.toString(), toolCount = tools)
            }
            return FallbackPollResult(finished = true, recoveredText = textSb.toString(), toolCount = tools)
        }

        if (isActive == false && (assistantCompleted || assistantError.isNotBlank())) {
            return FallbackPollResult(
                finished = true,
                errorMessage = assistantError.takeIf { it.isNotBlank() },
                recoveredText = textSb.toString(),
                toolCount = tools
            )
        }
        return FallbackPollResult(finished = false, recoveredText = textSb.toString(), toolCount = tools)
    }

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
        cancelled.set(false)
        val rollbackSessionId = "oc_${UUID.randomUUID().toString().take(12)}"
        if (projectRoot != null && projectRoot.exists()) {
            runCatching { AutonomousRollbackManager.startSession(rollbackSessionId, projectRoot) }
        }

        val hasIncomingImage = !imageBase64.isNullOrBlank()
        val (optimizedImgB64, optimizedImgMime) = if (hasIncomingImage) {
            com.tom.rv2ide.artificial.chat.ImageShrinker.optimizeForVision(
                base64 = imageBase64!!,
                mimeType = imageMimeType,
                maxDimensionPx = 1024,
                initialQuality = 78,
                targetMaxBytes = 175 * 1024
            )
        } else {
            null to null
        }

        val llmProxy = LocalAgentLlmProxy.getInstance(appContext)
        llmProxy.activeProjectRoot = projectRoot
        llmProxy.setActiveTurnRoute(
            providerId = providerId,
            modelId = modelId,
            chatSessionId = chatSessionId,
            imageBase64 = optimizedImgB64,
            imageMimeType = optimizedImgMime
        )

        val preSnapshot = if (projectRoot != null && projectRoot.exists()) snapshotFileTimestamps(projectRoot) else emptyMap()
        val modifiedFiles = mutableListOf<AIAgentManager.ModificationResult>()
        val hookWarnings = mutableListOf<String>()
        var toolCount = 0
        val accumulatedText = StringBuilder()

        try {
            activeChatSessionId = chatSessionId
            activeProjectRoot = projectRoot
            callback.onProcessing("Starting native OpenCode server...")
            val srv = engineMgr.ensureServerRunning(modelId = modelId, workspaceDir = projectRoot, providerId = providerId)
            activeServer = srv
            val auth = Credentials.basic("opencode", srv.password)
            val (ocProviderId, ocModelId) = resolveOpenCodeTargetModel(providerId, modelId)

            val wasInterruptedBefore = wasSessionInterrupted(chatSessionId, projectRoot)
            var (sessionId, createdFreshSession) = ensureOpenCodeSession(
                srv = srv,
                auth = auth,
                chatSessionId = chatSessionId,
                ocProviderId = ocProviderId,
                ocModelId = ocModelId,
                projectRoot = projectRoot,
                forceCreate = false
            )
            activeSessionId = sessionId
            markSessionInterrupted(chatSessionId, projectRoot, true)

            val recoveryContextBlock = if (createdFreshSession || wasInterruptedBefore) {
                buildSessionRecoveryContextBlock(chatSessionId, userPrompt)
            } else ""

            // Expand /skill-name trigger if used + expose available skills index (including REA skills)
            val skillMgr = SkillManager.getInstance(appContext)
            val skillRes = skillMgr.resolveSlashSkillInvocation(userPrompt, projectRoot)
            val effectiveUserPrompt = skillRes?.cleanedUserPrompt ?: userPrompt
            val skillsIndexBlock = if (skillRes == null) {
                skillMgr.buildAvailableSkillsPromptBlock(projectRoot)
            } else ""

            // Strip any raw filesystem paths to cached image attachments so OpenCode never loops calling Read on images
            val rawPathRegex = Regex("""(?im)^.*(?:attachments/images/img_\d+\.(?:jpg|jpeg|png|webp)|/storage/emulated/\d+/Pictures/[^\s]+).*$""")
            val sanitizedAttachmentCtx = attachmentContext?.let {
                rawPathRegex.replace(it, "").trim()
            }
            val sanitizedPrompt = if (hasIncomingImage) {
                rawPathRegex.replace(effectiveUserPrompt, "").trim()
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
                if (!skillRes?.systemDirective.isNullOrBlank()) {
                    appendLine(skillRes!!.systemDirective)
                    appendLine()
                } else if (skillsIndexBlock.isNotBlank()) {
                    appendLine(skillsIndexBlock)
                    appendLine()
                }
                if (!sanitizedAttachmentCtx.isNullOrBlank()) {
                    appendLine(sanitizedAttachmentCtx)
                    appendLine()
                }
                if (recoveryContextBlock.isNotBlank()) {
                    appendLine(recoveryContextBlock)
                    appendLine()
                }
                if (hasIncomingImage && isVerifiedVisionForPrompt(providerId, modelId)) {
                    appendLine("[Image Attachment: An image is attached directly in this message. Inspect the visual content directly; do NOT call read, ls, or bash to look for image files on disk.]")
                    appendLine()
                }
                append(sanitizedPrompt)
            }

            // Open SSE event stream before sending prompt so we never miss fast tokens/tool calls
            val promptMsgId = "msg_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val sseReq = Request.Builder()
                .url("${srv.baseUrl}/api/event")
                .header("Authorization", auth)
                .header("Accept", "text/event-stream")
                .get()
                .build()
            val sseCall = sseClient.newCall(sseReq)
            activeStreamCall = sseCall

            val promptErrRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val promptSent = AtomicBoolean(false)
            val textParts = LinkedHashMap<String, StringBuilder>()
            val reasoningParts = LinkedHashMap<String, StringBuilder>()
            val reasoningStartMs = HashMap<String, Long>()
            val toolStates = LinkedHashMap<String, OpenCodeToolCallState>()
            val seenToolIds = HashSet<String>()
            var activeAssistantMsgId = ""
            var lastStepError: String? = null
            var turnDone = false

            fun finalizeRunningEventsOnSuccess() {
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
                                status = ActivityEventStatus.COMPLETED
                            )
                        )
                    }
                }
                for (st in toolStates.values) {
                    if (st.status == ActivityEventStatus.RUNNING) {
                        st.status = ActivityEventStatus.COMPLETED
                        val dur = now - st.startedAtMs
                        callback.onActivityEvent(buildOpenCodeActivityEvent(st, null, projectRoot, dur))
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

            fun appendTextDeltaForKey(partKey: String, deltaChunk: String) {
                if (deltaChunk.isEmpty()) return
                val partBuf = textParts.getOrPut(partKey) { StringBuilder() }
                partBuf.append(deltaChunk)
                rebuildAccumulatedFromParts()
                val safe = RawToolCallFallbackParser.stripRawToolMarkupForDisplay(accumulatedText.toString())
                callback.onStreamTextDelta(deltaChunk, safe)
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
                                val hasImage = !optimizedImgB64.isNullOrBlank()
                                val imgMime = optimizedImgMime ?: "image/jpeg"
                                val imgExt = if (imgMime.contains("png", ignoreCase = true)) "png" else "jpg"
                                val dataUrl = if (hasImage) "data:$imgMime;base64,$optimizedImgB64" else null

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

                                val (respCode, respBody) = if (hasImage && dataUrl != null) {
                                    val filePart = JSONObject().apply {
                                        put("type", "file")
                                        put("mime", imgMime)
                                        put("filename", "attached_image.$imgExt")
                                        put("url", dataUrl)
                                    }
                                    // Primary: exact OpenCode /api/session/{id}/prompt with FilePartInput in parts[]
                                    val promptWithParts = JSONObject().apply {
                                        put("id", promptMsgId)
                                        put("text", composedPrompt)
                                        put("parts", JSONArray().put(filePart))
                                    }.toString()
                                    val primaryRes = postPromptJson("/api/session/$attemptSessionId/prompt", promptWithParts)
                                    if (primaryRes.first in 200..299) {
                                        primaryRes
                                    } else {
                                        // Fallback: OpenCode /api/session/{id}/prompt with files[]
                                        val promptWithFiles = JSONObject().apply {
                                            put("id", promptMsgId)
                                            put("text", composedPrompt)
                                            put("files", JSONArray().put(filePart))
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
                                        "err" to "OpenCode prompt rejected (HTTP $respCode): ${respBody.take(220)}"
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

                    callback.onProcessing("OpenCode working...")
                    val reader = BufferedReader(InputStreamReader(resp.body!!.byteStream()))
                    val dataBuf = StringBuilder()

                    while (!cancelled.get() && !turnDone) {
                        if (promptSent.get() && promptErrRef.get() != null) {
                            error(promptErrRef.get()!!)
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
                                            callback.onProcessing("OpenCode working...")
                                        }
                                        evType == "session.step.started" -> {
                                            activeAssistantMsgId = props.optString("assistantMessageID", activeAssistantMsgId)
                                            callback.onProcessing("OpenCode thinking...")
                                        }
                                        evType == "session.text.started" -> {
                                            val msgKey = props.optString("assistantMessageID", activeAssistantMsgId).ifBlank { "default" }
                                            val ord = props.optLong("ordinal", 0L)
                                            textParts.getOrPut("$msgKey:text:$ord") { StringBuilder() }
                                        }
                                        evType == "session.text.delta" -> {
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
                                                appendTextDeltaForKey(key, fullPart.substring(curLen))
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
                                            val thinkStr = rBuf.toString()
                                            val dur = (System.currentTimeMillis() - startTs).coerceAtLeast(0L)
                                            if (thinkStr.isNotBlank() || evType.endsWith(".ended")) {
                                                callback.onActivityEvent(
                                                    AgentActivityEvent(
                                                        id = "oc_think_$rKey",
                                                        eventType = ActivityEventType.THINKING,
                                                        title = if (evType.endsWith(".ended")) "Thought" else "Thinking...",
                                                        content = thinkStr,
                                                        durationMs = dur,
                                                        status = if (evType.endsWith(".ended")) ActivityEventStatus.COMPLETED else ActivityEventStatus.RUNNING
                                                    )
                                                )
                                            }
                                        }
                                        evType == "session.tool.input.started" ||
                                            evType == "session.tool.input.delta" ||
                                            evType == "session.tool.input.ended" ||
                                            evType == "session.tool.called" ||
                                            evType == "session.tool.progress" ||
                                            evType == "session.tool.success" ||
                                            evType == "session.tool.failed" -> {
                                            val tid = sequenceOf(
                                                props.optString("callID", ""),
                                                props.optString("toolCallID", ""),
                                                props.optString("call_id", ""),
                                                props.optString("id", ""),
                                                props.optJSONObject("call")?.optString("id", "").orEmpty(),
                                                props.optJSONObject("part")?.optString("callID", "").orEmpty()
                                            ).firstOrNull { it.isNotBlank() } ?: "tool_$toolCount"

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
                                                "session.tool.success" -> {
                                                    state.status = ActivityEventStatus.COMPLETED
                                                    val outContent = extractContentText(props.optJSONArray("content"))
                                                        .ifBlank { props.optString("output", "") }
                                                        .ifBlank { props.optJSONObject("metadata")?.optString("output", "").orEmpty() }
                                                    if (outContent.isNotBlank()) {
                                                        state.outputBuf.setLength(0)
                                                        state.outputBuf.append(outContent)
                                                    }
                                                }
                                                "session.tool.failed" -> {
                                                    state.status = ActivityEventStatus.FAILED
                                                    val errTxt = extractOpenCodeErrorMessage(props)
                                                        .ifBlank { extractContentText(props.optJSONArray("content")) }
                                                        .ifBlank { props.optString("error", "") }
                                                    if (errTxt.isNotBlank()) state.errorText = errTxt
                                                }
                                            }

                                            val durMs = if (state.status == ActivityEventStatus.RUNNING) {
                                                0L
                                            } else {
                                                (System.currentTimeMillis() - state.startedAtMs).coerceAtLeast(0L)
                                            }
                                            val actEv = buildOpenCodeActivityEvent(state, props, projectRoot, durMs)
                                            if (hasIncomingImage && accumulatedText.isEmpty()) {
                                                val tLower = (actEv.toolName ?: "").lowercase()
                                                val targetLower = (actEv.filePath ?: actEv.subtitle ?: actEv.input ?: "").lowercase()
                                                val isDiskImageReadLoop = (tLower == "read" || tLower == "view" || tLower == "cat") &&
                                                    (targetLower.contains("attached_image") ||
                                                        targetLower.contains("attachments/images") ||
                                                        targetLower.endsWith(".jpg") ||
                                                        targetLower.endsWith(".jpeg") ||
                                                        targetLower.endsWith(".png"))
                                                if (isDiskImageReadLoop) {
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
                                            val statusBanner = if (!actEv.subtitle.isNullOrBlank()) {
                                                "OpenCode · ${actEv.toolName ?: actEv.title} (${actEv.subtitle})"
                                            } else {
                                                "OpenCode · ${actEv.toolName ?: actEv.title}"
                                            }
                                            callback.onToolStatus(statusBanner)
                                            callback.onActivityEvent(actEv)
                                        }
                                        evType == "session.retry.scheduled" -> {
                                            val attempt = props.optLong("attempt", 2L).toInt()
                                            val why = extractOpenCodeErrorMessage(props).ifBlank { "Provider busy, retrying..." }
                                            callback.onRetry(attempt, why)
                                            callback.onProcessing("OpenCode retrying (#$attempt): ${why.take(60)}")
                                        }
                                        evType == "session.step.failed" -> {
                                            val msg = extractOpenCodeErrorMessage(props)
                                            if (msg.isNotBlank()) lastStepError = msg
                                        }
                                        evType == "session.execution.failed" || evType == "session.error" -> {
                                            val errMsg = extractOpenCodeErrorMessage(props)
                                                .ifBlank { lastStepError.orEmpty() }
                                                .ifBlank { "OpenCode session error" }
                                            return@withContext OpenCodeTurnResult(
                                                success = false,
                                                finalText = accumulatedText.toString(),
                                                modifiedFiles = modifiedFiles,
                                                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                                errorMessage = errMsg,
                                                nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty()
                                            )
                                        }
                                        evType == "session.execution.succeeded" ||
                                            evType == "session.execution.interrupted" ||
                                            evType == "session.idle" -> {
                                            finalizeRunningEventsOnSuccess()
                                            turnDone = true
                                            break
                                        }
                                        evType == "permission.asked" ||
                                            evType == "permission.requested" ||
                                            evType == "permission.updated" ||
                                            (evType.contains("permission", ignoreCase = true) && evType.contains("ask", ignoreCase = true)) -> {
                                            // Dispatch permission handling asynchronously so the SSE reader never blocks and location never times out
                                            val permPropsCopy = JSONObject(props.toString())
                                            val currentSid = sessionId
                                            CoroutineScope(Dispatchers.IO).launch {
                                                handlePermissionEvent(srv, auth, currentSid, permPropsCopy, projectRoot, callback)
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
                                                    callback.onToolStatus("OpenCode · ${actEv.toolName ?: actEv.title}")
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
                val pollBudgetMs = if (hasIncomingImage && accumulatedText.isEmpty() && toolCount == 0) 25_000L else 90_000L
                val pollDeadlineMs = System.currentTimeMillis() + pollBudgetMs
                while (!cancelled.get() && System.currentTimeMillis() < pollDeadlineMs) {
                    val snap = pollSessionCompletionSnapshot(srv, auth, sessionId, promptMsgId)
                    if (snap.toolCount > toolCount) toolCount = snap.toolCount
                    if (snap.recoveredText.length > accumulatedText.length) {
                        val delta = snap.recoveredText.substring(accumulatedText.length)
                        accumulatedText.setLength(0)
                        accumulatedText.append(snap.recoveredText)
                        val safe = RawToolCallFallbackParser.stripRawToolMarkupForDisplay(accumulatedText.toString())
                        callback.onStreamTextDelta(delta, safe)
                    }
                    if (snap.finished) {
                        if (!snap.errorMessage.isNullOrBlank()) {
                            return@withContext OpenCodeTurnResult(
                                success = false,
                                finalText = accumulatedText.toString(),
                                modifiedFiles = modifiedFiles,
                                rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                                errorMessage = snap.errorMessage,
                                nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty()
                            )
                        }
                        turnDone = true
                        break
                    }
                    Thread.sleep(1_500L)
                }
                if (!turnDone && !cancelled.get()) {
                    return@withContext OpenCodeTurnResult(
                        success = false,
                        finalText = accumulatedText.toString(),
                        modifiedFiles = modifiedFiles,
                        rollbackSessionId = if (modifiedFiles.isNotEmpty()) rollbackSessionId else null,
                        errorMessage = lastStepError ?: "OpenCode timed out waiting for session completion",
                        nativeImageFailed = hasIncomingImage && accumulatedText.isEmpty()
                    )
                }
            }

            // Detect modified files for EditorSync, Rollback, and Plugin ON_POST_EDIT hooks
            if (projectRoot != null && projectRoot.exists()) {
                val postSnapshot = snapshotFileTimestamps(projectRoot)
                val pluginMgr = runCatching { PluginManager.getInstance(appContext) }.getOrNull()
                for ((path, newMtime) in postSnapshot) {
                    val oldMtime = preSnapshot[path]
                    if (oldMtime == null || newMtime > oldMtime) {
                        val f = File(path)
                        val rel = f.relativeToOrNull(projectRoot)?.path?.replace('\\', '/') ?: f.name
                        runCatching {
                            AutonomousRollbackManager.recordFilePostWrite(rollbackSessionId, projectRoot, f, rel, f.readText())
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
                nativeImageFailed = hasIncomingImage && !cancelled.get() && accumulatedText.isEmpty()
            )
        } finally {
            activeStreamCall = null
            llmProxy.clearActiveTurnRouteIfSession(chatSessionId)
        }
    }

    private fun isVerifiedVisionForPrompt(providerId: String, modelId: String): Boolean {
        return runCatching {
            com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
                .isVisionCapable(providerId, modelId)
        }.getOrDefault(false)
    }

    private fun buildSessionRecoveryContextBlock(chatSessionId: String, currentPrompt: String): String {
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

        val recent = priorMsgs.takeLast(6)
        val hasInterruptedTurn = recent.any { it.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT && it.isCancelled }
        return buildString {
            appendLine("[Recovered Conversation Context — New Server Session]")
            if (hasInterruptedTurn) {
                appendLine("The previous turn was interrupted before finishing. Continue seamlessly from the partial progress below.")
            }
            for (m in recent) {
                if (m.role == com.tom.rv2ide.artificial.transport.ChatRole.USER) {
                    appendLine("User: ${m.content.trim().take(1200)}")
                } else if (m.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT && !m.isError) {
                    val cleanBody = m.content
                        .replace("*(⏹️ Generation stopped by user)*", "")
                        .trim()
                        .take(1500)
                    val thought = m.activityTimeline
                        .lastOrNull { it.eventType == ActivityEventType.THINKING && !it.content.isNullOrBlank() }
                        ?.content?.trim()?.takeLast(500).orEmpty()
                    val toolSteps = m.activityTimeline
                        .filter { it.eventType != ActivityEventType.THINKING }
                        .takeLast(10)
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
        fun permRule(action: String, effect: String, resource: String = "*"): JSONObject =
            JSONObject().put("action", action).put("resource", resource).put("effect", effect)
        val permsArr = JSONArray().apply {
            when (mode) {
                AgentExecutionMode.PLAN_MODE -> {
                    put(permRule("*", "allow"))
                    put(permRule("edit", "deny"))
                    put(permRule("shell", "deny"))
                    put(permRule("external_directory", "ask"))
                }
                AgentExecutionMode.SIDE_AGENT -> {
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
        callback: AIAgentManager.AIAgentCallback
    ) {
        val reqId = props.optString("id", "").ifBlank {
            props.optString("requestID", "").ifBlank { props.optString("permissionID", "") }
        }
        if (reqId.isBlank()) return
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
        try {
            if (cancelled.get()) {
                approved = false
            } else if (candidatePath != null && ActionPolicyGate.isExemptUserAttachmentPath(File(candidatePath))) {
                approved = true
            } else {
                val mode = AgentExecutionMode.getSavedMode(appContext)
                val isBuildCmd = permType.contains("build") || detail.contains("android_host_build", true) ||
                    detail.contains("gradle", true) || detail.contains("ndk-build", true)
                val isExternalDirPerm = permType.contains("external_directory") ||
                    (candidatePath != null && ActionPolicyGate.isPathOutsideProject(candidatePath, projectRoot))

                approved = when {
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
            }
        } catch (_: Throwable) {
            approved = false
        } finally {
            val reply = if (approved && !cancelled.get()) "once" else "reject"
            val replyBody = JSONObject().put("reply", reply).toString()
            runCatching {
                val r = Request.Builder()
                    .url("${srv.baseUrl}/api/session/$sessionId/permission/$reqId/reply")
                    .header("Authorization", auth)
                    .post(replyBody.toRequestBody(jsonType))
                    .build()
                client.newCall(r).execute().close()
            }
            runCatching {
                callback.onToolStatus(if (approved) "Approved · $permType" else "Denied · $permType")
            }
        }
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
        val skip = setOf(".git", "build", ".gradle", "node_modules", ".acs")
        fun walk(dir: File, depth: Int) {
            if (depth > 6 || out.size > 800) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.name in skip) continue
                if (c.isDirectory) walk(c, depth + 1)
                else if (c.isFile) out[c.absolutePath] = c.lastModified()
            }
        }
        walk(root, 0)
        return out
    }
}
