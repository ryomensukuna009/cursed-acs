/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.chat

import android.content.Context
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.CitationItem
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class ConversationSessionManager(
    private val storageDir: File
) {

    fun interface ConversationListener {
        fun onConversationUpdated(conversation: ChatConversation)
    }

    interface SessionListener : ConversationListener

    private val conversationsById = LinkedHashMap<String, ChatConversation>()
    private val activeConversationIdByProject = mutableMapOf<String, String>()
    private val draftByProject = mutableMapOf<String, String>()
    private val compactedMessagesByConvId = java.util.concurrent.ConcurrentHashMap<String, List<UnifiedChatMessage>>()
    private val runningSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val listeners = CopyOnWriteArrayList<ConversationListener>()
    private var lastStreamNotifyTime: Long = 0L
    private val STREAM_NOTIFY_INTERVAL_MS = 65L

    private val _activeConversationFlow = MutableStateFlow(ChatConversation())
    val activeConversationFlow: StateFlow<ChatConversation> = _activeConversationFlow.asStateFlow()

    private var currentProjectKey: String = ""
    @Volatile
    private var diskLoaded: Boolean = false
    private val persistGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile
    private var lastStreamPersistMs: Long = 0L
    private var pendingStreamPersistFuture: java.util.concurrent.ScheduledFuture<*>? = null
    private val streamPersistScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ChatStreamPersistDebounce").apply { isDaemon = true }
    }
    private val diskWriteExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ChatSessionPersistence").apply { isDaemon = true }
    }

    init {
        diskWriteExecutor.execute {
            loadFromDiskAsync()
        }
    }

    fun markSessionRunning(sessionId: String?, running: Boolean) {
        if (sessionId.isNullOrBlank()) return
        if (running) runningSessionIds.add(sessionId) else runningSessionIds.remove(sessionId)
    }

    fun isSessionRunning(sessionId: String?): Boolean {
        return !sessionId.isNullOrBlank() && runningSessionIds.contains(sessionId)
    }

    fun getRunningSessionIds(): Set<String> = runningSessionIds.toSet()

    @Synchronized
    fun getConversation(conversationId: String): ChatConversation? = conversationsById[conversationId]

    @Synchronized
    fun getConversationEngine(conversationId: String?): AgentEngineType {
        if (conversationId.isNullOrBlank()) return AgentEngineType.CURSED
        return conversationsById[conversationId]?.engineType ?: AgentEngineType.CURSED
    }

    @Synchronized
    fun setConversationEngine(conversationId: String, engineType: AgentEngineType): ChatConversation? {
        val conv = conversationsById[conversationId] ?: return null
        if (conv.engineType == engineType) return conv
        val updated = conv.copy(updatedAt = System.currentTimeMillis(), engineType = engineType)
        conversationsById[conversationId] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return updated
    }

    @Synchronized
    fun setActiveProjectPath(projectPath: String) {
        val norm = normalizeProjectKey(projectPath)
        if (norm.isNotEmpty()) {
            currentProjectKey = norm
        }
    }

    @Synchronized
    fun addListener(listener: ConversationListener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    @Synchronized
    fun removeListener(listener: ConversationListener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun getActiveConversation(projectPath: String = currentProjectKey): ChatConversation {
        val normKey = normalizeProjectKey(projectPath)
        if (normKey.isNotEmpty()) {
            currentProjectKey = normKey
        }
        val activeId = activeConversationIdByProject[currentProjectKey]
        val existing = if (activeId != null) conversationsById[activeId] else null
        if (existing != null) {
            _activeConversationFlow.value = existing
            return existing
        }

        // Find most recent conversation for this project, or create a new one
        val forProject = conversationsById.values
            .filter { normalizeProjectKey(it.projectPath) == currentProjectKey }
            .maxByOrNull { it.updatedAt }

        val resolved = forProject ?: ChatConversation(
            id = UUID.randomUUID().toString(),
            title = "New Conversation",
            projectPath = currentProjectKey
        ).also { created ->
            conversationsById[created.id] = created
            if (diskLoaded) {
                persistToDiskLocked()
            }
        }

        activeConversationIdByProject[currentProjectKey] = resolved.id
        _activeConversationFlow.value = resolved
        return resolved
    }

    @Synchronized
    fun startNewConversation(projectPath: String = currentProjectKey): ChatConversation {
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        currentProjectKey = normKey

        // If current active conversation is already completely empty, reuse it
        val currentId = activeConversationIdByProject[normKey]
        val current = currentId?.let { conversationsById[it] }
        if (current != null && current.messages.isEmpty()) {
            notifyListenersLocked(current)
            return current
        }

        val created = ChatConversation(
            id = UUID.randomUUID().toString(),
            title = "New Conversation",
            projectPath = normKey
        )
        conversationsById[created.id] = created
        activeConversationIdByProject[normKey] = created.id
        _activeConversationFlow.value = created
        persistToDiskLocked()
        notifyListenersLocked(created)
        return created
    }

    @Synchronized
    fun clearActiveConversation(projectPath: String = currentProjectKey): ChatConversation {
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        currentProjectKey = normKey
        val active = getActiveConversation(normKey)
        compactedMessagesByConvId.remove(active.id)
        val cleared = active.copy(
            title = "New Conversation",
            isCustomTitle = false,
            isTitleUserEdited = false,
            compactedBaseTokens = null,
            compactedAtMessageCount = 0,
            sessionRequests = 0,
            sessionPromptTokens = 0L,
            sessionCachedTokens = 0L,
            sessionCompletionTokens = 0L,
            lastPromptTokens = 0,
            updatedAt = System.currentTimeMillis(),
            messages = emptyList()
        )
        conversationsById[cleared.id] = cleared
        persistToDiskLocked()
        notifyListenersLocked(cleared)
        return cleared
    }

    @Synchronized
    fun getEffectiveContextTokens(conversation: ChatConversation): Int {
        if (conversation.messages.isEmpty()) return 0
        val estimated = estimateActiveContextTokens(conversation)
        return if (conversation.lastPromptTokens > 0) {
            maxOf(conversation.lastPromptTokens, estimated)
        } else {
            estimated
        }
    }

    @Synchronized
    fun recordSessionTurnTokenUsage(
        conversationId: String,
        promptTokens: Int,
        cachedTokens: Int,
        completionTokens: Int,
        lastTurnPromptTokens: Int = promptTokens
    ) {
        val conv = conversationsById[conversationId] ?: return
        val updated = conv.copy(
            sessionRequests = conv.sessionRequests + 1,
            sessionPromptTokens = conv.sessionPromptTokens + promptTokens.coerceAtLeast(0),
            sessionCachedTokens = conv.sessionCachedTokens + cachedTokens.coerceAtLeast(0),
            sessionCompletionTokens = conv.sessionCompletionTokens + completionTokens.coerceAtLeast(0),
            lastPromptTokens = if (lastTurnPromptTokens > 0) lastTurnPromptTokens else conv.lastPromptTokens
        )
        conversationsById[conversationId] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
    }

    @Synchronized
    fun estimateActiveContextTokens(conversation: ChatConversation): Int {
        val baseTokens = conversation.compactedBaseTokens
        val atCount = conversation.compactedAtMessageCount
        if (baseTokens != null && atCount in 1..conversation.messages.size) {
            val delta = conversation.messages.drop(atCount).sumOf { item ->
                if (item.role == ChatRole.SYSTEM) 0
                else ConversationCompactor.estimateMessageTokens(item.toUnifiedChatMessage())
            }
            return baseTokens + delta
        }
        return conversation.messages.sumOf { item ->
            if (item.role == ChatRole.SYSTEM) 0
            else ConversationCompactor.estimateMessageTokens(item.toUnifiedChatMessage())
        }
    }

    @Synchronized
    fun compactActiveConversation(
        projectPath: String = currentProjectKey,
        capabilities: com.tom.rv2ide.artificial.providers.ModelCapabilities? = null
    ): CompactionResult {
        val conv = getActiveConversation(projectPath)
        val nonSystem = conv.messages.filter { it.role != ChatRole.SYSTEM }
        if (nonSystem.isEmpty()) {
            return CompactionResult(
                messages = emptyList(),
                compacted = false,
                estimatedTokensBefore = 0,
                estimatedTokensAfter = 0,
                prunedToolOutputsCount = 0,
                prunedTurnsCount = 0,
                contextLimitUsed = capabilities?.contextLength ?: ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT,
                isEstimatedLimit = capabilities?.contextLength == null
            )
        }

        val workingUnified = buildUnifiedHistoryForCompactionLocked(conv)
        val result = ConversationCompactor.compactMessages(
            messages = workingUnified,
            capabilities = capabilities,
            systemPrompt = null,
            tools = emptyList(),
            forceCompaction = true
        )

        if (result.compacted && result.messages.isNotEmpty()) {
            compactedMessagesByConvId[conv.id] = result.messages
            val noticeText = result.summaryNotice
                ?: "Context compacted · ${result.utilizationBeforePct}% → ${result.utilizationAfterPct}%"
            val pillMsg = ChatMessageItem(
                conversationId = conv.id,
                role = ChatRole.SYSTEM,
                content = noticeText,
                activeToolStatus = "compaction_notice"
            )
            val newMessages = conv.messages + pillMsg
            val updated = conv.copy(
                messages = newMessages,
                compactedBaseTokens = result.estimatedTokensAfter,
                compactedAtMessageCount = newMessages.size,
                lastPromptTokens = result.estimatedTokensAfter,
                updatedAt = System.currentTimeMillis()
            )
            conversationsById[conv.id] = updated
            persistToDiskLocked()
            notifyListenersLocked(updated)
        }
        return result
    }

    @Synchronized
    fun recordAutoCompaction(
        notice: String,
        afterTokens: Int,
        projectPath: String = currentProjectKey,
        conversationId: String? = null
    ): ChatConversation {
        val conv = (conversationId?.let { conversationsById[it] }) ?: getActiveConversation(projectPath)
        val pillMsg = ChatMessageItem(
            conversationId = conv.id,
            role = ChatRole.SYSTEM,
            content = notice,
            activeToolStatus = "compaction_notice"
        )
        val msgs = conv.messages.toMutableList()
        val hasTrailingStreaming = msgs.lastOrNull()?.isStreaming == true
        if (hasTrailingStreaming) {
            msgs.add(msgs.lastIndex, pillMsg)
        } else {
            msgs.add(pillMsg)
        }
        val anchorCount = if (hasTrailingStreaming) (msgs.size - 1).coerceAtLeast(0) else msgs.size
        val updated = conv.copy(
            messages = msgs,
            compactedBaseTokens = afterTokens,
            compactedAtMessageCount = anchorCount,
            lastPromptTokens = afterTokens,
            updatedAt = System.currentTimeMillis()
        )
        conversationsById[conv.id] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return updated
    }

    private fun buildUnifiedHistoryForCompactionLocked(conv: ChatConversation): List<UnifiedChatMessage> {
        val cachedPrefix = compactedMessagesByConvId[conv.id]
        val atCount = conv.compactedAtMessageCount
        return if (cachedPrefix != null && atCount in 1..conv.messages.size) {
            val tail = conv.messages.drop(atCount)
                .filter { it.role != ChatRole.SYSTEM && !it.isStreaming && !it.isError }
                .map { it.toUnifiedChatMessage() }
            cachedPrefix + tail
        } else {
            conv.messages
                .filter { it.role != ChatRole.SYSTEM && !it.isStreaming && !it.isError }
                .map { it.toUnifiedChatMessage() }
        }
    }

    @Synchronized
    fun updateConversationMessages(conversationId: String, newMessages: List<ChatMessageItem>): ChatConversation? {
        val target = conversationsById[conversationId] ?: return null
        val updated = target.copy(
            updatedAt = System.currentTimeMillis(),
            messages = newMessages
        )
        conversationsById[conversationId] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return updated
    }

    @Synchronized
    fun switchConversation(conversationId: String, projectPath: String = currentProjectKey): ChatConversation? {
        val target = conversationsById[conversationId] ?: return null
        val normKey = normalizeProjectKey(target.projectPath).ifEmpty { normalizeProjectKey(projectPath).ifEmpty { currentProjectKey } }
        currentProjectKey = normKey
        activeConversationIdByProject[normKey] = target.id
        _activeConversationFlow.value = target
        persistToDiskLocked()
        notifyListenersLocked(target)
        return target
    }

    @Synchronized
    fun renameConversation(conversationId: String, newTitle: String): ChatConversation? {
        val target = conversationsById[conversationId] ?: return null
        val clean = newTitle.trim().ifEmpty { target.title }
        val renamed = target.copy(
            title = clean,
            isCustomTitle = true,
            isTitleUserEdited = true,
            updatedAt = System.currentTimeMillis()
        )
        conversationsById[conversationId] = renamed
        persistToDiskLocked()
        notifyListenersLocked(renamed)
        return renamed
    }

    /**
     * Applies an automatically generated title without marking the session as user-edited,
     * so subsequent substantive turns or upgrades are never locked out.
     */
    @Synchronized
    fun applyAutoTitle(conversationId: String, autoTitle: String): ChatConversation? {
        val target = conversationsById[conversationId] ?: return null
        if (target.isTitleUserEdited || target.isCustomTitle) return target
        val clean = autoTitle.trim()
        if (clean.isEmpty() || SmartTitleGenerator.isGenericTitle(clean)) return target
        if (target.title == clean) return target
        val updated = target.copy(
            title = clean,
            isCustomTitle = false,
            isTitleUserEdited = false,
            updatedAt = System.currentTimeMillis()
        )
        conversationsById[conversationId] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return updated
    }

    @Synchronized
    fun deleteConversation(conversationId: String, projectPath: String = currentProjectKey): ChatConversation {
        conversationsById.remove(conversationId)
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        if (activeConversationIdByProject[normKey] == conversationId) {
            activeConversationIdByProject.remove(normKey)
        }
        persistToDiskLocked()
        val nextActive = getActiveConversation(normKey)
        notifyListenersLocked(nextActive)
        return nextActive
    }

    @Synchronized
    fun deleteConversations(conversationIds: Collection<String>, projectPath: String = currentProjectKey): ChatConversation {
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        for (id in conversationIds) {
            conversationsById.remove(id)
            if (activeConversationIdByProject[normKey] == id) {
                activeConversationIdByProject.remove(normKey)
            }
        }
        persistToDiskLocked()
        val nextActive = getActiveConversation(normKey)
        notifyListenersLocked(nextActive)
        return nextActive
    }

    fun exportConversationToTxt(conversation: ChatConversation, projectRoot: File? = null): File? {
        val rootCandidate: File? = projectRoot?.takeIf { it.exists() && it.isDirectory }
            ?: try { com.tom.rv2ide.utils.ProjectHelper.getProjectRoot() } catch (_: Throwable) { null }
            ?: try { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir() } catch (_: Throwable) { null }
            ?: if (conversation.projectPath.isNotBlank()) File(conversation.projectPath).takeIf { it.exists() } else null

        val rootDir = rootCandidate ?: return null

        val baseTitle = conversation.title.trim().ifEmpty { "chat-transcript" }
        val safeTitle = baseTitle.replace(Regex("""[\\/:*?"<>|]"""), "_").trim()

        var targetFile = File(rootDir, "$safeTitle.txt")
        var index = 1
        while (targetFile.exists()) {
            targetFile = File(rootDir, "$safeTitle ($index).txt")
            index++
        }

        val transcript = buildString {
            appendLine("======================================================================")
            appendLine("CURSED-ACS AI Chat Transcript: ${conversation.title}")
            appendLine("Project: ${rootDir.name} (${rootDir.absolutePath})")
            appendLine("Date: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}")
            appendLine("Messages: ${conversation.messages.size}")
            appendLine("======================================================================\n")

            for (msg in conversation.messages) {
                val role = when (msg.role) {
                    ChatRole.USER -> "USER"
                    ChatRole.ASSISTANT -> "ASSISTANT (${msg.providerName ?: msg.providerId ?: "AI"})"
                    ChatRole.SYSTEM -> "SYSTEM"
                    else -> msg.role.name
                }
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(msg.timestamp))
                appendLine("----------------------------------------------------------------------")
                appendLine("[$time] $role:")
                appendLine("----------------------------------------------------------------------")
                appendLine(msg.content.trim())
                appendLine()
            }
        }

        targetFile.writeText(transcript, Charsets.UTF_8)
        return targetFile
    }

    @Synchronized
    fun listConversations(projectPath: String? = null): List<ChatConversation> {
        val filterKey = projectPath?.let { normalizeProjectKey(it) }
        return conversationsById.values
            .filter { conv ->
                if (!filterKey.isNullOrEmpty()) {
                    normalizeProjectKey(conv.projectPath) == filterKey
                } else {
                    true
                }
            }
            .sortedByDescending { it.updatedAt }
    }

    @Synchronized
    fun appendUserMessage(
        content: String,
        providerId: String? = null,
        providerName: String? = null,
        modelId: String? = null,
        projectPath: String = currentProjectKey,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        attachedMentions: List<AttachedMentionRef> = emptyList(),
        conversationId: String? = null
    ): ChatMessageItem {
        val conv = (conversationId?.let { conversationsById[it] }) ?: getActiveConversation(projectPath)
        val lastTs = conv.messages.lastOrNull()?.timestamp ?: 0L
        val msgTs = maxOf(System.currentTimeMillis(), lastTs + 1L)
        val msg = ChatMessageItem(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = ChatRole.USER,
            content = content.trim(),
            timestamp = msgTs,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            imageBase64 = imageBase64,
            imageMimeType = imageMimeType,
            attachedMentions = attachedMentions
        )
        val allMessages = conv.messages + msg
        val userMsgCount = allMessages.count { it.role == ChatRole.USER }
        val substantiveCount = allMessages.count {
            it.role == ChatRole.USER && !SmartTitleGenerator.isGenericTitle(SmartTitleGenerator.generateTitle(it.content))
        }
        val isGenericTitle = SmartTitleGenerator.isGenericTitle(conv.title)
        val isLockedByUser = conv.isTitleUserEdited || conv.isCustomTitle
        val shouldUpdateTitle = !isLockedByUser && (isGenericTitle || substantiveCount <= 1 || userMsgCount <= 3)
        val newTitle = if (shouldUpdateTitle) {
            val derived = SmartTitleGenerator.deriveFromConversation(allMessages)
            if (!SmartTitleGenerator.isGenericTitle(derived)) {
                derived
            } else {
                conv.title
            }
        } else {
            conv.title
        }

        val updated = conv.copy(
            title = newTitle,
            updatedAt = msg.timestamp,
            messages = allMessages
        )
        conversationsById[conv.id] = updated
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return msg
    }

    @Synchronized
    fun appendAssistantMessage(
        content: String,
        providerId: String? = null,
        providerName: String? = null,
        modelId: String? = null,
        projectPath: String = currentProjectKey
    ): ChatMessageItem {
        val begun = beginAssistantMessage(providerId, providerName, modelId, null, projectPath)
        return completeAssistantMessage(begun.id, content) ?: begun
    }

    @Synchronized
    fun beginAssistantMessage(
        providerId: String? = null,
        providerName: String? = null,
        modelId: String? = null,
        initialStatus: String? = "Analyzing your request...",
        projectPath: String = currentProjectKey,
        requestStartMs: Long = System.currentTimeMillis(),
        conversationId: String? = null
    ): ChatMessageItem {
        val conv = (conversationId?.let { conversationsById[it] }) ?: getActiveConversation(projectPath)
        val lastTs = conv.messages.lastOrNull()?.timestamp ?: 0L
        val msgTs = maxOf(System.currentTimeMillis(), requestStartMs, lastTs + 1L)
        val msg = ChatMessageItem(
            id = UUID.randomUUID().toString(),
            conversationId = conv.id,
            role = ChatRole.ASSISTANT,
            content = "",
            timestamp = msgTs,
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            isStreaming = true,
            activeToolStatus = initialStatus,
            toolStatusHistory = if (!initialStatus.isNullOrBlank()) listOf(initialStatus) else emptyList(),
            requestStartMs = maxOf(requestStartMs, msgTs)
        )
        val updated = conv.copy(
            updatedAt = msg.timestamp,
            messages = conv.messages + msg
        )
        conversationsById[conv.id] = updated
        lastStreamPersistMs = System.currentTimeMillis()
        persistToDiskLocked()
        notifyListenersLocked(updated)
        return msg
    }

    @Synchronized
    fun updateAssistantStreamingState(
        messageId: String,
        fullTextSoFar: String? = null,
        activeToolStatus: String? = null,
        appendToolStatusToHistory: Boolean = false,
        citations: List<CitationItem>? = null,
        fileModifications: List<ChatFileModification>? = null,
        firstTokenMs: Long? = null,
        outputTokens: Int? = null,
        tokensPerSecond: Double? = null,
        forceNotify: Boolean = false
    ): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        val displayContent = if (fullTextSoFar != null) {
            formatDisplayContentFromModelStream(fullTextSoFar)
        } else {
            existing.content
        }
        val updatedToolHistory = if (appendToolStatusToHistory && !activeToolStatus.isNullOrBlank()) {
            if (existing.toolStatusHistory.lastOrNull() != activeToolStatus) {
                existing.toolStatusHistory + activeToolStatus
            } else {
                existing.toolStatusHistory
            }
        } else {
            existing.toolStatusHistory
        }
        val updatedBlocks = applyStreamingTextToBlocks(existing.blocks, displayContent)
        val updatedMsg = existing.copy(
            content = displayContent,
            rawModelResponse = fullTextSoFar ?: existing.rawModelResponse,
            isStreaming = true,
            activeToolStatus = activeToolStatus ?: existing.activeToolStatus,
            toolStatusHistory = updatedToolHistory,
            citations = citations ?: existing.citations,
            fileModifications = fileModifications ?: existing.fileModifications,
            firstTokenMs = firstTokenMs?.takeIf { it > 0L } ?: existing.firstTokenMs,
            outputTokens = outputTokens?.takeIf { it >= 0 } ?: existing.outputTokens,
            tokensPerSecond = tokensPerSecond?.takeIf { it >= 0.0 } ?: existing.tokensPerSecond,
            blocks = updatedBlocks
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        persistStreamingDebouncedLocked()
        val now = System.currentTimeMillis()
        val isToolTransition = activeToolStatus != null && activeToolStatus != existing.activeToolStatus
        if (forceNotify || now - lastStreamNotifyTime >= STREAM_NOTIFY_INTERVAL_MS || isToolTransition) {
            lastStreamNotifyTime = now
            notifyListenersLocked(updatedConv)
        }
        return updatedMsg
    }

    @Synchronized
    fun appendOrUpdateActivityEvent(
        messageId: String,
        event: AgentActivityEvent,
        forceNotify: Boolean = false
    ): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        val timeline = existing.activityTimeline.toMutableList()
        val existingIdx = timeline.indexOfFirst { it.id == event.id }
        if (existingIdx >= 0) {
            timeline[existingIdx] = event
        } else {
            timeline.add(event)
        }
        val updatedBlocks = applyActivityEventToBlocks(existing.blocks, event)
        val updatedMsg = existing.copy(
            activityTimeline = timeline,
            activeToolStatus = if (event.status == ActivityEventStatus.RUNNING) event.title else existing.activeToolStatus,
            blocks = updatedBlocks
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        if (event.status != ActivityEventStatus.RUNNING) {
            // Save immediately whenever any tool call or thought block finishes
            pendingStreamPersistFuture?.cancel(false)
            pendingStreamPersistFuture = null
            lastStreamPersistMs = System.currentTimeMillis()
            persistToDiskLocked()
        } else {
            persistStreamingDebouncedLocked()
        }
        val now = System.currentTimeMillis()
        if (forceNotify || now - lastStreamNotifyTime >= STREAM_NOTIFY_INTERVAL_MS || event.status != ActivityEventStatus.RUNNING) {
            lastStreamNotifyTime = now
            notifyListenersLocked(updatedConv)
        }
        return updatedMsg
    }

    @Synchronized
    fun completeAssistantMessage(
        messageId: String,
        finalModelText: String,
        citations: List<CitationItem> = emptyList(),
        fileModifications: List<ChatFileModification> = emptyList(),
        completionReport: AgentCompletionReport? = null,
        requestStartMs: Long = 0L,
        firstTokenMs: Long = 0L,
        completionMs: Long = 0L,
        outputTokens: Int = 0,
        tokensPerSecond: Double = 0.0
    ): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        val cleanVisibleText = formatDisplayContentFromModelStream(finalModelText).ifBlank {
            if (fileModifications.isNotEmpty()) {
                val count = fileModifications.count { it.success }
                "Applied changes to $count file(s)."
            } else if (existing.activityTimeline.isNotEmpty()) {
                val lastAct = existing.activityTimeline.lastOrNull()
                lastAct?.title ?: "Action finished successfully."
            } else {
                finalModelText.trim().ifBlank { "Operation completed." }
            }
        }
        val mergedCitations = if (citations.isNotEmpty()) citations else existing.citations
        val mergedMods = if (fileModifications.isNotEmpty()) fileModifications else existing.fileModifications
        val finalizedTimeline = existing.activityTimeline.map { act ->
            if (act.status == ActivityEventStatus.RUNNING) {
                act.copy(status = ActivityEventStatus.COMPLETED)
            } else {
                act
            }
        }
        val finalizedBlocks = finalizeBlocks(
            existing = applyStreamingTextToBlocks(existing.blocks, cleanVisibleText),
            terminalStatus = ActivityEventStatus.COMPLETED
        )

        val updatedMsg = existing.copy(
            content = cleanVisibleText,
            rawModelResponse = finalModelText,
            isStreaming = false,
            isError = false,
            isCancelled = false,
            activeToolStatus = null,
            activityTimeline = finalizedTimeline,
            citations = mergedCitations,
            fileModifications = mergedMods,
            completionReport = completionReport ?: existing.completionReport,
            requestStartMs = requestStartMs.takeIf { it > 0L } ?: existing.requestStartMs,
            firstTokenMs = firstTokenMs.takeIf { it > 0L } ?: existing.firstTokenMs,
            completionMs = completionMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            outputTokens = outputTokens.takeIf { it > 0 } ?: existing.outputTokens,
            tokensPerSecond = tokensPerSecond.takeIf { it > 0.0 } ?: existing.tokensPerSecond,
            blocks = finalizedBlocks
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val userMsgCount = newMessages.count { it.role == ChatRole.USER }
        val substantiveCount = newMessages.count {
            it.role == ChatRole.USER && !SmartTitleGenerator.isGenericTitle(SmartTitleGenerator.generateTitle(it.content))
        }
        val isGenericTitle = SmartTitleGenerator.isGenericTitle(conv.title)
        val isLockedByUser = conv.isTitleUserEdited || conv.isCustomTitle
        val shouldUpdateTitle = !isLockedByUser && (isGenericTitle || substantiveCount <= 1 || userMsgCount <= 3)
        val smartTitle = if (shouldUpdateTitle) {
            val candidate = SmartTitleGenerator.deriveFromConversation(newMessages)
            if (!SmartTitleGenerator.isGenericTitle(candidate)) candidate else conv.title
        } else {
            conv.title
        }
        val updatedConv = conv.copy(title = smartTitle, updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return updatedMsg
    }

    @Synchronized
    fun failAssistantMessage(
        messageId: String,
        errorMessage: String,
        fileModifications: List<ChatFileModification> = emptyList(),
        completionReport: AgentCompletionReport? = null,
        requestStartMs: Long = 0L,
        firstTokenMs: Long = 0L,
        completionMs: Long = 0L,
        outputTokens: Int = 0,
        tokensPerSecond: Double = 0.0
    ): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        val partialContent = existing.content.trim()
        val cleanMsg = errorMessage.removePrefix("❌").removePrefix("⚠️").trim()
        val combinedContent = if (partialContent.isNotEmpty()) {
            "$partialContent\n\n---\n$cleanMsg"
        } else {
            cleanMsg
        }
        val finalizedBlocks = finalizeBlocks(existing.blocks, ActivityEventStatus.FAILED)
        val updatedMsg = existing.copy(
            content = combinedContent,
            isStreaming = false,
            isError = true,
            activeToolStatus = null,
            fileModifications = if (fileModifications.isNotEmpty()) fileModifications else existing.fileModifications,
            completionReport = completionReport ?: existing.completionReport,
            requestStartMs = requestStartMs.takeIf { it > 0L } ?: existing.requestStartMs,
            firstTokenMs = firstTokenMs.takeIf { it > 0L } ?: existing.firstTokenMs,
            completionMs = completionMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            outputTokens = outputTokens.takeIf { it > 0 } ?: existing.outputTokens,
            tokensPerSecond = tokensPerSecond.takeIf { it > 0.0 } ?: existing.tokensPerSecond,
            blocks = finalizedBlocks
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return updatedMsg
    }

    @Synchronized
    fun cancelAssistantMessage(
        messageId: String
    ): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        if (!existing.isStreaming && existing.isCancelled) {
            return existing
        }
        val stoppedMarker = "*(⏹️ Generation stopped by user)*"
        val partialContent = existing.content.trim()
        val displayContent = when {
            partialContent.isNotEmpty() && partialContent.contains("Generation stopped by user") -> partialContent
            partialContent.isNotEmpty() -> "$partialContent\n\n$stoppedMarker"
            else -> stoppedMarker
        }
        val finalizedTimeline = existing.activityTimeline.map { act ->
            if (act.status == ActivityEventStatus.RUNNING) {
                act.copy(status = ActivityEventStatus.CANCELLED)
            } else {
                act
            }
        }
        val blocksWithStop = applyStreamingTextToBlocks(existing.blocks, displayContent)
        val finalizedBlocks = finalizeBlocks(blocksWithStop, ActivityEventStatus.CANCELLED)
        val updatedMsg = existing.copy(
            content = displayContent,
            isStreaming = false,
            isCancelled = true,
            activeToolStatus = null,
            activityTimeline = finalizedTimeline,
            blocks = finalizedBlocks
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        pendingStreamPersistFuture?.cancel(false)
        pendingStreamPersistFuture = null
        lastStreamPersistMs = System.currentTimeMillis()
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return updatedMsg
    }

    /**
     * Marks an assistant message's completion report as rolled back and persists the updated conversation.
     */
    @Synchronized
    fun markSessionRolledBack(messageId: String): ChatMessageItem? {
        val (conv, idx, existing) = findMessageLocked(messageId) ?: return null
        val report = existing.completionReport ?: return null
        val updatedReport = report.copy(
            isRolledBack = true,
            verificationLevel = VerificationLevel.ROLLED_BACK
        )
        val updatedMsg = existing.copy(completionReport = updatedReport)
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }
        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return updatedMsg
    }

    @Synchronized
    fun bindUserCheckpoint(
        userMessageId: String,
        sessionId: String,
        files: List<String>
    ): ChatMessageItem? {
        if (userMessageId.isBlank() || sessionId.isBlank() || files.isEmpty()) return null
        val (conv, idx, existing) = findMessageLocked(userMessageId) ?: return null
        if (existing.role != ChatRole.USER) return null

        val updatedMsg = existing.copy(
            checkpointSessionId = sessionId,
            checkpointFiles = files.distinct(),
            isCheckpointReverted = false
        )
        val newMessages = conv.messages.toMutableList().apply { set(idx, updatedMsg) }

        // Cap stored user checkpoints per conversation to recent 15 turns
        val checkpointIndices = newMessages.indices.filter { i ->
            val m = newMessages[i]
            m.role == ChatRole.USER && !m.checkpointSessionId.isNullOrBlank()
        }
        if (checkpointIndices.size > 15) {
            val toTrim = checkpointIndices.dropLast(15)
            for (trimIdx in toTrim) {
                val old = newMessages[trimIdx]
                newMessages[trimIdx] = old.copy(
                    checkpointSessionId = null,
                    checkpointFiles = emptyList()
                )
            }
        }

        val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
        conversationsById[conv.id] = updatedConv
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return updatedMsg
    }

    @Synchronized
    fun getRevertSessionsFromUserMessage(
        userMessageId: String,
        projectPath: String = currentProjectKey
    ): List<String> {
        val conv = findMessageLocked(userMessageId)?.first ?: getActiveConversation(projectPath)
        val startIdx = conv.messages.indexOfFirst { it.id == userMessageId }
        if (startIdx < 0) return emptyList()

        val sessions = LinkedHashSet<String>()
        for (i in startIdx until conv.messages.size) {
            val m = conv.messages[i]
            if (m.role == ChatRole.USER && !m.isCheckpointReverted && !m.checkpointSessionId.isNullOrBlank()) {
                sessions.add(m.checkpointSessionId)
            } else if (m.role == ChatRole.ASSISTANT) {
                val rep = m.completionReport
                if (rep != null && !rep.isRolledBack && !rep.rollbackSessionId.isNullOrBlank() && rep.filesModified.isNotEmpty()) {
                    sessions.add(rep.rollbackSessionId)
                }
            }
        }
        return sessions.toList()
    }

    @Synchronized
    fun markCheckpointsRevertedFrom(
        userMessageId: String,
        projectPath: String = currentProjectKey
    ) {
        val conv = findMessageLocked(userMessageId)?.first ?: getActiveConversation(projectPath)
        val startIdx = conv.messages.indexOfFirst { it.id == userMessageId }
        if (startIdx < 0) return

        val newMessages = conv.messages.toMutableList()
        var changed = false
        for (i in startIdx until newMessages.size) {
            val m = newMessages[i]
            if (m.role == ChatRole.USER && !m.checkpointSessionId.isNullOrBlank() && !m.isCheckpointReverted) {
                newMessages[i] = m.copy(isCheckpointReverted = true)
                changed = true
            } else if (m.role == ChatRole.ASSISTANT) {
                val rep = m.completionReport
                if (rep != null && !rep.isRolledBack && !rep.rollbackSessionId.isNullOrBlank()) {
                    newMessages[i] = m.copy(
                        completionReport = rep.copy(
                            isRolledBack = true,
                            verificationLevel = VerificationLevel.ROLLED_BACK
                        )
                    )
                    changed = true
                }
            }
        }
        if (changed) {
            val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = newMessages)
            conversationsById[conv.id] = updatedConv
            persistToDiskLocked()
            notifyListenersLocked(updatedConv)
        }
    }

    /**
     * Truncates the conversation starting at [messageId] (removing [messageId] and all downstream turns)
     * so an edited user prompt can be re-sent cleanly without duplicating messages or leaving stale turns.
     */
    @Synchronized
    fun truncateConversationFromMessage(
        messageId: String,
        projectPath: String = currentProjectKey
    ): ChatMessageItem? {
        val (conv, idx, targetMsg) = findMessageLocked(messageId) ?: return null
        val trimmedMessages = conv.messages.subList(0, idx).toList()
        val invalidateCompaction = conv.compactedAtMessageCount > idx
        if (invalidateCompaction) {
            compactedMessagesByConvId.remove(conv.id)
        }
        val updatedConv = conv.copy(
            messages = trimmedMessages,
            compactedBaseTokens = if (invalidateCompaction) null else conv.compactedBaseTokens,
            compactedAtMessageCount = if (invalidateCompaction) 0 else conv.compactedAtMessageCount,
            updatedAt = System.currentTimeMillis()
        )
        conversationsById[conv.id] = updatedConv
        persistToDiskLocked()
        notifyListenersLocked(updatedConv)
        return targetMsg
    }


    /**
     * Finds the user prompt corresponding to an assistant message (or user message) for Retry / Regenerate,
     * removes only the failed/regenerated assistant bubble if it is the latest message, and preserves all earlier history!
     */
    @Synchronized
    fun prepareRetryOrRegenerate(messageId: String): String? {
        val (conv, idx, targetMsg) = findMessageLocked(messageId) ?: return null
        if (targetMsg.role == ChatRole.USER) {
            return targetMsg.content
        }
        // Find the preceding USER message
        var userPrompt: String? = null
        for (i in (idx - 1) downTo 0) {
            if (conv.messages[i].role == ChatRole.USER) {
                userPrompt = conv.messages[i].content
                break
            }
        }
        if (userPrompt != null && idx == conv.messages.lastIndex) {
            // Remove only the last assistant response being regenerated; keep the user message and all prior turns intact!
            val trimmedMessages = conv.messages.subList(0, idx)
            val updatedConv = conv.copy(updatedAt = System.currentTimeMillis(), messages = trimmedMessages)
            conversationsById[conv.id] = updatedConv
            persistToDiskLocked()
            notifyListenersLocked(updatedConv)
        }
        return userPrompt
    }

    /**
     * Builds the multi-turn model request history with context-budget management.
     * - Never truncates the visible UI conversation list.
     * - Preserves prior USER and ASSISTANT turns in chronological order.
     * - Does not duplicate system prompts or full project file dumps across old turns.
     * - Summarizes oldest turns safely when character/token budget is exceeded.
     */
    @Synchronized
    fun buildModelRequestMessages(
        conversationId: String?,
        latestUserPromptWithProjectContext: String,
        latestRawUserText: String,
        maxContextTokens: Int? = null,
        reservedSystemAndOutputTokens: Int = 6000
    ): List<UnifiedChatMessage> {
        val conv = (if (conversationId != null) conversationsById[conversationId] else getActiveConversation())
            ?: return listOf(UnifiedChatMessage(role = ChatRole.USER, content = latestUserPromptWithProjectContext))

        // Exclude any currently streaming placeholder at the tail and the just-appended user turn matching latestRawUserText
        val completedMessages = conv.messages.filter { !it.isStreaming && it.role != ChatRole.SYSTEM }
        val priorTurns = if (completedMessages.lastOrNull()?.role == ChatRole.USER &&
            completedMessages.last().content.trim() == latestRawUserText.trim()
        ) {
            completedMessages.dropLast(1)
        } else {
            completedMessages
        }

        val cachedCompactedPrefix = compactedMessagesByConvId[conv.id]
        val compactedIdx = conv.compactedAtMessageCount
        if (cachedCompactedPrefix != null && compactedIdx in 1..conv.messages.size) {
            val tailItems = conv.messages.drop(compactedIdx)
                .filter { !it.isStreaming && it.role != ChatRole.SYSTEM }
            val tailPrior = if (tailItems.lastOrNull()?.role == ChatRole.USER &&
                tailItems.last().content.trim() == latestRawUserText.trim()
            ) {
                tailItems.dropLast(1)
            } else {
                tailItems
            }
            val formattedTail = tailPrior.mapNotNull { item ->
                when (item.role) {
                    ChatRole.USER -> UnifiedChatMessage(ChatRole.USER, item.content, imageBase64 = item.imageBase64, imageMimeType = item.imageMimeType)
                    ChatRole.ASSISTANT -> if (item.isError) null else UnifiedChatMessage(ChatRole.ASSISTANT, item.content, toolCalls = item.toolCalls)
                    ChatRole.TOOL -> UnifiedChatMessage(ChatRole.TOOL, item.content, toolResult = item.toolResult)
                    else -> null
                }
            }
            val lastUserMsg = conv.messages.lastOrNull { it.role == ChatRole.USER }
            val combined = cachedCompactedPrefix + formattedTail + UnifiedChatMessage(
                role = ChatRole.USER,
                content = latestUserPromptWithProjectContext,
                imageBase64 = lastUserMsg?.imageBase64,
                imageMimeType = lastUserMsg?.imageMimeType
            )
            return combined
        }

        if (priorTurns.isEmpty()) {
            val lastUserMsg = conv.messages.lastOrNull { it.role == ChatRole.USER }
            return listOf(
                UnifiedChatMessage(
                    role = ChatRole.USER,
                    content = latestUserPromptWithProjectContext,
                    imageBase64 = lastUserMsg?.imageBase64,
                    imageMimeType = lastUserMsg?.imageMimeType
                )
            )
        }

        val effectiveTokenLimit = (maxContextTokens ?: ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT).coerceAtLeast(8192)
        val latestPromptTokens = estimateTokens(latestUserPromptWithProjectContext)
        val availableHistoryTokens = (effectiveTokenLimit - reservedSystemAndOutputTokens - latestPromptTokens)
            .coerceAtLeast(MIN_HISTORY_TOKEN_BUDGET)
        val availableHistoryChars = availableHistoryTokens * CHARS_PER_TOKEN

        val formattedPriorTurns = priorTurns.mapNotNull { item ->
            when (item.role) {
                ChatRole.USER -> UnifiedChatMessage(
                    role = ChatRole.USER,
                    content = item.content,
                    imageBase64 = item.imageBase64,
                    imageMimeType = item.imageMimeType
                )
                ChatRole.ASSISTANT -> {
                    if (item.isError) {
                        // Skip pure error/rate-limit messages from polluting LLM context
                        null
                    } else {
                        val modSummary = if (item.fileModifications.isNotEmpty()) {
                            "\n[Modified files in this turn: ${item.fileModifications.joinToString(", ") { "${it.fileName} (${it.statusMessage})" }}]"
                        } else {
                            ""
                        }
                        val timelineSummary = if (item.isCancelled && item.activityTimeline.isNotEmpty()) {
                            val steps = item.activityTimeline
                                .filter { it.eventType != ActivityEventType.THINKING }
                                .takeLast(10)
                                .joinToString(" -> ") { "${it.title} (${it.status.name.lowercase()})" }
                            if (steps.isNotBlank()) "\n[Interrupted turn tool steps: $steps]" else ""
                        } else {
                            ""
                        }
                        UnifiedChatMessage(
                            role = ChatRole.ASSISTANT,
                            content = (item.content + modSummary + timelineSummary).trim(),
                            toolCalls = item.toolCalls
                        )
                    }
                }
                ChatRole.TOOL -> UnifiedChatMessage(
                    role = ChatRole.TOOL,
                    content = item.content,
                    toolResult = item.toolResult
                )
                else -> null
            }
        }

        // Group formattedPriorTurns into atomic message batches to preserve tool-pairing integrity.
        // A tool interaction batch consists of an ASSISTANT message with toolCalls followed by its matching TOOL results.
        val atomicBatches = mutableListOf<List<UnifiedChatMessage>>()
        var batchIdx = 0
        while (batchIdx < formattedPriorTurns.size) {
            val currentMsg = formattedPriorTurns[batchIdx]
            if (currentMsg.role == ChatRole.ASSISTANT && currentMsg.toolCalls.isNotEmpty()) {
                val toolBatch = mutableListOf(currentMsg)
                var nextIdx = batchIdx + 1
                while (nextIdx < formattedPriorTurns.size && formattedPriorTurns[nextIdx].role == ChatRole.TOOL) {
                    toolBatch.add(formattedPriorTurns[nextIdx])
                    nextIdx++
                }
                atomicBatches.add(toolBatch)
                batchIdx = nextIdx
            } else {
                atomicBatches.add(listOf(currentMsg))
                batchIdx++
            }
        }

        // Walk backwards from most recent batches to keep recent turns verbatim within budget
        val keptRecent = ArrayDeque<UnifiedChatMessage>()
        var usedChars = 0
        var omittedCount = 0
        val omittedTurns = mutableListOf<UnifiedChatMessage>()

        for (bIdx in atomicBatches.indices.reversed()) {
            val batch = atomicBatches[bIdx]
            val batchChars = batch.sumOf { it.content.length }
            if (usedChars + batchChars <= availableHistoryChars || keptRecent.isEmpty()) {
                for (msg in batch.reversed()) {
                    val cappedContent = if (msg.content.length > MAX_SINGLE_HISTORICAL_TURN_CHARS) {
                        msg.content.take(MAX_SINGLE_HISTORICAL_TURN_CHARS) + "\n...[truncated historical turn]..."
                    } else {
                        msg.content
                    }
                    keptRecent.addFirst(msg.copy(content = cappedContent))
                    usedChars += cappedContent.length
                }
            } else {
                omittedCount += batch.size
                omittedTurns.addAll(0, batch)
            }
        }

        val result = mutableListOf<UnifiedChatMessage>()
        if (omittedCount > 0 && omittedTurns.isNotEmpty()) {
            val summaryText = buildOmittedTurnsSummary(omittedTurns)
            result.add(
                UnifiedChatMessage(
                    role = ChatRole.USER,
                    content = "[Earlier Conversation Context Summary (${omittedTurns.size} earlier messages summarized to fit context window)]:\n$summaryText"
                )
            )
            result.add(
                UnifiedChatMessage(
                    role = ChatRole.ASSISTANT,
                    content = "Understood. I have the context from those earlier turns."
                )
            )
        }

        result.addAll(keptRecent)
        val lastUserMsg = conv.messages.lastOrNull { it.role == ChatRole.USER }
        result.add(
            UnifiedChatMessage(
                role = ChatRole.USER,
                content = latestUserPromptWithProjectContext,
                imageBase64 = lastUserMsg?.imageBase64,
                imageMimeType = lastUserMsg?.imageMimeType
            )
        )
        return result
    }

    @Synchronized
    fun saveDraft(projectPath: String = currentProjectKey, draftText: String) {
        val key = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        draftByProject[key] = draftText
    }

    @Synchronized
    fun saveDraftText(draftText: String, projectPath: String = currentProjectKey) {
        saveDraft(projectPath = projectPath, draftText = draftText)
    }

    @Synchronized
    fun getDraft(projectPath: String = currentProjectKey): String {
        val key = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        return draftByProject[key].orEmpty()
    }

    @Synchronized
    fun getDraftText(projectPath: String = currentProjectKey): String {
        return getDraft(projectPath)
    }

    /**
     * Converts raw model responses into clean readable Markdown.
     * Safely strips thought/reasoning tags (which are shown in dedicated thought cards)
     * and summarizes any legacy FILE_TO_MODIFY blocks without dumping entire raw files.
     */
    data class TaskHandoffState(
        val originalGoal: String = "",
        val modifiedFiles: List<String> = emptyList(),
        val inspectedFiles: List<String> = emptyList(),
        val pendingChecklist: List<String> = emptyList(),
        val latestDiagnostics: String = ""
    ) {
        fun isEmpty(): Boolean =
            originalGoal.isBlank() && modifiedFiles.isEmpty() && inspectedFiles.isEmpty() &&
                pendingChecklist.isEmpty() && latestDiagnostics.isBlank()

        fun formatCompactBlock(): String = buildString {
            appendLine("=== STRUCTURED TASK HANDOFF STATE ===")
            if (originalGoal.isNotBlank()) appendLine("Original Goal: ${originalGoal.take(360)}")
            if (modifiedFiles.isNotEmpty()) appendLine("Modified Files: ${modifiedFiles.joinToString(", ")}")
            if (inspectedFiles.isNotEmpty()) appendLine("Inspected Files: ${inspectedFiles.take(12).joinToString(", ")}")
            if (pendingChecklist.isNotEmpty()) appendLine("Pending Checklist: ${pendingChecklist.joinToString(" | ")}")
            if (latestDiagnostics.isNotBlank()) appendLine("Latest Diagnostics: ${latestDiagnostics.take(400)}")
        }.trim()
    }

    private val handoffByConvId = java.util.concurrent.ConcurrentHashMap<String, TaskHandoffState>()

    fun updateTaskHandoffState(
        conversationId: String? = null,
        originalGoal: String? = null,
        modifiedFiles: List<String>? = null,
        inspectedFiles: List<String>? = null,
        pendingChecklist: List<String>? = null,
        latestDiagnostics: String? = null
    ) {
        val convId = conversationId ?: getActiveConversation().id
        val prev = handoffByConvId[convId] ?: TaskHandoffState()
        val mergedModified = if (modifiedFiles != null) (prev.modifiedFiles + modifiedFiles).distinct().takeLast(20) else prev.modifiedFiles
        val mergedInspected = if (inspectedFiles != null) (prev.inspectedFiles + inspectedFiles).distinct().takeLast(25) else prev.inspectedFiles
        val next = prev.copy(
            originalGoal = originalGoal?.takeIf { it.isNotBlank() } ?: prev.originalGoal,
            modifiedFiles = mergedModified,
            inspectedFiles = mergedInspected,
            pendingChecklist = pendingChecklist ?: prev.pendingChecklist,
            latestDiagnostics = latestDiagnostics ?: prev.latestDiagnostics
        )
        handoffByConvId[convId] = next
    }

    fun getTaskHandoffState(conversationId: String? = null): TaskHandoffState? {
        val convId = conversationId ?: getActiveConversation().id
        return handoffByConvId[convId]?.takeIf { !it.isEmpty() }
    }

    fun formatDisplayContentFromModelStream(rawText: String): String {
        val updatedTagRegex = Regex("""\[(?:MAHI|MAIN)[_-]UPDATED\]""", RegexOption.IGNORE_CASE)
        var clean = rawText
            .replace(Regex("""(?s)<(thought|think|thinking|reasoning|analysis|reflection|scratchpad|internal_monologue)>.*?(?:</\1>|$)"""), "")
            .replace(Regex("""(?s)<\|thought\|>.*?(?:<\|/thought\|>|$)"""), "")
            .replace(Regex("""(?s)<\|begin_of_thought\|>.*?(?:<\|end_of_thought\|>|$)"""), "")
            .replace(updatedTagRegex, "")
        clean = com.tom.rv2ide.artificial.transport.OpenAICompatibleAdapter.stripToolCallMarkup(clean)
            .replace(Regex("""</?(?:thought|think|thinking|reasoning|analysis|reflection|scratchpad|internal_monologue)>"""), "")
            .replace(updatedTagRegex, "")
            .trim()

        if (!clean.contains("FILE_TO_MODIFY:") && !clean.contains("FILE_TO_CREATE:") && !clean.contains("FILE_TO_PATCH:")) {
            return clean
        }

        val lines = clean.lines()
        val proseBuffer = StringBuilder()
        val touchedFiles = mutableListOf<String>()
        var inCodeDump = false

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("FILE_TO_MODIFY:") || trimmed.startsWith("FILE_TO_CREATE:") || trimmed.startsWith("FILE_TO_PATCH:")) {
                val path = trimmed.substringAfter(":").trim()
                if (path.isNotEmpty()) {
                    touchedFiles.add(File(path).name)
                }
                inCodeDump = true
            } else if (inCodeDump) {
                if (trimmed.startsWith("```") && proseBuffer.isEmpty()) {
                    // Inside raw file code fence; skip
                } else if (!trimmed.startsWith("```") && !trimmed.startsWith("//") && !trimmed.startsWith("package ") && !trimmed.startsWith("import ") && trimmed.length > 35 && !trimmed.contains("{")) {
                    inCodeDump = false
                    proseBuffer.append(line).append("\n")
                }
            } else {
                proseBuffer.append(line).append("\n")
            }
        }

        val prose = proseBuffer.toString().trim()
        return if (prose.isNotEmpty()) {
            prose
        } else if (touchedFiles.isNotEmpty()) {
            "Applied modifications to ${touchedFiles.distinct().joinToString(", ")}."
        } else {
            clean
        }
    }

    private fun buildOmittedTurnsSummary(omitted: List<UnifiedChatMessage>): String {
        return omitted.takeLast(10).joinToString("\n") { msg ->
            val roleLabel = if (msg.role == ChatRole.USER) "User" else "Assistant"
            val snippet = msg.content.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .take(180)
            "- $roleLabel: $snippet"
        }
    }

    private fun deriveConversationTitle(firstUserMessage: String): String {
        return SmartTitleGenerator.generateTitle(firstUserMessage)
    }

    private fun applyStreamingTextToBlocks(
        existing: List<AssistantBlock>,
        fullCleanText: String
    ): List<AssistantBlock> {
        if (fullCleanText.isBlank()) return existing
        val blocks = existing.toMutableList()
        val lastIsMarkdown = blocks.lastOrNull() is AssistantBlock.MarkdownSegment
        val priorCount = if (lastIsMarkdown) blocks.size - 1 else blocks.size
        val priorBuilder = StringBuilder()
        for (i in 0 until priorCount) {
            val b = blocks[i]
            if (b is AssistantBlock.MarkdownSegment && b.text.isNotEmpty()) {
                priorBuilder.append(b.text)
            }
        }
        val priorCombined = priorBuilder.toString()
        val tail = if (priorCombined.isEmpty()) {
            fullCleanText
        } else if (fullCleanText.startsWith(priorCombined)) {
            fullCleanText.substring(priorCombined.length)
        } else {
            val trimmedPrior = priorCombined.trim()
            val trimmedFull = fullCleanText.trimStart()
            if (trimmedPrior.isNotEmpty() && trimmedFull.startsWith(trimmedPrior)) {
                trimmedFull.substring(trimmedPrior.length)
            } else {
                // Prior MarkdownSegment(s) do not match the current clean prefix; drop stale prior segments
                // rather than slicing characters off the final visible text.
                for (i in (priorCount - 1) downTo 0) {
                    if (blocks[i] is AssistantBlock.MarkdownSegment) {
                        blocks.removeAt(i)
                    }
                }
                fullCleanText
            }
        }
        val currentLastIsMarkdown = blocks.lastOrNull() is AssistantBlock.MarkdownSegment
        if (tail.isNotEmpty()) {
            if (currentLastIsMarkdown) {
                val lastSeg = blocks.last() as AssistantBlock.MarkdownSegment
                blocks[blocks.lastIndex] = lastSeg.copy(text = tail)
            } else {
                blocks.add(AssistantBlock.MarkdownSegment(text = tail))
            }
        }
        return blocks
    }

    private fun applyActivityEventToBlocks(
        existing: List<AssistantBlock>,
        event: AgentActivityEvent
    ): List<AssistantBlock> {
        val blocks = existing.toMutableList()
        if (event.eventType == ActivityEventType.THINKING) {
            val idx = blocks.indexOfFirst { it is AssistantBlock.ThinkingSegment && it.id == event.id }
            val seg = AssistantBlock.ThinkingSegment(
                id = event.id,
                text = event.content.orEmpty(),
                durationMs = event.durationMs,
                isExpanded = false
            )
            if (idx >= 0) {
                blocks[idx] = seg
            } else {
                blocks.add(seg)
            }
            return blocks
        }
        if (!event.metadata["planStepsJson"].isNullOrBlank()) {
            return blocks
        }
        for (i in blocks.indices.reversed()) {
            val blk = blocks[i]
            if (blk is AssistantBlock.TimelineGroup) {
                val stepIdx = blk.steps.indexOfFirst { it.id == event.id }
                if (stepIdx >= 0) {
                    val newSteps = blk.steps.toMutableList().apply { set(stepIdx, event) }
                    blocks[i] = blk.copy(
                        steps = newSteps,
                        summaryLabel = buildTimelineGroupSummary(newSteps)
                    )
                    return blocks
                }
            }
        }
        // Drop trailing blank MarkdownSegment so consecutive inspections stay in one TimelineGroup
        while (blocks.lastOrNull() is AssistantBlock.MarkdownSegment &&
            (blocks.last() as AssistantBlock.MarkdownSegment).text.isBlank()
        ) {
            blocks.removeAt(blocks.lastIndex)
        }
        val last = blocks.lastOrNull()
        if (last is AssistantBlock.TimelineGroup) {
            val newSteps = last.steps + event
            blocks[blocks.lastIndex] = last.copy(
                steps = newSteps,
                summaryLabel = buildTimelineGroupSummary(newSteps)
            )
        } else {
            val newSteps = listOf(event)
            blocks.add(
                AssistantBlock.TimelineGroup(
                    id = "tg_${event.id}",
                    steps = newSteps,
                    summaryLabel = buildTimelineGroupSummary(newSteps),
                    isExpanded = false
                )
            )
        }
        return blocks
    }

    private fun finalizeBlocks(
        existing: List<AssistantBlock>,
        terminalStatus: ActivityEventStatus
    ): List<AssistantBlock> {
        if (existing.isEmpty()) return existing
        return existing.map { blk ->
            when (blk) {
                is AssistantBlock.TimelineGroup -> {
                    val doneSteps = blk.steps.map { st ->
                        if (st.status == ActivityEventStatus.RUNNING) st.copy(status = terminalStatus) else st
                    }
                    blk.copy(
                        steps = doneSteps,
                        summaryLabel = buildTimelineGroupSummary(doneSteps),
                        isExpanded = false
                    )
                }
                is AssistantBlock.ThinkingSegment -> blk.copy(isExpanded = false)
                is AssistantBlock.MarkdownSegment -> blk
            }
        }
    }

    private fun buildTimelineGroupSummary(steps: List<AgentActivityEvent>): String {
        if (steps.isEmpty()) return "0 steps"
        val running = steps.lastOrNull { it.status == ActivityEventStatus.RUNNING }
        if (running != null) {
            return running.title.ifBlank { "Working..." }
        }
        val reads = steps.count {
            it.eventType == ActivityEventType.FILE_READ ||
                it.eventType == ActivityEventType.SEARCH ||
                it.metadata["canonicalTool"] in setOf(
                    "list_directory",
                    "list_dir",
                    "list_files",
                    "list_project_files",
                    "inspect_file_info",
                    "get_file_outline"
                )
        }
        val writes = steps.count { it.eventType == ActivityEventType.FILE_WRITE }
        val cmds = steps.count { it.eventType == ActivityEventType.TERMINAL_COMMAND }
        val totalDurMs = steps.sumOf { it.durationMs }
        val durSuffix = if (totalDurMs >= 1000L) {
            String.format(java.util.Locale.US, " · %.1fs", totalDurMs / 1000.0)
        } else ""
        val coreLabel = when {
            writes > 0 && reads == 0 && cmds == 0 -> "Edited $writes file${if (writes == 1) "" else "s"}"
            reads == steps.size -> "Inspected $reads item${if (reads == 1) "" else "s"}"
            cmds == steps.size -> "Ran $cmds command${if (cmds == 1) "" else "s"}"
            else -> "${steps.size} step${if (steps.size == 1) "" else "s"}"
        }
        return "$coreLabel$durSuffix"
    }

    private fun findMessageLocked(messageId: String): Triple<ChatConversation, Int, ChatMessageItem>? {
        for (conv in conversationsById.values) {
            val idx = conv.messages.indexOfFirst { it.id == messageId }
            if (idx >= 0) {
                return Triple(conv, idx, conv.messages[idx])
            }
        }
        return null
    }

    fun normalizeProjectKey(projectPath: String?): String {
        val trimmed = projectPath?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        return try {
            File(trimmed).canonicalPath
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun estimateTokens(text: String): Int {
        return (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
    }

    private fun notifyListenersLocked(conversation: ChatConversation) {
        if (activeConversationIdByProject[currentProjectKey] == conversation.id || currentProjectKey.isEmpty()) {
            _activeConversationFlow.value = conversation
        }
        for (listener in listeners) {
            listener.onConversationUpdated(conversation)
        }
    }

    private fun isMainThread(): Boolean {
        return try {
            val mainLooper = android.os.Looper.getMainLooper()
            mainLooper != null && android.os.Looper.myLooper() == mainLooper
        } catch (_: Throwable) {
            false
        }
    }

    fun flushToDisk() {
        try {
            diskWriteExecutor.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) {}
    }

    fun persistAndFlushSync() {
        synchronized(this) {
            pendingStreamPersistFuture?.cancel(false)
            pendingStreamPersistFuture = null
            lastStreamPersistMs = System.currentTimeMillis()
            persistToDiskLocked()
        }
        flushToDisk()
    }

    private fun persistStreamingDebouncedLocked() {
        val now = System.currentTimeMillis()
        val elapsed = now - lastStreamPersistMs
        if (elapsed >= STREAM_PERSIST_DEBOUNCE_MS) {
            pendingStreamPersistFuture?.cancel(false)
            pendingStreamPersistFuture = null
            lastStreamPersistMs = now
            persistToDiskLocked()
            return
        }
        if (pendingStreamPersistFuture?.isDone == false) return
        val delayMs = (STREAM_PERSIST_DEBOUNCE_MS - elapsed).coerceAtLeast(250L)
        pendingStreamPersistFuture = runCatching {
            streamPersistScheduler.schedule({
                synchronized(this@ConversationSessionManager) {
                    pendingStreamPersistFuture = null
                    lastStreamPersistMs = System.currentTimeMillis()
                    persistToDiskLocked()
                }
            }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun persistToDiskLocked() {
        try {
            val gen = persistGeneration.incrementAndGet()
            val projectKeySnapshot = currentProjectKey
            val activeMapSnapshot = LinkedHashMap(activeConversationIdByProject)
            val conversationsSnapshot = conversationsById.values
                .sortedByDescending { it.updatedAt }
                .take(MAX_STORED_CONVERSATIONS)
                .toList()
            val targetDir = storageDir

            diskWriteExecutor.execute {
                if (persistGeneration.get() != gen) return@execute
                try {
                    if (!targetDir.exists()) {
                        targetDir.mkdirs()
                    }
                    val root = JSONObject()
                    root.put("version", 1)
                    root.put("currentProjectKey", projectKeySnapshot)

                    val activeMapObj = JSONObject()
                    for ((k, v) in activeMapSnapshot) {
                        activeMapObj.put(k, v)
                    }
                    root.put("activeByProject", activeMapObj)

                    val convArr = JSONArray()
                    for (conv in conversationsSnapshot) {
                        if (persistGeneration.get() != gen) return@execute
                        convArr.put(conv.toJson())
                    }
                    root.put("conversations", convArr)

                    val jsonString = root.toString()
                    if (persistGeneration.get() != gen) return@execute
                    val file = File(targetDir, STORAGE_FILE_NAME)
                    val tmpFile = File(targetDir, "$STORAGE_FILE_NAME.tmp")
                    tmpFile.writeText(jsonString)
                    if (!tmpFile.renameTo(file)) {
                        file.writeText(jsonString)
                        tmpFile.delete()
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun loadFromDiskAsync() {
        try {
            if (!storageDir.exists()) {
                storageDir.mkdirs()
            }
            val file = File(storageDir, STORAGE_FILE_NAME)
            val parsedRoot = if (file.exists()) {
                JSONObject(file.readText())
            } else {
                null
            }
            val diskProjectKey = parsedRoot?.optString("currentProjectKey", "").orEmpty()
            val diskActiveMap = LinkedHashMap<String, String>()
            val activeObj = parsedRoot?.optJSONObject("activeByProject")
            if (activeObj != null) {
                val keys = activeObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = activeObj.optString(k, "")
                    if (v.isNotEmpty()) {
                        diskActiveMap[k] = v
                    }
                }
            }
            val loadedConversations = mutableListOf<ChatConversation>()
            val convArr = parsedRoot?.optJSONArray("conversations")
            if (convArr != null) {
                for (i in 0 until convArr.length()) {
                    val obj = convArr.optJSONObject(i) ?: continue
                    loadedConversations.add(ChatConversation.fromJson(obj))
                }
            }

            synchronized(this) {
                if (currentProjectKey.isEmpty() && diskProjectKey.isNotEmpty()) {
                    currentProjectKey = diskProjectKey
                }
                var sanitizedAnyInterrupted = false
                for (rawConv in loadedConversations) {
                    val conv = if (rawConv.messages.any { it.role == ChatRole.ASSISTANT && it.isStreaming } && !isSessionRunning(rawConv.id)) {
                        sanitizedAnyInterrupted = true
                        val fixedMsgs = rawConv.messages.map { m ->
                            if (m.role == ChatRole.ASSISTANT && m.isStreaming) {
                                val partial = m.content.trim()
                                val stopped = when {
                                    partial.isNotEmpty() && partial.contains("Generation stopped by user") -> partial
                                    partial.isNotEmpty() -> "$partial\n\n*(⏹️ Generation stopped by user)*"
                                    else -> "*(⏹️ Generation stopped by user)*"
                                }
                                val tl = m.activityTimeline.map { act ->
                                    if (act.status == ActivityEventStatus.RUNNING) act.copy(status = ActivityEventStatus.CANCELLED) else act
                                }
                                val blks = finalizeBlocks(applyStreamingTextToBlocks(m.blocks, stopped), ActivityEventStatus.CANCELLED)
                                m.copy(
                                    content = stopped,
                                    isStreaming = false,
                                    isCancelled = true,
                                    activeToolStatus = null,
                                    activityTimeline = tl,
                                    blocks = blks
                                )
                            } else m
                        }
                        rawConv.copy(messages = fixedMsgs)
                    } else rawConv
                    val existing = conversationsById[conv.id]
                    if (existing == null || existing.messages.isEmpty()) {
                        conversationsById[conv.id] = conv
                    }
                }
                for ((projKey, convId) in diskActiveMap) {
                    val existingActiveId = activeConversationIdByProject[projKey]
                    val existingActive = existingActiveId?.let { conversationsById[it] }
                    if (existingActive == null || existingActive.messages.isEmpty()) {
                        if (existingActive != null && existingActive.messages.isEmpty() && existingActive.id != convId) {
                            conversationsById.remove(existingActive.id)
                        }
                        activeConversationIdByProject[projKey] = convId
                    }
                }
                diskLoaded = true
                if (sanitizedAnyInterrupted) {
                    persistToDiskLocked()
                }
                val active = getActiveConversation(currentProjectKey)
                notifyListenersLocked(active)
            }
        } catch (_: Exception) {
            synchronized(this) {
                diskLoaded = true
            }
        }
    }

    companion object {
        private const val STORAGE_FILE_NAME = "conversations_v1.json"
        private const val MAX_STORED_CONVERSATIONS = 40
        private const val STREAM_PERSIST_DEBOUNCE_MS = 2_000L
        private const val DEFAULT_CONTEXT_TOKEN_BUDGET = 28_000
        private const val MIN_HISTORY_TOKEN_BUDGET = 2_000
        private const val CHARS_PER_TOKEN = 4
        private const val MAX_SINGLE_HISTORICAL_TURN_CHARS = 12_000

        @Volatile
        private var instance: ConversationSessionManager? = null

        fun getInstance(context: Context): ConversationSessionManager {
            return instance ?: synchronized(this) {
                instance ?: ConversationSessionManager(
                    File(context.applicationContext.filesDir, "ai_conversations")
                ).also { instance = it }
            }
        }
    }
}
