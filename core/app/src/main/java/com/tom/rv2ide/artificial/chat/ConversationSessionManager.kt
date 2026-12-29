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
    private val storageDir: File,
    private val legacyStorageDirs: List<File> = emptyList()
) {

    fun interface ConversationListener {
        fun onConversationUpdated(conversation: ChatConversation)
    }

    interface SessionListener : ConversationListener

    private data class StreamCleanCacheEntry(
        val rawText: String,
        val untrimmedClean: String,
        val hasOpenThought: Boolean,
        val hasFileDirective: Boolean
    )

    private val conversationsById = LinkedHashMap<String, ChatConversation>()
    private val activeConversationIdByProject = mutableMapOf<String, String>()
    private val draftByProject = mutableMapOf<String, String>()
    private val compactedMessagesByConvId = java.util.concurrent.ConcurrentHashMap<String, List<UnifiedChatMessage>>()
    private val runningSessionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val listeners = CopyOnWriteArrayList<ConversationListener>()
    private val streamCleanCache = java.util.concurrent.ConcurrentHashMap<String, StreamCleanCacheEntry>()
    private val lastProjectSyncVersionByConvId = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()
    private val ignoreCheckedProjectRoots = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val mergedProjectDirs = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val normalizedPathCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var lastStreamNotifyTime: Long = 0L
    private val STREAM_NOTIFY_INTERVAL_MS = 80L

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
            val projectDir = File(norm)
            if (projectDir.isDirectory && mergedProjectDirs.add(norm)) {
                diskWriteExecutor.execute {
                    mergeProjectBackupChatsFromDisk(norm)
                }
            }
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
        val safePrompt = promptTokens.coerceAtLeast(0)
        val safeCached = cachedTokens.coerceAtLeast(0)
        val safeCompletion = completionTokens.coerceAtLeast(0)
        var updatedMessages = conv.messages
        val lastAssistantIdx = conv.messages.indexOfLast { it.role == ChatRole.ASSISTANT }
        if (lastAssistantIdx >= 0) {
            val lastMsg = conv.messages[lastAssistantIdx]
            val patched = lastMsg.copy(
                promptTokens = if (safePrompt > 0) safePrompt else lastMsg.promptTokens,
                cachedTokens = if (safeCached > 0) safeCached else lastMsg.cachedTokens,
                outputTokens = if (lastMsg.outputTokens <= 0 && safeCompletion > 0) safeCompletion else lastMsg.outputTokens
            )
            if (patched != lastMsg) {
                updatedMessages = conv.messages.toMutableList().apply { set(lastAssistantIdx, patched) }
            }
        }
        val updated = conv.copy(
            messages = updatedMessages,
            sessionRequests = conv.sessionRequests + 1,
            sessionPromptTokens = conv.sessionPromptTokens + safePrompt,
            sessionCachedTokens = conv.sessionCachedTokens + safeCached,
            sessionCompletionTokens = conv.sessionCompletionTokens + safeCompletion,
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
        val removed = conversationsById.remove(conversationId)
        lastProjectSyncVersionByConvId.remove(conversationId)
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        if (activeConversationIdByProject[normKey] == conversationId) {
            activeConversationIdByProject.remove(normKey)
        }
        scheduleDeleteProjectBackupChats(listOf(conversationId), listOfNotNull(removed?.projectPath, normKey))
        persistToDiskLocked()
        val nextActive = getActiveConversation(normKey)
        notifyListenersLocked(nextActive)
        return nextActive
    }

    @Synchronized
    fun deleteConversations(conversationIds: Collection<String>, projectPath: String = currentProjectKey): ChatConversation {
        val normKey = normalizeProjectKey(projectPath).ifEmpty { currentProjectKey }
        val projectHints = LinkedHashSet<String>()
        if (normKey.isNotEmpty()) projectHints.add(normKey)
        for (id in conversationIds) {
            val removed = conversationsById.remove(id)
            lastProjectSyncVersionByConvId.remove(id)
            removed?.projectPath?.takeIf { it.isNotBlank() }?.let { projectHints.add(it) }
            if (activeConversationIdByProject[normKey] == id) {
                activeConversationIdByProject.remove(normKey)
            }
        }
        scheduleDeleteProjectBackupChats(conversationIds.toList(), projectHints.toList())
        persistToDiskLocked()
        val nextActive = getActiveConversation(normKey)
        notifyListenersLocked(nextActive)
        return nextActive
    }

    fun exportConversationToFullMarkdown(conversation: ChatConversation, projectRoot: File? = null): File? {
        val projDir: File? = projectRoot?.takeIf { it.exists() && it.isDirectory }
            ?: runCatching { com.tom.rv2ide.utils.ProjectHelper.getProjectRoot() }.getOrNull()
            ?: runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()
            ?: conversation.projectPath.takeIf { it.isNotBlank() }?.let { File(it).takeIf { f -> f.exists() } }

        val exportDirs = listOfNotNull(
            File("/sdcard/Download/CURSED_ACS_Exports"),
            runCatching {
                File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS
                    ),
                    "CURSED_ACS_Exports"
                )
            }.getOrNull(),
            projDir?.let { File(it, ".acs/exports") }
        )

        val baseTitle = conversation.title.trim().ifEmpty { "chat_transcript" }
        val safeTitle = baseTitle
            .replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            .trim('_')
            .take(64)
            .ifEmpty { "chat_transcript" }
        val timestamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val fileName = "${safeTitle}_$timestamp.md"

        val markdown = buildFullMarkdownExport(conversation, projDir)
        for (dir in exportDirs) {
            val written = runCatching {
                if (!dir.exists()) dir.mkdirs()
                var outFile = File(dir, fileName)
                var suffix = 1
                while (outFile.exists()) {
                    outFile = File(dir, "${safeTitle}_${timestamp}_$suffix.md")
                    suffix++
                }
                outFile.writeText(markdown, Charsets.UTF_8)
                outFile
            }.getOrNull()
            if (written != null) return written
        }
        return null
    }

    private fun buildFullMarkdownExport(conversation: ChatConversation, projectRoot: File?): String {
        val dateFmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
        val timeFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        val msgs = conversation.messages
        val assistantMsgs = msgs.filter { it.role == ChatRole.ASSISTANT }
        val totalPromptTokens = maxOf(
            conversation.sessionPromptTokens,
            assistantMsgs.sumOf { it.promptTokens.toLong() }
        )
        val totalCachedTokens = maxOf(
            conversation.sessionCachedTokens,
            assistantMsgs.sumOf { it.cachedTokens.toLong() }
        )
        val totalCompletionTokens = maxOf(
            conversation.sessionCompletionTokens,
            assistantMsgs.sumOf { it.outputTokens.toLong() }
        )
        val totalTokens = totalPromptTokens + totalCompletionTokens
        val tpsValues = assistantMsgs.mapNotNull { m -> m.tokensPerSecond.takeIf { it > 0.0 } }
        val avgTps = if (tpsValues.isNotEmpty()) tpsValues.average() else 0.0
        val models = assistantMsgs
            .mapNotNull { m -> m.modelId?.takeIf { it.isNotBlank() } ?: m.providerName?.takeIf { it.isNotBlank() } }
            .distinct()
            .ifEmpty { listOf("Unknown") }
        val projDisplay = conversation.projectPath.ifBlank { projectRoot?.absolutePath ?: "(No project)" }

        fun pickSafeFence(body: String): String {
            var fence = "~~~~"
            while (body.contains(fence)) {
                fence += "~"
            }
            return fence
        }

        fun formatDur(ms: Long): String = when {
            ms <= 0L -> ""
            ms < 1000L -> "${ms}ms"
            else -> String.format(java.util.Locale.US, "%.2fs", ms / 1000.0)
        }

        fun extractThoughtsFromRaw(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val out = mutableListOf<String>()
            val regexes = listOf(
                Regex("""(?s)<(thought|think|thinking|reasoning|analysis|reflection|scratchpad|internal_monologue)>(.*?)</\1>"""),
                Regex("""(?s)<\|thought\|>(.*?)<\|/thought\|>"""),
                Regex("""(?s)<\|begin_of_thought\|>(.*?)<\|end_of_thought\|>""")
            )
            regexes[0].findAll(raw).forEach { m ->
                m.groupValues.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
            }
            regexes[1].findAll(raw).forEach { m ->
                m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
            }
            regexes[2].findAll(raw).forEach { m ->
                m.groupValues.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let(out::add)
            }
            return out
        }

        fun appendActivityEventMd(sb: StringBuilder, act: AgentActivityEvent) {
            val durStr = formatDur(act.durationMs)
            val exitStr = act.exitCode?.let { " | exit=$it" } ?: ""
            val metaParts = buildList {
                add(act.status.name)
                if (!act.toolName.isNullOrBlank()) add("tool=${act.toolName}")
                if (durStr.isNotEmpty()) add(durStr)
            }.joinToString(" · ")
            sb.appendLine("##### Tool: ${act.title} ($metaParts$exitStr)")
            if (!act.subtitle.isNullOrBlank()) {
                sb.appendLine("- **Target:** `${act.subtitle.trim()}`")
            }
            if (!act.filePath.isNullOrBlank() && act.filePath != act.subtitle) {
                val diffStats = if (act.linesAdded > 0 || act.linesRemoved > 0) {
                    " (+${act.linesAdded} / -${act.linesRemoved})"
                } else ""
                sb.appendLine("- **File:** `${act.filePath.trim()}`$diffStats")
            }
            val cmdOrArg = act.command?.takeIf { it.isNotBlank() } ?: act.input?.takeIf { it.isNotBlank() }
            if (!cmdOrArg.isNullOrBlank()) {
                val fence = pickSafeFence(cmdOrArg)
                sb.appendLine()
                sb.appendLine("**Command / Arguments:**")
                sb.appendLine("${fence}bash")
                sb.appendLine(cmdOrArg.trimEnd())
                sb.appendLine(fence)
            }
            if (!act.command.isNullOrBlank() && !act.input.isNullOrBlank() && act.input != act.command) {
                val argsText = act.input.trimEnd()
                val fence = pickSafeFence(argsText)
                sb.appendLine()
                sb.appendLine("**Input / Arguments:**")
                sb.appendLine("${fence}json")
                sb.appendLine(argsText)
                sb.appendLine(fence)
            }
            val bodyOut = listOfNotNull(
                act.output?.takeIf { it.isNotBlank() },
                act.content?.takeIf { it.isNotBlank() && it != act.output },
                act.summary?.takeIf { it.isNotBlank() && it != act.output && it != act.content }
            ).joinToString("\n\n").trimEnd()
            if (bodyOut.isNotEmpty()) {
                val fence = pickSafeFence(bodyOut)
                sb.appendLine()
                sb.appendLine("**Output:**")
                sb.appendLine("${fence}text")
                sb.appendLine(bodyOut)
                sb.appendLine(fence)
            }
            if (!act.error.isNullOrBlank()) {
                val errText = act.error.trimEnd()
                val fence = pickSafeFence(errText)
                sb.appendLine()
                sb.appendLine("**Error:**")
                sb.appendLine("${fence}text")
                sb.appendLine(errText)
                sb.appendLine(fence)
            }
            sb.appendLine()
        }

        return buildString {
            appendLine("# ${conversation.title}")
            appendLine()
            appendLine("- **Project:** `$projDisplay`")
            appendLine("- **Date:** ${dateFmt.format(java.util.Date(conversation.updatedAt))} (created ${dateFmt.format(java.util.Date(conversation.createdAt))})")
            appendLine("- **Engine:** ${conversation.engineType.name}")
            appendLine("- **Model(s):** ${models.joinToString(", ")}")
            appendLine("- **Messages:** ${msgs.size}")
            val cachedSuffix = if (totalCachedTokens > 0L) " | Cached: $totalCachedTokens" else ""
            appendLine("- **Total Tokens:** $totalTokens (Prompt: $totalPromptTokens | Completion: $totalCompletionTokens$cachedSuffix)")
            appendLine("- **Average Speed:** ${if (avgTps > 0.0) String.format(java.util.Locale.US, "%.1f tok/s", avgTps) else "N/A"}")
            appendLine()
            appendLine("---")
            appendLine()

            for ((msgIdx, msg) in msgs.withIndex()) {
                val timeStr = timeFmt.format(java.util.Date(msg.timestamp))
                when (msg.role) {
                    ChatRole.USER -> {
                        appendLine("## Turn ${msgIdx + 1} · User ($timeStr)")
                        if (msg.attachedMentions.isNotEmpty()) {
                            val refs = msg.attachedMentions.joinToString(", ") { "`${it.label}`" }
                            appendLine("- **Attached:** $refs")
                        }
                        appendLine()
                        appendLine(msg.content.trim())
                        appendLine()
                    }
                    ChatRole.SYSTEM -> {
                        appendLine("## System ($timeStr)")
                        appendLine()
                        appendLine(msg.content.trim())
                        appendLine()
                    }
                    ChatRole.ASSISTANT, ChatRole.TOOL -> {
                        val modelLabel = msg.modelId?.takeIf { it.isNotBlank() }
                            ?: msg.providerName?.takeIf { it.isNotBlank() }
                            ?: conversation.engineType.name
                        val statusTag = when {
                            msg.isCancelled -> " [CANCELLED]"
                            msg.isError -> " [ERROR]"
                            else -> ""
                        }
                        appendLine("## Turn ${msgIdx + 1} · Assistant ($modelLabel)$statusTag · $timeStr")

                        val metrics = buildList {
                            msg.modelId?.takeIf { it.isNotBlank() }?.let { add("Model: `$it`") }
                            if (msg.requestStartMs > 0L && msg.firstTokenMs > msg.requestStartMs) {
                                add("TTFT: ${formatDur(msg.firstTokenMs - msg.requestStartMs)}")
                            }
                            if (msg.requestStartMs > 0L && msg.completionMs > msg.requestStartMs) {
                                add("Total: ${formatDur(msg.completionMs - msg.requestStartMs)}")
                            }
                            if (msg.tokensPerSecond > 0.0) {
                                add("Speed: ${String.format(java.util.Locale.US, "%.1f tok/s", msg.tokensPerSecond)}")
                            }
                            val tokParts = buildList {
                                if (msg.promptTokens > 0) add("prompt=${msg.promptTokens}")
                                if (msg.outputTokens > 0) add("completion=${msg.outputTokens}")
                                if (msg.cachedTokens > 0) add("cached=${msg.cachedTokens}")
                            }
                            if (tokParts.isNotEmpty()) {
                                add("Tokens: ${tokParts.joinToString(", ")}")
                            }
                        }
                        if (metrics.isNotEmpty()) {
                            appendLine("> ${metrics.joinToString(" | ")}")
                        }
                        appendLine()

                        val renderedActivityIds = HashSet<String>()
                        var wroteMarkdownBlock = false
                        var wroteThinkingBlock = false

                        if (msg.blocks.isNotEmpty()) {
                            for (block in msg.blocks) {
                                when (block) {
                                    is AssistantBlock.ThinkingSegment -> {
                                        if (block.text.isNotBlank()) {
                                            wroteThinkingBlock = true
                                            val dur = formatDur(block.durationMs)
                                            val durTag = if (dur.isNotEmpty()) " ($dur)" else ""
                                            val fence = pickSafeFence(block.text)
                                            appendLine("#### Thinking / Reasoning$durTag")
                                            appendLine("${fence}text")
                                            appendLine(block.text.trimEnd())
                                            appendLine(fence)
                                            appendLine()
                                        }
                                    }
                                    is AssistantBlock.TimelineGroup -> {
                                        if (block.steps.isNotEmpty()) {
                                            appendLine("#### Activity & Tool Calls (${block.steps.size})")
                                            appendLine()
                                            for (step in block.steps) {
                                                renderedActivityIds.add(step.id)
                                                appendActivityEventMd(this, step)
                                            }
                                        }
                                    }
                                    is AssistantBlock.MarkdownSegment -> {
                                        if (block.text.isNotBlank()) {
                                            wroteMarkdownBlock = true
                                            appendLine(block.text.trimEnd())
                                            appendLine()
                                        }
                                    }
                                }
                            }
                        }

                        // Include any activityTimeline events not already inside blocks (e.g. legacy messages)
                        val remainingEvents = msg.activityTimeline.filter { it.id !in renderedActivityIds }
                        if (remainingEvents.isNotEmpty()) {
                            val remainingThoughts = remainingEvents.filter { it.eventType == ActivityEventType.THINKING }
                            if (remainingThoughts.isNotEmpty()) {
                                for (t in remainingThoughts) {
                                    val body = t.content?.takeIf { it.isNotBlank() } ?: t.output ?: t.summary
                                    if (!body.isNullOrBlank()) {
                                        wroteThinkingBlock = true
                                        val dur = formatDur(t.durationMs)
                                        val durTag = if (dur.isNotEmpty()) " ($dur)" else ""
                                        val fence = pickSafeFence(body)
                                        appendLine("#### Thinking / Reasoning$durTag")
                                        appendLine("${fence}text")
                                        appendLine(body.trimEnd())
                                        appendLine(fence)
                                        appendLine()
                                    }
                                }
                            }
                            val remainingTools = remainingEvents.filter { it.eventType != ActivityEventType.THINKING }
                            if (remainingTools.isNotEmpty()) {
                                appendLine("#### Tool Calls (${remainingTools.size})")
                                appendLine()
                                for (step in remainingTools) {
                                    appendActivityEventMd(this, step)
                                }
                            }
                        }

                        if (!wroteThinkingBlock) {
                            val rawThoughts = extractThoughtsFromRaw(msg.rawModelResponse)
                            for ((tIdx, tBody) in rawThoughts.withIndex()) {
                                val fence = pickSafeFence(tBody)
                                val label = if (rawThoughts.size > 1) "Thinking / Reasoning #${tIdx + 1}" else "Thinking / Reasoning"
                                appendLine("#### $label")
                                appendLine("${fence}text")
                                appendLine(tBody)
                                appendLine(fence)
                                appendLine()
                            }
                        }

                        if (msg.toolCalls.isNotEmpty()) {
                            appendLine("#### Invoked Tool Calls")
                            for (tc in msg.toolCalls) {
                                appendLine("- **${tc.name}** (`${tc.id}`)")
                                if (tc.argumentsJson.isNotBlank()) {
                                    val fence = pickSafeFence(tc.argumentsJson)
                                    appendLine("  ${fence}json")
                                    appendLine(tc.argumentsJson.trimEnd())
                                    appendLine("  $fence")
                                }
                            }
                            appendLine()
                        }

                        if (!wroteMarkdownBlock && msg.content.isNotBlank()) {
                            appendLine(msg.content.trim())
                            appendLine()
                        }

                        val fileMods = msg.fileModifications
                        val report = msg.completionReport
                        if (fileMods.isNotEmpty() || (report != null && report.filesModified.isNotEmpty())) {
                            appendLine("#### File Changes")
                            val seenPaths = HashSet<String>()
                            for (fm in fileMods) {
                                seenPaths.add(fm.filePath)
                                val statusStr = if (fm.success) "OK" else "FAILED"
                                val kindLabel = if (fm.isNewFile) "Created" else "Modified"
                                val stats = if (fm.linesAdded > 0 || fm.linesRemoved > 0) " (+${fm.linesAdded} / -${fm.linesRemoved})" else ""
                                val msgNote = fm.statusMessage.takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""
                                appendLine("- [$statusStr] `${fm.filePath}` ($kindLabel)$stats$msgNote")
                            }
                            if (report != null) {
                                for (rf in report.filesModified) {
                                    if (rf !in seenPaths) {
                                        appendLine("- `$rf`")
                                    }
                                }
                                if (report.mainChangesSummary.isNotBlank()) {
                                    appendLine("- **Summary:** ${report.mainChangesSummary}")
                                }
                            }
                            appendLine()
                        }
                    }
                }
                appendLine("---")
                appendLine()
            }
        }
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
            formatDisplayContentStreaming(messageId, fullTextSoFar)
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
        streamCleanCache.remove(messageId)
        pendingStreamPersistFuture?.cancel(false)
        pendingStreamPersistFuture = null
        lastStreamPersistMs = System.currentTimeMillis()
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
        streamCleanCache.remove(messageId)
        pendingStreamPersistFuture?.cancel(false)
        pendingStreamPersistFuture = null
        lastStreamPersistMs = System.currentTimeMillis()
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
        streamCleanCache.remove(messageId)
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

    fun formatDisplayContentStreaming(messageId: String, rawText: String): String {
        val prev = streamCleanCache[messageId]
        if (prev != null && rawText.length >= prev.rawText.length && rawText.length > 512) {
            if (rawText.length == prev.rawText.length && rawText == prev.rawText) {
                return prev.untrimmedClean.trim()
            }
            val prevLen = prev.rawText.length
            val checkStart = (prevLen - 32).coerceAtLeast(0)
            if (!prev.hasFileDirective &&
                rawText.regionMatches(0, prev.rawText, 0, prevLen)
            ) {
                val boundaryAndDelta = rawText.substring(checkStart)
                val hasSpecial = boundaryAndDelta.indexOf('<') >= 0 ||
                    boundaryAndDelta.indexOf('[') >= 0 ||
                    boundaryAndDelta.contains("FILE_TO_")
                if (!hasSpecial) {
                    if (prev.hasOpenThought) {
                        streamCleanCache[messageId] = prev.copy(rawText = rawText)
                        return prev.untrimmedClean.trim()
                    }
                    val delta = rawText.substring(prevLen)
                    val combinedClean = prev.untrimmedClean + delta
                    streamCleanCache[messageId] = prev.copy(
                        rawText = rawText,
                        untrimmedClean = combinedClean
                    )
                    return combinedClean.trim()
                }
            }
        }
        val clean = formatDisplayContentFromModelStream(rawText)
        val hasOpenThought = hasUnclosedThoughtTag(rawText)
        val hasFileDir = rawText.contains("FILE_TO_MODIFY:") ||
            rawText.contains("FILE_TO_CREATE:") ||
            rawText.contains("FILE_TO_PATCH:")
        streamCleanCache[messageId] = StreamCleanCacheEntry(
            rawText = rawText,
            untrimmedClean = clean,
            hasOpenThought = hasOpenThought,
            hasFileDirective = hasFileDir
        )
        return clean
    }

    private fun hasUnclosedThoughtTag(rawText: String): Boolean {
        val tagNames = listOf("thought", "think", "thinking", "reasoning", "analysis", "reflection", "scratchpad", "internal_monologue")
        for (tag in tagNames) {
            val openIdx = rawText.lastIndexOf("<$tag>")
            if (openIdx >= 0) {
                val closeIdx = rawText.lastIndexOf("</$tag>")
                if (closeIdx < openIdx) return true
            }
        }
        val specialOpen = rawText.lastIndexOf("<|thought|>")
        if (specialOpen >= 0 && rawText.lastIndexOf("<|/thought|>") < specialOpen) return true
        val beginOpen = rawText.lastIndexOf("<|begin_of_thought|>")
        if (beginOpen >= 0 && rawText.lastIndexOf("<|end_of_thought|>") < beginOpen) return true
        return false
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
        normalizedPathCache[trimmed]?.let { return it }
        if (isMainThread()) {
            // Avoid blocking Main Thread on FUSE canonicalPath stat syscalls; lexically normalize and
            // let background disk jobs upgrade the cache when off Main Thread.
            return try {
                java.io.File(trimmed).toPath().normalize().toString().trimEnd('/').ifEmpty { "/" }
            } catch (_: Exception) {
                trimmed.trimEnd('/')
            }
        }
        val resolved = try {
            File(trimmed).canonicalPath
        } catch (_: Exception) {
            trimmed
        }
        normalizedPathCache[trimmed] = resolved
        return resolved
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

    /**
     * Takes a fast in-memory snapshot and persists to `filesDir/chat_history/` +
     * `<project_root>/.acs/chats/` asynchronously on [diskWriteExecutor], never blocking Main Thread.
     */
    fun flushNow() {
        synchronized(this) {
            pendingStreamPersistFuture?.cancel(false)
            pendingStreamPersistFuture = null
            lastStreamPersistMs = System.currentTimeMillis()
            persistToDiskLocked()
        }
    }

    fun flushToDisk() {
        if (isMainThread()) {
            flushNow()
            return
        }
        try {
            diskWriteExecutor.submit {}.get(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Throwable) {}
    }

    fun persistAndFlushSync() {
        flushNow()
        if (!isMainThread()) {
            flushToDisk()
        }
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
                    root.put("version", 2)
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
                    val bakFile = File(targetDir, "$STORAGE_FILE_NAME.bak")
                    tmpFile.writeText(jsonString)
                    if (file.exists()) {
                        runCatching { file.copyTo(bakFile, overwrite = true) }
                    }
                    if (!tmpFile.renameTo(file)) {
                        file.writeText(jsonString)
                        tmpFile.delete()
                    }

                    syncProjectBackupChatsOnExecutor(conversationsSnapshot, activeMapSnapshot, gen)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun ensureAcsChatsIgnored(projectDir: File) {
        val normKey = projectDir.absolutePath
        if (!ignoreCheckedProjectRoots.add(normKey)) return
        val ignoreNames = listOf(".gitignore", ".acsignore")
        for (name in ignoreNames) {
            val ignoreFile = File(projectDir, name)
            if (!ignoreFile.exists() || !ignoreFile.isFile) continue
            runCatching {
                val content = ignoreFile.readText(Charsets.UTF_8)
                val alreadyIgnored = content.lineSequence().any { raw ->
                    val line = raw.trim()
                    line == ".acs/chats/" ||
                        line == ".acs/chats" ||
                        line == "/.acs/chats/" ||
                        line == "/.acs/chats" ||
                        line == ".acs/" ||
                        line == ".acs" ||
                        line == "/.acs/"
                }
                if (!alreadyIgnored) {
                    val prefix = if (content.isEmpty() || content.endsWith("\n")) "" else "\n"
                    ignoreFile.appendText("$prefix.acs/chats/\n", Charsets.UTF_8)
                }
            }
        }
    }

    private fun syncProjectBackupChatsOnExecutor(
        conversationsSnapshot: List<ChatConversation>,
        activeMapSnapshot: Map<String, String>,
        gen: Long
    ) {
        val byProject = conversationsSnapshot
            .filter { it.projectPath.isNotBlank() }
            .groupBy { normalizeProjectKey(it.projectPath) }

        for ((projPath, convs) in byProject) {
            if (persistGeneration.get() != gen) return
            if (projPath.isEmpty()) continue
            val projDir = File(projPath)
            if (!projDir.exists() || !projDir.isDirectory) continue

            val nonEmptyConvs = convs.filter { it.messages.isNotEmpty() || it.isTitleUserEdited }
            if (nonEmptyConvs.isEmpty()) continue

            ensureAcsChatsIgnored(projDir)
            val chatsDir = File(File(projDir, ".acs"), "chats")
            if (!chatsDir.exists() && !chatsDir.mkdirs()) continue

            for (conv in nonEmptyConvs) {
                if (persistGeneration.get() != gen) return
                val versionKey = conv.updatedAt to conv.messages.size
                val targetFile = File(chatsDir, "${conv.id}.json")
                if (lastProjectSyncVersionByConvId[conv.id] == versionKey && targetFile.exists()) {
                    continue
                }
                runCatching {
                    val tmp = File(chatsDir, "${conv.id}.json.tmp")
                    tmp.writeText(conv.toJson().toString(), Charsets.UTF_8)
                    if (!tmp.renameTo(targetFile)) {
                        targetFile.writeText(conv.toJson().toString(), Charsets.UTF_8)
                        tmp.delete()
                    }
                    lastProjectSyncVersionByConvId[conv.id] = versionKey
                }
            }

            val activeId = activeMapSnapshot[projPath]
            if (!activeId.isNullOrBlank()) {
                runCatching {
                    val activeFile = File(chatsDir, "active_session.json")
                    val activeJson = JSONObject().apply {
                        put("activeConversationId", activeId)
                        put("updatedAt", System.currentTimeMillis())
                    }.toString()
                    if (!activeFile.exists() || activeFile.readText(Charsets.UTF_8) != activeJson) {
                        activeFile.writeText(activeJson, Charsets.UTF_8)
                    }
                }
            }
        }
    }

    private fun scheduleDeleteProjectBackupChats(
        conversationIds: List<String>,
        projectHints: List<String>
    ) {
        if (conversationIds.isEmpty()) return
        val normalizedRoots = projectHints
            .mapNotNull { normalizeProjectKey(it).takeIf { n -> n.isNotEmpty() } }
            .distinct()
        diskWriteExecutor.execute {
            for (projPath in normalizedRoots) {
                val chatsDir = File(File(projPath, ".acs"), "chats")
                if (!chatsDir.isDirectory) continue
                for (id in conversationIds) {
                    runCatching { File(chatsDir, "$id.json").delete() }
                    runCatching { File(chatsDir, "$id.json.tmp").delete() }
                }
            }
        }
    }

    private fun mergeProjectBackupChatsFromDisk(normProjectPath: String) {
        val projDir = File(normProjectPath)
        if (!projDir.isDirectory) return
        val chatsDir = File(File(projDir, ".acs"), "chats")
        if (!chatsDir.isDirectory) return

        ensureAcsChatsIgnored(projDir)
        val loadedConvs = mutableListOf<ChatConversation>()
        chatsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != "active_session.json" }
            ?.forEach { file ->
                runCatching {
                    val obj = JSONObject(file.readText(Charsets.UTF_8))
                    val conv = ChatConversation.fromJson(obj)
                    val fixed = if (conv.projectPath.isBlank()) conv.copy(projectPath = normProjectPath) else conv
                    loadedConvs.add(fixed)
                }
            }
        val activeBackupId = runCatching {
            val activeFile = File(chatsDir, "active_session.json")
            if (activeFile.isFile) {
                JSONObject(activeFile.readText(Charsets.UTF_8)).optString("activeConversationId", "")
            } else ""
        }.getOrDefault("")

        if (loadedConvs.isEmpty() && activeBackupId.isBlank()) return

        synchronized(this) {
            var changed = false
            for (rawConv in loadedConvs) {
                val sanitized = sanitizeInterruptedStreaming(rawConv)
                if (mergeConversationLocked(sanitized)) {
                    lastProjectSyncVersionByConvId[sanitized.id] = sanitized.updatedAt to sanitized.messages.size
                    changed = true
                }
            }
            if (activeBackupId.isNotBlank() && conversationsById.containsKey(activeBackupId)) {
                val existingActiveId = activeConversationIdByProject[normProjectPath]
                val existingActive = existingActiveId?.let { conversationsById[it] }
                if (existingActive == null || existingActive.messages.isEmpty()) {
                    if (existingActive != null && existingActive.messages.isEmpty() && existingActive.id != activeBackupId) {
                        conversationsById.remove(existingActive.id)
                    }
                    activeConversationIdByProject[normProjectPath] = activeBackupId
                    changed = true
                }
            }
            if (changed) {
                persistToDiskLocked()
                notifyListenersLocked(getActiveConversation(normProjectPath))
            }
        }
    }

    private fun sanitizeInterruptedStreaming(rawConv: ChatConversation): ChatConversation {
        if (!rawConv.messages.any { it.role == ChatRole.ASSISTANT && it.isStreaming } || isSessionRunning(rawConv.id)) {
            return rawConv
        }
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
        return rawConv.copy(messages = fixedMsgs)
    }

    private fun mergeConversationLocked(candidate: ChatConversation): Boolean {
        if (isSessionRunning(candidate.id)) return false
        val existing = conversationsById[candidate.id]
        val shouldReplace = when {
            existing == null -> true
            existing.messages.isEmpty() && candidate.messages.isNotEmpty() -> true
            candidate.updatedAt > existing.updatedAt && (candidate.messages.isNotEmpty() || existing.messages.isEmpty()) -> true
            candidate.updatedAt == existing.updatedAt && candidate.messages.size > existing.messages.size -> true
            else -> false
        }
        if (shouldReplace) {
            conversationsById[candidate.id] = candidate
        }
        return shouldReplace
    }

    private fun parseStoreRootSafely(file: File): JSONObject? {
        if (!file.exists() || !file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun loadFromDiskAsync() {
        try {
            if (!storageDir.exists()) {
                storageDir.mkdirs()
            }

            val candidateDirs = listOf(storageDir) + legacyStorageDirs
            var primaryProjectKey = ""
            val mergedActiveMap = LinkedHashMap<String, String>()
            val loadedConversations = mutableListOf<ChatConversation>()

            for (dir in candidateDirs) {
                val primaryFile = File(dir, STORAGE_FILE_NAME)
                val backupFile = File(dir, "$STORAGE_FILE_NAME.bak")
                val parsedRoot = parseStoreRootSafely(primaryFile) ?: parseStoreRootSafely(backupFile) ?: continue

                if (primaryProjectKey.isEmpty()) {
                    primaryProjectKey = parsedRoot.optString("currentProjectKey", "")
                }
                val activeObj = parsedRoot.optJSONObject("activeByProject")
                if (activeObj != null) {
                    val keys = activeObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = activeObj.optString(k, "")
                        if (v.isNotEmpty() && !mergedActiveMap.containsKey(k)) {
                            mergedActiveMap[k] = v
                        }
                    }
                }
                val convArr = parsedRoot.optJSONArray("conversations")
                if (convArr != null) {
                    for (i in 0 until convArr.length()) {
                        val obj = convArr.optJSONObject(i) ?: continue
                        runCatching { ChatConversation.fromJson(obj) }.getOrNull()?.let {
                            loadedConversations.add(it)
                        }
                    }
                }
            }

            synchronized(this) {
                if (currentProjectKey.isEmpty() && primaryProjectKey.isNotEmpty()) {
                    currentProjectKey = primaryProjectKey
                }
                var sanitizedAnyInterrupted = false
                for (rawConv in loadedConversations) {
                    val sanitized = sanitizeInterruptedStreaming(rawConv)
                    if (sanitized !== rawConv) sanitizedAnyInterrupted = true
                    mergeConversationLocked(sanitized)
                }
                for ((projKey, convId) in mergedActiveMap) {
                    val existingActiveId = activeConversationIdByProject[projKey]
                    val existingActive = existingActiveId?.let { conversationsById[it] }
                    if ((existingActive == null || existingActive.messages.isEmpty()) && conversationsById.containsKey(convId)) {
                        if (existingActive != null && existingActive.messages.isEmpty() && existingActive.id != convId) {
                            conversationsById.remove(existingActive.id)
                        }
                        activeConversationIdByProject[projKey] = convId
                    }
                }
                diskLoaded = true
                if (sanitizedAnyInterrupted || (legacyStorageDirs.isNotEmpty() && loadedConversations.isNotEmpty() && !File(storageDir, STORAGE_FILE_NAME).exists())) {
                    persistToDiskLocked()
                }
                val active = getActiveConversation(currentProjectKey)
                notifyListenersLocked(active)
            }

            val projToMerge = synchronized(this) { currentProjectKey }
            if (projToMerge.isNotBlank() && File(projToMerge).isDirectory && mergedProjectDirs.add(projToMerge)) {
                mergeProjectBackupChatsFromDisk(projToMerge)
            }
        } catch (_: Exception) {
            synchronized(this) {
                diskLoaded = true
            }
        }
    }

    companion object {
        private const val STORAGE_FILE_NAME = "conversations_v1.json"
        private const val MAX_STORED_CONVERSATIONS = 500
        private const val STREAM_PERSIST_DEBOUNCE_MS = 2_500L
        private const val DEFAULT_CONTEXT_TOKEN_BUDGET = 28_000
        private const val MIN_HISTORY_TOKEN_BUDGET = 2_000
        private const val CHARS_PER_TOKEN = 4
        private const val MAX_SINGLE_HISTORICAL_TURN_CHARS = 12_000

        @Volatile
        private var instance: ConversationSessionManager? = null

        fun getInstance(context: Context): ConversationSessionManager {
            return instance ?: synchronized(this) {
                val appCtx = context.applicationContext
                instance ?: ConversationSessionManager(
                    storageDir = File(appCtx.filesDir, "chat_history"),
                    legacyStorageDirs = listOf(File(appCtx.filesDir, "ai_conversations"))
                ).also { instance = it }
            }
        }
    }
}
