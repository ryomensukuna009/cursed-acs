package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.util.Log
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.ActionType
import com.tom.rv2ide.artificial.policy.AgentExecutionMode
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.policy.UserApprovalResult
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.editor.sync.EditorSyncManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * JSON-RPC 2.0 over stdio Agent Client Protocol (ACP) bridge for `hermes acp`.
 *
 * Maintains a warm persistent `hermes acp` daemon per `(workspacePath, chatSessionId)` across
 * turns (10-minute idle timeout, hard-killed on Stop/workspace change/crash) so follow-up turns
 * skip PRoot + Python cold-boot, while [LocalAgentLlmProxy] dynamically routes each turn's
 * selected provider/model without restarting the daemon.
 */
class AcpAgentClient(private val appContext: Context) {

    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var boundDaemon: WarmDaemon? = null

    @Volatile
    private var boundTurn: ActiveTurnState? = null

    data class AcpTurnResult(
        val responseText: String,
        val modifiedFiles: List<AIAgentManager.ModificationResult>,
        val rollbackSessionId: String?
    )

    private class ActiveTurnState(
        val projectRoot: File?,
        val rollbackSessionId: String,
        val callback: AIAgentManager.AIAgentCallback
    ) {
        val fullOutputText = StringBuilder()
        val fullThinkingText = StringBuilder()
        val touchedPaths = ConcurrentHashMap.newKeySet<String>()
        val cancelled = AtomicBoolean(false)
        @Volatile var anyStreamReceived = false
        @Volatile var turnBuildApproved = false
    }

