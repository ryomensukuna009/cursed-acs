package com.tom.rv2ide.handlers

import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.adapters.FileModificationAdapter
import com.tom.rv2ide.artificial.agents.AIAgent
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.agents.StreamingToolCapableAgent
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.AgentCompletionReport
import com.tom.rv2ide.artificial.chat.ChatFileModification
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.chat.MessageQueueManager
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.services.AgentExecutionService
import com.tom.rv2ide.artificial.transport.CitationItem
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AIRequestHandler(
    private val lifecycleScope: LifecycleCoroutineScope,
    private val aiAgent: AIAgentManager,
    private val statusText: MaterialTextView? = null,
    private val summaryText: MaterialTextView? = null,
    private val progressIndicator: CircularProgressIndicator? = null,
    private val executeBtn: MaterialButton? = null,
    private val fileModificationList: RecyclerView? = null,
    private val fileModificationAdapter: FileModificationAdapter? = null,
    private val summaryCard: LinearLayout? = null,
    private val onFileOpen: (String) -> Unit,
    private val onTypeText: (String, Long) -> Unit,
    private val getCurrentFile: () -> File?,
    private val refreshEditor: () -> Unit,
    private val stopBtn: MaterialButton? = null,
    private val toolStatusBanner: MaterialTextView? = null,
    private val onCitationsUpdated: ((List<CitationItem>) -> Unit)? = null,
    private val sessionManager: ConversationSessionManager? = null,
    private val getActiveModelId: (() -> String)? = null,
    private val hostContext: android.content.Context? = null
) {

    data class ActiveSessionRun(
        val sessionId: String,
        val reqId: Long,
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val isolatedAgent: AIAgent?,
        @Volatile var isHermes: Boolean = false,
        @Volatile var isOpenCode: Boolean = false,
        @Volatile var acpClient: com.tom.rv2ide.artificial.hermes.AcpAgentClient? = null,
        @Volatile var openCodeClient: com.tom.rv2ide.artificial.opencode.OpenCodeClient? = null,
        @Volatile var hermesCompletionReport: AgentCompletionReport? = null,
        var job: Job? = null,
        @Volatile var userMessageId: String? = null,
        @Volatile var assistantMessageId: String? = null,
        val inFlightFileMods: MutableMap<String, ChatFileModification> = ConcurrentHashMap(),
        val pendingSteerTexts: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        @Volatile var explicitWebSearch: Boolean = false,
        @Volatile var submittedUserRequest: String = "",
        @Volatile var submittedAttachmentContext: String? = null,
        @Volatile var submittedImageBase64: String? = null,
        @Volatile var submittedImageMimeType: String? = null,
        @Volatile var turnRequestStartMs: Long = System.currentTimeMillis(),
        @Volatile var turnFirstTokenMs: Long = 0L,
        @Volatile var lastTokRateFlushMs: Long = 0L,
        @Volatile var activeStreamStartMs: Long = 0L,
        @Volatile var activeStreamLastTokenMs: Long = 0L,
        @Volatile var completedStreamDurationMs: Long = 0L,
        @Volatile var retrySleepStartedMs: Long = 0L,
        @Volatile var accumulatedRetrySleepMs: Long = 0L,
        @Volatile var streamedReasoningChars: Int = 0,
        @Volatile var streamedOutputChars: Int = 0,
        val failedEventIdsInTurn: MutableSet<String> = ConcurrentHashMap.newKeySet(),
        val reasoningCharsByEventId: MutableMap<String, Int> = ConcurrentHashMap(),
        @Volatile var isBackupOverride: Boolean = false,
        @Volatile var savedPrimaryProviderId: String? = null,
        @Volatile var savedPrimaryModelId: String? = null,
        val streamCoalesceLock: Any = Any(),
        var coalesceTickerJob: Job? = null,
        @Volatile var pendingStreamText: String? = null,
        @Volatile var lastFlushedStreamLen: Int = 0,
        @Volatile var lastToolBannerSnapshot: String? = null,
        @Volatile var shadowTurnId: String? = null,
        var pendingToolStatus: String? = null,
        var pendingToolBannerText: String? = null,
        val pendingToolHistoryEntries: MutableList<String> = mutableListOf(),
        var pendingCitations: List<CitationItem>? = null,
        val pendingActivityEvents: LinkedHashMap<String, AgentActivityEvent> = LinkedHashMap()
    )

    private val requestSeq = AtomicLong(0L)
    private val activeRunsBySession = ConcurrentHashMap<String, ActiveSessionRun>()

    @Volatile
    var currentDisplayedSessionId: String? = null
        private set

    var onGenerationStateChanged: ((Boolean) -> Unit)? = null
    var onSteeringQueueChanged: ((List<String>) -> Unit)? = null
    var onSteeringConsumed: ((List<String>) -> Unit)? = null
    var onMessageQueueChanged: ((sessionId: String, items: List<String>) -> Unit)? = null
    var onContextCompacted: ((beforePct: Int, afterPct: Int, beforeTokens: Int, afterTokens: Int, notice: String) -> Unit)? = null
    var onBackupFailoverAvailable: ((primaryLabel: String, backupProviderId: String, backupModelId: String, errorSummary: String, continuationPrompt: String) -> Unit)? = null
    var onMessageDiffCardUpdated: ((sessionId: String, messageId: String) -> Unit)? = null

    private val resumeWatchdogJobs = ConcurrentHashMap<Long, Job>()

    fun repaintActiveRunToUi() {
        val sid = currentDisplayedSessionId ?: return
        val run = activeRunsBySession[sid] ?: return
        runOnMain {
            if (isDisplayed(run.sessionId)) {
                flushRunBuffersSync(run)
                onGenerationStateChanged?.invoke(true)
            }
        }
    }

    fun notifyAppResumedWatchdog() {
        if (activeRunsBySession.isEmpty()) return
        val resumeTs = System.currentTimeMillis()
        for (run in activeRunsBySession.values) {
            if (!isRunStillActive(run)) continue
            resumeWatchdogJobs.remove(run.reqId)?.cancel()
            resumeWatchdogJobs[run.reqId] = lifecycleScope.launch(Dispatchers.IO) {
                kotlinx.coroutines.delay(35_000L)
                if (!isRunStillActive(run)) return@launch
                val lastTick = maxOf(
                    run.activeStreamLastTokenMs,
                    run.acpClient?.getLastStreamActivityMs() ?: 0L,
                    run.openCodeClient?.getLastStreamActivityMs() ?: 0L,
                )
                if (lastTick > resumeTs) return@launch
                if (run.retrySleepStartedMs > resumeTs) return@launch
                val healthy = when {
                    run.isHermes -> run.acpClient?.probeOrRecoverAfterResume() ?: true
                    run.openCodeClient != null -> run.openCodeClient?.probeOrRecoverAfterResume() ?: true
                    else -> true
                }
                if (!healthy && isRunStillActive(run)) {
                    withContext(Dispatchers.Main) {
                        if (isRunStillActive(run)) {
                            handleError(run, "Agent stream stalled while switching apps. Tap Retry to continue.")
                        }
                    }
                }
            }
        }
    }

    private val messageQueueManager by lazy { MessageQueueManager.getInstance(appContext) }

    fun enqueuePrompt(text: String, sessionId: String? = currentDisplayedSessionId): Boolean {
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return false
        val added = messageQueueManager.enqueue(targetId, text)
        if (added) {
            val snapshot = messageQueueManager.peekAll(targetId)
            runOnMain { onMessageQueueChanged?.invoke(targetId, snapshot) }
        }
        return added
    }

    fun getQueuedPrompts(sessionId: String? = currentDisplayedSessionId): List<String> {
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return emptyList()
        return messageQueueManager.peekAll(targetId)
    }

    fun removeQueuedPromptAt(index: Int, sessionId: String? = currentDisplayedSessionId): String? {
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return null
        val removed = messageQueueManager.removeAt(targetId, index)
        val snapshot = messageQueueManager.peekAll(targetId)
        runOnMain { onMessageQueueChanged?.invoke(targetId, snapshot) }
        return removed
    }

    fun updateQueuedPromptAt(index: Int, newText: String, sessionId: String? = currentDisplayedSessionId): Boolean {
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return false
        val updated = messageQueueManager.updateAt(targetId, index, newText)
        if (updated) {
            val snapshot = messageQueueManager.peekAll(targetId)
            runOnMain { onMessageQueueChanged?.invoke(targetId, snapshot) }
        }
        return updated
    }

    /**
     * Antigravity-style live interrupt/steering for both CURSED and Hermes:
     * cancels the active run in [sessionId] (including any pending approval hold) and immediately
     * dispatches [text] as the next live turn without discarding remaining queued follow-ups.
     */
    fun interruptAndSendNow(
        text: String,
        sessionId: String? = currentDisplayedSessionId,
        explicitWebSearch: Boolean = false
    ) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return
        com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
        if (isSessionGenerating(targetId)) {
            cancel(targetId)
        }
        runOnMain {
            execute(
                userRequest = clean,
                explicitWebSearch = explicitWebSearch,
                appendUserTurn = true,
                targetSessionId = targetId
            )
        }
    }

    fun clearQueuedPrompts(sessionId: String? = currentDisplayedSessionId) {
        val targetId = sessionId?.takeIf { it.isNotBlank() } ?: return
        messageQueueManager.clear(targetId)
        runOnMain { onMessageQueueChanged?.invoke(targetId, emptyList()) }
    }

    private val appContext: android.content.Context
        get() = hostContext?.applicationContext
            ?: executeBtn?.context?.applicationContext
            ?: executeBtn?.context
            ?: com.tom.rv2ide.app.IDEApplication.instance.applicationContext

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            lifecycleScope.launch(Dispatchers.Main.immediate) {
                block()
            }
        }
    }

    private fun isDisplayed(sessionId: String): Boolean {
        val displayed = currentDisplayedSessionId
        return displayed == null || displayed == sessionId
    }

    private fun isRunStillActive(run: ActiveSessionRun): Boolean {
        return activeRunsBySession[run.sessionId] === run
    }

    fun setDisplayedSession(sessionId: String?) {
        currentDisplayedSessionId = sessionId
        val activeRun = sessionId?.let { activeRunsBySession[it] }?.takeIf { it.job?.isActive == true }
        runOnMain {
            if (currentDisplayedSessionId != sessionId) return@runOnMain
            if (activeRun != null) {
                setRunningUiState(activeRun.lastToolBannerSnapshot ?: "Working...")
                onSteeringQueueChanged?.invoke(activeRun.pendingSteerTexts.toList())
            } else {
                setIdleUiState()
                onSteeringQueueChanged?.invoke(emptyList())
            }
        }
    }

    fun isGenerating(): Boolean = isSessionGenerating(currentDisplayedSessionId)

    fun isSessionGenerating(sessionId: String?): Boolean {
        if (sessionId.isNullOrBlank()) {
            return activeRunsBySession.values.any { it.job?.isActive == true }
        }
        return activeRunsBySession[sessionId]?.job?.isActive == true
    }

    fun getActiveRunningSessionIds(): Set<String> {
        return activeRunsBySession.entries
            .filter { it.value.job?.isActive == true }
            .map { it.key }
            .toSet()
    }

    fun enqueueSteering(message: String, sessionId: String? = currentDisplayedSessionId) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        val targetId = sessionId ?: return
        val run = activeRunsBySession[targetId] ?: return
        run.pendingSteerTexts.add(trimmed)
        (run.isolatedAgent as? StreamingToolCapableAgent)?.enqueueSteeringMessage(trimmed)
            ?: aiAgent.enqueueSteeringMessage(trimmed)
        val snapshot = run.pendingSteerTexts.toList()
        if (isDisplayed(targetId)) {
            runOnMain {
                if (isDisplayed(targetId)) {
                    onSteeringQueueChanged?.invoke(snapshot)
                }
            }
        }
    }

    fun clearSteeringQueue(sessionId: String? = currentDisplayedSessionId) {
        val targetId = sessionId
        if (targetId == null) {
            activeRunsBySession.values.forEach { r ->
                r.pendingSteerTexts.clear()
                (r.isolatedAgent as? StreamingToolCapableAgent)?.clearSteeringQueue()
            }
            aiAgent.clearSteeringQueue()
            runOnMain { onSteeringQueueChanged?.invoke(emptyList()) }
            return
        }
        val run = activeRunsBySession[targetId]
        run?.pendingSteerTexts?.clear()
        (run?.isolatedAgent as? StreamingToolCapableAgent)?.clearSteeringQueue()
        if (isDisplayed(targetId)) {
            runOnMain {
                if (isDisplayed(targetId)) {
                    onSteeringQueueChanged?.invoke(emptyList())
                }
            }
        }
    }

    fun getPendingSteeringMessages(sessionId: String? = currentDisplayedSessionId): List<String> {
        val targetId = sessionId ?: return emptyList()
        return activeRunsBySession[targetId]?.pendingSteerTexts?.toList() ?: emptyList()
    }

    private fun setRunningUiState(bannerText: String = "Analyzing your request...") {
        if (stopBtn != null) {
            executeBtn?.isEnabled = false
            stopBtn.visibility = View.VISIBLE
        }
        progressIndicator?.visibility = View.VISIBLE
        if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(appContext)) {
            toolStatusBanner?.visibility = View.VISIBLE
            toolStatusBanner?.text = bannerText
        } else {
            toolStatusBanner?.visibility = View.GONE
        }
        summaryCard?.visibility = View.GONE
        fileModificationAdapter?.clear()
        fileModificationList?.visibility = View.GONE
        onCitationsUpdated?.invoke(emptyList())
        onGenerationStateChanged?.invoke(true)
    }

    private fun setIdleUiState() {
        progressIndicator?.visibility = View.GONE
        stopBtn?.visibility = View.GONE
        toolStatusBanner?.visibility = View.GONE
        executeBtn?.isEnabled = true
        onGenerationStateChanged?.invoke(false)
    }

    private fun ensureCoalesceTicker(run: ActiveSessionRun) {
        synchronized(run.streamCoalesceLock) {
            if (run.coalesceTickerJob?.isActive == true || !isRunStillActive(run)) return
            run.coalesceTickerJob = lifecycleScope.launch(Dispatchers.Main) {
                while (isActive && isRunStillActive(run)) {
                    flushCoalescedBuffersOnMain(run)
                    val streamedLen = synchronized(run.streamCoalesceLock) {
                        run.pendingStreamText?.length ?: run.lastFlushedStreamLen
                    }
                    val intervalMs = when {
                        streamedLen >= 8192 -> 280L
                        streamedLen >= 2048 -> 200L
                        else -> 64L
                    }
                    kotlinx.coroutines.delay(intervalMs)
                    if (!isRunStillActive(run)) break
                    val hasPending = synchronized(run.streamCoalesceLock) {
                        run.pendingStreamText != null ||
                            run.pendingToolStatus != null ||
                            run.pendingToolBannerText != null ||
                            run.pendingToolHistoryEntries.isNotEmpty() ||
                            run.pendingCitations != null ||
                            run.pendingActivityEvents.isNotEmpty()
                    }
                    if (!hasPending) break
                }
                synchronized(run.streamCoalesceLock) {
                    if (run.coalesceTickerJob === coroutineContext[Job]) {
                        run.coalesceTickerJob = null
                    }
                }
            }
        }
    }

    private fun flushCoalescedBuffersOnMain(run: ActiveSessionRun) {
        if (!isRunStillActive(run)) return
        var textToDisplay: String? = null
        var toolStatusToApply: String? = null
        var toolBannerToApply: String? = null
        var toolHistoryToApply: List<String> = emptyList()
        var citationsToApply: List<CitationItem>? = null
        var eventsToApply: List<AgentActivityEvent> = emptyList()

        synchronized(run.streamCoalesceLock) {
            if (run.pendingStreamText != null) {
                textToDisplay = com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
                    .stripRawToolMarkupForDisplay(run.pendingStreamText!!)
                run.pendingStreamText = null
            }
            if (run.pendingToolStatus != null) {
                toolStatusToApply = run.pendingToolStatus
                run.pendingToolStatus = null
            }
            if (run.pendingToolBannerText != null) {
                toolBannerToApply = run.pendingToolBannerText
                run.pendingToolBannerText = null
            }
            if (run.pendingToolHistoryEntries.isNotEmpty()) {
                toolHistoryToApply = run.pendingToolHistoryEntries.toList()
                run.pendingToolHistoryEntries.clear()
            }
            if (run.pendingCitations != null) {
                citationsToApply = run.pendingCitations
                run.pendingCitations = null
            }
            if (run.pendingActivityEvents.isNotEmpty()) {
                eventsToApply = run.pendingActivityEvents.values.toList()
                run.pendingActivityEvents.clear()
            }
        }

        val showOnScreen = isDisplayed(run.sessionId)
        if (showOnScreen) {
            toolBannerToApply?.let { banner ->
                if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(appContext)) {
                    toolStatusBanner?.visibility = View.VISIBLE
                    toolStatusBanner?.text = banner
                }
            }
            citationsToApply?.let { cites ->
                onCitationsUpdated?.invoke(cites)
            }
        }

        val msgId = run.assistantMessageId
        if (msgId != null) {
            val hasTrailingTextOrToolUpdate = textToDisplay != null || toolStatusToApply != null || citationsToApply != null
            eventsToApply.forEachIndexed { idx, ev ->
                val isFinalEventOnly = !hasTrailingTextOrToolUpdate && idx == eventsToApply.lastIndex
                sessionManager?.appendOrUpdateActivityEvent(
                    messageId = msgId,
                    event = ev,
                    forceNotify = isFinalEventOnly
                )
            }
            for (histEntry in toolHistoryToApply) {
                sessionManager?.updateAssistantStreamingState(
                    messageId = msgId,
                    activeToolStatus = histEntry,
                    appendToolStatusToHistory = true
                )
            }
            if (hasTrailingTextOrToolUpdate) {
                textToDisplay?.let { full ->
                    run.lastFlushedStreamLen = full.length
                    if (showOnScreen && statusText?.isShown == true) {
                        val cur = statusText.text
                        if (cur.isNotEmpty() && full.startsWith(cur)) {
                            statusText.append(full, cur.length, full.length)
                        } else {
                            statusText.text = full
                        }
                    }
                }
                val nowMs = System.currentTimeMillis()
                val hermesSnap = if (run.isHermes) {
                    com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(appContext)
                        .getTurnTelemetrySnapshot(run.sessionId)
                } else null
                val effectiveFirstTokenMs = when {
                    run.isHermes && hermesSnap != null && hermesSnap.firstUpstreamTokenTtftMs > 0L ->
                        run.turnRequestStartMs + hermesSnap.firstUpstreamTokenTtftMs
                    run.isHermes -> 0L
                    else -> run.turnFirstTokenMs
                }
                val shouldUpdateTelemetry = (nowMs - run.lastTokRateFlushMs) >= 450L &&
                    effectiveFirstTokenMs > 0L &&
                    (run.isHermes || run.retrySleepStartedMs == 0L)
                val estTokens = if (shouldUpdateTelemetry) {
                    if (run.isHermes) {
                        hermesSnap?.liveOutputTokens?.takeIf { it > 0 }
                    } else {
                        computeEstimatedOutputTokens(run)
                    }
                } else null
                val tokRate = if (shouldUpdateTelemetry && estTokens != null && estTokens > 0) {
                    val computed = if (run.isHermes) {
                        hermesSnap?.liveTokensPerSecond?.takeIf { it > 0.0 }
                    } else {
                        val activeStreamMs = computeActiveStreamMs(run)
                        if (activeStreamMs > 0L) estTokens / (activeStreamMs.coerceAtLeast(100L) / 1000.0) else null
                    }
                    if (computed != null && computed > 0.0) {
                        run.lastTokRateFlushMs = nowMs
                        computed
                    } else null
                } else null
                sessionManager?.updateAssistantStreamingState(
                    messageId = msgId,
                    fullTextSoFar = textToDisplay,
                    activeToolStatus = toolStatusToApply,
                    citations = citationsToApply,
                    firstTokenMs = effectiveFirstTokenMs.takeIf { it > 0L },
                    outputTokens = estTokens,
                    tokensPerSecond = tokRate,
                    forceNotify = true
                )
            } else {
                val nowMs = System.currentTimeMillis()
                val hermesSnap = if (run.isHermes) {
                    com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(appContext)
                        .getTurnTelemetrySnapshot(run.sessionId)
                } else null
                val effectiveFirstTokenMs = when {
                    run.isHermes && hermesSnap != null && hermesSnap.firstUpstreamTokenTtftMs > 0L ->
                        run.turnRequestStartMs + hermesSnap.firstUpstreamTokenTtftMs
                    run.isHermes -> 0L
                    else -> run.turnFirstTokenMs
                }
                if ((nowMs - run.lastTokRateFlushMs) >= 450L &&
                    effectiveFirstTokenMs > 0L &&
                    (run.isHermes || run.retrySleepStartedMs == 0L)
                ) {
                    val estTokens = if (run.isHermes) {
                        hermesSnap?.liveOutputTokens ?: 0
                    } else {
                        computeEstimatedOutputTokens(run)
                    }
                    val tokRate = if (run.isHermes) {
                        hermesSnap?.liveTokensPerSecond ?: 0.0
                    } else if (estTokens > 0) {
                        val activeStreamMs = computeActiveStreamMs(run)
                        if (activeStreamMs > 0L) estTokens / (activeStreamMs.coerceAtLeast(100L) / 1000.0) else 0.0
                    } else 0.0
                    if (estTokens > 0 && tokRate > 0.0) {
                        run.lastTokRateFlushMs = nowMs
                        sessionManager?.updateAssistantStreamingState(
                            messageId = msgId,
                            firstTokenMs = effectiveFirstTokenMs,
                            outputTokens = estTokens,
                            tokensPerSecond = tokRate
                        )
                    }
                }
            }
        } else if (showOnScreen) {
            textToDisplay?.let { full ->
                run.lastFlushedStreamLen = full.length
                if (statusText != null && (statusText.isShown || sessionManager == null)) {
                    val cur = statusText.text
                    if (cur.isNotEmpty() && full.startsWith(cur)) {
                        statusText.append(full, cur.length, full.length)
                    } else {
                        statusText.text = full
                    }
                }
            }
        }
    }

    private fun flushPendingActivityEventsOnTerminal(run: ActiveSessionRun) {
        val msgId = run.assistantMessageId ?: return
        var eventsToApply: List<AgentActivityEvent> = emptyList()
        synchronized(run.streamCoalesceLock) {
            if (run.pendingActivityEvents.isNotEmpty()) {
                eventsToApply = run.pendingActivityEvents.values.toList()
                run.pendingActivityEvents.clear()
            }
        }
        if (eventsToApply.isNotEmpty()) {
            for (ev in eventsToApply) {
                sessionManager?.appendOrUpdateActivityEvent(
                    messageId = msgId,
                    event = ev
                )
            }
        }
    }

    private fun flushRunBuffersSync(run: ActiveSessionRun) {
        val msgId = run.assistantMessageId ?: return
        var textToFlush: String? = null
        var toolStatusToFlush: String? = null
        var toolHistoryToFlush: List<String> = emptyList()
        var citationsToFlush: List<CitationItem>? = null
        var eventsToFlush: List<AgentActivityEvent> = emptyList()

        synchronized(run.streamCoalesceLock) {
            if (run.pendingStreamText != null) {
                textToFlush = com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
                    .stripRawToolMarkupForDisplay(run.pendingStreamText!!)
                run.pendingStreamText = null
            }
            if (run.pendingToolStatus != null) {
                toolStatusToFlush = run.pendingToolStatus
                run.pendingToolStatus = null
            }
            if (run.pendingToolHistoryEntries.isNotEmpty()) {
                toolHistoryToFlush = run.pendingToolHistoryEntries.toList()
                run.pendingToolHistoryEntries.clear()
            }
            if (run.pendingCitations != null) {
                citationsToFlush = run.pendingCitations
                run.pendingCitations = null
            }
            if (run.pendingActivityEvents.isNotEmpty()) {
                eventsToFlush = run.pendingActivityEvents.values.toList()
                run.pendingActivityEvents.clear()
            }
        }

        for (ev in eventsToFlush) {
            sessionManager?.appendOrUpdateActivityEvent(messageId = msgId, event = ev, forceNotify = false)
        }
        for (hist in toolHistoryToFlush) {
            sessionManager?.updateAssistantStreamingState(
                messageId = msgId,
                activeToolStatus = hist,
                appendToolStatusToHistory = true
            )
        }
        if (textToFlush != null || toolStatusToFlush != null || citationsToFlush != null) {
            sessionManager?.updateAssistantStreamingState(
                messageId = msgId,
                fullTextSoFar = textToFlush,
                activeToolStatus = toolStatusToFlush,
                citations = citationsToFlush,
                forceNotify = true
            )
        }
    }

    fun flushActiveRunsToDiskSync() {
        for (run in activeRunsBySession.values) {
            flushRunBuffersSync(run)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sessionManager?.flushNow()
        } else {
            sessionManager?.persistAndFlushSync()
        }
    }

    fun interruptAllActiveRunsAndFlushSync() {
        val isMain = Looper.myLooper() == Looper.getMainLooper()
        val runs = activeRunsBySession.values.toList()
        activeRunsBySession.clear()
        ActionPolicyGate.cancelHold()
        for (run in runs) {
            sessionManager?.markSessionRunning(run.sessionId, false)
            run.pendingSteerTexts.clear()
            flushRunBuffersSync(run)
            val acpToCancel = run.acpClient
            if (acpToCancel != null) {
                runCatching { acpToCancel.cancel() }
            }
            val ocToCancel = run.openCodeClient
            if (ocToCancel != null) {
                if (isMain) {
                    runCatching { ocToCancel.cancel() }
                } else {
                    ocToCancel.cancelAndAbortSync(timeoutMs = 700L)
                }
            }
            (run.isolatedAgent as? StreamingToolCapableAgent)?.clearSteeringQueue()
            (run.isolatedAgent as? StreamingToolCapableAgent)?.cancelActiveRequest()
            if (run.isolatedAgent == null && !run.isHermes && !run.isOpenCode) {
                aiAgent.clearSteeringQueue()
                aiAgent.cancelActiveRequest()
            }
            run.job?.cancel()
            resetStreamBuffers(run)
            restorePrimaryModelIfBackupOverride(run)
            val msgId = run.assistantMessageId ?: sessionManager?.beginAssistantMessage(
                providerId = run.providerId,
                providerName = run.providerName,
                modelId = run.modelId,
                initialStatus = null,
                requestStartMs = run.turnRequestStartMs,
                conversationId = run.sessionId
            )?.id
            val reportOnCancel = getRunCompletionReport(run)
            val modsOnCancel = run.inFlightFileMods.values.toList()
            bindTurnCheckpointIfAny(run, reportOnCancel, modsOnCancel)
            msgId?.let { sessionManager?.cancelAssistantMessage(it) }
        }
        if (runs.isEmpty()) {
            aiAgent.cancelActiveRequest()
        }
        if (isMain) {
            sessionManager?.flushNow()
        } else {
            sessionManager?.persistAndFlushSync()
        }
        stopForegroundServiceIfIdle()
    }

    private fun resetStreamBuffers(run: ActiveSessionRun) {
        val jobToCancel: Job?
        synchronized(run.streamCoalesceLock) {
            jobToCancel = run.coalesceTickerJob
            run.coalesceTickerJob = null
            run.pendingStreamText = null
            run.lastFlushedStreamLen = 0
            run.pendingToolStatus = null
            run.pendingToolBannerText = null
            run.pendingToolHistoryEntries.clear()
            run.pendingCitations = null
            run.pendingActivityEvents.clear()
        }
        jobToCancel?.cancel()
    }

    private fun recordStreamTokenTick(run: ActiveSessionRun) {
        val now = System.currentTimeMillis()
        if (run.activeStreamStartMs == 0L) {
            run.activeStreamStartMs = now
        }
        run.activeStreamLastTokenMs = now
    }

    private fun pauseActiveStreamWindow(run: ActiveSessionRun) {
        val start = run.activeStreamStartMs
        if (start > 0L) {
            val end = run.activeStreamLastTokenMs.coerceAtLeast(start)
            run.completedStreamDurationMs += (end - start).coerceAtLeast(25L)
            run.activeStreamStartMs = 0L
            run.activeStreamLastTokenMs = 0L
        }
    }

    private fun computeActiveStreamMs(run: ActiveSessionRun): Long {
        val openMs = if (run.activeStreamStartMs > 0L) {
            (run.activeStreamLastTokenMs - run.activeStreamStartMs).coerceAtLeast(25L)
        } else 0L
        return run.completedStreamDurationMs + openMs
    }

    private fun computeEstimatedOutputTokens(run: ActiveSessionRun): Int {
        val totalChars = run.streamedOutputChars + run.streamedReasoningChars
        return if (totalChars <= 0) 0 else ((totalChars + 3) / 4).coerceAtLeast(1)
    }

    private fun computeFinalTurnMetrics(run: ActiveSessionRun): Triple<Long, Int, Double> {
        val nowMs = System.currentTimeMillis()
        if (run.isHermes) {
            val hermesSnap = com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(appContext)
                .getTurnTelemetrySnapshot(run.sessionId)
            if (hermesSnap != null && hermesSnap.firstUpstreamTokenTtftMs > 0L) {
                run.turnFirstTokenMs = run.turnRequestStartMs + hermesSnap.firstUpstreamTokenTtftMs
            }
            val finalOut = hermesSnap?.totalOutputTokens?.takeIf { it > 0 } ?: computeEstimatedOutputTokens(run)
            val tokPerSec = when {
                hermesSnap != null && hermesSnap.finalTokensPerSecond > 0.0 -> hermesSnap.finalTokensPerSecond
                hermesSnap != null && finalOut > 0 && hermesSnap.activeStreamMs > 0L ->
                    finalOut / (hermesSnap.activeStreamMs.coerceAtLeast(100L) / 1000.0)
                else -> 0.0
            }
            val ttftMs = hermesSnap?.firstUpstreamTokenTtftMs?.takeIf { it > 0L }
                ?: if (run.turnRequestStartMs > 0L && run.turnFirstTokenMs > run.turnRequestStartMs) {
                    run.turnFirstTokenMs - run.turnRequestStartMs
                } else 0L
            val totalLatencyMs = if (run.turnRequestStartMs > 0L) (nowMs - run.turnRequestStartMs).coerceAtLeast(0L) else 0L
            if (finalOut > 0 || totalLatencyMs > 0L) {
                try {
                    com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                        .recordTurnPerformance(ttftMs = ttftMs, tokensPerSecond = tokPerSec, latencyMs = totalLatencyMs)
                } catch (_: Throwable) {}
            }
            return Triple(nowMs, finalOut, tokPerSec)
        }

        val realUsageOut = (run.isolatedAgent as? StreamingToolCapableAgent)?.getLastTokenUsage()?.completionTokens?.takeIf { it > 0 }
            ?: aiAgent.getLastTokenUsage()?.completionTokens?.takeIf { it > 0 }
        val streamEstOut = computeEstimatedOutputTokens(run)
        val finalOut = realUsageOut ?: streamEstOut
        val activeStreamMs = computeActiveStreamMs(run)
        val rateTokens = if (streamEstOut > 0 && finalOut > streamEstOut * 2) streamEstOut else finalOut
        val tokPerSec = if (rateTokens > 0 && activeStreamMs > 0L) {
            rateTokens / (activeStreamMs.coerceAtLeast(100L) / 1000.0)
        } else 0.0
        val ttftMs = if (run.turnRequestStartMs > 0L && run.turnFirstTokenMs > run.turnRequestStartMs) {
            run.turnFirstTokenMs - run.turnRequestStartMs
        } else 0L
        val totalLatencyMs = if (run.turnRequestStartMs > 0L) (nowMs - run.turnRequestStartMs).coerceAtLeast(0L) else 0L
        if (finalOut > 0 || totalLatencyMs > 0L) {
            try {
                com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                    .recordTurnPerformance(ttftMs = ttftMs, tokensPerSecond = tokPerSec, latencyMs = totalLatencyMs)
            } catch (_: Throwable) {}
        }
        return Triple(nowMs, finalOut, tokPerSec)
    }

    private fun restorePrimaryModelIfBackupOverride(run: ActiveSessionRun?) {
        if (run == null || !run.isBackupOverride) return
        val prevProv = run.savedPrimaryProviderId
        val prevModel = run.savedPrimaryModelId
        run.isBackupOverride = false
        run.savedPrimaryProviderId = null
        run.savedPrimaryModelId = null
        try {
            val agents = com.tom.rv2ide.artificial.agents.Agents(appContext)
            if (!prevProv.isNullOrBlank()) {
                agents.setProvider(prevProv)
                aiAgent.setProvider(prevProv)
            }
            if (!prevModel.isNullOrBlank()) {
                agents.setAgent(prevModel)
            }
            aiAgent.reinitializeWithSelectedModel()
        } catch (_: Throwable) {}
    }

    fun executeBackupContinuation(
        backupProviderId: String,
        backupModelId: String,
        continuationPrompt: String
    ) {
        val targetSessionId = currentDisplayedSessionId ?: sessionManager?.getActiveConversation()?.id
        val prevRun = targetSessionId?.let { activeRunsBySession[it] }
        val agents = com.tom.rv2ide.artificial.agents.Agents(appContext)
        val savedProv = agents.getProvider()
        val savedModel = agents.getAgent()
        agents.setProvider(backupProviderId)
        agents.setAgent(backupModelId)
        aiAgent.setProvider(backupProviderId)
        aiAgent.reinitializeWithSelectedModel()
        val handoff = sessionManager?.getTaskHandoffState(conversationId = targetSessionId)?.formatCompactBlock().orEmpty()
        val promptToRun = buildString {
            appendLine("Continue the previous task seamlessly from where the prior model stopped.")
            if (handoff.isNotBlank()) {
                appendLine()
                appendLine(handoff)
            }
            if (continuationPrompt.isNotBlank()) {
                appendLine()
                appendLine("Original user request:")
                append(continuationPrompt)
            }
        }.trim()
        execute(
            userRequest = promptToRun,
            explicitWebSearch = prevRun?.explicitWebSearch ?: false,
            appendUserTurn = false,
            overrideModelId = backupModelId,
            keepBackupOverride = true,
            llmContextPrefix = prevRun?.submittedAttachmentContext,
            targetSessionId = targetSessionId,
            backupSavedPrimary = savedProv to savedModel
        )
    }

    private fun maybeNotifyBackupFailover(run: ActiveSessionRun, errorMessage: String) {
        if (run.isBackupOverride || !isDisplayed(run.sessionId)) return
        val lower = errorMessage.lowercase()
        val isFailoverTrigger = com.tom.rv2ide.artificial.tools.ToolOrchestrator.isExternalBlockerMessage(errorMessage) ||
            lower.contains("429") ||
            lower.contains("quota") ||
            lower.contains("rate limit") ||
            lower.contains("502") ||
            lower.contains("503") ||
            lower.contains("504") ||
            lower.contains("overloaded") ||
            lower.contains("timeout") ||
            lower.contains("unavailable") ||
            lower.contains("connection")
        if (!isFailoverTrigger) return
        val backup = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getBackupModel(appContext) ?: return
        if (backup.first.equals(run.providerId, ignoreCase = true) && backup.second.equals(run.modelId, ignoreCase = true)) {
            return
        }
        val primaryLabel = run.modelId.ifBlank { run.providerName }
        onBackupFailoverAvailable?.invoke(
            primaryLabel,
            backup.first,
            backup.second,
            errorMessage,
            run.submittedUserRequest
        )
    }

    fun execute(
        userRequest: String,
        explicitWebSearch: Boolean = false,
        appendUserTurn: Boolean = true,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        overrideModelId: String? = null,
        keepBackupOverride: Boolean = false,
        llmContextPrefix: String? = null,
        attachedMentions: List<com.tom.rv2ide.artificial.chat.AttachedMentionRef> = emptyList(),
        targetSessionId: String? = null,
        backupSavedPrimary: Pair<String, String>? = null
    ) {
        val resolvedSessionId = targetSessionId
            ?: currentDisplayedSessionId?.takeIf { it.isNotBlank() }
            ?: sessionManager?.getActiveConversation()?.id
            ?: "default"
        currentDisplayedSessionId = resolvedSessionId

        // Cancel ONLY any prior active run in this exact session (never touch other chats!)
        activeRunsBySession.remove(resolvedSessionId)?.let { prev ->
            prev.acpClient?.cancel()
            prev.openCodeClient?.cancel()
            (prev.isolatedAgent as? StreamingToolCapableAgent)?.cancelActiveRequest()
            prev.job?.cancel()
            resetStreamBuffers(prev)
            restorePrimaryModelIfBackupOverride(prev)
            prev.assistantMessageId?.let { prevMsgId ->
                sessionManager?.cancelAssistantMessage(prevMsgId)
            }
        }

        val normalizedRequest = com.tom.rv2ide.ui.MarkdownAutoListController.normalizeForAi(userRequest)
        val reqId = requestSeq.incrementAndGet()
        val providerId = aiAgent.getCurrentProviderId()
        val providerName = aiAgent.getCurrentProviderName()
        val modelId = overrideModelId?.takeIf { it.isNotBlank() } ?: (getActiveModelId?.invoke() ?: "")
        val isOpenCodeLocked = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isOpenCodeProviderOrModel(providerId, modelId)
        val isolated = if (isOpenCodeLocked) null else aiAgent.createIsolatedAgent(providerId)

        val userCreatedAtMs = System.currentTimeMillis()
        val userMsg = if (appendUserTurn) {
            sessionManager?.appendUserMessage(
                content = normalizedRequest,
                providerId = providerId,
                providerName = providerName,
                modelId = modelId,
                imageBase64 = imageBase64,
                imageMimeType = imageMimeType,
                attachedMentions = attachedMentions,
                conversationId = resolvedSessionId
            )
        } else {
            null
        }
        val resolvedUserMsgId = userMsg?.id ?: sessionManager?.getConversation(resolvedSessionId)
            ?.messages
            ?.lastOrNull { it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER }
            ?.id

        val turnStartMs = maxOf(System.currentTimeMillis(), (userMsg?.timestamp ?: userCreatedAtMs) + 1L)
        val run = ActiveSessionRun(
            sessionId = resolvedSessionId,
            reqId = reqId,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            isolatedAgent = isolated,
            explicitWebSearch = explicitWebSearch,
            submittedUserRequest = normalizedRequest,
            submittedAttachmentContext = llmContextPrefix,
            submittedImageBase64 = imageBase64,
            submittedImageMimeType = imageMimeType,
            turnRequestStartMs = turnStartMs,
            isBackupOverride = keepBackupOverride,
            savedPrimaryProviderId = backupSavedPrimary?.first,
            savedPrimaryModelId = backupSavedPrimary?.second
        )
        run.userMessageId = resolvedUserMsgId
        activeRunsBySession[resolvedSessionId] = run
        sessionManager?.markSessionRunning(resolvedSessionId, true)

        val placeholder = sessionManager?.beginAssistantMessage(
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            initialStatus = "Analyzing your request...",
            requestStartMs = run.turnRequestStartMs,
            conversationId = resolvedSessionId
        )
        run.assistantMessageId = placeholder?.id

        val terminalCallbackDispatched = AtomicBoolean(false)
        ActionPolicyGate.initForegroundTracking(appContext)
        AgentExecutionService.onStopRequestedListener = { cancel() }
        val convEngineType = if (isOpenCodeLocked) {
            sessionManager?.setConversationEngine(resolvedSessionId, com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE)
            com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE
        } else {
            sessionManager?.getConversationEngine(resolvedSessionId)
                ?: com.tom.rv2ide.artificial.chat.AgentEngineType.CURSED
        }
        com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentTurnStarted(convEngineType)
        val engineTag = when (convEngineType) {
            com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES -> "CURSED ACS · Hermes working..."
            com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE -> "CURSED ACS · OpenCode working..."
            else -> "CURSED ACS · Agent working..."
        }
        AgentExecutionService.start(appContext, engineTag)

        run.job = lifecycleScope.launch {
            try {
                withContext(Dispatchers.Main) {
                    if (!isRunStillActive(run)) return@withContext
                    if (isDisplayed(run.sessionId)) {
                        setRunningUiState("Analyzing your request...")
                    }
                }

                if (!isRunStillActive(run)) return@launch
                executeAIRequest(run, terminalCallbackDispatched)
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main + NonCancellable) {
                    if (activeRunsBySession.remove(run.sessionId, run)) {
                        sessionManager?.markSessionRunning(run.sessionId, false)
                        flushRunBuffersSync(run)
                        resetStreamBuffers(run)
                        val rep = getRunCompletionReport(run)
                        val mods = run.inFlightFileMods.values.toList()
                        bindTurnCheckpointIfAny(run, rep, mods)
                        if (e is TimeoutCancellationException) {
                            val timeoutMsg = e.message?.takeIf { it.isNotBlank() } ?: "Request timed out"
                            run.assistantMessageId?.let { msgId ->
                                sessionManager?.failAssistantMessage(
                                    messageId = msgId,
                                    errorMessage = timeoutMsg,
                                    fileModifications = mods,
                                    completionReport = rep
                                )
                            }
                            if (isDisplayed(run.sessionId)) {
                                statusText?.text = timeoutMsg
                            }
                        } else {
                            run.assistantMessageId?.let { msgId ->
                                sessionManager?.cancelAssistantMessage(msgId)
                            }
                        }
                        sessionManager?.persistAndFlushSync()
                        if (isDisplayed(run.sessionId)) {
                            setIdleUiState()
                        }
                        stopForegroundServiceIfIdle()
                    }
                }
            } catch (e: Exception) {
                val err = e.message.orEmpty().lowercase()
                val isOpenCodeProv = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isOpenCodeProviderOrModel(run.providerId, run.modelId)
                val isQuotaError = err.contains("quota") || err.contains("rate limit") || err.contains("429") ||
                    err.contains("402") || err.contains("credit") || err.contains("balance") ||
                    err.contains("free-models-per-day") || err.contains("resource_exhausted") ||
                    (isOpenCodeProv && com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isFreeTierOrQuotaLimitError(e.message, isOpenCodeContext = true))
                if (isQuotaError && isRunStillActive(run)) {
                    val ctx = appContext
                    val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctx)
                    val currentAcc = registry.getActiveAccount(run.providerId)
                    if (currentAcc != null) {
                        val nextAcc = if (isOpenCodeProv) {
                            // Never stamp cooldown/exhaustion lockouts on OpenCode accounts.
                            registry.getAccounts(run.providerId).firstOrNull {
                                it.id != currentAcc.id && it.status != com.tom.rv2ide.artificial.auth.OAuthAccountStatus.EXPIRED
                            }
                        } else {
                            registry.rotateToNextHealthyAccount(
                                provider = run.providerId,
                                failingAccountId = currentAcc.id,
                                isExhausted = err.contains("quota") || err.contains("402") || err.contains("credit"),
                                cooldownSeconds = 120L,
                                confirmedExhaustion = false
                            ).second
                        }
                        if (nextAcc != null && nextAcc.accessToken.isNotBlank() && nextAcc.id != currentAcc.id) {
                            val rawNext = nextAcc.email.ifBlank { "Fallback Account" }
                            val masked = if (rawNext.contains("@")) com.tom.rv2ide.artificial.auth.EmailMasker.maskEmail(rawNext, hidden = true) else rawNext
                            if (isOpenCodeProv) {
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    runCatching {
                                        android.widget.Toast.makeText(ctx, "Switched OpenCode account to $masked", android.widget.Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            withContext(Dispatchers.Main) {
                                if (isRunStillActive(run) && isDisplayed(run.sessionId)) {
                                    toolStatusBanner?.text = "Switching to $masked..."
                                    statusText?.text = "Switching to fallback account $masked..."
                                }
                            }
                            if (!isOpenCodeProv) {
                                com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, run.providerId, nextAcc.accessToken)
                                run.isolatedAgent?.reinitializeWithNewModel(nextAcc.accessToken, ctx)
                            }
                            try {
                                terminalCallbackDispatched.set(false)
                                executeAIRequest(run, terminalCallbackDispatched)
                                return@launch
                            } catch (retryEx: Exception) {
                                if (retryEx is CancellationException) throw retryEx
                            }
                        }
                    } else if (isOpenCodeProv) {
                        val ocAuth = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(ctx)
                        val (_, nextCred) = ocAuth.rotateToNextHealthyCredential(
                            isExhausted = false,
                            modelId = run.modelId,
                            workspaceDir = resolveLiveProjectRoot()
                        )
                        if (nextCred != null) {
                            val rawNext = nextCred.email.ifBlank { nextCred.label }
                            val masked = if (rawNext.contains("@")) com.tom.rv2ide.artificial.auth.EmailMasker.maskEmail(rawNext, hidden = true) else rawNext
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    android.widget.Toast.makeText(ctx, "Switched OpenCode account to $masked", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                            try {
                                terminalCallbackDispatched.set(false)
                                executeAIRequest(run, terminalCallbackDispatched)
                                return@launch
                            } catch (retryEx: Exception) {
                                if (retryEx is CancellationException) throw retryEx
                            }
                        }
                    }
                }
                withContext(Dispatchers.Main + NonCancellable) {
                    if (activeRunsBySession.remove(run.sessionId, run)) {
                        sessionManager?.markSessionRunning(run.sessionId, false)
                        resetStreamBuffers(run)
                        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics(run)
                        val wasBackup = run.isBackupOverride
                        restorePrimaryModelIfBackupOverride(run)
                        val rep = getRunCompletionReport(run)
                        val mods = run.inFlightFileMods.values.toList()
                        bindTurnCheckpointIfAny(run, rep, mods)
                        val errText = e.message ?: "Unexpected error"
                        run.assistantMessageId?.let { msgId ->
                            sessionManager?.failAssistantMessage(
                                messageId = msgId,
                                errorMessage = errText,
                                fileModifications = mods,
                                completionReport = rep,
                                requestStartMs = run.turnRequestStartMs,
                                firstTokenMs = run.turnFirstTokenMs,
                                completionMs = compMs,
                                outputTokens = finalOut,
                                tokensPerSecond = tokPerSec
                            )
                        }
                        if (isDisplayed(run.sessionId)) {
                            setIdleUiState()
                            statusText?.text = errText
                            if (!wasBackup) {
                                maybeNotifyBackupFailover(run, errText)
                            }
                        }
                        stopForegroundServiceIfIdle()
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (!terminalCallbackDispatched.get() && isRunStillActive(run)) {
                        withContext(Dispatchers.Main) {
                            if (activeRunsBySession.remove(run.sessionId, run)) {
                                sessionManager?.markSessionRunning(run.sessionId, false)
                                flushRunBuffersSync(run)
                                resetStreamBuffers(run)
                                run.assistantMessageId?.let { msgId ->
                                    sessionManager?.cancelAssistantMessage(msgId)
                                }
                                sessionManager?.persistAndFlushSync()
                                if (isDisplayed(run.sessionId)) {
                                    setIdleUiState()
                                }
                            }
                        }
                    }
                    stopForegroundServiceIfIdle()
                }
            }
        }
    }

    private fun stopForegroundServiceIfIdle() {
        if (activeRunsBySession.values.none { it.job?.isActive == true }) {
            AgentExecutionService.stop(appContext)
        }
    }

    private fun maybePostCompletionAlert(title: String, body: String) {
        if (!ActionPolicyGate.isAppInForeground(appContext)) {
            AgentExecutionService.postCompletionNotification(appContext, title, body)
        }
    }

    private fun getRunCompletionReport(run: ActiveSessionRun): AgentCompletionReport? {
        return run.hermesCompletionReport
            ?: (run.isolatedAgent as? StreamingToolCapableAgent)?.getLastCompletionReport()
            ?: aiAgent.getLastCompletionReport()
    }

    private fun getRunCitations(run: ActiveSessionRun): List<CitationItem> {
        return (run.isolatedAgent as? StreamingToolCapableAgent)?.getLastCitations()
            ?: aiAgent.getLastCitations()
    }

    private fun resolveLiveProjectRoot(): File? {
        return runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.utils.ProjectHelper.getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()
    }

    private suspend fun executeAIRequest(
        run: ActiveSessionRun,
        terminalCallbackDispatched: AtomicBoolean
    ) {
        val activeEditorFile = getCurrentFile()
        val problemRegistry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
        if (problemRegistry.getActiveEditorFile()?.absolutePath != activeEditorFile?.absolutePath) {
            problemRegistry.setActiveEditorFile(activeEditorFile)
        }
        val isOpenCodeForced = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isOpenCodeProviderOrModel(run.providerId, run.modelId)
        val engine = if (isOpenCodeForced) {
            sessionManager?.setConversationEngine(run.sessionId, com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE)
            com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE
        } else {
            sessionManager?.getConversationEngine(run.sessionId)
                ?: com.tom.rv2ide.artificial.chat.AgentEngineType.CURSED
        }

        val projectRoot = resolveLiveProjectRoot()
        if (projectRoot != null && projectRoot.exists() && projectRoot.isDirectory) {
            val turnId = run.userMessageId?.takeIf { it.isNotBlank() } ?: "${run.sessionId}_${run.reqId}"
            val captured = runCatching {
                com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.captureBeforeTurn(
                    workspaceRoot = projectRoot,
                    turnId = turnId,
                    engine = engine.name,
                    promptPreview = run.submittedUserRequest
                )
            }.getOrNull()
            if (captured != null) {
                run.shadowTurnId = turnId
                com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.bindActiveShadowTurn(projectRoot, turnId)
            }
        }

        // Hard runtime guard: OpenCode / Zen models ALWAYS dispatch to native OpenCodeClient, never CURSED (46 tools) or Hermes.
        if (isOpenCodeForced || engine == com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE) {
            executeOpenCodeRequest(run, terminalCallbackDispatched)
            return
        }
        if (engine == com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES) {
            executeHermesRequest(run, terminalCallbackDispatched)
            return
        }
        val cursedCallback = object : AIAgentManager.AIAgentCallback {
                override fun onProcessing(message: String) {
                    if (!isRunStillActive(run)) return
                    pauseActiveStreamWindow(run)
                    AgentExecutionService.updateProgress(appContext, message)
                    run.lastToolBannerSnapshot = message
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingToolBannerText = message
                        run.pendingToolStatus = message
                    }
                    ensureCoalesceTicker(run)
                }

                override fun onToolStatus(statusMessage: String) {
                    if (!isRunStillActive(run)) return
                    pauseActiveStreamWindow(run)
                    val lowerStatus = statusMessage.lowercase()
                    val isRetryOrWaitStatus = lowerStatus.contains("rate limit") ||
                        lowerStatus.contains("retrying") ||
                        lowerStatus.contains("retry") ||
                        lowerStatus.contains("http 429") ||
                        lowerStatus.contains("cooldown") ||
                        lowerStatus.contains("rotated to")
                    if (isRetryOrWaitStatus) {
                        if (run.retrySleepStartedMs == 0L) {
                            run.retrySleepStartedMs = System.currentTimeMillis()
                        }
                    } else if (run.retrySleepStartedMs > 0L) {
                        run.accumulatedRetrySleepMs += (System.currentTimeMillis() - run.retrySleepStartedMs).coerceAtLeast(0L)
                        run.retrySleepStartedMs = 0L
                    }
                    AgentExecutionService.updateProgress(appContext, statusMessage)
                    run.lastToolBannerSnapshot = "🔎 $statusMessage"
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingToolBannerText = "🔎 $statusMessage"
                        run.pendingToolStatus = statusMessage
                        if (run.pendingToolHistoryEntries.lastOrNull() != statusMessage) {
                            run.pendingToolHistoryEntries.add(statusMessage)
                        }
                    }
                    ensureCoalesceTicker(run)
                }

                override fun onStreamTextDelta(delta: String, fullTextSoFar: String) {
                    if (!isRunStillActive(run)) return
                    if (run.retrySleepStartedMs > 0L) {
                        run.accumulatedRetrySleepMs += (System.currentTimeMillis() - run.retrySleepStartedMs).coerceAtLeast(0L)
                        run.retrySleepStartedMs = 0L
                    }
                    if (run.turnFirstTokenMs == 0L && (delta.isNotEmpty() || fullTextSoFar.isNotEmpty())) {
                        run.turnFirstTokenMs = System.currentTimeMillis()
                    }
                    if (delta.isNotEmpty() || fullTextSoFar.isNotEmpty()) {
                        recordStreamTokenTick(run)
                    }
                    run.streamedOutputChars = maxOf(run.streamedOutputChars + delta.length, fullTextSoFar.length)
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingStreamText = fullTextSoFar
                    }
                    ensureCoalesceTicker(run)
                }

                override fun onCitationsUpdated(citations: List<CitationItem>) {
                    if (!isRunStillActive(run)) return
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingCitations = citations
                    }
                    ensureCoalesceTicker(run)
                }

                override fun onActivityEvent(event: AgentActivityEvent) {
                    if (!isRunStillActive(run)) return
                    if (event.eventType == ActivityEventType.THINKING && !event.content.isNullOrBlank()) {
                        if (run.retrySleepStartedMs > 0L) {
                            run.accumulatedRetrySleepMs += (System.currentTimeMillis() - run.retrySleepStartedMs).coerceAtLeast(0L)
                            run.retrySleepStartedMs = 0L
                        }
                        if (run.turnFirstTokenMs == 0L) {
                            run.turnFirstTokenMs = System.currentTimeMillis()
                        }
                        recordStreamTokenTick(run)
                        val prevLen = run.reasoningCharsByEventId.put(event.id, event.content.length) ?: 0
                        if (event.content.length > prevLen) {
                            run.streamedReasoningChars += (event.content.length - prevLen)
                        }
                    } else if (event.eventType != ActivityEventType.THINKING) {
                        pauseActiveStreamWindow(run)
                    }
                    if (event.status == ActivityEventStatus.FAILED &&
                        event.eventType != ActivityEventType.THINKING &&
                        run.failedEventIdsInTurn.add(event.id)
                    ) {
                        try {
                            com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                                .recordToolFailure()
                        } catch (_: Throwable) {}
                    }
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingActivityEvents[event.id] = event
                    }
                    ensureCoalesceTicker(run)
                }

                override fun onSteeringApplied(instructions: List<String>) {
                    if (!isRunStillActive(run)) return
                    for (inst in instructions) {
                        run.pendingSteerTexts.remove(inst)
                    }
                    val remaining = run.pendingSteerTexts.toList()
                    if (isDisplayed(run.sessionId)) {
                        runOnMain {
                            if (isDisplayed(run.sessionId)) {
                                onSteeringQueueChanged?.invoke(remaining)
                                onSteeringConsumed?.invoke(instructions)
                            }
                        }
                    }
                }

                override fun onContextCompacted(
                    beforePct: Int,
                    afterPct: Int,
                    beforeTokens: Int,
                    afterTokens: Int,
                    notice: String
                ) {
                    if (!isRunStillActive(run)) return
                    runOnMain {
                        if (!isRunStillActive(run)) return@runOnMain
                        sessionManager?.recordAutoCompaction(
                            notice = notice,
                            afterTokens = afterTokens,
                            conversationId = run.sessionId
                        )
                        if (isDisplayed(run.sessionId)) {
                            onContextCompacted?.invoke(beforePct, afterPct, beforeTokens, afterTokens, notice)
                        }
                    }
                }

                override fun onFileModifying(filePath: String, fileName: String) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(filePath)) return
                    AgentExecutionService.updateProgress(appContext, "Writing $fileName...")
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!isRunStillActive(run)) return@launch
                        if (isDisplayed(run.sessionId)) {
                            if (fileModificationList?.visibility == View.GONE) {
                                fileModificationList.visibility = View.VISIBLE
                            }
                            fileModificationAdapter?.addItem(fileName)
                        }
                        run.inFlightFileMods[filePath] = ChatFileModification(
                            filePath = filePath,
                            fileName = fileName,
                            isNewFile = false,
                            success = true,
                            statusMessage = "Writing…"
                        )
                        run.assistantMessageId?.let { msgId ->
                            sessionManager?.updateAssistantStreamingState(
                                messageId = msgId,
                                activeToolStatus = "Writing $fileName…",
                                fileModifications = run.inFlightFileMods.values.toList()
                            )
                            val event = AgentActivityEvent(
                                id = "file_write_${File(filePath).name}",
                                eventType = ActivityEventType.FILE_WRITE,
                                title = "Modifying $fileName",
                                subtitle = filePath,
                                filePath = filePath,
                                status = ActivityEventStatus.RUNNING,
                                timestamp = System.currentTimeMillis()
                            )
                            sessionManager?.appendOrUpdateActivityEvent(msgId, event)
                        }
                    }
                }

                override fun onFileModified(filePath: String, fileName: String, success: Boolean) {
                    if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(filePath)) return
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!isRunStillActive(run)) return@launch
                        if (isDisplayed(run.sessionId)) {
                            fileModificationAdapter?.updateItemStatus(fileName, success)
                        }
                        run.inFlightFileMods[filePath] = ChatFileModification(
                            filePath = filePath,
                            fileName = fileName,
                            isNewFile = false,
                            success = success,
                            statusMessage = if (success) "Modified" else "Failed"
                        )
                        run.assistantMessageId?.let { msgId ->
                            sessionManager?.updateAssistantStreamingState(
                                messageId = msgId,
                                fileModifications = run.inFlightFileMods.values.toList()
                            )
                            val event = AgentActivityEvent(
                                id = "file_write_${File(filePath).name}",
                                eventType = ActivityEventType.FILE_WRITE,
                                title = if (success) "Modified $fileName" else "Failed to modify $fileName",
                                subtitle = filePath,
                                filePath = filePath,
                                status = if (success) ActivityEventStatus.COMPLETED else ActivityEventStatus.FAILED,
                                timestamp = System.currentTimeMillis()
                            )
                            sessionManager?.appendOrUpdateActivityEvent(msgId, event)
                        }

                        if (getCurrentFile()?.name == fileName && success) {
                            refreshEditor()
                        }
                    }
                }

                override fun onSuccess(
                    response: String,
                    modifications: List<AIAgentManager.ModificationResult>,
                    summary: AIAgentManager.ModificationSummary
                ) {
                    if (!isRunStillActive(run)) return
                    terminalCallbackDispatched.set(true)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (activeRunsBySession.remove(run.sessionId, run)) {
                            sessionManager?.markSessionRunning(run.sessionId, false)
                            handleSuccess(run, response, modifications, summary)
                        }
                    }
                }

                override fun onTextResponse(
                    response: String,
                    summary: AIAgentManager.ModificationSummary
                ) {
                    if (!isRunStillActive(run)) return
                    terminalCallbackDispatched.set(true)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (activeRunsBySession.remove(run.sessionId, run)) {
                            sessionManager?.markSessionRunning(run.sessionId, false)
                            handleTextResponse(run, response)
                        }
                    }
                }

                override fun onError(message: String) {
                    if (!isRunStillActive(run)) return
                    terminalCallbackDispatched.set(true)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (activeRunsBySession.remove(run.sessionId, run)) {
                            sessionManager?.markSessionRunning(run.sessionId, false)
                            handleError(run, message)
                        }
                    }
                }

                override fun onRetry(attemptNumber: Int, message: String) {
                    if (!isRunStillActive(run)) return
                    pauseActiveStreamWindow(run)
                    if (run.retrySleepStartedMs == 0L) {
                        run.retrySleepStartedMs = System.currentTimeMillis()
                    }
                    AgentExecutionService.updateProgress(appContext, "Retry #$attemptNumber: $message")
                    val retryStatus = "Retry #$attemptNumber: $message"
                    run.lastToolBannerSnapshot = "🔄 $retryStatus"
                    synchronized(run.streamCoalesceLock) {
                        if (!isRunStillActive(run)) return
                        run.pendingToolBannerText = "🔄 $retryStatus"
                        run.pendingToolStatus = retryStatus
                        if (run.pendingToolHistoryEntries.lastOrNull() != retryStatus) {
                            run.pendingToolHistoryEntries.add(retryStatus)
                        }
                    }
                    ensureCoalesceTicker(run)
                }
            }
        val (cursedAttachCtx, _, _) = prepareImageOrVisionBridge(run, cursedCallback, forceVisionBridge = false, isOpenCodeEngine = false)
        aiAgent.executeRequest(
            userRequest = run.submittedUserRequest,
            explicitWebSearch = run.explicitWebSearch,
            attachmentContext = cursedAttachCtx,
            sessionId = run.sessionId,
            isolatedAgent = run.isolatedAgent,
            overrideModelId = run.modelId.takeIf { it.isNotBlank() },
            callback = cursedCallback
        )
    }

    private fun handleSuccess(
        run: ActiveSessionRun,
        response: String,
        modifications: List<AIAgentManager.ModificationResult>,
        summary: AIAgentManager.ModificationSummary
    ) {
        val visibleModifications = modifications.filterNot {
            com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it.filePath)
        }
        val showOnScreen = isDisplayed(run.sessionId)
        if (showOnScreen) {
            statusText?.text = "Operation completed"
            summaryText?.text = buildSummaryText(summary)
            summaryCard?.visibility = if (visibleModifications.isNotEmpty()) View.VISIBLE else View.GONE
        }

        val rawReport = getRunCompletionReport(run)
        val report = rawReport?.let { r ->
            val filteredFiles = r.filesModified.filterNot {
                com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it)
            }
            if (filteredFiles.size == r.filesModified.size) r
            else r.copy(
                filesModified = filteredFiles,
                rollbackSessionId = if (filteredFiles.isNotEmpty()) r.rollbackSessionId else null
            )
        }
        val quickMods = visibleModifications.map { mod ->
            val fileObj = File(mod.filePath)
            val cached = run.inFlightFileMods[mod.filePath]
            ChatFileModification(
                filePath = mod.filePath,
                fileName = fileObj.name,
                isNewFile = mod.isNewFile || cached?.isNewFile == true,
                success = mod.success,
                statusMessage = if (mod.success) (if (mod.isNewFile) "Created" else "Modified") else "Failed",
                linesAdded = cached?.linesAdded ?: 0,
                linesRemoved = cached?.linesRemoved ?: 0,
                unifiedDiff = cached?.unifiedDiff
            )
        }

        flushPendingActivityEventsOnTerminal(run)
        resetStreamBuffers(run)
        resumeWatchdogJobs.remove(run.reqId)?.cancel()
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics(run)
        restorePrimaryModelIfBackupOverride(run)

        val safeResponse = response.ifBlank {
            if (visibleModifications.isNotEmpty()) {
                val names = visibleModifications.take(6).joinToString(", ") { File(it.filePath).name }
                "Done — updated ${visibleModifications.size} file${if (visibleModifications.size == 1) "" else "s"}: $names."
            } else {
                "No changes applied — model returned an empty response without executing any tool calls."
            }
        }
        run.assistantMessageId?.let { msgId ->
            sessionManager?.completeAssistantMessage(
                messageId = msgId,
                finalModelText = safeResponse,
                citations = getRunCitations(run),
                fileModifications = quickMods,
                completionReport = report,
                requestStartMs = run.turnRequestStartMs,
                firstTokenMs = run.turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(run, report, quickMods)
            triggerAiAutoRenamingIfEligible(run)

            if (visibleModifications.isNotEmpty()) {
                val rollbackId = report?.rollbackSessionId
                val sid = run.sessionId
                lifecycleScope.launch(Dispatchers.IO) {
                    val computedMods = kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                        enrichFileModificationsWithDiffs(visibleModifications, rollbackId)
                    } ?: return@launch
                    val hasRichDiffs = computedMods.any {
                        it.linesAdded > 0 || it.linesRemoved > 0 || !it.unifiedDiff.isNullOrBlank()
                    }
                    if (!hasRichDiffs && computedMods == quickMods) return@launch
                    withContext(Dispatchers.Main) {
                        val sm = sessionManager ?: return@withContext
                        val conv = sm.getConversation(sid) ?: return@withContext
                        var updated = false
                        val newMsgs = conv.messages.map { m ->
                            if (m.id == msgId) {
                                updated = true
                                m.copy(fileModifications = computedMods)
                            } else {
                                m
                            }
                        }
                        if (updated) {
                            sm.updateConversationMessages(sid, newMsgs)
                            onMessageDiffCardUpdated?.invoke(sid, msgId)
                        }
                    }
                }
            }
        }

        if (showOnScreen && visibleModifications.isNotEmpty()) {
            val firstMod = visibleModifications.first()
            val file = File(firstMod.filePath)
            if (file.exists()) {
                onFileOpen(file.name)
            }
        }

        if (showOnScreen) {
            setIdleUiState()
        }
        stopForegroundServiceIfIdle()
        val count = visibleModifications.size
        val alertBody = if (count > 0) {
            "Done ($count file${if (count == 1) "" else "s"} changed)"
        } else {
            "Done"
        }
        maybePostCompletionAlert("CURSED ACS · $alertBody", safeResponse.take(140))
        dispatchNextQueuedSteeringIfAny(run)
    }

    private fun enrichFileModificationsWithDiffs(
        modifications: List<AIAgentManager.ModificationResult>,
        rollbackSessionId: String?
    ): List<ChatFileModification> {
        val projectRoot = try {
            com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        } catch (_: Throwable) {
            null
        }
        val journal = if (!rollbackSessionId.isNullOrBlank()) {
            com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.getJournal(rollbackSessionId, projectRoot)
        } else {
            null
        }
        val entries = journal?.entries?.values?.toList().orEmpty()
        return modifications.filterNot { mod ->
            com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(mod.filePath)
        }.map { mod ->
            val fileObj = File(mod.filePath)
            val normPath = mod.filePath.replace('\\', '/')
            val canonicalMod = runCatching { fileObj.canonicalPath.replace('\\', '/') }.getOrDefault(normPath)
            val journalEntry = entries.firstOrNull { entry ->
                val rel = entry.relativePath.replace('\\', '/')
                val canon = entry.canonicalPath.replace('\\', '/')
                rel == normPath || canon == normPath || canon == canonicalMod || normPath.endsWith("/$rel")
            } ?: entries.filter { File(it.relativePath).name == fileObj.name }.singleOrNull()
            if (journalEntry != null &&
                (journalEntry.originalContent?.length ?: 0) <= 262_144 &&
                (journalEntry.latestWrittenContent?.length ?: 0) <= 262_144
            ) {
                val diff = com.tom.rv2ide.artificial.diff.DiffEngine.computeDiff(
                    relativePath = journalEntry.relativePath,
                    originalContent = journalEntry.originalContent,
                    newContent = journalEntry.latestWrittenContent
                )
                ChatFileModification(
                    filePath = mod.filePath,
                    fileName = fileObj.name,
                    isNewFile = journalEntry.operation == com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED,
                    success = mod.success,
                    statusMessage = if (mod.success) (if (journalEntry.operation == com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED) "Created" else "Modified") else "Failed",
                    linesAdded = diff.linesAdded,
                    linesRemoved = diff.linesRemoved,
                    unifiedDiff = diff.toUnifiedDiff().take(12_000)
                )
            } else {
                ChatFileModification(
                    filePath = mod.filePath,
                    fileName = fileObj.name,
                    isNewFile = mod.isNewFile,
                    success = mod.success,
                    statusMessage = if (mod.success) (if (mod.isNewFile) "Created" else "Modified") else "Failed"
                )
            }
        }
    }

    private fun dispatchNextQueuedSteeringIfAny(run: ActiveSessionRun) {
        if (run.pendingSteerTexts.isNotEmpty()) {
            val queued = run.pendingSteerTexts.toList()
            run.pendingSteerTexts.clear()
            (run.isolatedAgent as? StreamingToolCapableAgent)?.clearSteeringQueue()
            if (isDisplayed(run.sessionId)) {
                onSteeringQueueChanged?.invoke(emptyList())
            }
            val combined = queued.joinToString("\n\n").trim()
            if (combined.isNotEmpty()) {
                execute(
                    userRequest = combined,
                    explicitWebSearch = run.explicitWebSearch,
                    appendUserTurn = true,
                    targetSessionId = run.sessionId
                )
                return
            }
        }
        // Auto-dispatch next prompt from persistent per-session queue after a 250ms settle delay.
        // Delay BEFORE dequeuing so FIFO head is never re-ordered if a concurrent Steer arrives.
        if (messageQueueManager.peekAll(run.sessionId).isEmpty()) return
        lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(250L)
            if (isSessionGenerating(run.sessionId)) {
                return@launch
            }
            val nextQueued = messageQueueManager.dequeueNext(run.sessionId) ?: return@launch
            onMessageQueueChanged?.invoke(run.sessionId, messageQueueManager.peekAll(run.sessionId))
            execute(
                userRequest = nextQueued,
                explicitWebSearch = false,
                appendUserTurn = true,
                targetSessionId = run.sessionId
            )
        }
    }

    private fun handleTextResponse(run: ActiveSessionRun, response: String) {
        val showOnScreen = isDisplayed(run.sessionId)
        if (showOnScreen) {
            statusText?.text = response
            summaryCard?.visibility = View.GONE
            fileModificationList?.visibility = View.GONE
        }

        flushPendingActivityEventsOnTerminal(run)
        resetStreamBuffers(run)
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics(run)
        restorePrimaryModelIfBackupOverride(run)

        val safeResponse = response.ifBlank {
            "No changes applied — model returned an empty response without executing any tool calls."
        }
        val report = getRunCompletionReport(run)
        run.assistantMessageId?.let { msgId ->
            sessionManager?.completeAssistantMessage(
                messageId = msgId,
                finalModelText = safeResponse,
                citations = getRunCitations(run),
                fileModifications = emptyList(),
                completionReport = report,
                requestStartMs = run.turnRequestStartMs,
                firstTokenMs = run.turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(run, report, emptyList())
            triggerAiAutoRenamingIfEligible(run)
        }
        if (showOnScreen) {
            setIdleUiState()
        }
        stopForegroundServiceIfIdle()
        maybePostCompletionAlert("CURSED ACS · Done", safeResponse.take(140))
        dispatchNextQueuedSteeringIfAny(run)
    }

    private fun triggerAiAutoRenamingIfEligible(run: ActiveSessionRun) {
        val sm = sessionManager ?: return
        val conv = sm.getConversation(run.sessionId) ?: return
        if (conv.isTitleUserEdited || conv.isCustomTitle) return

        val substantiveMsgs = conv.messages.filter {
            it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER &&
                !com.tom.rv2ide.artificial.chat.SmartTitleGenerator.isGenericTitle(
                    com.tom.rv2ide.artificial.chat.SmartTitleGenerator.generateTitle(it.content)
                )
        }
        if (substantiveMsgs.isEmpty()) return

        val isGeneric = com.tom.rv2ide.artificial.chat.SmartTitleGenerator.isGenericTitle(conv.title)
        if (isGeneric || substantiveMsgs.size <= 1) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val aiTitle = com.tom.rv2ide.artificial.chat.SmartTitleGenerator.generateAiTitleWithFallback(conv, aiAgent)
                    if (aiTitle.isNotBlank() && !com.tom.rv2ide.artificial.chat.SmartTitleGenerator.isGenericTitle(aiTitle)) {
                        withContext(Dispatchers.Main) {
                            sm.applyAutoTitle(conv.id, aiTitle)
                        }
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private fun handleError(run: ActiveSessionRun, message: String) {
        val showOnScreen = isDisplayed(run.sessionId)
        flushPendingActivityEventsOnTerminal(run)
        resetStreamBuffers(run)
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics(run)
        val wasBackup = run.isBackupOverride
        restorePrimaryModelIfBackupOverride(run)

        val displayMsg = message.removePrefix("PROVIDER_SWITCH_REQUIRED::").trim()
        if (showOnScreen) {
            statusText?.text = displayMsg
        }

        val report = getRunCompletionReport(run)
        val mods = run.inFlightFileMods.values.toList()
        run.assistantMessageId?.let { msgId ->
            sessionManager?.failAssistantMessage(
                messageId = msgId,
                errorMessage = displayMsg,
                fileModifications = mods,
                completionReport = report,
                requestStartMs = run.turnRequestStartMs,
                firstTokenMs = run.turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(run, report, mods)
        }
        if (showOnScreen) {
            setIdleUiState()
            if (!wasBackup) {
                maybeNotifyBackupFailover(run, displayMsg)
            }
        }
        stopForegroundServiceIfIdle()
        maybePostCompletionAlert("CURSED ACS · Task failed", displayMsg.take(140))
    }

    private fun bindTurnCheckpointIfAny(
        run: ActiveSessionRun,
        report: AgentCompletionReport?,
        mods: List<ChatFileModification>
    ) {
        val uId = run.userMessageId ?: return
        val sid = report?.rollbackSessionId?.takeIf { it.isNotBlank() }
            ?: run.shadowTurnId?.takeIf { it.isNotBlank() && mods.isNotEmpty() }
            ?: return
        val shadowId = run.shadowTurnId
        if (!shadowId.isNullOrBlank()) {
            val projectRoot = runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
            if (projectRoot != null && projectRoot.exists()) {
                runCatching {
                    com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.bindShadowTurnToSession(sid, projectRoot, shadowId)
                }
            }
        }
        val visibleFiles = (report?.filesModified?.takeIf { it.isNotEmpty() } ?: mods.map { it.filePath })
            .filterNot { com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it) }
            .distinct()
        if (visibleFiles.isNotEmpty()) {
            sessionManager?.bindUserCheckpoint(uId, sid, visibleFiles)
        }
    }

    private fun buildSummaryText(summary: AIAgentManager.ModificationSummary): String {
        val builder = StringBuilder()
        builder.append("📊 Total Files: ${summary.totalFiles}\n")
        builder.append("✅ Successful: ${summary.successfulFiles}\n")
        if (summary.failedFiles > 0) {
            builder.append("❌ Failed: ${summary.failedFiles}\n")
        }
        builder.append("🆕 New Files: ${summary.newFiles}\n")
        builder.append("✏️ Modified Files: ${summary.modifiedFiles}\n\n")

        builder.append("Files:\n")
        summary.fileDetails.forEach { detail ->
            val icon = if (detail.status == AIAgentManager.FileStatus.SUCCESS) "✅" else "❌"
            val type = if (detail.changeType == AIAgentManager.ChangeType.CREATED) "Created" else "Modified"
            builder.append("$icon $type: ${detail.fileName}\n")
        }

        return builder.toString()
    }

    fun cancel(sessionId: String? = currentDisplayedSessionId) {
        val targetId = sessionId
        if (targetId.isNullOrBlank()) {
            val allRuns = activeRunsBySession.values.toList()
            activeRunsBySession.clear()
            for (r in allRuns) {
                cancelSingleRun(r, updateUi = true)
            }
            if (allRuns.isEmpty()) {
                aiAgent.cancelActiveRequest()
                runOnMain { setIdleUiState() }
            }
            stopForegroundServiceIfIdle()
            return
        }
        val run = activeRunsBySession.remove(targetId)
        if (run != null) {
            cancelSingleRun(run, updateUi = isDisplayed(targetId))
        } else if (isDisplayed(targetId)) {
            runOnMain { setIdleUiState() }
        }
        stopForegroundServiceIfIdle()
    }

    private suspend fun executeHermesRequest(
        run: ActiveSessionRun,
        terminalCallbackDispatched: AtomicBoolean
    ) {
        run.isHermes = true
        val projectRoot = resolveLiveProjectRoot()
        val client = com.tom.rv2ide.artificial.hermes.AcpAgentClient(appContext)
        run.acpClient = client
        val callback = object : AIAgentManager.AIAgentCallback {
            override fun onProcessing(message: String) {
                if (!isRunStillActive(run)) return
                pauseActiveStreamWindow(run)
                AgentExecutionService.updateProgress(appContext, message)
                run.lastToolBannerSnapshot = message
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingToolBannerText = message
                    run.pendingToolStatus = message
                }
                ensureCoalesceTicker(run)
            }

            override fun onToolStatus(statusMessage: String) {
                if (!isRunStillActive(run)) return
                pauseActiveStreamWindow(run)
                AgentExecutionService.updateProgress(appContext, statusMessage)
                run.lastToolBannerSnapshot = "🔎 $statusMessage"
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingToolBannerText = "🔎 $statusMessage"
                    run.pendingToolStatus = statusMessage
                    if (run.pendingToolHistoryEntries.lastOrNull() != statusMessage) {
                        run.pendingToolHistoryEntries.add(statusMessage)
                    }
                }
                ensureCoalesceTicker(run)
            }

            override fun onStreamTextDelta(delta: String, fullTextSoFar: String) {
                if (!isRunStillActive(run)) return
                if (run.turnFirstTokenMs == 0L && (delta.isNotEmpty() || fullTextSoFar.isNotEmpty())) {
                    run.turnFirstTokenMs = System.currentTimeMillis()
                }
                if (delta.isNotEmpty() || fullTextSoFar.isNotEmpty()) {
                    recordStreamTokenTick(run)
                }
                run.streamedOutputChars = maxOf(run.streamedOutputChars + delta.length, fullTextSoFar.length)
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingStreamText = fullTextSoFar
                }
                ensureCoalesceTicker(run)
            }

            override fun onCitationsUpdated(citations: List<CitationItem>) {}

            override fun onActivityEvent(event: AgentActivityEvent) {
                if (!isRunStillActive(run)) return
                if (event.eventType == ActivityEventType.THINKING && !event.content.isNullOrBlank()) {
                    if (run.turnFirstTokenMs == 0L) run.turnFirstTokenMs = System.currentTimeMillis()
                    recordStreamTokenTick(run)
                    val prevLen = run.reasoningCharsByEventId.put(event.id, event.content.length) ?: 0
                    if (event.content.length > prevLen) {
                        run.streamedReasoningChars += (event.content.length - prevLen)
                    }
                }
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingActivityEvents[event.id] = event
                }
                ensureCoalesceTicker(run)
            }

            override fun onSteeringApplied(instructions: List<String>) {}
            override fun onContextCompacted(beforePct: Int, afterPct: Int, beforeTokens: Int, afterTokens: Int, notice: String) {}
            override fun onFileModifying(filePath: String, fileName: String) {}
            override fun onFileModified(filePath: String, fileName: String, success: Boolean) {
                if (!isRunStillActive(run)) return
                if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(filePath)) return
                val fMod = ChatFileModification(
                    filePath = filePath,
                    fileName = fileName.ifBlank { File(filePath).name },
                    isNewFile = false,
                    success = success,
                    statusMessage = if (success) "Modified" else "Failed"
                )
                run.inFlightFileMods[filePath] = fMod
            }
            override fun onSuccess(response: String, modifications: List<AIAgentManager.ModificationResult>, summary: AIAgentManager.ModificationSummary) {}
            override fun onTextResponse(response: String, summary: AIAgentManager.ModificationSummary) {}
            override fun onError(message: String) {}
            override fun onRetry(attemptNumber: Int, message: String) {}
        }

        val (effectiveAttachCtx, effectiveImgB64, effectiveImgMime) = prepareImageOrVisionBridge(run, callback, forceVisionBridge = false, isOpenCodeEngine = false)
        val llmProxy = com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(appContext)
        llmProxy.setActiveTurnRoute(
            providerId = run.providerId,
            modelId = run.modelId,
            chatSessionId = run.sessionId,
            imageBase64 = effectiveImgB64,
            imageMimeType = effectiveImgMime
        )
        val result = try {
            client.executePrompt(
                userPrompt = run.submittedUserRequest,
                attachmentContext = effectiveAttachCtx,
                projectRoot = projectRoot,
                chatSessionId = run.sessionId,
                callback = callback,
                imageBase64 = effectiveImgB64,
                imageMimeType = effectiveImgMime
            )
        } finally {
            llmProxy.clearActiveTurnRouteIfSession(run.sessionId)
        }

        val visibleHermesMods = result.modifiedFiles.filterNot {
            com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it.filePath)
        }
        if (!result.rollbackSessionId.isNullOrBlank() && visibleHermesMods.isNotEmpty()) {
            val checks = mutableListOf("Hermes ACP Execution")
            if (result.hookWarnings.isNotEmpty()) {
                checks.addAll(result.hookWarnings.take(3))
            }
            run.hermesCompletionReport = AgentCompletionReport(
                goalOrRootCause = run.submittedUserRequest.take(200),
                filesModified = visibleHermesMods.map { it.filePath },
                mainChangesSummary = "Completed by Hermes ACP (${visibleHermesMods.size} file(s) changed).",
                validationChecksRun = checks,
                validationPassed = true,
                verificationLevel = com.tom.rv2ide.artificial.chat.VerificationLevel.EDITED_UNVERIFIED,
                rollbackSessionId = result.rollbackSessionId
            )
        }

        if (!isRunStillActive(run)) return
        terminalCallbackDispatched.set(true)
        withContext(Dispatchers.Main) {
            if (activeRunsBySession.remove(run.sessionId, run)) {
                sessionManager?.markSessionRunning(run.sessionId, false)
                if (visibleHermesMods.isNotEmpty()) {
                    val activeFile = getCurrentFile()
                    if (activeFile != null && visibleHermesMods.any { File(it.filePath).name == activeFile.name }) {
                        runCatching { refreshEditor() }
                    }
                    val created = visibleHermesMods.count { it.isNewFile }
                    val modified = visibleHermesMods.size - created
                    val details = visibleHermesMods.map {
                        AIAgentManager.FileDetail(
                            fileName = File(it.filePath).name,
                            filePath = it.filePath,
                            status = if (it.success) AIAgentManager.FileStatus.SUCCESS else AIAgentManager.FileStatus.FAILED,
                            changeType = if (it.isNewFile) AIAgentManager.ChangeType.CREATED else AIAgentManager.ChangeType.MODIFIED
                        )
                    }
                    val summary = AIAgentManager.ModificationSummary(
                        totalFiles = visibleHermesMods.size,
                        successfulFiles = visibleHermesMods.count { it.success },
                        failedFiles = visibleHermesMods.count { !it.success },
                        newFiles = created,
                        modifiedFiles = modified,
                        fileDetails = details
                    )
                    handleSuccess(run, result.responseText, visibleHermesMods, summary)
                } else {
                    handleTextResponse(run, result.responseText)
                }
            }
        }
    }

    private fun isModelVisionCapable(providerId: String, modelId: String): Boolean {
        return com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
            .isVisionCapable(providerId, modelId)
    }

    private fun extractReadableLocalImagePath(vararg texts: String?): Pair<File, String>? {
        val quotedRegex = Regex("""["']((?:/|~/)[^"'\r\n]+?\.(?:png|jpe?g|webp))["']""", RegexOption.IGNORE_CASE)
        val bareRegex = Regex("""(?:^|[\s(\[{=:,])((?:/|~/)[^\s"'`<>\r\n|;,\])\}]+?\.(?:png|jpe?g|webp))(?=$|[\s"'`<>\r\n|;,.\)\]}])""", RegexOption.IGNORE_CASE)
        val homeDir = runCatching { com.tom.rv2ide.utils.Environment.HOME?.absolutePath }.getOrNull().orEmpty()
        fun resolveCandidate(rawPath: String): File? {
            val cleaned = rawPath.trim()
            val expanded = if (cleaned.startsWith("~/") && homeDir.isNotBlank()) {
                homeDir.trimEnd('/') + cleaned.removePrefix("~")
            } else cleaned
            val f = File(expanded)
            return if (f.exists() && f.isFile && f.canRead() && f.length() in 1L..(35L * 1024L * 1024L)) f else null
        }
        for (txt in texts) {
            if (txt.isNullOrBlank()) continue
            for (match in quotedRegex.findAll(txt)) {
                val raw = match.groupValues[1]
                resolveCandidate(raw)?.let { return it to raw }
            }
            for (match in bareRegex.findAll(txt)) {
                val raw = match.groupValues[1]
                resolveCandidate(raw)?.let { return it to raw }
            }
        }
        return null
    }

    private fun replaceRawImagePath(text: String, rawPath: String, replacement: String): String {
        val quotedDouble = "\"$rawPath\""
        val quotedSingle = "'$rawPath'"
        return text
            .replace(quotedDouble, replacement)
            .replace(quotedSingle, replacement)
            .replace(rawPath, replacement)
            .trim()
    }

    private suspend fun prepareImageOrVisionBridge(
        run: ActiveSessionRun,
        callback: AIAgentManager.AIAgentCallback,
        forceVisionBridge: Boolean,
        isOpenCodeEngine: Boolean = run.isOpenCode
    ): Triple<String?, String?, String?> {
        var imgB64 = run.submittedImageBase64?.takeIf { it.isNotBlank() }
        var imgMime = run.submittedImageMimeType
        var autoDetectedLocalImage: Pair<File, String>? = null

        if (imgB64 == null) {
            val detected = withContext(Dispatchers.IO) {
                extractReadableLocalImagePath(run.submittedUserRequest, run.submittedAttachmentContext)
            }
            if (detected != null) {
                val (imgFile, rawPath) = detected
                val shrunk = com.tom.rv2ide.artificial.chat.ImageShrinker.shrinkUri(
                    appContext,
                    android.net.Uri.fromFile(imgFile)
                )
                if (shrunk != null && shrunk.base64.isNotBlank()) {
                    ActionPolicyGate.registerUserAttachmentPath(imgFile)
                    imgB64 = shrunk.base64
                    imgMime = shrunk.mimeType
                    run.submittedImageBase64 = imgB64
                    run.submittedImageMimeType = imgMime
                    autoDetectedLocalImage = detected
                }
            }
        }

        if (imgB64 == null) {
            return Triple(run.submittedAttachmentContext, null, null)
        }

        val masterBridgeEnabled = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)
        val modelVisionCapable = isModelVisionCapable(run.providerId, run.modelId)
        val autoBridgeEnabled = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isAutoVisionBridgeEnabled(appContext)
        val forceBridgeOnVision = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isForceVisionBridgeOnVisionModels(appContext)

        // Case A: Master Vision Bridge disabled OR active model supports vision and Force Vision Bridge is OFF -> bypass Vision Bridge (native first)
        if (!masterBridgeEnabled || (modelVisionCapable && !forceVisionBridge && !forceBridgeOnVision)) {
            if (autoDetectedLocalImage != null) {
                val (imgFile, rawPath) = autoDetectedLocalImage
                val placeholder = "[Attached Image: ${imgFile.name}]"
                run.submittedUserRequest = replaceRawImagePath(run.submittedUserRequest, rawPath, placeholder)
                    .ifBlank { "Inspect the attached image (${imgFile.name})." }
                run.submittedAttachmentContext = run.submittedAttachmentContext?.let {
                    replaceRawImagePath(it, rawPath, placeholder).takeIf { s -> s.isNotBlank() }
                }
            }
            return Triple(run.submittedAttachmentContext, imgB64, imgMime)
        }

        // Case B2: Active model is text-only and user manually turned Auto Vision Bridge OFF -> respect choice cleanly
        if (!modelVisionCapable && !forceVisionBridge && !autoBridgeEnabled) {
            throw IllegalStateException(
                "Model '${run.modelId}' does not support images and Auto Vision Bridge is turned OFF in AI Settings. Enable Auto Vision Bridge or switch to a vision-capable model."
            )
        }

        val statusBanner = when {
            forceVisionBridge -> "👁 Native vision failed — analyzing image(s) via Vision Bridge..."
            modelVisionCapable && forceBridgeOnVision -> "👁 Force Vision Bridge enabled — analyzing image(s)..."
            autoDetectedLocalImage != null -> "👁 Detected local image (${autoDetectedLocalImage.first.name}) — analyzing via Vision Bridge..."
            else -> "👁 Analyzing image(s) via Vision Bridge..."
        }
        callback.onProcessing(statusBanner)
        callback.onToolStatus(statusBanner)
        AgentExecutionService.updateProgress(appContext, statusBanner)

        val bridgeStartMs = System.currentTimeMillis()
        val bridgeMgr = com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
        val decodedImages = com.tom.rv2ide.artificial.vision.VisionBridgeManager.decodeMultiImagePayload(imgB64, imgMime)
        val bridgeRes = bridgeMgr.analyzeImages(
            images = decodedImages,
            userQuestion = run.submittedUserRequest
        )
        if (!bridgeRes.success || bridgeRes.analysisText.isBlank()) {
            val errDetail = bridgeRes.errorMessage
                ?: "No vision-capable model or API key/account is available for Vision Bridge."
            throw IllegalStateException("Vision Bridge error: $errDetail")
        }

        val bridgeDurationMs = (System.currentTimeMillis() - bridgeStartMs).coerceAtLeast(0L)
        val countTag = if (decodedImages.size > 1) " · ${decodedImages.size} imgs" else ""
        val badgeTitle = "👁 Vision Bridge: ${bridgeRes.modelId}$countTag"
        callback.onToolStatus(badgeTitle)
        callback.onActivityEvent(
            AgentActivityEvent(
                id = "vision_bridge_${run.reqId}",
                eventType = ActivityEventType.SEARCH,
                title = badgeTitle,
                subtitle = "${bridgeRes.providerName} · ${bridgeRes.analysisText.length} chars",
                output = bridgeRes.analysisText.trim(),
                durationMs = bridgeDurationMs,
                status = ActivityEventStatus.COMPLETED
            )
        )

        if (autoDetectedLocalImage != null) {
            val (imgFile, rawPath) = autoDetectedLocalImage
            val placeholder = "[Attached Image Analysis (via Vision Bridge): ${imgFile.name}]"
            run.submittedUserRequest = replaceRawImagePath(run.submittedUserRequest, rawPath, placeholder)
                .ifBlank { "Use the attached Vision Bridge image analysis for ${imgFile.name}." }
            run.submittedAttachmentContext = run.submittedAttachmentContext?.let {
                replaceRawImagePath(it, rawPath, placeholder).takeIf { s -> s.isNotBlank() }
            }
        }

        val bridgeBlock = buildString {
            appendLine("[Attached Image Analysis (via Vision Bridge)]:")
            appendLine("(Model: ${bridgeRes.providerName} · ${bridgeRes.modelId})")
            append(bridgeRes.analysisText.trim())
        }
        val combined = listOfNotNull(bridgeBlock, run.submittedAttachmentContext?.takeIf { it.isNotBlank() })
            .joinToString("\n\n")
        return Triple(combined, null, null)
    }

    private suspend fun executeOpenCodeRequest(
        run: ActiveSessionRun,
        terminalCallbackDispatched: AtomicBoolean
    ) {
        run.isOpenCode = true
        val projectRoot = resolveLiveProjectRoot()
        val client = com.tom.rv2ide.artificial.opencode.OpenCodeClient(appContext)
        run.openCodeClient = client
        val callback = object : AIAgentManager.AIAgentCallback {
            override fun onProcessing(message: String) {
                if (!isRunStillActive(run)) return
                pauseActiveStreamWindow(run)
                AgentExecutionService.updateProgress(appContext, message)
                run.lastToolBannerSnapshot = message
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingToolBannerText = message
                    run.pendingToolStatus = message
                }
                ensureCoalesceTicker(run)
            }
            override fun onToolStatus(statusMessage: String) {
                if (!isRunStillActive(run)) return
                pauseActiveStreamWindow(run)
                AgentExecutionService.updateProgress(appContext, statusMessage)
                run.lastToolBannerSnapshot = "⌘ $statusMessage"
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingToolBannerText = "⌘ $statusMessage"
                    run.pendingToolStatus = statusMessage
                    if (run.pendingToolHistoryEntries.lastOrNull() != statusMessage) {
                        run.pendingToolHistoryEntries.add(statusMessage)
                    }
                }
                ensureCoalesceTicker(run)
            }
            override fun onStreamTextDelta(delta: String, fullTextSoFar: String) {
                if (!isRunStillActive(run)) return
                if (run.turnFirstTokenMs == 0L && (delta.isNotEmpty() || fullTextSoFar.isNotEmpty())) {
                    run.turnFirstTokenMs = System.currentTimeMillis()
                }
                if (delta.isNotEmpty() || fullTextSoFar.isNotEmpty()) {
                    recordStreamTokenTick(run)
                }
                run.streamedOutputChars = maxOf(run.streamedOutputChars + delta.length, fullTextSoFar.length)
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingStreamText = fullTextSoFar
                }
                ensureCoalesceTicker(run)
            }
            override fun onCitationsUpdated(citations: List<CitationItem>) {}
            override fun onActivityEvent(event: AgentActivityEvent) {
                if (!isRunStillActive(run)) return
                if (event.eventType == ActivityEventType.THINKING && !event.content.isNullOrBlank()) {
                    if (run.turnFirstTokenMs == 0L) run.turnFirstTokenMs = System.currentTimeMillis()
                    recordStreamTokenTick(run)
                    val prevLen = run.reasoningCharsByEventId.put(event.id, event.content.length) ?: 0
                    if (event.content.length > prevLen) {
                        run.streamedReasoningChars += (event.content.length - prevLen)
                    }
                }
                synchronized(run.streamCoalesceLock) {
                    if (!isRunStillActive(run)) return
                    run.pendingActivityEvents[event.id] = event
                }
                ensureCoalesceTicker(run)
            }
            override fun onSteeringApplied(instructions: List<String>) {}
            override fun onContextCompacted(beforePct: Int, afterPct: Int, beforeTokens: Int, afterTokens: Int, notice: String) {}
            override fun onFileModifying(filePath: String, fileName: String) {}
            override fun onFileModified(filePath: String, fileName: String, success: Boolean) {
                if (!isRunStillActive(run)) return
                if (com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(filePath)) return
                run.inFlightFileMods[filePath] = ChatFileModification(
                    filePath = filePath,
                    fileName = fileName.ifBlank { File(filePath).name },
                    isNewFile = false,
                    success = success,
                    statusMessage = if (success) "Modified" else "Failed"
                )
            }
            override fun onSuccess(response: String, modifications: List<AIAgentManager.ModificationResult>, summary: AIAgentManager.ModificationSummary) {}
            override fun onTextResponse(response: String, summary: AIAgentManager.ModificationSummary) {}
            override fun onError(message: String) {}
            override fun onRetry(attemptNumber: Int, message: String) {}
        }

        val (effectiveAttachCtx, effectiveImgB64, effectiveImgMime) = prepareImageOrVisionBridge(run, callback, forceVisionBridge = false, isOpenCodeEngine = true)
        var result = client.executePrompt(
            userPrompt = run.submittedUserRequest,
            attachmentContext = effectiveAttachCtx,
            projectRoot = projectRoot,
            chatSessionId = run.sessionId,
            providerId = run.providerId,
            modelId = run.modelId,
            callback = callback,
            imageBase64 = effectiveImgB64,
            imageMimeType = effectiveImgMime
        )
        if (!result.success && result.nativeImageFailed && !effectiveImgB64.isNullOrBlank() && isRunStillActive(run)) {
            val baseErr = result.errorMessage?.takeIf { it.isNotBlank() }
                ?: "Native vision failed on ${run.modelId}."
            val tip =
                if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)) {
                    "\n\nTip: Enable 'Force Vision Bridge on Vision Models' in AI Settings if this model fails to read images directly."
                } else {
                    "\n\nTip: Switch to a vision-capable model or enable Vision Bridge in AI Settings."
                }
            result = result.copy(errorMessage = "$baseErr$tip")
        }

        val visibleOcMods = result.modifiedFiles.filterNot {
            com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it.filePath)
        }
        if (!result.rollbackSessionId.isNullOrBlank() && visibleOcMods.isNotEmpty()) {
            val checks = mutableListOf("OpenCode Native Execution")
            if (result.hookWarnings.isNotEmpty()) checks.addAll(result.hookWarnings.take(3))
            run.hermesCompletionReport = AgentCompletionReport(
                goalOrRootCause = run.submittedUserRequest.take(200),
                filesModified = visibleOcMods.map { it.filePath },
                mainChangesSummary = "Completed by OpenCode Native (${visibleOcMods.size} file(s) changed).",
                validationChecksRun = checks,
                validationPassed = true,
                verificationLevel = com.tom.rv2ide.artificial.chat.VerificationLevel.EDITED_UNVERIFIED,
                rollbackSessionId = result.rollbackSessionId
            )
        }

        if (!isRunStillActive(run)) return
        terminalCallbackDispatched.set(true)
        withContext(Dispatchers.Main) {
            if (activeRunsBySession.remove(run.sessionId, run)) {
                sessionManager?.markSessionRunning(run.sessionId, false)
                if (!result.success && !result.errorMessage.isNullOrBlank()) {
                    handleError(run, result.errorMessage)
                } else if (visibleOcMods.isNotEmpty()) {
                    val activeFile = getCurrentFile()
                    if (activeFile != null && visibleOcMods.any { File(it.filePath).name == activeFile.name }) {
                        runCatching { refreshEditor() }
                    }
                    val details = visibleOcMods.map {
                        AIAgentManager.FileDetail(
                            fileName = File(it.filePath).name,
                            filePath = it.filePath,
                            status = if (it.success) AIAgentManager.FileStatus.SUCCESS else AIAgentManager.FileStatus.FAILED,
                            changeType = AIAgentManager.ChangeType.MODIFIED
                        )
                    }
                    val summary = AIAgentManager.ModificationSummary(
                        totalFiles = visibleOcMods.size,
                        successfulFiles = visibleOcMods.count { it.success },
                        failedFiles = visibleOcMods.count { !it.success },
                        newFiles = 0,
                        modifiedFiles = visibleOcMods.size,
                        fileDetails = details
                    )
                    handleSuccess(run, result.finalText, visibleOcMods, summary)
                } else {
                    handleTextResponse(run, result.finalText)
                }
            }
        }
    }

    private fun cancelSingleRun(run: ActiveSessionRun, updateUi: Boolean) {
        sessionManager?.markSessionRunning(run.sessionId, false)
        ActionPolicyGate.cancelHold()
        run.pendingSteerTexts.clear()
        flushRunBuffersSync(run)
        val acpToCancel = run.acpClient
        if (acpToCancel != null) {
            Thread({ runCatching { acpToCancel.cancel() } }, "hermes-cancel").apply {
                isDaemon = true
                start()
            }
        }
        val ocToCancel = run.openCodeClient
        if (ocToCancel != null) {
            Thread({ runCatching { ocToCancel.cancel() } }, "opencode-cancel").apply {
                isDaemon = true
                start()
            }
        }
        (run.isolatedAgent as? StreamingToolCapableAgent)?.clearSteeringQueue()
        (run.isolatedAgent as? StreamingToolCapableAgent)?.cancelActiveRequest()
        if (run.isolatedAgent == null && !run.isHermes && !run.isOpenCode) {
            aiAgent.clearSteeringQueue()
            aiAgent.cancelActiveRequest()
        }
        run.job?.cancel()
        resetStreamBuffers(run)
        restorePrimaryModelIfBackupOverride(run)
        val msgId = run.assistantMessageId ?: sessionManager?.beginAssistantMessage(
            providerId = run.providerId,
            providerName = run.providerName,
            modelId = run.modelId,
            initialStatus = null,
            requestStartMs = run.turnRequestStartMs,
            conversationId = run.sessionId
        )?.id
        val reportOnCancel = getRunCompletionReport(run)
        val modsOnCancel = run.inFlightFileMods.values.toList()
        bindTurnCheckpointIfAny(run, reportOnCancel, modsOnCancel)
        msgId?.let { sessionManager?.cancelAssistantMessage(it) }
        sessionManager?.persistAndFlushSync()
        runOnMain {
            if (updateUi) {
                setIdleUiState()
                onSteeringQueueChanged?.invoke(emptyList())
            }
        }
    }
}
