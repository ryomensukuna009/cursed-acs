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
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.ChatFileModification
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.services.AIAgentForegroundService
import com.tom.rv2ide.artificial.transport.CitationItem
import java.io.File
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

    private var executionJob: Job? = null
    private val requestSeq = AtomicLong(0L)
    private val activeRequestId = AtomicLong(0L)
    @Volatile
    private var activeAssistantMessageId: String? = null
    @Volatile
    private var activeUserMessageId: String? = null
    private val inFlightFileMods = mutableMapOf<String, ChatFileModification>()
    private val pendingSteerTexts = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile
    private var lastExplicitWebSearch: Boolean = false
    @Volatile
    private var lastSubmittedUserRequest: String = ""
    @Volatile
    private var lastSubmittedAttachmentContext: String? = null
    @Volatile
    private var turnRequestStartMs: Long = 0L
    @Volatile
    private var turnFirstTokenMs: Long = 0L
    @Volatile
    private var lastTokRateFlushMs: Long = 0L
    @Volatile
    private var streamedReasoningChars: Int = 0
    @Volatile
    private var streamedOutputChars: Int = 0
    private val failedEventIdsInTurn = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val reasoningCharsByEventId = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile
    private var activeTurnIsBackupOverride: Boolean = false
    @Volatile
    private var savedPrimaryProviderId: String? = null
    @Volatile
    private var savedPrimaryModelId: String? = null
    var onGenerationStateChanged: ((Boolean) -> Unit)? = null
    var onSteeringQueueChanged: ((List<String>) -> Unit)? = null
    var onSteeringConsumed: ((List<String>) -> Unit)? = null
    var onContextCompacted: ((beforePct: Int, afterPct: Int, beforeTokens: Int, afterTokens: Int, notice: String) -> Unit)? = null
    var onBackupFailoverAvailable: ((primaryLabel: String, backupProviderId: String, backupModelId: String, errorSummary: String, continuationPrompt: String) -> Unit)? = null

    fun enqueueSteering(message: String) {
        val trimmed = message.trim()
        if (trimmed.isEmpty()) return
        pendingSteerTexts.add(trimmed)
        aiAgent.enqueueSteeringMessage(trimmed)
        val snapshot = pendingSteerTexts.toList()
        runOnMain { onSteeringQueueChanged?.invoke(snapshot) }
    }

    fun clearSteeringQueue() {
        pendingSteerTexts.clear()
        aiAgent.clearSteeringQueue()
        runOnMain { onSteeringQueueChanged?.invoke(emptyList()) }
    }

    fun getPendingSteeringMessages(): List<String> = pendingSteerTexts.toList()

    private fun isCurrentRequest(reqId: Long): Boolean = activeRequestId.get() == reqId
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

    private fun setRunningUiState() {
        if (stopBtn != null) {
            executeBtn?.isEnabled = false
            stopBtn.visibility = View.VISIBLE
        }
        progressIndicator?.visibility = View.VISIBLE
        if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(appContext)) {
            toolStatusBanner?.visibility = View.VISIBLE
            toolStatusBanner?.text = "Analyzing your request..."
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

    private val streamCoalesceLock = Any()
    private var coalesceTickerJob: Job? = null
    @Volatile
    private var pendingStreamReqId: Long = 0L
    @Volatile
    private var pendingStreamText: String? = null
    @Volatile
    private var lastFlushedStreamLen: Int = 0
    private var pendingToolStatus: String? = null
    private var pendingToolBannerText: String? = null
    private val pendingToolHistoryEntries = mutableListOf<String>()
    private var pendingCitations: List<CitationItem>? = null
    private val pendingActivityEvents = LinkedHashMap<String, AgentActivityEvent>()

    private fun ensureCoalesceTicker(reqId: Long) {
        synchronized(streamCoalesceLock) {
            if (coalesceTickerJob?.isActive == true || !isCurrentRequest(reqId)) return
            coalesceTickerJob = lifecycleScope.launch(Dispatchers.Main) {
                while (isActive && isCurrentRequest(reqId)) {
                    flushCoalescedBuffersOnMain(reqId)
                    val streamedLen = synchronized(streamCoalesceLock) {
                        pendingStreamText?.length ?: lastFlushedStreamLen
                    }
                    val intervalMs = when {
                        streamedLen >= 8192 -> 280L
                        streamedLen >= 2048 -> 240L
                        else -> 100L
                    }
                    kotlinx.coroutines.delay(intervalMs)
                    if (!isCurrentRequest(reqId)) break
                    val hasPending = synchronized(streamCoalesceLock) {
                        pendingStreamText != null ||
                            pendingToolStatus != null ||
                            pendingToolBannerText != null ||
                            pendingToolHistoryEntries.isNotEmpty() ||
                            pendingCitations != null ||
                            pendingActivityEvents.isNotEmpty()
                    }
                    if (!hasPending) break
                }
                synchronized(streamCoalesceLock) {
                    if (coalesceTickerJob === coroutineContext[Job]) {
                        coalesceTickerJob = null
                    }
                }
            }
        }
    }

    private fun flushCoalescedBuffersOnMain(reqId: Long) {
        if (!isCurrentRequest(reqId)) return
        var textToDisplay: String? = null
        var toolStatusToApply: String? = null
        var toolBannerToApply: String? = null
        var toolHistoryToApply: List<String> = emptyList()
        var citationsToApply: List<CitationItem>? = null
        var eventsToApply: List<AgentActivityEvent> = emptyList()

        synchronized(streamCoalesceLock) {
            if (pendingStreamReqId == reqId && pendingStreamText != null) {
                textToDisplay = pendingStreamText
                pendingStreamText = null
            }
            if (pendingToolStatus != null) {
                toolStatusToApply = pendingToolStatus
                pendingToolStatus = null
            }
            if (pendingToolBannerText != null) {
                toolBannerToApply = pendingToolBannerText
                pendingToolBannerText = null
            }
            if (pendingToolHistoryEntries.isNotEmpty()) {
                toolHistoryToApply = pendingToolHistoryEntries.toList()
                pendingToolHistoryEntries.clear()
            }
            if (pendingCitations != null) {
                citationsToApply = pendingCitations
                pendingCitations = null
            }
            if (pendingActivityEvents.isNotEmpty()) {
                eventsToApply = pendingActivityEvents.values.toList()
                pendingActivityEvents.clear()
            }
        }

        toolBannerToApply?.let { banner ->
            if (com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(appContext)) {
                toolStatusBanner?.visibility = View.VISIBLE
                toolStatusBanner?.text = banner
            }
        }

        citationsToApply?.let { cites ->
            onCitationsUpdated?.invoke(cites)
        }

        val msgId = activeAssistantMessageId
        if (msgId != null) {
            for (ev in eventsToApply) {
                sessionManager?.appendOrUpdateActivityEvent(
                    messageId = msgId,
                    event = ev
                )
            }
            for (histEntry in toolHistoryToApply) {
                sessionManager?.updateAssistantStreamingState(
                    messageId = msgId,
                    activeToolStatus = histEntry,
                    appendToolStatusToHistory = true
                )
            }
            if (textToDisplay != null || toolStatusToApply != null || citationsToApply != null) {
                textToDisplay?.let { full ->
                    lastFlushedStreamLen = full.length
                    if (statusText?.isShown == true) {
                        val cur = statusText.text
                        if (cur.isNotEmpty() && full.startsWith(cur)) {
                            statusText.append(full, cur.length, full.length)
                        } else {
                            statusText.text = full
                        }
                    }
                }
                val nowMs = System.currentTimeMillis()
                val shouldUpdateTelemetry = (nowMs - lastTokRateFlushMs) >= 450L && turnFirstTokenMs > 0L
                val estTokens = if (shouldUpdateTelemetry) {
                    computeEstimatedOutputTokens()
                } else null
                val tokRate = if (shouldUpdateTelemetry && estTokens != null && estTokens > 0) {
                    lastTokRateFlushMs = nowMs
                    val genSec = ((nowMs - turnFirstTokenMs).coerceAtLeast(250L)) / 1000.0
                    estTokens / genSec
                } else null
                sessionManager?.updateAssistantStreamingState(
                    messageId = msgId,
                    fullTextSoFar = textToDisplay,
                    activeToolStatus = toolStatusToApply,
                    citations = citationsToApply,
                    firstTokenMs = turnFirstTokenMs.takeIf { it > 0L },
                    outputTokens = estTokens,
                    tokensPerSecond = tokRate
                )
            } else {
                val nowMs = System.currentTimeMillis()
                if ((nowMs - lastTokRateFlushMs) >= 450L && turnFirstTokenMs > 0L) {
                    val estTokens = computeEstimatedOutputTokens()
                    if (estTokens > 0) {
                        lastTokRateFlushMs = nowMs
                        val genSec = ((nowMs - turnFirstTokenMs).coerceAtLeast(250L)) / 1000.0
                        sessionManager?.updateAssistantStreamingState(
                            messageId = msgId,
                            firstTokenMs = turnFirstTokenMs,
                            outputTokens = estTokens,
                            tokensPerSecond = estTokens / genSec
                        )
                    }
                }
            }
        } else {
            textToDisplay?.let { full ->
                lastFlushedStreamLen = full.length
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

    private fun flushPendingActivityEventsOnTerminal(msgId: String?) {
        var eventsToApply: List<AgentActivityEvent> = emptyList()
        synchronized(streamCoalesceLock) {
            if (pendingActivityEvents.isNotEmpty()) {
                eventsToApply = pendingActivityEvents.values.toList()
                pendingActivityEvents.clear()
            }
        }
        if (msgId != null && eventsToApply.isNotEmpty()) {
            for (ev in eventsToApply) {
                sessionManager?.appendOrUpdateActivityEvent(
                    messageId = msgId,
                    event = ev
                )
            }
        }
    }

    private fun resetStreamBuffers() {
        val jobToCancel: Job?
        synchronized(streamCoalesceLock) {
            jobToCancel = coalesceTickerJob
            coalesceTickerJob = null
            pendingStreamReqId = 0L
            pendingStreamText = null
            lastFlushedStreamLen = 0
            pendingToolStatus = null
            pendingToolBannerText = null
            pendingToolHistoryEntries.clear()
            pendingCitations = null
            pendingActivityEvents.clear()
        }
        jobToCancel?.cancel()
    }

    private fun computeEstimatedOutputTokens(): Int {
        val totalChars = streamedOutputChars + streamedReasoningChars
        return if (totalChars <= 0) 0 else ((totalChars + 3) / 4).coerceAtLeast(1)
    }

    private fun computeFinalTurnMetrics(): Triple<Long, Int, Double> {
        val nowMs = System.currentTimeMillis()
        val realUsageOut = aiAgent.getLastTokenUsage()?.completionTokens?.takeIf { it > 0 }
        val finalOut = realUsageOut ?: computeEstimatedOutputTokens()
        val genStart = when {
            turnFirstTokenMs > 0L -> turnFirstTokenMs
            turnRequestStartMs > 0L -> turnRequestStartMs
            else -> nowMs
        }
        val genSec = ((nowMs - genStart).coerceAtLeast(100L)) / 1000.0
        val tokPerSec = if (finalOut > 0) finalOut / genSec else 0.0
        val ttftMs = if (turnRequestStartMs > 0L && turnFirstTokenMs > turnRequestStartMs) {
            turnFirstTokenMs - turnRequestStartMs
        } else 0L
        val totalLatencyMs = if (turnRequestStartMs > 0L) (nowMs - turnRequestStartMs).coerceAtLeast(0L) else 0L
        if (finalOut > 0 || totalLatencyMs > 0L) {
            try {
                com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                    .recordTurnPerformance(ttftMs = ttftMs, tokensPerSecond = tokPerSec, latencyMs = totalLatencyMs)
            } catch (_: Throwable) {}
        }
        return Triple(nowMs, finalOut, tokPerSec)
    }

    private fun restorePrimaryModelIfBackupOverride() {
        if (!activeTurnIsBackupOverride) return
        val prevProv = savedPrimaryProviderId
        val prevModel = savedPrimaryModelId
        activeTurnIsBackupOverride = false
        savedPrimaryProviderId = null
        savedPrimaryModelId = null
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
        val agents = com.tom.rv2ide.artificial.agents.Agents(appContext)
        savedPrimaryProviderId = agents.getProvider()
        savedPrimaryModelId = agents.getAgent()
        activeTurnIsBackupOverride = true
        agents.setProvider(backupProviderId)
        agents.setAgent(backupModelId)
        aiAgent.setProvider(backupProviderId)
        aiAgent.reinitializeWithSelectedModel()
        val promptToRun = buildString {
            appendLine("Continue the previous task seamlessly from where the prior model stopped.")
            if (continuationPrompt.isNotBlank()) {
                appendLine("Original user request:")
                append(continuationPrompt)
            }
        }.trim()
        execute(
            userRequest = promptToRun,
            explicitWebSearch = lastExplicitWebSearch,
            appendUserTurn = false,
            overrideModelId = backupModelId,
            keepBackupOverride = true,
            llmContextPrefix = lastSubmittedAttachmentContext
        )
    }

    private fun maybeNotifyBackupFailover(errorMessage: String) {
        if (activeTurnIsBackupOverride) return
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
        val currentProv = aiAgent.getCurrentProviderId()
        val currentModel = getActiveModelId?.invoke() ?: ""
        if (backup.first.equals(currentProv, ignoreCase = true) && backup.second.equals(currentModel, ignoreCase = true)) {
            return
        }
        val primaryLabel = currentModel.ifBlank { aiAgent.getCurrentProviderName() }
        onBackupFailoverAvailable?.invoke(
            primaryLabel,
            backup.first,
            backup.second,
            errorMessage,
            lastSubmittedUserRequest
        )
    }

    fun isGenerating(): Boolean = activeRequestId.get() != 0L && executionJob?.isActive == true

    fun execute(
        userRequest: String,
        explicitWebSearch: Boolean = false,
        appendUserTurn: Boolean = true,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        overrideModelId: String? = null,
        keepBackupOverride: Boolean = false,
        llmContextPrefix: String? = null,
        attachedMentions: List<com.tom.rv2ide.artificial.chat.AttachedMentionRef> = emptyList()
    ) {
        if (!keepBackupOverride) {
            restorePrimaryModelIfBackupOverride()
        }
        val reqId = requestSeq.incrementAndGet()
        activeRequestId.set(reqId)
        lastExplicitWebSearch = explicitWebSearch
        if (appendUserTurn) {
            lastSubmittedUserRequest = userRequest
            lastSubmittedAttachmentContext = llmContextPrefix
        }
        turnRequestStartMs = System.currentTimeMillis()
        turnFirstTokenMs = 0L
        lastTokRateFlushMs = 0L
        streamedReasoningChars = 0
        streamedOutputChars = 0
        failedEventIdsInTurn.clear()
        reasoningCharsByEventId.clear()

        aiAgent.cancelActiveRequest()
        executionJob?.cancel()
        resetStreamBuffers()
        activeAssistantMessageId?.let { prevMsgId ->
            sessionManager?.cancelAssistantMessage(prevMsgId)
        }
        activeAssistantMessageId = null
        activeUserMessageId = null

        val providerId = aiAgent.getCurrentProviderId()
        val providerName = aiAgent.getCurrentProviderName()
        val modelId = overrideModelId?.takeIf { it.isNotBlank() } ?: (getActiveModelId?.invoke() ?: "")

        inFlightFileMods.clear()

        if (appendUserTurn) {
            val userMsg = sessionManager?.appendUserMessage(
                content = userRequest,
                providerId = providerId,
                providerName = providerName,
                modelId = modelId,
                imageBase64 = imageBase64,
                imageMimeType = imageMimeType,
                attachedMentions = attachedMentions
            )
            activeUserMessageId = userMsg?.id
        } else {
            activeUserMessageId = sessionManager?.getActiveConversation()
                ?.messages
                ?.lastOrNull { it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER }
                ?.id
        }

        val placeholder = sessionManager?.beginAssistantMessage(
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            initialStatus = "Analyzing your request...",
            requestStartMs = turnRequestStartMs
        )
        activeAssistantMessageId = placeholder?.id

        val terminalCallbackDispatched = AtomicBoolean(false)
        AIAgentForegroundService.start(appContext, "Analyzing your request...")

        executionJob = lifecycleScope.launch {
            try {
                withContext(Dispatchers.Main) {
                    if (!isCurrentRequest(reqId)) return@withContext
                    setRunningUiState()
                }

                if (!isCurrentRequest(reqId)) return@launch

                executeAIRequest(userRequest, explicitWebSearch, reqId, terminalCallbackDispatched, llmContextPrefix)
            } catch (e: CancellationException) {
                withContext(Dispatchers.Main + NonCancellable) {
                    if (activeRequestId.compareAndSet(reqId, 0L)) {
                        resetStreamBuffers()
                        val rep = aiAgent.getLastCompletionReport()
                        val mods = inFlightFileMods.values.toList()
                        bindTurnCheckpointIfAny(rep, mods)
                        if (e is TimeoutCancellationException) {
                            val timeoutMsg = e.message?.takeIf { it.isNotBlank() } ?: "Request timed out"
                            activeAssistantMessageId?.let { msgId ->
                                sessionManager?.failAssistantMessage(
                                    messageId = msgId,
                                    errorMessage = timeoutMsg,
                                    fileModifications = mods,
                                    completionReport = rep
                                )
                            }
                            statusText?.text = timeoutMsg
                        } else {
                            activeAssistantMessageId?.let { msgId ->
                                sessionManager?.cancelAssistantMessage(msgId)
                            }
                        }
                        activeAssistantMessageId = null
                        activeUserMessageId = null
                        setIdleUiState()
                        AIAgentForegroundService.stop(appContext)
                    }
                }
            } catch (e: Exception) {
                val err = e.message.orEmpty().lowercase()
                val isQuotaError = err.contains("quota") || err.contains("rate limit") || err.contains("429") || err.contains("credit") || err.contains("balance")
                if (isQuotaError && isCurrentRequest(reqId)) {
                    val ctx = appContext
                    val isAntigravity = providerId.equals("antigravity", ignoreCase = true) || providerId.equals("agy", ignoreCase = true)
                    val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctx)
                    val currentAcc = registry.getActiveAccount(providerId)
                    val nextAcc = registry.getNextAvailableAccount(providerId)
                    if (nextAcc != null && nextAcc.id != currentAcc?.id) {
                        if (currentAcc != null && !isAntigravity) {
                            registry.markQuotaExhausted(currentAcc.id)
                        }
                        withContext(Dispatchers.Main) {
                            if (isCurrentRequest(reqId)) {
                                toolStatusBanner?.text = "Quota reached. Auto-switching to ${nextAcc.email.ifBlank { "Fallback Account" }}..."
                                statusText?.text = "Switching to fallback account ${nextAcc.email}..."
                            }
                        }
                        com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, providerId, nextAcc.accessToken)
                        aiAgent.reinitializeWithSelectedModel()
                        try {
                            terminalCallbackDispatched.set(false)
                            executeAIRequest(userRequest, explicitWebSearch, reqId, terminalCallbackDispatched, llmContextPrefix)
                            return@launch
                        } catch (retryEx: Exception) {
                            if (retryEx is CancellationException) throw retryEx
                        }
                    }
                }
                withContext(Dispatchers.Main + NonCancellable) {
                    if (activeRequestId.compareAndSet(reqId, 0L)) {
                        resetStreamBuffers()
                        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics()
                        val wasBackup = activeTurnIsBackupOverride
                        restorePrimaryModelIfBackupOverride()
                        val rep = aiAgent.getLastCompletionReport()
                        val mods = inFlightFileMods.values.toList()
                        bindTurnCheckpointIfAny(rep, mods)
                        val errText = e.message ?: "Unexpected error"
                        activeAssistantMessageId?.let { msgId ->
                            sessionManager?.failAssistantMessage(
                                messageId = msgId,
                                errorMessage = errText,
                                fileModifications = mods,
                                completionReport = rep,
                                requestStartMs = turnRequestStartMs,
                                firstTokenMs = turnFirstTokenMs,
                                completionMs = compMs,
                                outputTokens = finalOut,
                                tokensPerSecond = tokPerSec
                            )
                        }
                        activeAssistantMessageId = null
                        activeUserMessageId = null
                        setIdleUiState()
                        AIAgentForegroundService.stop(appContext)
                        statusText?.text = errText
                        if (!wasBackup) {
                            maybeNotifyBackupFailover(errText)
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (!terminalCallbackDispatched.get() && isCurrentRequest(reqId)) {
                        withContext(Dispatchers.Main) {
                            if (activeRequestId.compareAndSet(reqId, 0L)) {
                                resetStreamBuffers()
                                activeAssistantMessageId?.let { msgId ->
                                    sessionManager?.cancelAssistantMessage(msgId)
                                }
                                activeAssistantMessageId = null
                                setIdleUiState()
                            }
                        }
                    }
                    if (activeRequestId.get() == 0L || isCurrentRequest(reqId)) {
                        if (terminalCallbackDispatched.get() || activeRequestId.get() == 0L) {
                            AIAgentForegroundService.stop(appContext)
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeAIRequest(
        userRequest: String,
        explicitWebSearch: Boolean,
        reqId: Long,
        terminalCallbackDispatched: AtomicBoolean,
        attachmentContext: String? = null
    ) {
        val activeEditorFile = getCurrentFile()
        val problemRegistry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
        if (problemRegistry.getActiveEditorFile()?.absolutePath != activeEditorFile?.absolutePath) {
            problemRegistry.setActiveEditorFile(activeEditorFile)
        }
        aiAgent.executeRequest(
            userRequest = userRequest,
            explicitWebSearch = explicitWebSearch,
            attachmentContext = attachmentContext,
            callback = object : AIAgentManager.AIAgentCallback {
                override fun onProcessing(message: String) {
                    AIAgentForegroundService.updateProgress(appContext, message)
                    if (!isCurrentRequest(reqId)) return
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingToolBannerText = message
                        pendingToolStatus = message
                    }
                    ensureCoalesceTicker(reqId)
                }

                override fun onToolStatus(statusMessage: String) {
                    AIAgentForegroundService.updateProgress(appContext, statusMessage)
                    if (!isCurrentRequest(reqId)) return
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingToolBannerText = "🔎 $statusMessage"
                        pendingToolStatus = statusMessage
                        if (pendingToolHistoryEntries.lastOrNull() != statusMessage) {
                            pendingToolHistoryEntries.add(statusMessage)
                        }
                    }
                    ensureCoalesceTicker(reqId)
                }

                override fun onStreamTextDelta(delta: String, fullTextSoFar: String) {
                    if (!isCurrentRequest(reqId)) return
                    if (turnFirstTokenMs == 0L && (delta.isNotEmpty() || fullTextSoFar.isNotEmpty())) {
                        turnFirstTokenMs = System.currentTimeMillis()
                    }
                    streamedOutputChars = maxOf(streamedOutputChars + delta.length, fullTextSoFar.length)
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingStreamReqId = reqId
                        pendingStreamText = fullTextSoFar
                    }
                    ensureCoalesceTicker(reqId)
                }

                override fun onCitationsUpdated(citations: List<CitationItem>) {
                    if (!isCurrentRequest(reqId)) return
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingCitations = citations
                    }
                    ensureCoalesceTicker(reqId)
                }

                override fun onActivityEvent(event: AgentActivityEvent) {
                    if (!isCurrentRequest(reqId)) return
                    if (event.eventType == ActivityEventType.THINKING && !event.content.isNullOrBlank()) {
                        if (turnFirstTokenMs == 0L) {
                            turnFirstTokenMs = System.currentTimeMillis()
                        }
                        val prevLen = reasoningCharsByEventId.put(event.id, event.content.length) ?: 0
                        if (event.content.length > prevLen) {
                            streamedReasoningChars += (event.content.length - prevLen)
                        }
                    }
                    if (event.status == ActivityEventStatus.FAILED &&
                        event.eventType != ActivityEventType.THINKING &&
                        failedEventIdsInTurn.add(event.id)
                    ) {
                        try {
                            com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                                .recordToolFailure()
                        } catch (_: Throwable) {}
                    }
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingActivityEvents[event.id] = event
                    }
                    ensureCoalesceTicker(reqId)
                }

                override fun onSteeringApplied(instructions: List<String>) {
                    if (!isCurrentRequest(reqId)) return
                    for (inst in instructions) {
                        pendingSteerTexts.remove(inst)
                    }
                    val remaining = pendingSteerTexts.toList()
                    runOnMain {
                        onSteeringQueueChanged?.invoke(remaining)
                        onSteeringConsumed?.invoke(instructions)
                    }
                }

                override fun onContextCompacted(
                    beforePct: Int,
                    afterPct: Int,
                    beforeTokens: Int,
                    afterTokens: Int,
                    notice: String
                ) {
                    if (!isCurrentRequest(reqId)) return
                    runOnMain {
                        if (!isCurrentRequest(reqId)) return@runOnMain
                        sessionManager?.recordAutoCompaction(
                            notice = notice,
                            afterTokens = afterTokens
                        )
                        onContextCompacted?.invoke(beforePct, afterPct, beforeTokens, afterTokens, notice)
                    }
                }

                override fun onFileModifying(filePath: String, fileName: String) {
                    AIAgentForegroundService.updateProgress(appContext, "Writing $fileName...")
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!isCurrentRequest(reqId)) return@launch
                        if (fileModificationList?.visibility == View.GONE) {
                            fileModificationList.visibility = View.VISIBLE
                        }
                        fileModificationAdapter?.addItem(fileName)
                        inFlightFileMods[filePath] = ChatFileModification(
                            filePath = filePath,
                            fileName = fileName,
                            isNewFile = false,
                            success = true,
                            statusMessage = "Writing…"
                        )
                        activeAssistantMessageId?.let { msgId ->
                            sessionManager?.updateAssistantStreamingState(
                                messageId = msgId,
                                activeToolStatus = "Writing $fileName…",
                                fileModifications = inFlightFileMods.values.toList()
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
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!isCurrentRequest(reqId)) return@launch
                        fileModificationAdapter?.updateItemStatus(fileName, success)
                        inFlightFileMods[filePath] = ChatFileModification(
                            filePath = filePath,
                            fileName = fileName,
                            isNewFile = false,
                            success = success,
                            statusMessage = if (success) "Modified" else "Failed"
                        )
                        activeAssistantMessageId?.let { msgId ->
                            sessionManager?.updateAssistantStreamingState(
                                messageId = msgId,
                                fileModifications = inFlightFileMods.values.toList()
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
                    if (!isCurrentRequest(reqId)) return
                    terminalCallbackDispatched.set(true)
                    AIAgentForegroundService.stop(appContext)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!activeRequestId.compareAndSet(reqId, 0L)) return@launch
                        handleSuccess(response, modifications, summary)
                    }
                }

                override fun onTextResponse(
                    response: String,
                    summary: AIAgentManager.ModificationSummary
                ) {
                    if (!isCurrentRequest(reqId)) return
                    terminalCallbackDispatched.set(true)
                    AIAgentForegroundService.stop(appContext)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!activeRequestId.compareAndSet(reqId, 0L)) return@launch
                        handleTextResponse(response)
                    }
                }

                override fun onError(message: String) {
                    if (!isCurrentRequest(reqId)) return
                    terminalCallbackDispatched.set(true)
                    AIAgentForegroundService.stop(appContext)
                    lifecycleScope.launch(Dispatchers.Main) {
                        if (!activeRequestId.compareAndSet(reqId, 0L)) return@launch
                        handleError(message)
                    }
                }

                override fun onRetry(attemptNumber: Int, message: String) {
                    AIAgentForegroundService.updateProgress(appContext, "Retry #$attemptNumber: $message")
                    if (!isCurrentRequest(reqId)) return
                    val retryStatus = "Retry #$attemptNumber: $message"
                    synchronized(streamCoalesceLock) {
                        if (!isCurrentRequest(reqId)) return
                        pendingToolBannerText = "🔄 $retryStatus"
                        pendingToolStatus = retryStatus
                        if (pendingToolHistoryEntries.lastOrNull() != retryStatus) {
                            pendingToolHistoryEntries.add(retryStatus)
                        }
                    }
                    ensureCoalesceTicker(reqId)
                }
            }
        )
    }

    private fun handleSuccess(
        response: String,
        modifications: List<AIAgentManager.ModificationResult>,
        summary: AIAgentManager.ModificationSummary
    ) {
        statusText?.text = "Operation completed"
        summaryText?.text = buildSummaryText(summary)
        summaryCard?.visibility = View.VISIBLE

        val report = aiAgent.getLastCompletionReport()
        val chatMods = enrichFileModificationsWithDiffs(
            modifications = modifications,
            rollbackSessionId = report?.rollbackSessionId
        )

        val activeMsgId = activeAssistantMessageId
        flushPendingActivityEventsOnTerminal(activeMsgId)
        resetStreamBuffers()
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics()
        restorePrimaryModelIfBackupOverride()

        activeAssistantMessageId?.let { msgId ->
            sessionManager?.completeAssistantMessage(
                messageId = msgId,
                finalModelText = response,
                citations = aiAgent.getLastCitations(),
                fileModifications = chatMods,
                completionReport = report,
                requestStartMs = turnRequestStartMs,
                firstTokenMs = turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(report, chatMods)
            triggerAiAutoRenamingIfEligible()
        }
        activeAssistantMessageId = null
        activeUserMessageId = null

        if (modifications.isNotEmpty()) {
            val firstMod = modifications.first()
            val file = File(firstMod.filePath)
            if (file.exists()) {
                onFileOpen(file.name)
            }
        }

        setIdleUiState()
        AIAgentForegroundService.stop(appContext)
        dispatchNextQueuedSteeringIfAny()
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
        return modifications.map { mod ->
            val fileObj = File(mod.filePath)
            val normPath = mod.filePath.replace('\\', '/')
            val journalEntry = journal?.entries?.values?.firstOrNull { entry ->
                entry.relativePath.replace('\\', '/') == normPath ||
                    entry.canonicalPath.replace('\\', '/') == normPath ||
                    normPath.endsWith("/" + entry.relativePath.replace('\\', '/')) ||
                    File(entry.relativePath).name == fileObj.name
            }
            if (journalEntry != null) {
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

    private fun dispatchNextQueuedSteeringIfAny() {
        if (pendingSteerTexts.isEmpty()) return
        val queued = pendingSteerTexts.toList()
        pendingSteerTexts.clear()
        aiAgent.clearSteeringQueue()
        onSteeringQueueChanged?.invoke(emptyList())
        val combined = queued.joinToString("\n\n").trim()
        if (combined.isNotEmpty()) {
            execute(
                userRequest = combined,
                explicitWebSearch = lastExplicitWebSearch,
                appendUserTurn = true
            )
        }
    }

    private fun handleTextResponse(response: String) {
        statusText?.text = response
        summaryCard?.visibility = View.GONE
        fileModificationList?.visibility = View.GONE

        val activeMsgId = activeAssistantMessageId
        flushPendingActivityEventsOnTerminal(activeMsgId)
        resetStreamBuffers()
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics()
        restorePrimaryModelIfBackupOverride()

        val report = aiAgent.getLastCompletionReport()
        activeAssistantMessageId?.let { msgId ->
            sessionManager?.completeAssistantMessage(
                messageId = msgId,
                finalModelText = response,
                citations = aiAgent.getLastCitations(),
                fileModifications = emptyList(),
                completionReport = report,
                requestStartMs = turnRequestStartMs,
                firstTokenMs = turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(report, emptyList())
            triggerAiAutoRenamingIfEligible()
        }
        activeAssistantMessageId = null
        activeUserMessageId = null
        setIdleUiState()
        AIAgentForegroundService.stop(appContext)
        dispatchNextQueuedSteeringIfAny()
    }

    private fun triggerAiAutoRenamingIfEligible() {
        val sm = sessionManager ?: return
        val conv = sm.getActiveConversation()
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

    private fun handleError(message: String) {
        flushPendingActivityEventsOnTerminal(activeAssistantMessageId)
        resetStreamBuffers()
        val (compMs, finalOut, tokPerSec) = computeFinalTurnMetrics()
        val wasBackup = activeTurnIsBackupOverride
        restorePrimaryModelIfBackupOverride()

        val displayMsg = message.removePrefix("PROVIDER_SWITCH_REQUIRED::").trim()
        statusText?.text = displayMsg

        val report = aiAgent.getLastCompletionReport()
        val mods = inFlightFileMods.values.toList()
        activeAssistantMessageId?.let { msgId ->
            sessionManager?.failAssistantMessage(
                messageId = msgId,
                errorMessage = displayMsg,
                fileModifications = mods,
                completionReport = report,
                requestStartMs = turnRequestStartMs,
                firstTokenMs = turnFirstTokenMs,
                completionMs = compMs,
                outputTokens = finalOut,
                tokensPerSecond = tokPerSec
            )
            bindTurnCheckpointIfAny(report, mods)
        }
        activeAssistantMessageId = null
        activeUserMessageId = null
        setIdleUiState()
        AIAgentForegroundService.stop(appContext)
        if (!wasBackup) {
            maybeNotifyBackupFailover(displayMsg)
        }
    }

    private fun bindTurnCheckpointIfAny(
        report: com.tom.rv2ide.artificial.chat.AgentCompletionReport?,
        mods: List<ChatFileModification>
    ) {
        val uId = activeUserMessageId ?: return
        val sid = report?.rollbackSessionId?.takeIf { it.isNotBlank() } ?: return
        val files = (report.filesModified.takeIf { it.isNotEmpty() } ?: mods.map { it.filePath }).distinct()
        if (files.isNotEmpty()) {
            sessionManager?.bindUserCheckpoint(uId, sid, files)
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

    fun cancel() {
        val cancelledId = activeRequestId.getAndSet(0L)
        val prevJob = executionJob
        executionJob = null
        clearSteeringQueue()
        aiAgent.cancelActiveRequest()
        prevJob?.cancel()
        resetStreamBuffers()
        restorePrimaryModelIfBackupOverride()
        AIAgentForegroundService.stop(appContext)
        val msgId = activeAssistantMessageId
        val reportOnCancel = aiAgent.getLastCompletionReport()
        val modsOnCancel = inFlightFileMods.values.toList()
        bindTurnCheckpointIfAny(reportOnCancel, modsOnCancel)
        activeAssistantMessageId = null
        activeUserMessageId = null
        if (cancelledId != 0L || prevJob?.isActive == true || msgId != null) {
            runOnMain {
                msgId?.let { sessionManager?.cancelAssistantMessage(it) }
                setIdleUiState()
            }
        }
    }
}