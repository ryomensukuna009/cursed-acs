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
import com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
import com.tom.rv2ide.editor.sync.EditorSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class OpenCodeTurnResult(
    val success: Boolean,
    val finalText: String,
    val modifiedFiles: List<AIAgentManager.ModificationResult>,
    val rollbackSessionId: String?,
    val hookWarnings: List<String> = emptyList(),
    val errorMessage: String? = null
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

    private fun getMappedServerSessionId(chatSessionId: String): String? =
        sessionPrefs.getString("map_$chatSessionId", null)?.takeIf { isValidOpenCodeSessionId(it) }

    private fun saveMappedServerSessionId(chatSessionId: String, serverSessionId: String) {
        if (isValidOpenCodeSessionId(serverSessionId)) {
            sessionPrefs.edit().putString("map_$chatSessionId", serverSessionId).apply()
        }
    }

    private fun clearMappedServerSessionId(chatSessionId: String) {
        sessionPrefs.edit().remove("map_$chatSessionId").apply()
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
    private var activeStreamCall: Call? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private val sseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private fun extractOpenCodeErrorMessage(obj: JSONObject?): String {
        if (obj == null) return ""
        val errObj = obj.optJSONObject("error")
        val direct = errObj?.optString("message", "")?.trim().orEmpty()
            .ifBlank { obj.optString("message", "").trim() }
        if (direct.isNotBlank()) return direct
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
        return ""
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

    fun cancel() {
        cancelled.set(true)
        val srv = activeServer
        val sid = activeSessionId
        if (srv != null && !sid.isNullOrBlank()) {
            Thread({
                runCatching {
                    val req = Request.Builder()
                        .url("${srv.baseUrl}/api/session/$sid/interrupt")
                        .header("Authorization", Credentials.basic("opencode", srv.password))
                        .post("{}".toRequestBody(jsonType))
                        .build()
                    client.newCall(req).execute().close()
                }
            }, "opencode-interrupt").apply {
                isDaemon = true
                start()
            }
        }
        runCatching { activeStreamCall?.cancel() }
    }

    suspend fun executePrompt(
        userPrompt: String,
        attachmentContext: String?,
        projectRoot: File?,
        chatSessionId: String,
        providerId: String,
        modelId: String,
        callback: AIAgentManager.AIAgentCallback
    ): OpenCodeTurnResult = withContext(Dispatchers.IO) {
        cancelled.set(false)
        val rollbackSessionId = "oc_${UUID.randomUUID().toString().take(12)}"
        if (projectRoot != null && projectRoot.exists()) {
            runCatching { AutonomousRollbackManager.startSession(rollbackSessionId, projectRoot) }
        }

        val llmProxy = LocalAgentLlmProxy.getInstance(appContext)
        llmProxy.activeProjectRoot = projectRoot
        llmProxy.setActiveTurnRoute(providerId, modelId, chatSessionId)

        val preSnapshot = if (projectRoot != null && projectRoot.exists()) snapshotFileTimestamps(projectRoot) else emptyMap()
        val modifiedFiles = mutableListOf<AIAgentManager.ModificationResult>()
        val hookWarnings = mutableListOf<String>()
        var toolCount = 0
        val accumulatedText = StringBuilder()

        try {
            callback.onProcessing("Starting native OpenCode server...")
            val srv = engineMgr.ensureServerRunning(modelId = modelId, workspaceDir = projectRoot)
            activeServer = srv
            val auth = Credentials.basic("opencode", srv.password)
            val (ocProviderId, ocModelId) = resolveOpenCodeTargetModel(providerId, modelId)

            var sessionId = ensureOpenCodeSession(
                srv = srv,
                auth = auth,
                chatSessionId = chatSessionId,
                ocProviderId = ocProviderId,
                ocModelId = ocModelId,
                projectRoot = projectRoot,
                forceCreate = false
            )
            activeSessionId = sessionId

            // Build prompt enriched with active workspace, rules, and attachments
            val rulesPrompt = runCatching {
                RulesManager.getInstance(appContext).resolveActiveRules(projectRoot, emptyList()).promptBlock
            }.getOrDefault("")
            val composedPrompt = buildString {
                if (rulesPrompt.isNotBlank()) {
                    appendLine("[CURSED ACS ACTIVE RULES]")
                    appendLine(rulesPrompt.take(1800))
                    appendLine()
                }
                if (!attachmentContext.isNullOrBlank()) {
                    appendLine(attachmentContext.trim())
                    appendLine()
                }
                append(userPrompt.trim())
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
            val seenToolIds = HashSet<String>()
            var activeAssistantMsgId = ""
            var lastStepError: String? = null
            var turnDone = false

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

                    // Dispatch prompt asynchronously while listening on SSE (auto-recover on Invalid session ID)
                    Thread({
                        try {
                            var attemptSessionId = sessionId
                            var retriedSession = false
                            while (true) {
                                val body = JSONObject().apply {
                                    put("id", promptMsgId)
                                    put("text", composedPrompt)
                                }.toString()
                                val pReq = Request.Builder()
                                    .url("${srv.baseUrl}/api/session/$attemptSessionId/prompt")
                                    .header("Authorization", auth)
                                    .post(body.toRequestBody(jsonType))
                                    .build()
                                val outcome = client.newCall(pReq).execute().use { pResp ->
                                    if (pResp.isSuccessful) {
                                        "ok" to ""
                                    } else {
                                        val errBody = pResp.body?.string().orEmpty()
                                        val isInvalidSession = (pResp.code == 400 || pResp.code == 404) &&
                                            (errBody.contains("Invalid session", ignoreCase = true) ||
                                                errBody.contains("sessionID", ignoreCase = true) ||
                                                errBody.contains("NotFound", ignoreCase = true))
                                        if (isInvalidSession && !retriedSession) {
                                            "retry" to ""
                                        } else {
                                            "err" to "OpenCode prompt rejected (HTTP ${pResp.code}): ${errBody.take(220)}"
                                        }
                                    }
                                }
                                when (outcome.first) {
                                    "ok" -> return@Thread
                                    "retry" -> {
                                        retriedSession = true
                                        clearMappedServerSessionId(chatSessionId)
                                        val freshId = ensureOpenCodeSession(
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
                                        return@Thread
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            promptErrRef.set(t.message ?: "Failed to send prompt to OpenCode")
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
                                            if (thinkStr.isNotBlank()) {
                                                callback.onActivityEvent(
                                                    AgentActivityEvent(
                                                        id = "oc_think_$rKey",
                                                        eventType = ActivityEventType.THINKING,
                                                        title = if (evType.endsWith(".ended")) "Thought" else "Thinking...",
                                                        content = thinkStr,
                                                        status = if (evType.endsWith(".ended")) ActivityEventStatus.COMPLETED else ActivityEventStatus.RUNNING
                                                    )
                                                )
                                            }
                                        }
                                        evType == "session.tool.input.started" ||
                                            evType == "session.tool.input.ended" ||
                                            evType == "session.tool.called" ||
                                            evType == "session.tool.progress" ||
                                            evType == "session.tool.success" ||
                                            evType == "session.tool.failed" -> {
                                            val tid = props.optString("id", "").ifBlank { props.optString("callID", "tool_$toolCount") }
                                            val tName = props.optString("name", "").ifBlank { props.optString("tool", "tool") }
                                            if (seenToolIds.add(tid)) toolCount++
                                            val evStatus = when (evType) {
                                                "session.tool.success" -> ActivityEventStatus.COMPLETED
                                                "session.tool.failed" -> ActivityEventStatus.FAILED
                                                else -> ActivityEventStatus.RUNNING
                                            }
                                            val inputObj = props.optJSONObject("input")
                                            val subtitle = inputObj?.let { inp ->
                                                inp.optString("filePath").ifBlank { inp.optString("path") }.ifBlank { inp.optString("command") }.take(64)
                                            }.orEmpty()
                                            val outText = when (evType) {
                                                "session.tool.progress" -> props.optJSONObject("metadata")?.let { md ->
                                                    md.optString("output").ifBlank { md.optString("stdout") }
                                                }.orEmpty()
                                                "session.tool.success" -> extractContentText(props.optJSONArray("content"))
                                                "session.tool.failed" -> extractOpenCodeErrorMessage(props).ifBlank {
                                                    extractContentText(props.optJSONArray("content"))
                                                }
                                                else -> ""
                                            }
                                            callback.onToolStatus("OpenCode · $tName")
                                            callback.onActivityEvent(
                                                AgentActivityEvent(
                                                    id = tid,
                                                    eventType = mapToolEventType(tName),
                                                    title = tName,
                                                    subtitle = subtitle,
                                                    output = outText.takeIf { it.isNotBlank() }?.take(1200),
                                                    status = evStatus
                                                )
                                            )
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
                                                errorMessage = errMsg
                                            )
                                        }
                                        evType == "session.execution.succeeded" ||
                                            evType == "session.execution.interrupted" ||
                                            evType == "session.idle" -> {
                                            turnDone = true
                                            break
                                        }
                                        evType == "permission.asked" ||
                                            evType == "permission.requested" ||
                                            evType == "permission.updated" ||
                                            (evType.contains("permission", ignoreCase = true) && evType.contains("ask", ignoreCase = true)) -> {
                                            handlePermissionEvent(srv, auth, sessionId, props, projectRoot, callback)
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
                                                    val tid = part.optString("id", "").ifBlank { part.optString("callID", "tool_$toolCount") }
                                                    val tName = part.optString("tool", part.optString("name", "tool"))
                                                    val stateObj = part.optJSONObject("state")
                                                    val stStr = stateObj?.optString("status", "").orEmpty()
                                                    if (seenToolIds.add(tid)) toolCount++
                                                    val evStatus = when (stStr.lowercase()) {
                                                        "completed", "done" -> ActivityEventStatus.COMPLETED
                                                        "error", "failed" -> ActivityEventStatus.FAILED
                                                        else -> ActivityEventStatus.RUNNING
                                                    }
                                                    callback.onToolStatus("OpenCode · $tName")
                                                    callback.onActivityEvent(
                                                        AgentActivityEvent(
                                                            id = tid,
                                                            eventType = mapToolEventType(tName),
                                                            title = tName,
                                                            subtitle = stateObj?.optString("title", "").orEmpty(),
                                                            status = evStatus
                                                        )
                                                    )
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
                val pollDeadlineMs = System.currentTimeMillis() + 90_000L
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
                                errorMessage = snap.errorMessage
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
                        errorMessage = lastStepError ?: "OpenCode timed out waiting for session completion"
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
                errorMessage = if (cancelled.get()) "Cancelled" else (t.message ?: t.javaClass.simpleName)
            )
        } finally {
            activeStreamCall = null
            llmProxy.clearActiveTurnRouteIfSession(chatSessionId)
        }
    }

    private fun ensureOpenCodeSession(
        srv: OpenCodeEngineManager.RunningServer,
        auth: String,
        chatSessionId: String,
        ocProviderId: String,
        ocModelId: String,
        projectRoot: File?,
        forceCreate: Boolean = false
    ): String {
        val modelObj = JSONObject()
            .put("id", ocModelId.ifBlank { "default" })
            .put("providerID", ocProviderId)
        if (!forceCreate) {
            val mapped = getMappedServerSessionId(chatSessionId)
            if (mapped != null) {
                // Verify session still exists on running server and sync target model
                val checkReq = Request.Builder()
                    .url("${srv.baseUrl}/api/session/$mapped")
                    .header("Authorization", auth)
                    .get()
                    .build()
                val valid = runCatching {
                    client.newCall(checkReq).execute().use { it.isSuccessful }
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
                    return mapped
                }
                clearMappedServerSessionId(chatSessionId)
            }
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
                }
            }
        }
        val body = JSONObject().apply {
            // Never pass CURSED's local UUID as OpenCode's session ID: OpenCode issues its own `ses_...` ID.
            if (projectRoot != null && projectRoot.exists()) {
                put("location", JSONObject().put("directory", projectRoot.absolutePath))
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
                    saveMappedServerSessionId(chatSessionId, createdId)
                    return createdId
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
        val reqId = props.optString("id", "").ifBlank { props.optString("requestID", "") }
        if (reqId.isBlank()) return
        val permType = props.optString("action", "").ifBlank {
            props.optString("permission", props.optString("type", "action"))
        }.lowercase()
        val resourcesDetail = props.optJSONArray("resources")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.joinToString(", ")
        }.orEmpty()
        val detail = props.optString("title", "").ifBlank {
            props.optString("message", "").ifBlank { resourcesDetail.ifBlank { permType } }
        }
        val mode = AgentExecutionMode.getSavedMode(appContext)
        val isBuildCmd = permType.contains("build") || detail.contains("android_host_build", true) ||
            detail.contains("gradle", true) || detail.contains("ndk-build", true)

        val approved = when {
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

        val reply = if (approved) "once" else "reject"
        val replyBody = JSONObject().put("reply", reply).toString()
        runCatching {
            val r = Request.Builder()
                .url("${srv.baseUrl}/api/session/$sessionId/permission/$reqId/reply")
                .header("Authorization", auth)
                .post(replyBody.toRequestBody(jsonType))
                .build()
            client.newCall(r).execute().close()
        }
        callback.onToolStatus(if (approved) "Approved · $permType" else "Denied · $permType")
    }

    private fun mapToolEventType(toolName: String): ActivityEventType {
        val n = toolName.lowercase()
        return when {
            n.contains("read") || n.contains("view") -> ActivityEventType.FILE_READ
            n.contains("write") || n.contains("edit") || n.contains("patch") -> ActivityEventType.FILE_WRITE
            n.contains("grep") || n.contains("search") || n.contains("glob") -> ActivityEventType.SEARCH
            n.contains("bash") || n.contains("shell") || n.contains("term") -> ActivityEventType.TERMINAL_COMMAND
            else -> ActivityEventType.TASK_PROGRESS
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