    private class WarmDaemon(
        val workspacePath: String,
        val chatSessionId: String,
        val commandKey: String,
        val process: Process,
        val writer: BufferedWriter,
        val stdoutReader: BufferedReader,
        val stderrReader: BufferedReader
    ) {
        val nextId = AtomicInteger(1)
        val pendingResponses = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
        val writeLock = Any()
        val turnMutex = Mutex()
        val closed = AtomicBoolean(false)
        val stderrTail = StringBuilder()

        @Volatile var acpSessionId: String = "default"
        @Volatile var currentTurn: ActiveTurnState? = null
        @Volatile var lastUsedAtMs: Long = System.currentTimeMillis()
        @Volatile var idleFuture: ScheduledFuture<*>? = null
        @Volatile var readerThread: Thread? = null
        @Volatile var stderrThread: Thread? = null

        val isAlive: Boolean
            get() = !closed.get() && process.isAlive

        fun close(cancelError: Throwable? = null) {
            if (!closed.compareAndSet(false, true)) return
            idleFuture?.cancel(false)
            idleFuture = null
            currentTurn?.cancelled?.set(true)
            val err = cancelError ?: IllegalStateException("Hermes ACP daemon closed")
            pendingResponses.values.forEach { it.completeExceptionally(err) }
            pendingResponses.clear()
            ProcessTreeKiller.killProcessTree(process)
            runCatching { writer.close() }
            runCatching { stdoutReader.close() }
            runCatching { stderrReader.close() }
        }
    }

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        boundTurn?.cancelled?.set(true)
        val daemon = boundDaemon ?: return
        val sid = daemon.acpSessionId
        runCatching {
            synchronized(daemon.writeLock) {
                val notif = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("method", "session/cancel")
                    put("params", JSONObject().put("sessionId", sid))
                }
                daemon.writer.write(notif.toString())
                daemon.writer.newLine()
                daemon.writer.flush()
            }
        }
        synchronized(daemonLock) {
            if (warmDaemon === daemon) {
                warmDaemon = null
            }
        }
        daemon.close(CancellationException("Hermes request cancelled"))
    }

    suspend fun executePrompt(
        userPrompt: String,
        attachmentContext: String?,
        projectRoot: File?,
        chatSessionId: String,
        callback: AIAgentManager.AIAgentCallback
    ): AcpTurnResult = withContext(Dispatchers.IO) {
        val hermesMgr = HermesEngineManager.getInstance(appContext)
        if (!hermesMgr.isReady()) {
            throw IllegalStateException("Hermes Agent is not installed. Open Packages Configurations → Agent Engines to download.")
        }

        // Ensure proxy is running & activeTurnRoute has a valid fallback if caller didn't pre-set it
        val proxy = LocalAgentLlmProxy.getInstance(appContext)
        proxy.activeProjectRoot = projectRoot
        proxy.ensureStarted()

        // Expand /skill-name trigger if used in composer
        val skillRes = SkillManager.getInstance(appContext).resolveSlashSkillInvocation(userPrompt, projectRoot)
        val effectiveUserPrompt = skillRes?.cleanedUserPrompt ?: userPrompt

        val activePaths = Regex("""[A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8}""")
            .findAll("$effectiveUserPrompt\n${attachmentContext.orEmpty()}")
            .map { it.value }
            .distinct()
            .toList()

        hermesMgr.syncContextToHermesHome(projectRoot, activePaths)

        val workspacePath = projectRoot?.absolutePath ?: hermesMgr.getHomeDir().absolutePath
        val commandKey = if (hermesMgr.isCustomCommandEnabled()) {
            "custom:${hermesMgr.getCustomAcpCommand()}"
        } else {
            "proot"
        }

        // Snapshot existing workspace files so EditorSync + Rollback work cleanly for Hermes edits
        val rollbackSessionId = "hermes_${chatSessionId}_${System.currentTimeMillis()}"
        if (projectRoot != null && projectRoot.isDirectory) {
            runCatching { AutonomousRollbackManager.startSession(rollbackSessionId, projectRoot) }
        }
        val preTurnSnapshots = captureLightweightWorkspaceSnapshot(projectRoot)

        val composedPrompt = buildString {
            if (!skillRes?.systemDirective.isNullOrBlank()) {
                appendLine(skillRes!!.systemDirective)
                appendLine()
            }
            if (!attachmentContext.isNullOrBlank()) {
                appendLine(attachmentContext)
                appendLine()
            }
            append(effectiveUserPrompt)
        }.trim()

        var attempt = 0
        var finalResult: AcpTurnResult? = null
        while (finalResult == null) {
            if (cancelled.get()) throw CancellationException("Hermes request cancelled")
            val (daemon, wasReused) = acquireOrSpawnDaemon(
                hermesMgr = hermesMgr,
                projectRoot = projectRoot,
                workspacePath = workspacePath,
                chatSessionId = chatSessionId,
                commandKey = commandKey,
                callback = callback
            )
            boundDaemon = daemon
            val turn = ActiveTurnState(
                projectRoot = projectRoot,
                rollbackSessionId = rollbackSessionId,
                callback = callback
            )
            boundTurn = turn

            try {
                finalResult = daemon.turnMutex.withLock {
                    if (cancelled.get()) throw CancellationException("Hermes request cancelled")
                    if (!daemon.isAlive) {
                        throw IllegalStateException("Hermes ACP process exited before turn")
                    }
                    daemon.idleFuture?.cancel(false)
                    daemon.idleFuture = null
                    daemon.currentTurn = turn
                    try {
                        callback.onProcessing("Hermes working...")
                        val promptResp = sendRpc(daemon, "session/prompt", JSONObject().apply {
                            put("sessionId", daemon.acpSessionId)
                            put("prompt", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("type", "text")
                                    put("text", composedPrompt)
                                })
                            })
                        }, timeoutMs = 600_000L)

                        if (cancelled.get() || turn.cancelled.get()) {
                            throw CancellationException("Hermes request cancelled")
                        }

                        promptResp.optJSONObject("error")?.let { err ->
                            throw IllegalStateException("Hermes turn failed: ${err.optString("message")}")
                        }

                        if (turn.fullThinkingText.isNotEmpty()) {
                            callback.onActivityEvent(
                                AgentActivityEvent(
                                    id = "hermes_think",
                                    eventType = ActivityEventType.THINKING,
                                    title = "Hermes Thinking",
                                    content = turn.fullThinkingText.toString(),
                                    status = ActivityEventStatus.COMPLETED
                                )
                            )
                        }

                        // Detect modified files & wire EditorSync + Rollback cleanly
                        val modifications = reconcileWorkspaceEdits(
                            projectRoot = projectRoot,
                            rollbackSessionId = rollbackSessionId,
                            preSnapshots = preTurnSnapshots,
                            reportedPaths = turn.touchedPaths
                        )

                        val fallbackResultText = promptResp.optJSONObject("result")
                            ?.optString("text", "")
                            ?.takeIf { it.isNotBlank() }
                            .orEmpty()
                        val finalText = turn.fullOutputText.toString().ifBlank { fallbackResultText }

                        AcpTurnResult(
                            responseText = finalText,
                            modifiedFiles = modifications,
                            rollbackSessionId = if (modifications.isNotEmpty()) rollbackSessionId else null
                        )
                    } finally {
                        daemon.currentTurn = null
                        daemon.lastUsedAtMs = System.currentTimeMillis()
                        if (daemon.isAlive && !cancelled.get()) {
                            scheduleIdleTimeout(daemon)
                        }
                    }
                }
            } catch (t: Throwable) {
                val rootCause = if (t is ExecutionException) (t.cause ?: t) else t
                if (rootCause is CancellationException || cancelled.get()) {
                    throw CancellationException("Hermes request cancelled")
                }
                val deadDaemon = !daemon.isAlive ||
                    rootCause.message.orEmpty().contains("exited", ignoreCase = true) ||
                    rootCause.message.orEmpty().contains("broken pipe", ignoreCase = true)
                if (deadDaemon) {
                    evictDaemon(daemon, rootCause)
                }
                if (wasReused && !turn.anyStreamReceived && attempt == 0 && !cancelled.get()) {
                    Log.w(TAG, "Warm Hermes ACP daemon died before response; respawning cleanly: ${rootCause.message}")
                    attempt++
                    continue
                }
                throw rootCause
            }
        }
        finalResult
    }

    private fun acquireOrSpawnDaemon(
        hermesMgr: HermesEngineManager,
        projectRoot: File?,
        workspacePath: String,
        chatSessionId: String,
        commandKey: String,
        callback: AIAgentManager.AIAgentCallback
    ): Pair<WarmDaemon, Boolean> {
        synchronized(daemonLock) {
            val existing = warmDaemon
            if (existing != null &&
                existing.isAlive &&
                existing.workspacePath == workspacePath &&
                existing.chatSessionId == chatSessionId &&
                existing.commandKey == commandKey
            ) {
                existing.idleFuture?.cancel(false)
                existing.idleFuture = null
                existing.lastUsedAtMs = System.currentTimeMillis()
                Log.i(TAG, "Reusing warm Hermes ACP daemon (session=${existing.acpSessionId}, chat=$chatSessionId)")
                return existing to true
            }
            if (existing != null) {
                warmDaemon = null
                existing.close()
            }
        }

        callback.onProcessing("Starting Hermes ACP session...")
        val pb = hermesMgr.buildAcpProcessBuilder(projectRoot)
        val proc = pb.start()
        val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
        val stdoutReader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
        val stderrReader = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8))

        val daemon = WarmDaemon(
            workspacePath = workspacePath,
            chatSessionId = chatSessionId,
            commandKey = commandKey,
            process = proc,
            writer = writer,
            stdoutReader = stdoutReader,
            stderrReader = stderrReader
        )

        daemon.stderrThread = Thread({
            try {
                stderrReader.useLines { seq ->
                    for (line in seq) {
                        synchronized(daemon.stderrTail) {
                            daemon.stderrTail.appendLine(line)
                            if (daemon.stderrTail.length > 4000) {
                                daemon.stderrTail.delete(0, daemon.stderrTail.length - 3000)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }, "hermes-acp-stderr").apply {
            isDaemon = true
            start()
        }

        daemon.readerThread = Thread({
            try {
                while (!daemon.closed.get()) {
                    val line = stdoutReader.readLine() ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("{")) continue
                    val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue

                    if (json.has("method") && json.has("id") && !json.isNull("id")) {
                        val reqId = json.get("id")
                        val method = json.optString("method", "")
                        val params = json.optJSONObject("params") ?: JSONObject()
                        val turn = daemon.currentTurn
                        handleAgentRequest(reqId, method, params, turn?.projectRoot ?: projectRoot, daemon) { approved ->
                            if (approved) turn?.turnBuildApproved = true
                        }
                    } else if (json.has("id") && !json.isNull("id")) {
                        val id = json.optInt("id", -1)
                        daemon.pendingResponses.remove(id)?.complete(json)
                    } else if (json.optString("method") == "session/update") {
                        val turn = daemon.currentTurn ?: continue
                        if (turn.cancelled.get()) continue
                        val params = json.optJSONObject("params") ?: continue
                        val update = params.optJSONObject("update") ?: params
                        val kind = update.optString("sessionUpdate", update.optString("type", ""))
                        when (kind) {
                            "agent_thought_chunk" -> {
                                val txt = extractChunkText(update)
                                if (txt.isNotEmpty()) {
                                    turn.anyStreamReceived = true
                                    turn.fullThinkingText.append(txt)
                                    turn.callback.onActivityEvent(
                                        AgentActivityEvent(
                                            id = "hermes_think",
                                            eventType = ActivityEventType.THINKING,
                                            title = "Hermes Thinking",
                                            content = turn.fullThinkingText.toString(),
                                            status = ActivityEventStatus.RUNNING
                                        )
                                    )
                                }
                            }
                            "agent_message_chunk" -> {
                                val txt = extractChunkText(update)
                                if (txt.isNotEmpty()) {
                                    turn.anyStreamReceived = true
                                    turn.fullOutputText.append(txt)
                                    turn.callback.onStreamTextDelta(txt, turn.fullOutputText.toString())
                                }
                            }
                            "tool_call", "tool_call_update" -> {
                                turn.anyStreamReceived = true
                                val tcId = update.optString("toolCallId", "tc_${System.currentTimeMillis()}")
                                val title = update.optString("title", update.optString("name", "Tool"))
                                val statusStr = update.optString("status", "in_progress").lowercase(Locale.ROOT)
                                val toolKind = update.optString("kind", "").lowercase(Locale.ROOT)

                                val turnProj = turn.projectRoot
                                update.optJSONArray("locations")?.let { locs ->
                                    for (i in 0 until locs.length()) {
                                        val p = locs.optJSONObject(i)?.optString("path", "").orEmpty().trim()
                                        if (p.isNotBlank()) {
                                            turn.touchedPaths.add(p)
                                            if (turnProj != null && (toolKind.contains("edit") || toolKind.contains("write"))) {
                                                val targetFile = if (File(p).isAbsolute) File(p) else File(turnProj, p)
                                                val rel = runCatching { targetFile.relativeTo(turnProj).path.replace('\\', '/') }
                                                    .getOrDefault(targetFile.name)
                                                runCatching {
                                                    AutonomousRollbackManager.recordFilePreState(
                                                        turn.rollbackSessionId,
                                                        turnProj,
                                                        targetFile,
                                                        rel
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                val evType = when {
                                    toolKind.contains("edit") || toolKind.contains("write") -> ActivityEventType.FILE_WRITE
                                    toolKind.contains("read") -> ActivityEventType.FILE_READ
                                    toolKind.contains("exec") || toolKind.contains("bash") || toolKind.contains("term") -> ActivityEventType.TERMINAL_COMMAND
                                    else -> ActivityEventType.TOOL_CALL
                                }
                                val evStatus = when (statusStr) {
                                    "completed", "done", "success" -> ActivityEventStatus.COMPLETED
                                    "failed", "error" -> ActivityEventStatus.FAILED
                                    else -> ActivityEventStatus.RUNNING
                                }
                                turn.callback.onToolStatus(title)
                                turn.callback.onActivityEvent(
                                    AgentActivityEvent(
                                        id = "hermes_$tcId",
                                        eventType = evType,
                                        title = title,
                                        subtitle = statusStr,
                                        status = evStatus
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                daemon.pendingResponses.values.forEach { it.completeExceptionally(t) }
            } finally {
                val errDetail = synchronized(daemon.stderrTail) { daemon.stderrTail.toString().trim().takeLast(300) }
                val msg = if (errDetail.isNotBlank()) "Hermes ACP process exited: $errDetail" else "Hermes ACP process exited"
                daemon.pendingResponses.values.forEach { it.completeExceptionally(IllegalStateException(msg)) }
                synchronized(daemonLock) {
                    if (warmDaemon === daemon) {
                        warmDaemon = null
                    }
                }
            }
        }, "hermes-acp-stdout").apply {
            isDaemon = true
            start()
        }

        try {
            val initResp = sendRpc(daemon, "initialize", JSONObject().apply {
                put("protocolVersion", 1)
                put("clientInfo", JSONObject().apply {
                    put("name", "CURSED-ACS")
                    put("version", "2.0")
                })
                put("clientCapabilities", JSONObject().apply {
                    put("fs", JSONObject().apply {
                        put("readTextFile", false)
                        put("writeTextFile", false)
                    })
                    put("terminal", false)
                })
            }, timeoutMs = 25_000L)
            initResp.optJSONObject("error")?.let { err ->
                throw IllegalStateException("Hermes ACP initialize failed: ${err.optString("message")}")
            }

            val sessResp = sendRpc(daemon, "session/new", JSONObject().apply {
                put("cwd", workspacePath)
                put("mcpServers", JSONArray())
            }, timeoutMs = 25_000L)
            sessResp.optJSONObject("error")?.let { err ->
                throw IllegalStateException("Hermes session/new failed: ${err.optString("message")}")
            }
            daemon.acpSessionId = sessResp.optJSONObject("result")?.optString("sessionId", "").orEmpty()
                .ifBlank { "default" }
            daemon.lastUsedAtMs = System.currentTimeMillis()

            synchronized(daemonLock) {
                warmDaemon?.let { prev ->
                    if (prev !== daemon) prev.close()
                }
                warmDaemon = daemon
            }
            return daemon to false
        } catch (t: Throwable) {
            daemon.close(t)
            throw t
        }
    }

    private fun scheduleIdleTimeout(daemon: WarmDaemon) {
        daemon.idleFuture?.cancel(false)
        daemon.idleFuture = idleScheduler.schedule({
            synchronized(daemonLock) {
                if (warmDaemon === daemon &&
                    daemon.currentTurn == null &&
                    System.currentTimeMillis() - daemon.lastUsedAtMs >= IDLE_TIMEOUT_MS
                ) {
                    warmDaemon = null
                    daemon.close()
                    Log.i(TAG, "Shut down idle Hermes ACP daemon after 10 min inactivity")
                }
            }
        }, IDLE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
    }

    private fun evictDaemon(daemon: WarmDaemon, reason: Throwable? = null) {
        synchronized(daemonLock) {
            if (warmDaemon === daemon) {
                warmDaemon = null
            }
        }
        daemon.close(reason)
    }

    private fun handleAgentRequest(
        reqId: Any,
        method: String,
        params: JSONObject,
        projectRoot: File?,
        daemon: WarmDaemon,
        onBuildApproved: (Boolean) -> Unit
    ) {
        if (method != "session/request_permission") {
            sendRpcResult(daemon, reqId, JSONObject())
            return
        }

        val toolCall = params.optJSONObject("toolCall") ?: JSONObject()
        val title = toolCall.optString("title", "Tool execution")
        val kind = toolCall.optString("kind", "").lowercase(Locale.ROOT)
        val rawInput = toolCall.opt("rawInput")?.toString().orEmpty()
        val combined = "$title $rawInput".lowercase(Locale.ROOT)

        val isBuildCmd = combined.contains("gradle") ||
            combined.contains("ndk-build") ||
            combined.contains("cmake") ||
            combined.contains("assembledebug") ||
            combined.contains("assemblerelease")

        val allowed = runBlocking {
            if (isBuildCmd) {
                val decision = ActionPolicyGate.requestPreBuildConfirmation(
                    projectName = projectRoot?.name ?: "Workspace",
                    buildModeLabel = "Hermes ACP",
                    modifiedFilesCount = 0
                )
                val ok = decision == BuildApprovalDecision.BUILD_AND_FIX_ERRORS
                onBuildApproved(ok)
                ok
            } else {
                val mode = AgentExecutionMode.getSavedMode(appContext)
                if (mode == AgentExecutionMode.PLAN_MODE) {
                    false
                } else {
                    val actType = when {
                        kind.contains("delete") -> ActionType.DELETE_FILE
                        kind.contains("edit") || kind.contains("write") -> ActionType.MODIFY_FILE
                        else -> ActionType.EXECUTE_COMMAND
                    }
                    val res = ActionPolicyGate.checkAndRequestApproval(
                        actionType = actType,
                        targetDetail = rawInput.take(300).ifBlank { title },
                        projectRoot = projectRoot,
                        isExplicitlyDestructive = actType == ActionType.DELETE_FILE
                    )
                    res == UserApprovalResult.ALLOW_ONCE ||
                        res == UserApprovalResult.ALLOW_ALWAYS
                }
            }
        }

        val options = params.optJSONArray("options")
        val chosenOptionId = if (allowed) {
            findOptionId(options, preferAllow = true) ?: "allow_once"
        } else {
            findOptionId(options, preferAllow = false) ?: "reject_once"
        }
        val resultObj = JSONObject().apply {
            put("outcome", JSONObject().apply {
                put("outcome", "selected")
                put("optionId", chosenOptionId)
            })
        }
        sendRpcResult(daemon, reqId, resultObj)
    }

    private fun findOptionId(options: JSONArray?, preferAllow: Boolean): String? {
        if (options == null) return null
        for (i in 0 until options.length()) {
            val opt = options.optJSONObject(i) ?: continue
            val kind = opt.optString("kind", "").lowercase(Locale.ROOT)
            val id = opt.optString("optionId", opt.optString("id", ""))
            if (id.isBlank()) continue
            if (preferAllow && kind.startsWith("allow")) return id
            if (!preferAllow && (kind.startsWith("reject") || kind.startsWith("deny"))) return id
        }
        return null
    }

    private fun sendRpc(
        daemon: WarmDaemon,
        method: String,
        params: JSONObject,
        timeoutMs: Long
    ): JSONObject {
        val id = daemon.nextId.getAndIncrement()
        val future = CompletableFuture<JSONObject>()
        daemon.pendingResponses[id] = future
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }
        synchronized(daemon.writeLock) {
            daemon.writer.write(payload.toString())
            daemon.writer.newLine()
            daemon.writer.flush()
        }
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } finally {
            daemon.pendingResponses.remove(id)
        }
    }

    private fun sendRpcResult(daemon: WarmDaemon, reqId: Any, result: JSONObject) {
        val payload = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", reqId)
            put("result", result)
        }
        synchronized(daemon.writeLock) {
            daemon.writer.write(payload.toString())
            daemon.writer.newLine()
            daemon.writer.flush()
        }
    }

    private fun extractChunkText(update: JSONObject): String {
        val content = update.opt("content")
        return when (content) {
            is JSONObject -> content.optString("text", "")
            is String -> content
            else -> update.optString("text", "")
        }
    }

    private fun captureLightweightWorkspaceSnapshot(projectRoot: File?): Map<String, Pair<Long, String>> {
        if (projectRoot == null || !projectRoot.isDirectory) return emptyMap()
        val map = HashMap<String, Pair<Long, String>>()
        val ignored = setOf(".git", "build", ".gradle", "node_modules", ".acs")
        var count = 0
        fun walk(dir: File, depth: Int) {
            if (depth > 5 || count >= 350) return
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (count >= 350) return
                if (f.name in ignored) continue
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else if (f.isFile && f.length() <= 128_000L) {
                    val content = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                    map[f.absolutePath] = f.lastModified() to content
                    count++
                }
            }
        }
        walk(projectRoot, 0)
        return map
    }

    private fun reconcileWorkspaceEdits(
        projectRoot: File?,
        rollbackSessionId: String,
        preSnapshots: Map<String, Pair<Long, String>>,
        reportedPaths: Set<String>
    ): List<AIAgentManager.ModificationResult> {
        if (projectRoot == null || !projectRoot.isDirectory) return emptyList()
        val mods = mutableListOf<AIAgentManager.ModificationResult>()
        val checked = HashSet<String>()

        fun checkFile(file: File) {
            if (!file.exists() || !file.isFile) return
            val abs = file.absolutePath
            if (!checked.add(abs)) return
            val prev = preSnapshots[abs]
            val rel = runCatching { file.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(file.name)
            if (prev == null) {
                val nowContent = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                runCatching { AutonomousRollbackManager.recordFilePostWrite(rollbackSessionId, projectRoot, file, rel, nowContent) }
                EditorSyncManager.notifyFileModified(file)
                mods.add(
                    AIAgentManager.ModificationResult(
                        filePath = abs,
                        content = nowContent,
                        success = true,
                        message = "Created by Hermes",
                        isNewFile = true
                    )
                )
            } else if (file.lastModified() != prev.first) {
                val nowContent = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                if (nowContent != null && nowContent != prev.second) {
                    runCatching {
                        AutonomousRollbackManager.recordFilePostWrite(rollbackSessionId, projectRoot, file, rel, nowContent)
                    }
                    EditorSyncManager.notifyFileModified(file)
                    mods.add(
                        AIAgentManager.ModificationResult(
                            filePath = abs,
                            content = nowContent,
                            success = true,
                            message = "Modified by Hermes",
                            isNewFile = false
                        )
                    )
                }
            }
        }

        reportedPaths.forEach { raw ->
            val f = if (File(raw).isAbsolute) File(raw) else File(projectRoot, raw)
            checkFile(f)
        }
        preSnapshots.keys.forEach { abs -> checkFile(File(abs)) }
        return mods
    }

    companion object {
        private const val TAG = "AcpAgentClient"
        private const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L

        private val daemonLock = Any()

        @Volatile
        private var warmDaemon: WarmDaemon? = null

        private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "hermes-acp-idle").apply { isDaemon = true }
        }

        fun shutdownDaemon() {
            val d = synchronized(daemonLock) {
                warmDaemon.also { warmDaemon = null }
            }
            d?.close()
        }
    }
}
