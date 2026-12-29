package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.graphics.Color
import android.util.Log
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.artificial.diff.DiffEngine
import com.tom.rv2ide.artificial.plugins.PluginHookEvent
import com.tom.rv2ide.artificial.plugins.PluginManager
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.ActionType
import com.tom.rv2ide.artificial.policy.AgentExecutionMode
import com.tom.rv2ide.artificial.policy.ApprovalManager
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.policy.UserApprovalResult
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.rules.RulesManager
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.editor.sync.EditorSyncManager
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.problems.ProjectProblemRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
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
        val rollbackSessionId: String?,
        val hookWarnings: List<String> = emptyList(),
        val deniedEditsCount: Int = 0
    )

    private data class TrackedFileWrite(
        val eventId: String,
        val title: String,
        val filePath: String,
        val status: ActivityEventStatus
    )

    private data class ToolCallMeta(
        val title: String,
        val toolKind: String,
        val filePath: String?,
        val command: String?,
        val query: String?
    )

    private class ActiveTurnState(
        val projectRoot: File?,
        val rollbackSessionId: String,
        val callback: AIAgentManager.AIAgentCallback,
        val preSnapshots: MutableMap<String, Pair<Long, String>>
    ) {
        val fullOutputText = StringBuilder()
        val fullThinkingText = StringBuilder()
        val touchedPaths = ConcurrentHashMap.newKeySet<String>()
        val emittedFileWrites = ConcurrentHashMap<String, TrackedFileWrite>()
        val toolMetaById = ConcurrentHashMap<String, ToolCallMeta>()
        val deniedPaths = ConcurrentHashMap.newKeySet<String>()
        val deniedReasons = ConcurrentHashMap.newKeySet<String>()
        val cancelled = AtomicBoolean(false)
        @Volatile var anyStreamReceived = false
        @Volatile var turnBuildApproved = false
        @Volatile var allowSkillTools = false
        @Volatile var lastStreamActivityMs: Long = System.currentTimeMillis()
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

    fun getLastStreamActivityMs(): Long = boundTurn?.lastStreamActivityMs ?: 0L

    /**
     * Checks daemon health after the app returns from background. If [boundTurn] is still active
     * and the daemon process died or stopped responding, aborts the stalled turn cleanly.
     */
    fun probeOrRecoverAfterResume(): Boolean {
        val daemon = boundDaemon
        val turn = boundTurn
        if (daemon == null || turn == null || turn.cancelled.get() || cancelled.get()) return true
        if (!daemon.isAlive) {
            turn.cancelled.set(true)
            daemon.close(IllegalStateException("Hermes ACP daemon exited while app was in background"))
            return false
        }
        val alivePing = runCatching {
            val pong = sendRpc(daemon, "ping", JSONObject(), timeoutMs = 4_000L)
            !pong.has("error") || pong.optJSONObject("error")?.optInt("code", 0) == -32601
        }.getOrDefault(false)
        if (!alivePing) {
            turn.cancelled.set(true)
            daemon.close(IllegalStateException("Hermes ACP stream unresponsive after app resume"))
            return false
        }
        return true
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
        callback: AIAgentManager.AIAgentCallback,
        imageBase64: String? = null,
        imageMimeType: String? = null
    ): AcpTurnResult = withContext(Dispatchers.IO) {
        val hermesMgr = HermesEngineManager.getInstance(appContext)
        if (!hermesMgr.isReady()) {
            throw IllegalStateException("Hermes Agent is not installed. Open Packages Configurations → Agent Engines to download.")
        }

        val resolvedProjectRoot = projectRoot?.takeIf { it.isDirectory }
            ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { ProjectProblemRegistry.getInstance().getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.utils.ProjectHelper.getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()

        // Ensure proxy is running & activeTurnRoute has a valid fallback if caller didn't pre-set it
        val proxy = LocalAgentLlmProxy.getInstance(appContext)
        proxy.activeProjectRoot = resolvedProjectRoot
        proxy.ensureStarted()

        // Expand /skill-name trigger if used in composer
        val skillRes = SkillManager.getInstance(appContext).resolveSlashSkillInvocation(userPrompt, resolvedProjectRoot)
        val effectiveUserPrompt = skillRes?.cleanedUserPrompt ?: userPrompt
        val allowSkillToolsForTurn = (skillRes != null) || isExplicitSkillQuestion(userPrompt)

        val activePaths = Regex("""[A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8}""")
            .findAll("$effectiveUserPrompt\n${attachmentContext.orEmpty()}")
            .map { it.value }
            .distinct()
            .toList()

        if (!hermesMgr.isMcpSdkInstalled()) {
            callback.onProcessing("Enabling Hermes MCP SDK (one-time)...")
            runCatching { hermesMgr.ensureMcpSdkInstalled() }
        }
        hermesMgr.syncContextToHermesHome(resolvedProjectRoot, activePaths)

        val workspacePath = resolvedProjectRoot?.absolutePath ?: hermesMgr.getHomeDir().absolutePath
        val mcpSig = hermesMgr.getMcpConfigSignature(resolvedProjectRoot)
        val commandKey = if (hermesMgr.isCustomCommandEnabled()) {
            "custom:v41:${hermesMgr.getCustomAcpCommand()}:$mcpSig"
        } else {
            "proot:v41:$mcpSig"
        }

        // Snapshot existing workspace files so EditorSync + Rollback work cleanly for Hermes edits
        val rollbackSessionId = "hermes_${chatSessionId}_${System.currentTimeMillis()}"
        if (resolvedProjectRoot != null && resolvedProjectRoot.isDirectory) {
            runCatching { AutonomousRollbackManager.startSession(rollbackSessionId, resolvedProjectRoot) }
        }
        val preTurnSnapshots = captureLightweightWorkspaceSnapshot(resolvedProjectRoot).toMutableMap()
        val ideContextBlock = buildHermesIdeContextBlock(resolvedProjectRoot, effectiveUserPrompt, attachmentContext)

        val composedPrompt = buildString {
            if (!skillRes?.systemDirective.isNullOrBlank()) {
                appendLine(skillRes!!.systemDirective)
                appendLine()
            } else if (!allowSkillToolsForTurn) {
                appendLine("[EXPLICIT-ONLY SKILLS]: No `/<skill>` command was invoked. NEVER call `skill_view`, `skills_list`, `skill_manage`, or read any skill file on this turn.")
                appendLine()
            }
            if (ideContextBlock.isNotBlank()) {
                appendLine(ideContextBlock)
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
                projectRoot = resolvedProjectRoot,
                workspacePath = workspacePath,
                chatSessionId = chatSessionId,
                commandKey = commandKey,
                callback = callback
            )
            boundDaemon = daemon
            val turn = ActiveTurnState(
                projectRoot = resolvedProjectRoot,
                rollbackSessionId = rollbackSessionId,
                callback = callback,
                preSnapshots = preTurnSnapshots
            ).apply {
                allowSkillTools = allowSkillToolsForTurn
            }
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
                                val acpImages = com.tom.rv2ide.artificial.vision.VisionBridgeManager
                                    .decodeMultiImagePayload(imageBase64, imageMimeType)
                                for (imgPart in acpImages) {
                                    put(JSONObject().apply {
                                        put("type", "image")
                                        put("data", imgPart.base64)
                                        put("mimeType", imgPart.mimeType)
                                    })
                                }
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

                        // Detect modified files & wire EditorSync + Rollback + Plugin ON_POST_EDIT hooks cleanly
                        val modifications = reconcileWorkspaceEdits(
                            projectRoot = projectRoot,
                            rollbackSessionId = rollbackSessionId,
                            preSnapshots = turn.preSnapshots,
                            reportedPaths = turn.touchedPaths
                        )
                        val modifiedPathsSet = modifications.map { runCatching { File(it.filePath).canonicalPath }.getOrDefault(it.filePath) }.toSet()

                        // Reconcile any emitted FILE_WRITE events: never leave denied/unchanged edits as COMPLETED
                        for ((evId, tracked) in turn.emittedFileWrites) {
                            val canon = runCatching { File(tracked.filePath).canonicalPath }.getOrDefault(tracked.filePath)
                            val actuallyChanged = canon in modifiedPathsSet
                            if (!actuallyChanged && tracked.status != ActivityEventStatus.FAILED) {
                                val wasDenied = canon in turn.deniedPaths || turn.deniedPaths.isNotEmpty()
                                val fName = File(tracked.filePath).name.ifBlank { "file" }
                                callback.onActivityEvent(
                                    AgentActivityEvent(
                                        id = evId,
                                        eventType = ActivityEventType.FILE_WRITE,
                                        title = if (wasDenied) "Edit denied: $fName" else "Edit not applied: $fName",
                                        subtitle = turn.deniedReasons.firstOrNull() ?: "File unchanged on disk",
                                        filePath = tracked.filePath,
                                        status = ActivityEventStatus.FAILED
                                    )
                                )
                            }
                        }

                        // Run enabled Plugin ON_POST_EDIT hooks on genuinely modified files
                        val hookWarnings = mutableListOf<String>()
                        if (modifications.isNotEmpty() && resolvedProjectRoot != null) {
                            val pluginMgr = runCatching { PluginManager.getInstance(appContext) }.getOrNull()
                            if (pluginMgr != null) {
                                for (mod in modifications) {
                                    val warnings = runCatching {
                                        pluginMgr.runHooksForEvent(PluginHookEvent.ON_POST_EDIT, resolvedProjectRoot, File(mod.filePath))
                                    }.getOrDefault(emptyList())
                                    hookWarnings.addAll(warnings)
                                }
                            }
                            if (hookWarnings.isNotEmpty()) {
                                callback.onActivityEvent(
                                    AgentActivityEvent(
                                        id = "hermes_post_edit_hooks_${System.currentTimeMillis()}",
                                        eventType = ActivityEventType.TOOL_CALL,
                                        title = "Plugin ON_POST_EDIT (${hookWarnings.size} notice${if (hookWarnings.size == 1) "" else "s"})",
                                        subtitle = hookWarnings.first().take(120),
                                        output = hookWarnings.joinToString("\n"),
                                        status = ActivityEventStatus.COMPLETED
                                    )
                                )
                            }
                        }

                        val fallbackResultText = promptResp.optJSONObject("result")
                            ?.optString("text", "")
                            ?.takeIf { it.isNotBlank() }
                            .orEmpty()
                        val rawFinalText = turn.fullOutputText.toString().ifBlank { fallbackResultText }.ifBlank {
                            buildFallbackSummaryFromTurn(modifications, turn.deniedPaths, turn.toolMetaById.size)
                        }
                        val finalText = if (hookWarnings.isNotEmpty() && rawFinalText.isNotBlank()) {
                            "$rawFinalText\n\n> **Plugin Hook Notice:** ${hookWarnings.distinct().joinToString(" | ")}"
                        } else {
                            rawFinalText
                        }

                        AcpTurnResult(
                            responseText = finalText,
                            modifiedFiles = modifications,
                            rollbackSessionId = if (modifications.isNotEmpty()) rollbackSessionId else null,
                            hookWarnings = hookWarnings.distinct(),
                            deniedEditsCount = turn.deniedPaths.size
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
            var lastThinkEmitMs = 0L
            var lastEmittedThinkLen = 0
            var lastTextEmitMs = 0L
            var lastEmittedTextLen = 0
            var pendingTextDelta = StringBuilder()
            var lastTurnRef: ActiveTurnState? = null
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
                        val curT = daemon.currentTurn
                        if (curT != null && curT === lastTurnRef) {
                            if (curT.fullThinkingText.length > lastEmittedThinkLen) {
                                lastEmittedThinkLen = curT.fullThinkingText.length
                                curT.callback.onActivityEvent(
                                    AgentActivityEvent(
                                        id = "hermes_think",
                                        eventType = ActivityEventType.THINKING,
                                        title = "Hermes Thinking",
                                        content = curT.fullThinkingText.toString(),
                                        status = ActivityEventStatus.RUNNING
                                    )
                                )
                            }
                            if (pendingTextDelta.isNotEmpty()) {
                                val deltaOut = pendingTextDelta.toString()
                                pendingTextDelta.setLength(0)
                                lastEmittedTextLen = curT.fullOutputText.length
                                curT.callback.onStreamTextDelta(deltaOut, curT.fullOutputText.toString())
                            }
                        }
                        daemon.pendingResponses.remove(id)?.complete(json)
                    } else if (json.optString("method") == "session/update") {
                        val turn = daemon.currentTurn ?: continue
                        if (turn.cancelled.get()) continue
                        if (lastTurnRef !== turn) {
                            lastTurnRef = turn
                            lastThinkEmitMs = 0L
                            lastEmittedThinkLen = 0
                            lastTextEmitMs = 0L
                            lastEmittedTextLen = 0
                            pendingTextDelta.setLength(0)
                        }
                        val params = json.optJSONObject("params") ?: continue
                        val update = params.optJSONObject("update") ?: params
                        val kind = update.optString("sessionUpdate", update.optString("type", ""))
                        when (kind) {
                            "agent_thought_chunk" -> {
                                val txt = extractChunkText(update)
                                if (txt.isNotEmpty()) {
                                    turn.anyStreamReceived = true
                                    turn.lastStreamActivityMs = System.currentTimeMillis()
                                    turn.fullThinkingText.append(txt)
                                    val nowTs = System.currentTimeMillis()
                                    if (turn.fullThinkingText.length <= 512 || (nowTs - lastThinkEmitMs) >= 120L) {
                                        lastThinkEmitMs = nowTs
                                        lastEmittedThinkLen = turn.fullThinkingText.length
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
                            }
                            "agent_message_chunk" -> {
                                val txt = extractChunkText(update)
                                if (txt.isNotEmpty()) {
                                    turn.anyStreamReceived = true
                                    turn.lastStreamActivityMs = System.currentTimeMillis()
                                    turn.fullOutputText.append(txt)
                                    pendingTextDelta.append(txt)
                                    val nowTs = System.currentTimeMillis()
                                    if (turn.fullOutputText.length <= 512 || (nowTs - lastTextEmitMs) >= 90L) {
                                        val deltaOut = pendingTextDelta.toString()
                                        pendingTextDelta.setLength(0)
                                        lastTextEmitMs = nowTs
                                        lastEmittedTextLen = turn.fullOutputText.length
                                        turn.callback.onStreamTextDelta(deltaOut, turn.fullOutputText.toString())
                                    }
                                }
                            }
                            "tool_call", "tool_call_update" -> {
                                if (turn.fullThinkingText.length > lastEmittedThinkLen) {
                                    lastEmittedThinkLen = turn.fullThinkingText.length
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
                                if (pendingTextDelta.isNotEmpty()) {
                                    val deltaOut = pendingTextDelta.toString()
                                    pendingTextDelta.setLength(0)
                                    lastEmittedTextLen = turn.fullOutputText.length
                                    turn.callback.onStreamTextDelta(deltaOut, turn.fullOutputText.toString())
                                }
                                turn.anyStreamReceived = true
                                turn.lastStreamActivityMs = System.currentTimeMillis()
                                val tcId = update.optString("toolCallId", "tc_${System.currentTimeMillis()}")
                                val prevMeta = turn.toolMetaById[tcId]
                                val rawTitle = update.optString("title", "").ifBlank { update.optString("name", "") }.trim()
                                val rawTitleLower = rawTitle.lowercase(Locale.ROOT)
                                val isStatusTitle = rawTitleLower in STATUS_ONLY_WORDS
                                val statusStr = update.optString("status", "in_progress").lowercase(Locale.ROOT)
                                val incomingKind = update.optString("kind", "").trim().lowercase(Locale.ROOT)
                                val toolKind = incomingKind.ifBlank { prevMeta?.toolKind.orEmpty() }
                                val title = when {
                                    rawTitle.isNotBlank() && !isStatusTitle -> rawTitle
                                    prevMeta != null && prevMeta.title.isNotBlank() -> prevMeta.title
                                    else -> "Tool"
                                }
                                val outputText = extractToolOutputText(update)

                                val turnProj = turn.projectRoot
                                val resolvedPaths = extractTargetPathsFromToolCall(update, turnProj)
                                for (targetFile in resolvedPaths) {
                                    val abs = targetFile.absolutePath
                                    turn.touchedPaths.add(abs)
                                    if (turnProj != null && (toolKind.contains("edit") || toolKind.contains("write"))) {
                                        recordPreEditSnapshotIfNeeded(turn, turnProj, targetFile)
                                    }
                                }
                                val primaryFile = resolvedPaths.firstOrNull()
                                    ?: prevMeta?.filePath?.let { File(it) }
                                val primaryPath = primaryFile?.absolutePath ?: prevMeta?.filePath

                                val incomingCmd = extractCommandTextFromToolCall(update, if (isStatusTitle) "" else rawTitle)
                                    .takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS }
                                val preservedCommand = incomingCmd ?: prevMeta?.command
                                val incomingQuery = extractSearchQueryFromToolCall(update, if (isStatusTitle) "" else rawTitle)
                                    ?.takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS }
                                val preservedQuery = incomingQuery ?: prevMeta?.query

                                turn.toolMetaById[tcId] = ToolCallMeta(
                                    title = title,
                                    toolKind = toolKind,
                                    filePath = primaryPath,
                                    command = preservedCommand,
                                    query = preservedQuery
                                )

                                val outputLower = outputText.lowercase(Locale.ROOT)
                                val looksDeniedOrFailed = statusStr in setOf("failed", "error", "cancelled", "canceled", "rejected", "denied") ||
                                    outputLower.contains("edit approval denied") ||
                                    outputLower.contains("denied by acp client") ||
                                    outputLower.contains("file was not modified") ||
                                    outputLower.contains("permission denied") ||
                                    outputLower.contains("plan mode is read-only") ||
                                    outputLower.contains("\"error\":")

                                val evType = when {
                                    toolKind.contains("edit") || toolKind.contains("write") -> ActivityEventType.FILE_WRITE
                                    toolKind.contains("read") -> ActivityEventType.FILE_READ
                                    toolKind.contains("search") -> ActivityEventType.SEARCH
                                    toolKind.contains("exec") || toolKind.contains("bash") || toolKind.contains("term") -> ActivityEventType.TERMINAL_COMMAND
                                    else -> ActivityEventType.TOOL_CALL
                                }
                                val evStatus = when {
                                    looksDeniedOrFailed -> ActivityEventStatus.FAILED
                                    statusStr == "completed" || statusStr == "done" || statusStr == "success" -> ActivityEventStatus.COMPLETED
                                    else -> ActivityEventStatus.RUNNING
                                }

                                val rawInputPayload = update.opt("rawInput")?.toString().orEmpty()
                                val cleanTitle = describeCodeModeToolCall(title, rawInputPayload.ifBlank { preservedCommand ?: preservedQuery })
                                    .takeIf { it.isNotBlank() && it != title }
                                    ?: title
                                val liveLabel = formatLiveToolStatus(cleanTitle, toolKind, primaryFile?.name, evStatus, preservedCommand, preservedQuery)
                                turn.callback.onToolStatus(liveLabel)

                                var linesAdded = 0
                                var linesRemoved = 0
                                var unifiedDiff: String? = null
                                if (evType == ActivityEventType.FILE_WRITE && evStatus == ActivityEventStatus.COMPLETED && primaryFile != null && primaryFile.isFile) {
                                    val prev = turn.preSnapshots[primaryPath]
                                    val nowContent = runCatching { primaryFile.readText(Charsets.UTF_8) }.getOrNull()
                                    if (nowContent != null && (prev == null || nowContent != prev.second)) {
                                        val rel = if (turnProj != null) {
                                            runCatching { primaryFile.relativeTo(turnProj).path.replace('\\', '/') }.getOrDefault(primaryFile.name)
                                        } else primaryFile.name
                                        val diff = runCatching { DiffEngine.computeDiff(rel, prev?.second, nowContent) }.getOrNull()
                                        if (diff != null) {
                                            linesAdded = diff.linesAdded
                                            linesRemoved = diff.linesRemoved
                                            unifiedDiff = diff.toUnifiedDiff().takeIf { it.isNotBlank() }
                                        }
                                        EditorSyncManager.notifyFileModified(primaryFile)
                                        turn.callback.onFileModified(primaryFile.absolutePath, primaryFile.name, true)
                                    }
                                }

                                val eventId = "hermes_$tcId"
                                if (evType == ActivityEventType.FILE_WRITE && primaryPath != null) {
                                    turn.emittedFileWrites[eventId] = TrackedFileWrite(
                                        eventId = eventId,
                                        title = liveLabel,
                                        filePath = primaryPath,
                                        status = evStatus
                                    )
                                }

                                val meta = mutableMapOf<String, String>()
                                if (!unifiedDiff.isNullOrBlank()) {
                                    meta["unifiedDiff"] = unifiedDiff
                                }
                                val displaySubtitle = when {
                                    evStatus == ActivityEventStatus.FAILED -> turn.deniedReasons.firstOrNull() ?: statusStr
                                    evType == ActivityEventType.TERMINAL_COMMAND && !preservedCommand.isNullOrBlank() -> preservedCommand.take(80)
                                    evType == ActivityEventType.SEARCH && !preservedQuery.isNullOrBlank() -> preservedQuery.take(80)
                                    else -> primaryFile?.name ?: statusStr
                                }
                                turn.callback.onActivityEvent(
                                    AgentActivityEvent(
                                        id = eventId,
                                        eventType = evType,
                                        title = if (evStatus == ActivityEventStatus.FAILED && evType == ActivityEventType.FILE_WRITE) {
                                            "Edit denied: ${primaryFile?.name ?: title}"
                                        } else {
                                            liveLabel
                                        },
                                        subtitle = displaySubtitle,
                                        input = if (evType == ActivityEventType.SEARCH) preservedQuery else null,
                                        command = if (evType == ActivityEventType.TERMINAL_COMMAND) preservedCommand else null,
                                        filePath = primaryPath,
                                        output = outputText.takeIf { it.isNotBlank() },
                                        linesAdded = linesAdded,
                                        linesRemoved = linesRemoved,
                                        status = evStatus,
                                        metadata = meta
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

            val proxy = LocalAgentLlmProxy.getInstance(appContext)
            proxy.ensureStarted()
            val sessionMcpServers = JSONArray().apply {
                if (hermesMgr.isMcpSdkInstalled()) {
                    put(JSONObject().apply {
                        put("type", "http")
                        put("name", "cursed_acs_mcp")
                        put("url", proxy.getUnifiedLocalMcpUrl())
                        put("headers", JSONArray().apply {
                            put(JSONObject().apply {
                                put("name", "Authorization")
                                put("value", "Bearer ${proxy.localToken}")
                            })
                        })
                    })
                }
            }
            val sessResp = sendRpc(daemon, "session/new", JSONObject().apply {
                put("cwd", workspacePath)
                put("mcpServers", sessionMcpServers)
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

        val turn = daemon.currentTurn
        val toolCall = params.optJSONObject("toolCall") ?: JSONObject()
        val title = toolCall.optString("title", "Tool execution")
        val kind = toolCall.optString("kind", "").lowercase(Locale.ROOT)
        val rawInputObj = toolCall.optJSONObject("rawInput")
        val rawInputStr = toolCall.opt("rawInput")?.toString().orEmpty()
        val toolName = rawInputObj?.optString("tool", "").orEmpty()
            .ifBlank { rawInputObj?.optString("name", "").orEmpty() }
            .ifBlank { title.substringBefore(":").substringBefore("(").trim() }
            .lowercase(Locale.ROOT)

        val targetFiles = extractTargetPathsFromToolCall(toolCall, projectRoot)
        val primaryTargetFile = targetFiles.firstOrNull()
        val cmdText = extractCommandTextFromToolCall(toolCall, title)
        val proposedDiff = extractProposedDiffFromToolCall(toolCall)
        val combinedCmd = "$title $cmdText $rawInputStr".lowercase(Locale.ROOT)

        val isEditOrWrite = kind.contains("edit") || kind.contains("write") || kind.contains("delete") ||
            toolName in setOf("patch", "write_file", "edit_file", "create_file", "delete_file", "remove_file", "skill_manage")
        val isDelete = kind.contains("delete") || toolName in setOf("delete_file", "remove_file")
        val isAndroidHostBuildTool = toolName == "android_host_build" || toolName.endsWith("_android_host_build")

        val isBuildCmd = !isEditOrWrite && !isAndroidHostBuildTool && isBuildCommand(combinedCmd)
        val isDestructiveCmd = !isEditOrWrite && !isAndroidHostBuildTool && isDestructiveCommand(cmdText, projectRoot)
        val isReadOnly = !isEditOrWrite && !isAndroidHostBuildTool && !isBuildCmd && !isDestructiveCmd &&
            isReadOnlyToolOrCommand(kind, toolName, cmdText)

        val mode = AgentExecutionMode.getSavedMode(appContext)
        val isAutoOrTurbo = ActionPolicyGate.isTurboModeActive(appContext)

        // Explicit-only skills enforcement: block unrequested skill_view / skills_list / skill_manage even in Turbo mode
        if (toolName in setOf("skill_view", "skills_list", "skill_manage", "skill", "load_skill") &&
            turn?.allowSkillTools != true
        ) {
            turn?.deniedReasons?.add("Explicit-only skills: $toolName requires user /<skill> invocation.")
            val denyOpt = findOptionId(params.optJSONArray("options"), preferAllow = false, preferAlways = false)
                ?: "reject_once"
            sendRpcResult(daemon, reqId, JSONObject().apply {
                put("outcome", JSONObject().apply {
                    put("outcome", "selected")
                    put("optionId", denyOpt)
                })
            })
            return
        }

        // #1 short-circuit: Turbo mode never triggers confirmation/permission prompts anywhere
        // (including outside-project paths, builds, deletes, or shell commands).
        if (isAutoOrTurbo) {
            if (isEditOrWrite && turn != null && projectRoot != null) {
                for (tf in targetFiles) {
                    turn.touchedPaths.add(tf.absolutePath)
                    recordPreEditSnapshotIfNeeded(turn, projectRoot, tf)
                }
            }
            if (isBuildCmd || isAndroidHostBuildTool) {
                onBuildApproved(true)
            }
            val chosenOptionId =
                findOptionId(params.optJSONArray("options"), preferAllow = true, preferAlways = true)
                    ?: "allow_once"
            val resultObj = JSONObject().apply {
                put("outcome", JSONObject().apply {
                    put("outcome", "selected")
                    put("optionId", chosenOptionId)
                })
            }
            sendRpcResult(daemon, reqId, resultObj)
            return
        }

        val externalPaths = LinkedHashMap<String, File>()
        for (tf in targetFiles) {
            if (ActionPolicyGate.isPathOutsideProject(tf, projectRoot)) {
                val canon = runCatching { tf.canonicalFile }.getOrDefault(tf.absoluteFile)
                externalPaths[canon.path] = canon
            }
        }
        if (rawInputObj != null) {
            for (k in listOf("path", "file_path", "filePath", "directory", "dir", "cwd", "working_dir", "target")) {
                val rawP = rawInputObj.optString(k, "").trim()
                if (rawP.isNotEmpty() && ActionPolicyGate.isPathOutsideProject(rawP, projectRoot)) {
                    val canon = ActionPolicyGate.resolveCanonicalTarget(rawP, projectRoot)
                    externalPaths[canon.path] = canon
                }
            }
        }
        if (cmdText.isNotBlank()) {
            for (ext in ActionPolicyGate.extractOutOfWorkspacePathsFromCommand(cmdText, projectRoot, projectRoot)) {
                externalPaths[ext.path] = ext
            }
        }

        val approvalResult: UserApprovalResult = runBlocking {
            if (externalPaths.isNotEmpty()) {
                val boundaryAction = when {
                    isDelete -> "Delete File"
                    isEditOrWrite -> "Edit / Write File"
                    isReadOnly && (toolName.contains("list") || toolName.contains("glob") || toolName.contains("find") || kind.contains("search")) -> "List / Search Directory"
                    isReadOnly -> "Read File"
                    else -> "Run Command"
                }
                for (extFile in externalPaths.values) {
                    val ok = ActionPolicyGate.requestOutOfWorkspaceAccess(
                        actionLabel = boundaryAction,
                        targetPath = extFile.path,
                        projectRoot = projectRoot,
                        engineLabel = "Hermes"
                    )
                    if (!ok) {
                        turn?.deniedReasons?.add("Outside-project access to ${extFile.path} was denied by user.")
                        return@runBlocking UserApprovalResult.REFUSE
                    }
                }
                if (isEditOrWrite && mode == AgentExecutionMode.PLAN_MODE) {
                    turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to edit files.")
                    targetFiles.forEach { f -> turn?.deniedPaths?.add(runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)) }
                    return@runBlocking UserApprovalResult.DENIED_BY_POLICY
                }
                return@runBlocking UserApprovalResult.ALLOW_ONCE
            }
            when {
                isReadOnly -> UserApprovalResult.ALLOW_ONCE

                isAndroidHostBuildTool -> {
                    // BuiltInMcpServerBridge.executeAndroidHostBuild enforces the single authoritative
                    // Ask-Before-Build UI dialog across all non-Plan modes.
                    if (mode == AgentExecutionMode.PLAN_MODE) {
                        turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to build projects.")
                        UserApprovalResult.DENIED_BY_POLICY
                    } else {
                        UserApprovalResult.ALLOW_ONCE
                    }
                }

                isBuildCmd -> {
                    if (mode == AgentExecutionMode.PLAN_MODE) {
                        turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to build projects.")
                        UserApprovalResult.DENIED_BY_POLICY
                    } else {
                        val decision = ActionPolicyGate.requestPreBuildConfirmation(
                            projectName = projectRoot?.name ?: "Workspace",
                            buildModeLabel = "Hermes ACP",
                            modifiedFilesCount = turn?.touchedPaths?.size ?: 0
                        )
                        val ok = decision == BuildApprovalDecision.BUILD_AND_FIX_ERRORS
                        onBuildApproved(ok)
                        if (ok) UserApprovalResult.ALLOW_ONCE else UserApprovalResult.REFUSE
                    }
                }

                isDestructiveCmd -> {
                    if (mode == AgentExecutionMode.PLAN_MODE) {
                        turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to run commands.")
                        UserApprovalResult.DENIED_BY_POLICY
                    } else {
                        requestDestructiveConfirmationDialog(
                            actionLabel = "Destructive Terminal Command",
                            detail = cmdText.ifBlank { title },
                            projectName = projectRoot?.name ?: "Workspace"
                        )
                    }
                }

                isEditOrWrite -> {
                    if (mode == AgentExecutionMode.PLAN_MODE) {
                        turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to edit files.")
                        targetFiles.forEach { f -> turn?.deniedPaths?.add(runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)) }
                        UserApprovalResult.DENIED_BY_POLICY
                    } else {
                        // Capture pre-edit snapshot BEFORE approving write/patch
                        if (turn != null && projectRoot != null) {
                            for (tf in targetFiles) {
                                turn.touchedPaths.add(tf.absolutePath)
                                recordPreEditSnapshotIfNeeded(turn, projectRoot, tf)
                            }
                        }
                        val targetDetail = primaryTargetFile?.absolutePath
                            ?: projectRoot?.let { File(it, title.substringAfter(":").trim().ifBlank { "workspace_file" }).absolutePath }
                            ?: title
                        val isSensitive = isSensitiveEditPath(targetDetail)

                        if (isAutoOrTurbo && !isSensitive && !isDelete) {
                            UserApprovalResult.ALLOW_ONCE
                        } else if (isSensitive) {
                            requestDestructiveConfirmationDialog(
                                actionLabel = "Sensitive File Edit",
                                detail = targetDetail,
                                projectName = projectRoot?.name ?: "Workspace"
                            )
                        } else {
                            val actType = if (isDelete) ActionType.DELETE_FILE else ActionType.MODIFY_FILE
                            ActionPolicyGate.checkAndRequestApproval(
                                actionType = actType,
                                targetDetail = targetDetail,
                                projectRoot = projectRoot,
                                proposedDiff = proposedDiff,
                                isExplicitlyDestructive = isDelete,
                                engineLabel = "Hermes · ${toolName.ifBlank { if (isDelete) "delete" else "patch" }}"
                            )
                        }
                    }
                }

                else -> {
                    // Terminal / execute / external tool
                    if (mode == AgentExecutionMode.PLAN_MODE) {
                        turn?.deniedReasons?.add("Plan mode is read-only — switch to Auto/Ask to run commands.")
                        UserApprovalResult.DENIED_BY_POLICY
                    } else if (isAutoOrTurbo) {
                        UserApprovalResult.ALLOW_ONCE
                    } else {
                        ActionPolicyGate.checkAndRequestApproval(
                            actionType = ActionType.EXECUTE_COMMAND,
                            targetDetail = cmdText.ifBlank { title }.take(300),
                            projectRoot = projectRoot,
                            isExplicitlyDestructive = false,
                            engineLabel = "Hermes · ${toolName.ifBlank { "terminal" }}"
                        )
                    }
                }
            }
        }

        val allowed = approvalResult == UserApprovalResult.ALLOW_ONCE || approvalResult == UserApprovalResult.ALLOW_ALWAYS
        if (!allowed && isEditOrWrite && turn != null) {
            targetFiles.forEach { f ->
                turn.deniedPaths.add(runCatching { f.canonicalPath }.getOrDefault(f.absolutePath))
            }
            if (turn.deniedReasons.isEmpty()) {
                turn.deniedReasons.add(
                    if (mode == AgentExecutionMode.PLAN_MODE) "Plan mode is read-only — switch to Auto/Ask to edit files."
                    else "Edit denied by user"
                )
            }
        }

        val options = params.optJSONArray("options")
        val chosenOptionId = if (allowed) {
            findOptionId(options, preferAllow = true, preferAlways = (approvalResult == UserApprovalResult.ALLOW_ALWAYS))
                ?: "allow_once"
        } else {
            findOptionId(options, preferAllow = false, preferAlways = false)
                ?: "deny"
        }
        Log.i(TAG, "ACP permission [$mode] kind=$kind tool=$toolName target=${primaryTargetFile?.name ?: title} -> $approvalResult (optionId=$chosenOptionId)")
        val resultObj = JSONObject().apply {
            put("outcome", JSONObject().apply {
                put("outcome", "selected")
                put("optionId", chosenOptionId)
            })
        }
        sendRpcResult(daemon, reqId, resultObj)
    }

    private fun findOptionId(options: JSONArray?, preferAllow: Boolean, preferAlways: Boolean = false): String? {
        if (options == null) return null
        val candidates = mutableListOf<Pair<String, String>>() // (id, kind)
        for (i in 0 until options.length()) {
            val opt = options.optJSONObject(i) ?: continue
            val kind = opt.optString("kind", "").lowercase(Locale.ROOT)
            val id = opt.optString("optionId", opt.optString("id", ""))
            if (id.isNotBlank()) candidates.add(id to kind)
        }
        if (candidates.isEmpty()) return null
        return if (preferAllow) {
            if (preferAlways) {
                candidates.firstOrNull { it.second == "allow_always" || it.first == "allow_always" || it.first == "allow_session" }?.first
                    ?: candidates.firstOrNull { it.second == "allow_once" || it.first == "allow_once" }?.first
                    ?: candidates.firstOrNull { it.second.startsWith("allow") }?.first
            } else {
                candidates.firstOrNull { it.second == "allow_once" || it.first == "allow_once" }?.first
                    ?: candidates.firstOrNull { it.second.startsWith("allow") }?.first
            }
        } else {
            candidates.firstOrNull { it.second == "reject_once" || it.first == "deny" || it.first == "reject_once" }?.first
                ?: candidates.firstOrNull { it.second.startsWith("reject") || it.second.startsWith("deny") }?.first
        }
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
        var count = 0
        val deadlineMs = System.currentTimeMillis() + 1_200L
        fun walk(dir: File, depth: Int) {
            if (depth > 5 || count >= 350 || System.currentTimeMillis() > deadlineMs) return
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (count >= 350) return
                if (f.isDirectory) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredArtifactDirName(f.name)) continue
                    walk(f, depth + 1)
                } else if (f.isFile && f.length() <= 128_000L &&
                    !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(f.absolutePath)
                ) {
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
            if (!file.exists() || !file.isFile || file.length() > 262_144L) return
            if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(file.absolutePath)) return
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
                    val hasPreState = runCatching {
                        AutonomousRollbackManager.getJournal(rollbackSessionId, projectRoot)?.entries?.containsKey(rel) == true
                    }.getOrDefault(false)
                    if (hasPreState) {
                        runCatching {
                            AutonomousRollbackManager.recordFilePostWrite(rollbackSessionId, projectRoot, file, rel, nowContent)
                        }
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
        if (mods.isNotEmpty()) {
            EditorSyncManager.notifyFilesModified(mods.map { File(it.filePath) })
        }
        return mods
    }

    private fun recordPreEditSnapshotIfNeeded(turn: ActiveTurnState, projectRoot: File, targetFile: File) {
        val abs = targetFile.absolutePath
        if (!turn.preSnapshots.containsKey(abs)) {
            val content = if (targetFile.exists() && targetFile.isFile) {
                runCatching { targetFile.readText(Charsets.UTF_8) }.getOrNull()
            } else null
            if (content != null) {
                turn.preSnapshots[abs] = targetFile.lastModified() to content
            }
        }
        val rel = runCatching { targetFile.relativeTo(projectRoot).path.replace('\\', '/') }
            .getOrDefault(targetFile.name)
        runCatching {
            AutonomousRollbackManager.recordFilePreState(
                turn.rollbackSessionId,
                projectRoot,
                targetFile,
                rel
            )
        }
    }

    private fun extractTargetPathsFromToolCall(toolCall: JSONObject, projectRoot: File?): List<File> {
        val rawPaths = linkedSetOf<String>()
        toolCall.optJSONArray("locations")?.let { locs ->
            for (i in 0 until locs.length()) {
                val p = locs.optJSONObject(i)?.optString("path", "").orEmpty().trim()
                if (p.isNotBlank()) rawPaths.add(p)
            }
        }
        toolCall.optJSONArray("content")?.let { contents ->
            for (i in 0 until contents.length()) {
                val item = contents.optJSONObject(i) ?: continue
                val p = item.optString("path", "").trim()
                if (p.isNotBlank()) rawPaths.add(p)
            }
        }
        val rawInputObj = toolCall.optJSONObject("rawInput")
        if (rawInputObj != null) {
            rawInputObj.optString("path", "").trim().takeIf { it.isNotBlank() }?.let { rawPaths.add(it) }
            val argsObj = rawInputObj.optJSONObject("arguments")
            if (argsObj != null) {
                argsObj.optString("path", "").trim().takeIf { it.isNotBlank() }?.let { rawPaths.add(it) }
                val patchBody = argsObj.optString("patch", "")
                if (patchBody.isNotBlank()) {
                    Regex("""^\*\*\*\s+(?:Update|Add|Delete)\s+File:\s*(.+)$""", RegexOption.MULTILINE)
                        .findAll(patchBody)
                        .forEach { m -> m.groupValues[1].trim().takeIf { it.isNotBlank() }?.let { rawPaths.add(it) } }
                }
            }
            val directPatch = rawInputObj.optString("patch", "")
            if (directPatch.isNotBlank()) {
                Regex("""^\*\*\*\s+(?:Update|Add|Delete)\s+File:\s*(.+)$""", RegexOption.MULTILINE)
                    .findAll(directPatch)
                    .forEach { m -> m.groupValues[1].trim().takeIf { it.isNotBlank() }?.let { rawPaths.add(it) } }
            }
        }
        if (rawPaths.isEmpty()) {
            val title = toolCall.optString("title", "").trim()
            val cleaned = title
                .removePrefix("Approve edit:")
                .removePrefix("write:")
                .removePrefix("read:")
                .replace(Regex("""^patch\s*\([^)]*\)\s*:"""), "")
                .trim()
            if (cleaned.isNotBlank() && cleaned != "?" && !cleaned.contains("{") && !cleaned.startsWith("terminal")) {
                cleaned.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { rawPaths.add(it) }
            }
        }
        return rawPaths.mapNotNull { raw ->
            val f = File(raw)
            val resolved = when {
                f.isAbsolute -> f
                projectRoot != null -> File(projectRoot, raw)
                else -> f
            }
            runCatching { resolved.canonicalFile }.getOrDefault(resolved)
        }
    }

    private fun extractCommandTextFromToolCall(toolCall: JSONObject, title: String): String {
        val rawInput = toolCall.optJSONObject("rawInput")
        val cmd = rawInput?.optString("command", "").orEmpty().trim()
            .ifBlank { rawInput?.optJSONObject("arguments")?.optString("command", "").orEmpty().trim() }
            .ifBlank { rawInput?.optString("cmd", "").orEmpty().trim() }
        if (cmd.isNotBlank()) return cmd
        return title.removePrefix("terminal:").removePrefix("Run ").trim()
            .takeIf { it.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS }
            .orEmpty()
    }

    private fun extractSearchQueryFromToolCall(toolCall: JSONObject, title: String): String? {
        val rawInput = toolCall.optJSONObject("rawInput")
        val args = rawInput?.optJSONObject("arguments") ?: rawInput
        val q = listOf("pattern", "query", "search", "regex", "text")
            .firstNotNullOfOrNull { key -> args?.optString(key, "")?.trim()?.takeIf { it.isNotBlank() } }
        if (!q.isNullOrBlank()) return q
        val fromTitle = title.removePrefix("Searching ").removePrefix("Searched ")
            .removePrefix("search:").removePrefix("Search:").removePrefix("Search ")
            .trim().trim('"', '\'')
        return fromTitle.takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS }
    }

    private fun extractProposedDiffFromToolCall(toolCall: JSONObject): String? {
        toolCall.optJSONArray("content")?.let { contents ->
            for (i in 0 until contents.length()) {
                val item = contents.optJSONObject(i) ?: continue
                if (item.optString("type") == "diff" || item.has("newText")) {
                    val path = item.optString("path", "file")
                    val oldTxt = if (item.isNull("oldText")) null else item.optString("oldText", "")
                    val newTxt = item.optString("newText", "")
                    val diff = runCatching { DiffEngine.computeDiff(File(path).name, oldTxt, newTxt).toUnifiedDiff() }.getOrNull()
                    if (!diff.isNullOrBlank()) return diff
                    if (newTxt.isNotBlank()) return newTxt.take(4000)
                }
            }
        }
        val args = toolCall.optJSONObject("rawInput")?.optJSONObject("arguments")
            ?: toolCall.optJSONObject("rawInput")
            ?: return null
        args.optString("patch", "").takeIf { it.isNotBlank() }?.let { return it.take(4000) }
        args.optString("new_string", "").takeIf { it.isNotBlank() }?.let { ns ->
            val os = args.optString("old_string", "")
            return "--- old\n$os\n+++ new\n$ns".take(4000)
        }
        args.optString("content", "").takeIf { it.isNotBlank() }?.let { return it.take(4000) }
        return null
    }

    private fun extractToolOutputText(update: JSONObject): String {
        val rawOut = update.opt("rawOutput")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
        if (!rawOut.isNullOrBlank()) return rawOut
        val contentArr = update.optJSONArray("content") ?: return ""
        return buildString {
            for (i in 0 until contentArr.length()) {
                val item = contentArr.optJSONObject(i) ?: continue
                val text = item.optJSONObject("content")?.optString("text", "")
                    ?: item.optString("text", "")
                if (text.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(text)
                }
            }
        }
    }

    private fun formatLiveToolStatus(
        title: String,
        toolKind: String,
        fileName: String?,
        status: ActivityEventStatus,
        command: String? = null,
        query: String? = null
    ): String {
        val cleanTitle = describeCodeModeToolCall(title, command ?: query ?: fileName)
            .takeIf { it.isNotBlank() && it.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS }.orEmpty()
        if (cleanTitle != title && cleanTitle.isNotBlank()) {
            return cleanTitle
        }
        if (status != ActivityEventStatus.RUNNING) {
            return when {
                toolKind.contains("search") && !query.isNullOrBlank() -> "Searched \"${query.take(36)}\""
                (toolKind.contains("exec") || toolKind.contains("bash") || toolKind.contains("term")) && !command.isNullOrBlank() ->
                    "Ran ${command.take(44)}"
                cleanTitle.isNotBlank() -> cleanTitle
                !fileName.isNullOrBlank() -> fileName
                else -> "Tool"
            }
        }
        return when {
            toolKind.contains("read") && !fileName.isNullOrBlank() -> "Reading $fileName..."
            (toolKind.contains("edit") || toolKind.contains("write")) && !fileName.isNullOrBlank() -> {
                if (cleanTitle.contains("patch", ignoreCase = true)) "Patching $fileName..."
                else if (cleanTitle.contains("write", ignoreCase = true)) "Writing $fileName..."
                else "Editing $fileName..."
            }
            toolKind.contains("search") -> {
                val q = (query ?: cleanTitle.removePrefix("search:")).trim().take(36)
                if (q.isNotBlank() && q.lowercase(Locale.ROOT) !in STATUS_ONLY_WORDS) "Searching $q..." else "Searching files..."
            }
            toolKind.contains("exec") || toolKind.contains("bash") || toolKind.contains("term") ->
                if (!command.isNullOrBlank()) "Running ${command.take(38)}..." else "Running command..."
            else -> cleanTitle.ifBlank { "Working..." }
        }
    }

    private fun isBuildCommand(lowerCombined: String): Boolean {
        return lowerCombined.contains("gradlew") ||
            Regex("""\bgradle\b""").containsMatchIn(lowerCombined) ||
            lowerCombined.contains("ndk-build") ||
            Regex("""\bcmake\b""").containsMatchIn(lowerCombined) ||
            Regex("""\bninja\b""").containsMatchIn(lowerCombined) ||
            Regex("""\bmake\b""").containsMatchIn(lowerCombined) ||
            Regex("""\baapt2?\b""").containsMatchIn(lowerCombined) ||
            lowerCombined.contains("apksigner") ||
            lowerCombined.contains("assembledebug") ||
            lowerCombined.contains("assemblerelease")
    }

    private fun isDestructiveCommand(cmdText: String, projectRoot: File?): Boolean {
        if (cmdText.isBlank()) return false
        if (ActionPolicyGate.isCatastrophicShellCommand(cmdText, projectRoot)) return true
        val lower = cmdText.lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ").trim()
        return lower.contains("rm -rf") ||
            lower.contains("rm -fr") ||
            lower.contains("git reset --hard") ||
            lower.contains("git push --force") ||
            lower.contains("git push -f") ||
            lower.contains("mkfs") ||
            lower.contains("dd if=") ||
            Regex("""\bsu\s+-c\b""").containsMatchIn(lower)
    }

    private fun isReadOnlyToolOrCommand(kind: String, toolName: String, cmdText: String): Boolean {
        if (kind in setOf("read", "search", "think", "fetch")) return true
        if (toolName in setOf(
                "read_file", "search_files", "list_files", "list_dir", "skill_view", "skills_list",
                "todo", "session_search", "fs_list_directory", "fs_read_file", "fs_search_files",
                "android_project_summary", "android_adb_devices", "android_logcat_tail",
                "read_device_logcat", "mcp_cursed_acs_mcp_read_device_logcat", "cursed_acs_mcp_read_device_logcat",
                "get_ide_diagnostics", "mcp_cursed_acs_mcp_get_ide_diagnostics", "cursed_acs_mcp_get_ide_diagnostics",
                "web_fetch_status", "web_fetch_url", "sqlite_find_databases", "sqlite_inspect_schema",
                "sqlite_query_readonly", "memory_list_entries", "memory_search",
                "git_status", "git_diff", "git_log", "apk_inspect", "apk_manifest", "dex_search",
                "elf_header", "elf_symbols", "elf_strings", "il2cpp_search", "arm_patch_calc"
            ) || toolName.endsWith("read_device_logcat") || toolName.endsWith("get_ide_diagnostics")
        ) return true
        if (kind == "execute" && cmdText.isNotBlank()) {
            val trimmed = cmdText.trim()
            if (trimmed.contains(">") || trimmed.contains(";") || trimmed.contains("&&") || trimmed.contains("||") || trimmed.contains("$(") || trimmed.contains("`")) {
                return false
            }
            val firstWord = trimmed.substringBefore(' ').substringAfterLast('/').lowercase(Locale.ROOT)
            if (firstWord in setOf("ls", "cat", "head", "tail", "rg", "grep", "find", "pwd", "which", "file", "stat", "wc", "readelf", "nm", "strings", "objdump")) {
                return true
            }
            if (trimmed.startsWith("git status") || trimmed.startsWith("git diff") || trimmed.startsWith("git log")) {
                return true
            }
        }
        return false
    }

    private fun isSensitiveEditPath(path: String): Boolean {
        val lower = path.lowercase(Locale.ROOT).replace('\\', '/')
        val name = File(path).name.lowercase(Locale.ROOT)
        return lower.contains("/.git/") ||
            lower.contains("/.ssh/") ||
            lower.endsWith(".jks") ||
            lower.endsWith(".keystore") ||
            name == "id_rsa" ||
            name == "id_ed25519" ||
            name == ".env" ||
            name.startsWith(".env.")
    }

    private suspend fun requestDestructiveConfirmationDialog(
        actionLabel: String,
        detail: String,
        projectName: String
    ): UserApprovalResult = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val activity = BaseApplication.getCurrentActivity()
            if (activity == null || activity.isFinishing || activity.isDestroyed) {
                if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)
                return@suspendCancellableCoroutine
            }
            var dialog: androidx.appcompat.app.AlertDialog? = null
            continuation.invokeOnCancellation { runCatching { dialog?.dismiss() } }
            val d = activity.resources.displayMetrics.density
            fun px(v: Int) = (v * d).toInt()
            val shell = ObsidianDialogHelper.createDialogShell(activity, 18)
            shell.addView(TextView(activity).apply {
                text = "⚠️ Confirm $actionLabel"
                textSize = 16f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#F85149"))
            })
            shell.addView(TextView(activity).apply {
                text = "Project: $projectName\n\n$detail"
                textSize = 13f
                setTextColor(Color.parseColor("#CBD5E1"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(10) }
            })
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(16) }
            }
            row.addView(ObsidianDialogHelper.createButton(activity, "Deny", indigo = false, heightDp = 38) {
                dialog?.dismiss()
                if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, px(38), 1f).apply { marginEnd = px(8) }
            })
            row.addView(ObsidianDialogHelper.createButton(activity, "Allow Once", indigo = true, heightDp = 38) {
                dialog?.dismiss()
                if (continuation.isActive) continuation.resume(UserApprovalResult.ALLOW_ONCE)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, px(38), 1f)
            })
            shell.addView(row)
            dialog = MaterialAlertDialogBuilder(activity).setView(shell).setCancelable(true).create()
            dialog.setOnCancelListener { if (continuation.isActive) continuation.resume(UserApprovalResult.REFUSE) }
            dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            dialog.show()
        }
    }

    private fun buildHermesIdeContextBlock(
        projectRoot: File?,
        userPrompt: String,
        attachmentContext: String?
    ): String {
        val buildMode = runCatching { SharedBuildOrchestrator.getCurrentBuildMode() }.getOrDefault(BuildMode.GRADLE)
        val activeNdk = runCatching { NdkResolver.findActiveNdkDir(projectRoot, buildMode) }.getOrNull()
        val problemRegistry = runCatching { ProjectProblemRegistry.getInstance() }.getOrNull()
        val activeFile = runCatching { problemRegistry?.getActiveEditorFile() }.getOrNull()
        val activeFileDisplay = when {
            activeFile == null -> "none"
            projectRoot != null -> activeFile.relativeToOrNull(projectRoot)?.path?.replace('\\', '/') ?: activeFile.absolutePath
            else -> activeFile.absolutePath
        }
        val errorCount = runCatching { problemRegistry?.getAllProblemFileGroups()?.sumOf { it.errorCount } ?: 0 }.getOrDefault(0)
        val diagSnippet = if (errorCount > 0 && attachmentContext?.contains("[Mention @errors]") != true) {
            runCatching { problemRegistry?.formatDiagnosticsForAgent()?.take(700) }.getOrNull().orEmpty()
        } else ""
        val rulesBundle = runCatching {
            RulesManager.getInstance(appContext).resolveActiveRules(projectRoot, listOfNotNull(activeFileDisplay.takeIf { it != "none" }))
        }.getOrNull()
        val rulesLayers = rulesBundle?.activeSources.orEmpty()
        val mandatoryRulesBlock = rulesBundle?.promptBlock.orEmpty()

        return buildString {
            if (mandatoryRulesBlock.isNotBlank()) {
                appendLine(mandatoryRulesBlock)
                appendLine()
            }
            appendLine("[CURSED ACS IDE Context]")
            appendLine("workspace_root: ${projectRoot?.absolutePath ?: "none"}")
            if (projectRoot != null && projectRoot.absolutePath.any { it == ' ' || it == '[' || it == ']' }) {
                val sq = "'" + projectRoot.absolutePath.replace("'", "'\"'\"'") + "'"
                appendLine("bracket_path_note: Workspace path contains spaces/brackets — always single-quote paths in shell commands ($sq) and avoid unquoted glob patterns.")
            }
            appendLine("active_open_file: $activeFileDisplay")
            appendLine("build_mode: ${buildMode.name}")
            if (buildMode == BuildMode.OFFLINE_NDK) {
                appendLine("toolchain_rule: OFFLINE_NDK active (ndk=${activeNdk?.absolutePath ?: "\$HOME/offline-ndk/aide_ndk_arm64"}). Java + C/C++ (ndk-build) only; NEVER mix with Online Gradle/SDK NDK or Kotlin/Compose.")
            } else {
                appendLine("toolchain_rule: GRADLE active (online_ndk=${activeNdk?.absolutePath ?: "\$ANDROID_HOME/ndk"}). Use ./gradlew and Online SDK/NDK only; NEVER mix with \$HOME/offline-ndk.")
            }
            appendLine("execution_policy: ${com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY}")
            appendLine("host_build_tool: Android NDK/Gradle binaries use Android Bionic and CANNOT run inside PRoot terminal (causes exit code 127). Use `run_host_shell` for host commands, `launch_android_app` to open apps, `read_device_logcat` for logs, `ide_build_apk`/`android_host_build` for builds, and `get_ide_diagnostics` for IDE diagnostics (all via cursed_acs_mcp).")
            appendLine("verification_rule: For comment-only, formatting, or single-line text edits, verify by reading back edited lines with read_file only (do NOT run compilers, ndk-build, or /tmp/hermes-verify-* scripts). Give one concise final summary.")
            if (rulesLayers.isNotEmpty()) {
                appendLine("active_rules: ${rulesLayers.joinToString(", ")}")
            }
            appendLine("diagnostics_errors: $errorCount")
            if (diagSnippet.isNotBlank()) {
                appendLine("active_diagnostics:")
                appendLine(diagSnippet)
            }
        }.trim()
    }

    private fun buildFallbackSummaryFromTurn(
        modifications: List<AIAgentManager.ModificationResult>,
        deniedPaths: Set<String>,
        toolCount: Int
    ): String {
        if (modifications.isNotEmpty()) {
            val names = modifications.take(6).joinToString(", ") { File(it.filePath).name }
            val extra = if (modifications.size > 6) " (+${modifications.size - 6} more)" else ""
            return "Done — updated ${modifications.size} file${if (modifications.size == 1) "" else "s"}: $names$extra."
        }
        if (deniedPaths.isNotEmpty()) {
            val names = deniedPaths.take(4).joinToString(", ") { File(it).name }
            return "No changes applied — edit permission was denied for: $names."
        }
        if (toolCount > 0) {
            return "Completed $toolCount tool step${if (toolCount == 1) "" else "s"}."
        }
        return "No changes applied — model returned an empty response without executing any tool calls."
    }

    companion object {
        @JvmStatic
        fun isExplicitSkillQuestion(rawPrompt: String?): Boolean {
            if (rawPrompt.isNullOrBlank()) return false
            val stripped = rawPrompt
                .replace(Regex("""(?im)^\[EXPLICIT-ONLY SKILLS[^\]]*\].*$"""), "")
                .replace(Regex("""(?im)^.*NEVER call .*?skill_view.*$"""), "")
                .trim()
            if (stripped.contains("<skill_directive>", ignoreCase = true)) return true
            val trimmed = stripped.trimStart()
            if (Regex("""^(?:/[A-Za-z0-9_-]{2,48})(?:\s|$)""").containsMatchIn(trimmed)) return true
            return Regex("""\b(skill|skills|skill_view|skills_list|load_skill|SKILL\.md)\b""", RegexOption.IGNORE_CASE)
                .containsMatchIn(stripped)
        }

        @JvmStatic
        fun describeCodeModeToolCall(toolName: String?, rawArgs: String?): String {
            val rawName = toolName?.trim().orEmpty()
            val argsStr = rawArgs?.trim().orEmpty()
            val lower = rawName.lowercase(Locale.ROOT)

            val jsonObj = if (argsStr.startsWith("{")) runCatching { JSONObject(argsStr) }.getOrNull() else null

            fun basenameOfPath(rawPath: String?): String? {
                val p = rawPath?.trim()?.trim('"', '\'')?.takeIf { it.isNotBlank() } ?: return null
                return File(p).name.ifBlank { p }
            }

            fun extractPathFromJsonOrArgs(snippet: String): String? {
                if (jsonObj != null) {
                    for (k in listOf("filePath", "file_path", "path", "file", "target", "directoryPath")) {
                        val v = jsonObj.optString(k, "").trim()
                        if (v.isNotBlank()) return basenameOfPath(v)
                    }
                }
                val pm = Regex("""(?:filePath|file_path|path|file)\s*[:=]\s*['"]([^'"]+)['"]""").find(snippet)
                if (pm != null) return basenameOfPath(pm.groupValues[1])
                val quotedFile = Regex("""['"]([^'"]+\.[A-Za-z0-9]{1,10})['"]""").find(snippet)
                return quotedFile?.groupValues?.get(1)?.let(::basenameOfPath)
            }

            fun formatSingleToolCall(fnName: String, fnArgsSnippet: String): String {
                val clean = fnName.trim()
                    .removePrefix("functions.")
                    .replace(Regex("""^mcp__[^_]+__"""), "")
                    .removePrefix("tools.cursed_acs_mcp.")
                    .removePrefix("cursed_acs_mcp.")
                    .removePrefix("cursed_acs_mcp_")
                return when (clean.lowercase(Locale.ROOT)) {
                    "ide_build_apk" -> "Build APK (Gradle/NDK)"
                    "android_host_build", "build_current_project" -> "Build APK (Host Build)"
                    "analyze_project_toolchain" -> "Analyze Toolchain"
                    "configure_project_toolchain" -> "Configure Toolchain"
                    "auto_fix_and_init_project" -> "Auto-Fix & Init Project"
                    "install_ide_package" -> {
                        val pkg = Regex("""['"](?:category|version)['"]\s*:\s*['"]([^'"]+)['"]""").findAll(fnArgsSnippet)
                            .map { it.groupValues[1] }.take(2).joinToString(" ")
                        if (pkg.isNotBlank()) "Install Package · $pkg" else "Install Package"
                    }
                    "list_ide_packages" -> "List IDE Packages"
                    "get_ide_diagnostics", "get_build_diagnostics", "get_diagnostics" -> "Get Diagnostics"
                    "launch_android_app" -> "Launch App"
                    "read_device_logcat" -> "Read Logcat"
                    "fs_read_file", "read_file", "read_project_file", "read_file_range", "read" -> {
                        val b = extractPathFromJsonOrArgs(fnArgsSnippet)
                        if (!b.isNullOrBlank()) "Read $b" else "Read File"
                    }
                    "fs_write_file", "write_file", "edit_file", "write", "edit" -> {
                        val b = extractPathFromJsonOrArgs(fnArgsSnippet)
                        if (!b.isNullOrBlank()) "Edit $b" else "Edit File"
                    }
                    "fs_search_files", "search_files", "search_project", "search", "grep" -> {
                        val q = jsonObj?.optString("query")?.ifBlank { jsonObj.optString("pattern") }?.takeIf { it.isNotBlank() }
                            ?: Regex("""['"]([^'"]{1,48})['"]""").find(fnArgsSnippet)?.groupValues?.get(1)
                        if (!q.isNullOrBlank()) "Search Tools · ${q.take(36)}" else "Search Tools"
                    }
                    "run_host_shell", "bash", "shell", "execute_command", "run_terminal_command" -> {
                        val cmd = jsonObj?.optString("command")?.ifBlank { jsonObj.optString("cmd") }?.takeIf { it.isNotBlank() }
                            ?: Regex("""(?:command|cmd)\s*[:=]\s*['"]([^'"]+)['"]""").find(fnArgsSnippet)?.groupValues?.get(1)
                            ?: Regex("""run_host_shell\s*\(\s*\{?[^}]*['"]([^'"]+)['"]""").find(fnArgsSnippet)?.groupValues?.get(1)
                        if (!cmd.isNullOrBlank()) "Ran ${cmd.trim().take(48)}" else "Run Host Shell"
                    }
                    "skill_view" -> "Read Skill"
                    "skills_list" -> "List Skills"
                    else -> {
                        if (clean != rawName && clean.isNotBlank()) {
                            clean.replace('_', ' ').replaceFirstChar { it.uppercase() }
                        } else ""
                    }
                }
            }

            // Code-mode wrapper (`execute`, `execute_code`, `code_execution`, or `functions.*`)
            val isCodeMode = lower == "execute" ||
                lower == "execute_code" ||
                lower == "code_execution" ||
                lower == "run_code" ||
                lower.startsWith("functions.")
            if (isCodeMode) {
                if (lower.startsWith("functions.")) {
                    val mapped = formatSingleToolCall(rawName, argsStr)
                    if (mapped.isNotBlank()) return mapped
                }
                val payload = jsonObj?.let { obj ->
                    obj.optString("code").takeIf { it.isNotBlank() }
                        ?: obj.optString("script").takeIf { it.isNotBlank() }
                        ?: obj.optString("command").takeIf { it.isNotBlank() }
                        ?: obj.optString("cmd").takeIf { it.isNotBlank() }
                        ?: obj.optString("query").takeIf { it.isNotBlank() }
                } ?: argsStr

                if (payload.isNotBlank()) {
                    val labels = LinkedHashSet<String>()
                    val toolCallRx = Regex("""(?:tools\.)?(?:cursed_acs_mcp\.)?([A-Za-z_][A-Za-z0-9_]{2,})\s*\(([^)]{0,240})""")
                    for (m in toolCallRx.findAll(payload)) {
                        val fn = m.groupValues[1]
                        val snippet = m.groupValues[2]
                        if (fn == "Promise" || fn == "all" || fn == "log" || fn == "stringify") continue
                        val lbl = if (fn == "search") {
                            val qm = Regex("""['"]([^'"]{1,48})['"]""").find(snippet)?.groupValues?.get(1)
                            if (!qm.isNullOrBlank()) "Search Tools · ${qm.take(36)}" else "Search Tools"
                        } else {
                            formatSingleToolCall(fn, snippet)
                        }
                        if (lbl.isNotBlank()) {
                            labels.add(lbl)
                            if (labels.size >= 2) break
                        }
                    }
                    if (labels.isNotEmpty()) {
                        return labels.joinToString(" + ")
                    }
                    val firstLine = payload.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
                    if (firstLine.isNotBlank() && !firstLine.startsWith("{")) {
                        return "Ran ${firstLine.take(48)}"
                    }
                }
            }

            if (lower.startsWith("mcp__") || lower.contains("cursed_acs_mcp")) {
                val mapped = formatSingleToolCall(rawName, argsStr)
                if (mapped.isNotBlank()) return mapped
            }

            return rawName
        }
        private const val TAG = "AcpAgentClient"
        private const val IDLE_TIMEOUT_MS = 10 * 60 * 1000L
        private val STATUS_ONLY_WORDS = setOf(
            "completed", "in_progress", "pending", "running", "done", "success",
            "failed", "error", "cancelled", "canceled", "rejected", "denied", "tool", "ok", ""
        )

        private val daemonLock = Any()

        @Volatile
        private var warmDaemon: WarmDaemon? = null

        private val idleScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "hermes-acp-idle").apply { isDaemon = true }
        }

        fun isWarmDaemonAlive(): Boolean =
            synchronized(daemonLock) { warmDaemon?.process?.isAlive == true }

        fun shutdownDaemon() {
            val d = synchronized(daemonLock) {
                warmDaemon.also { warmDaemon = null }
            }
            d?.close()
        }
    }
}
