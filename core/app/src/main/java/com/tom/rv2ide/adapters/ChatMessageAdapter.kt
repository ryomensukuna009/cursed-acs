package com.tom.rv2ide.adapters







import android.content.ClipData



import android.content.ClipboardManager



import android.content.Context



import android.content.Intent



import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface



import android.graphics.drawable.GradientDrawable
import android.graphics.Rect



import android.net.Uri



import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannedString
import android.text.method.ArrowKeyMovementMethod
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.view.ViewConfiguration



import android.util.TypedValue



import android.view.Gravity



import android.view.MotionEvent
import android.view.View



import android.view.ViewGroup



import android.widget.FrameLayout



import android.widget.HorizontalScrollView



import android.widget.LinearLayout



import android.widget.TextView
import android.widget.TableLayout
import android.widget.TableRow



import android.widget.Toast



import androidx.recyclerview.widget.DiffUtil



import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext



import com.google.android.material.card.MaterialCardView



import com.tom.rv2ide.R



import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.AgentCompletionReport
import com.tom.rv2ide.artificial.chat.AssistantBlock
import com.tom.rv2ide.artificial.chat.ChatFileModification



import com.tom.rv2ide.artificial.chat.ChatMarkdownRenderer



import com.tom.rv2ide.artificial.chat.ChatMessageItem



import com.tom.rv2ide.artificial.chat.FileTypeIconHelper



import com.tom.rv2ide.artificial.chat.MarkdownBlock



import com.tom.rv2ide.artificial.chat.VerificationLevel



import com.tom.rv2ide.artificial.transport.ChatRole



import com.tom.rv2ide.artificial.transport.CitationItem



import java.io.File

import java.text.SimpleDateFormat



import java.util.Date



import java.util.Locale







/**



 * Chronological RecyclerView adapter for multi-turn AI chat messages.



 * Supports streaming updates in-place, Markdown + fenced code blocks with Copy Code,



 * separate tool-status pills, clickable file modification chips, citations, and completion reports.



 */



class ChatMessageAdapter(



    private val onRetryMessage: (ChatMessageItem) -> Unit,



    private val onOpenFile: (String) -> Unit,



    private val onRollbackSession: ((messageId: String, sessionId: String, files: List<String>) -> Unit)? = null,



    private val onReviewSessionChanges: ((messageId: String, sessionId: String, files: List<String>) -> Unit)? = null,
    private val onEditMessage: ((ChatMessageItem) -> Unit)? = null,
    private val isKnownProjectFile: ((String) -> Boolean)? = null,
    private val onRevertToBeforeMessage: ((ChatMessageItem) -> Unit)? = null,
    private val onLoadEarlierMessages: (() -> Unit)? = null
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<ChatMessageItem>()
    private var remainingEarlierCount: Int = 0
    val displayedMessageCount: Int get() = items.size
    private val hasLoadEarlierHeader: Boolean get() = remainingEarlierCount > 0
    private fun headerOffset(): Int = if (hasLoadEarlierHeader) 1 else 0
    private val stableIdMap = HashMap<String, Long>()
    private var nextStableId = 1L

    init {
        setHasStableIds(true)
    }

    fun findAdapterPositionByMessageId(messageId: String): Int {
        val idx = items.indexOfFirst { it.id == messageId }
        return if (idx >= 0) idx + headerOffset() else -1
    }

    fun isLastDisplayedMessage(messageId: String): Boolean = items.lastOrNull()?.id == messageId

    fun hasMoreEarlierMessages(): Boolean = hasLoadEarlierHeader



    private val timeFormatter = SimpleDateFormat("HH:mm", Locale.getDefault())



    private val expandedThoughtMessageIds = mutableSetOf<String>()



    private val userCollapsedThoughtMessageIds = mutableSetOf<String>()



    private val expandedActivityEventIds = mutableSetOf<String>()
    private val userCollapsedActivityEventIds = mutableSetOf<String>()
    private val userExpandedTimelineMessageIds = mutableSetOf<String>()
    private val userCollapsedTimelineMessageIds = mutableSetOf<String>()
    private val expandedEditedFilesMessageIds = mutableSetOf<String>()
    private val expandedEditedFileDiffKeys = mutableSetOf<String>()
    private val userExpandedBatchIds = mutableSetOf<String>()
    private val userCollapsedBatchIds = mutableSetOf<String>()
    private val userExpandedAllStepsMessageIds = mutableSetOf<String>()
    private val userExpandedEarlierStepsGroupIds = mutableSetOf<String>()
    private val userExpandedInterleavedGroupIds = mutableSetOf<String>()
    private val userCollapsedInterleavedGroupIds = mutableSetOf<String>()
    private val userMasterCollapsedMessageIds = mutableSetOf<String>()
    private val renderedFileSpannableCache = LruCache<String, CharSequence>(384)
    private val revertibleUserMessageIds = HashSet<String>()

    private fun recomputeRevertibleUserMessages() {
        revertibleUserMessageIds.clear()
        var hasLaterCheckpoint = false
        for (i in items.indices.reversed()) {
            val m = items[i]
            if (m.role == ChatRole.ASSISTANT) {
                val rep = m.completionReport
                val hasVisibleFiles = rep?.filesModified.orEmpty().any {
                    !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it)
                }
                if (rep != null && !rep.isRolledBack && !rep.rollbackSessionId.isNullOrBlank() && hasVisibleFiles) {
                    hasLaterCheckpoint = true
                }
            } else if (m.role == ChatRole.USER) {
                val hasVisibleCpFiles = m.checkpointFiles.any {
                    !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it)
                }
                if (!m.isCheckpointReverted && !m.checkpointSessionId.isNullOrBlank() && hasVisibleCpFiles) {
                    hasLaterCheckpoint = true
                }
                if (hasLaterCheckpoint) {
                    revertibleUserMessageIds.add(m.id)
                }
            }
        }
    }

    private fun buildMarkdownSpanCacheKey(
        ctx: Context,
        textContent: String,
        messageId: String? = null
    ): String {
        val isDark = com.tom.rv2ide.ui.design.DesignTokens.isDarkTheme(ctx)
        return "${messageId.orEmpty()}_${textContent.hashCode()}_${textContent.length}_$isDark"
    }

    private fun getCachedRenderedSpannable(
        ctx: Context,
        textContent: String,
        messageId: String? = null
    ): CharSequence {
        val key = buildMarkdownSpanCacheKey(ctx, textContent, messageId)
        renderedFileSpannableCache.get(key)?.let { return SpannableString.valueOf(it) }
        val rendered = ChatMarkdownRenderer.renderTextSpannable(
            rawText = textContent,
            context = ctx,
            onFileClick = onOpenFile,
            isKnownProjectFile = isKnownProjectFile
        )
        renderedFileSpannableCache.put(key, SpannedString(rendered))
        return rendered
    }







    private data class ChecklistStep(
        val label: String,
        val isDone: Boolean,
        val isActive: Boolean
    )

    data class ExtractedThoughts(



        val thought: String?,



        val mainContent: String



    )







    private fun extractThoughtContent(content: String): ExtractedThoughts {
        val sanitizedContent = if (containsUpdatedTag(content)) {
            MAIN_UPDATED_REGEX.replace(content, "")
        } else {
            content
        }
        val hasBracketThought = sanitizedContent.contains("[thought", ignoreCase = true) ||
            sanitizedContent.contains("[think", ignoreCase = true) ||
            sanitizedContent.contains("[reasoning", ignoreCase = true) ||
            sanitizedContent.contains("[analysis", ignoreCase = true) ||
            sanitizedContent.contains("[reflection", ignoreCase = true)
        val hasTagThought = sanitizedContent.contains("<thought", ignoreCase = true) ||
            sanitizedContent.contains("<think", ignoreCase = true) ||
            sanitizedContent.contains("<reasoning", ignoreCase = true) ||
            sanitizedContent.contains("<analysis", ignoreCase = true) ||
            sanitizedContent.contains("<reflection", ignoreCase = true) ||
            sanitizedContent.contains("<antThinking", ignoreCase = true)
        val hasDetailsTag = sanitizedContent.contains("<details", ignoreCase = true)

        if (!hasBracketThought && !hasTagThought && !hasDetailsTag) {
            return ExtractedThoughts(null, sanitizedContent.trim())
        }

        val cacheKey = "${sanitizedContent.length}_${sanitizedContent.hashCode()}"
        extractedThoughtsCache.get(cacheKey)?.let { cached ->
            if (cached.first == sanitizedContent) return cached.second
        }

        val thoughtParts = mutableListOf<String>()
        var clean = sanitizedContent

        if (hasBracketThought) {
            val bracketMatches = THOUGHT_BRACKET_REGEX.findAll(clean).toList()
            for (m in bracketMatches) {
                val t = m.groupValues[2].trim()
                if (t.isNotEmpty()) thoughtParts.add(t)
            }
            if (bracketMatches.isNotEmpty()) {
                clean = THOUGHT_BRACKET_REGEX.replace(clean, "")
            }
        }

        if (hasTagThought) {
            val tagMatches = THOUGHT_TAG_REGEX.findAll(clean).toList()
            for (m in tagMatches) {
                val t = m.groupValues[2].trim()
                if (t.isNotEmpty()) thoughtParts.add(t)
            }
            if (tagMatches.isNotEmpty()) {
                clean = THOUGHT_TAG_REGEX.replace(clean, "")
            }
        }

        if (hasDetailsTag) {
            val detailMatches = DETAILS_TAG_REGEX.findAll(clean).toList()
            for (m in detailMatches) {
                val t = "${m.groupValues[1]}:\n${m.groupValues[2].trim()}"
                thoughtParts.add(t)
            }
            if (detailMatches.isNotEmpty()) {
                clean = DETAILS_TAG_REGEX.replace(clean, "")
            }
        }

        val thoughtText = thoughtParts.joinToString("\n\n").trim().ifEmpty { null }
        val result = ExtractedThoughts(thoughtText, clean.trim())
        extractedThoughtsCache.put(cacheKey, sanitizedContent to result)
        return result
    }







    companion object {
        private const val VIEW_TYPE_MESSAGE = 0
        private const val VIEW_TYPE_LOAD_EARLIER = 1
        private const val PAYLOAD_STREAM_UPDATE = "stream_update"
        private const val PAYLOAD_STREAM_DELTA = "stream_delta"
        private const val PAYLOAD_TELEMETRY_TICK = "telemetry_tick"
        private const val STREAM_COALESCE_MS = 65L
        private const val MAX_INLINE_VISIBLE_STEPS = 8

        private val MAIN_UPDATED_REGEX = Regex("""\[(?:MAHI|MAIN)[_-]UPDATED\]""", RegexOption.IGNORE_CASE)
        private fun containsUpdatedTag(text: String): Boolean =
            text.contains("[MAHI", ignoreCase = true) || text.contains("[MAIN", ignoreCase = true)
        private val THOUGHT_TAG_REGEX = Regex("""(?s)<(thought|think|reasoning|analysis|reflection|antThinking)>(.*?)(?:</\1>|$)""")
        private val THOUGHT_BRACKET_REGEX = Regex("""(?s)\[(thought|think|reasoning|analysis|reflection)\](.*?)\[/\1\]""")
        private val DETAILS_TAG_REGEX = Regex("""(?s)<details>\s*<summary>(.*?)</summary>(.*?)</details>""")

        private val parsedBlocksCache = LruCache<String, List<MarkdownBlock>>(128)
        private val extractedThoughtsCache = LruCache<String, Pair<String, ExtractedThoughts>>(256)
        private val checklistStepsCache = LruCache<String, List<ChecklistStep>>(256)

        private fun getCachedMarkdownBlocks(cleanBody: String): List<MarkdownBlock> {
            val key = "${cleanBody.length}_${cleanBody.hashCode()}"
            parsedBlocksCache.get(key)?.let { return it }
            return ChatMarkdownRenderer.parseBlocks(cleanBody).also {
                parsedBlocksCache.put(key, it)
            }
        }

        private val imageBitmapCache: LruCache<String, Bitmap> by lazy {
            val maxKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 16L)
                .toInt()
                .coerceIn(4 * 1024, 24 * 1024)
            object : LruCache<String, Bitmap>(maxKb) {
                override fun sizeOf(key: String, value: Bitmap): Int {
                    return (value.allocationByteCount / 1024).coerceAtLeast(1)
                }
            }
        }

        private fun calculateInSampleSize(
            options: BitmapFactory.Options,
            reqWidth: Int,
            reqHeight: Int
        ): Int {
            val height = options.outHeight
            val width = options.outWidth
            var inSampleSize = 1
            if (height > reqHeight || width > reqWidth) {
                val halfHeight = height / 2
                val halfWidth = width / 2
                while ((halfHeight / inSampleSize) >= reqHeight &&
                    (halfWidth / inSampleSize) >= reqWidth
                ) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }

        private fun decodeDownsampledBitmap(base64: String, reqWidth: Int, reqHeight: Int): Bitmap? {
            if (base64.isBlank()) return null
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            if (bytes.isEmpty()) return null
            val boundsOpts = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(boundsOpts, reqWidth, reqHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
        }

        internal fun categorizeTimelineEvent(event: AgentActivityEvent): TimelineEventCategory {
            return when (event.eventType) {
                ActivityEventType.FILE_READ, ActivityEventType.SEARCH -> TimelineEventCategory.READ_SEARCH
                ActivityEventType.TOOL_CALL -> {
                    val titleLower = event.title.lowercase(java.util.Locale.US)
                    val cmdLower = (event.command ?: "").lowercase(java.util.Locale.US)
                    if (titleLower.contains("read") || titleLower.contains("search") || titleLower.contains("grep") ||
                        titleLower.contains("find") || titleLower.contains("list") || titleLower.contains("inspect") ||
                        cmdLower.contains("cat ") || cmdLower.contains("grep ") || cmdLower.contains("find ") || cmdLower.contains("ls ")) {
                        TimelineEventCategory.READ_SEARCH
                    } else if (titleLower.contains("write") || titleLower.contains("edit") || titleLower.contains("patch")) {
                        TimelineEventCategory.FILE_WRITE
                    } else if (titleLower.contains("command") || titleLower.contains("exec") || cmdLower.isNotBlank()) {
                        TimelineEventCategory.COMMAND
                    } else {
                        TimelineEventCategory.OTHER
                    }
                }
                ActivityEventType.THINKING, ActivityEventType.TASK_PROGRESS -> TimelineEventCategory.THINKING_PROGRESS
                ActivityEventType.FILE_WRITE -> TimelineEventCategory.FILE_WRITE
                ActivityEventType.TERMINAL_COMMAND -> TimelineEventCategory.COMMAND
                else -> TimelineEventCategory.OTHER
            }
        }

        internal fun groupTimelineEvents(events: List<AgentActivityEvent>): List<TimelineItem> {
            if (events.isEmpty()) return emptyList()
            val result = mutableListOf<TimelineItem>()
            var currentBatch = mutableListOf<AgentActivityEvent>()
            var currentCategory: TimelineEventCategory? = null

            fun flushBatch() {
                if (currentBatch.isEmpty()) return
                if (currentBatch.size == 1) {
                    result.add(TimelineItem.Single(currentBatch[0]))
                } else {
                    val cat = currentCategory ?: TimelineEventCategory.OTHER
                    val representativeType = when (cat) {
                        TimelineEventCategory.READ_SEARCH -> {
                            if (currentBatch.any { it.eventType == ActivityEventType.FILE_READ }) {
                                ActivityEventType.FILE_READ
                            } else {
                                ActivityEventType.SEARCH
                            }
                        }
                        TimelineEventCategory.THINKING_PROGRESS -> ActivityEventType.THINKING
                        TimelineEventCategory.FILE_WRITE -> ActivityEventType.FILE_WRITE
                        TimelineEventCategory.COMMAND -> ActivityEventType.TERMINAL_COMMAND
                        TimelineEventCategory.OTHER -> currentBatch.first().eventType
                    }
                    result.add(
                        TimelineItem.Batched(
                            id = "batch_${currentBatch.first().id}",
                            eventType = representativeType,
                            events = currentBatch.toList()
                        )
                    )
                }
                currentBatch = mutableListOf()
                currentCategory = null
            }

            // For multi-step tasks (>5 steps), filter out minor completed intermediate thinking events
            // with no substantial content between tool calls, preventing tool batch fracturing and step spamming.
            val filteredEvents = if (events.size > 5) {
                events.filterIndexed { index, ev ->
                    val isMinorCompletedThinking = ev.eventType == ActivityEventType.THINKING &&
                        ev.status == ActivityEventStatus.COMPLETED &&
                        (ev.content.isNullOrBlank() || ev.content.length < 120) &&
                        index < events.size - 1
                    !isMinorCompletedThinking
                }.ifEmpty { events }
            } else {
                events
            }

            for (event in filteredEvents) {
                // RUNNING, FAILED or WAITING_APPROVAL events always get their own standalone card for instant live feedback
                if (event.status == ActivityEventStatus.RUNNING ||
                    event.status == ActivityEventStatus.FAILED ||
                    event.status == ActivityEventStatus.WAITING_APPROVAL) {
                    flushBatch()
                    result.add(TimelineItem.Single(event))
                    continue
                }

                val cat = categorizeTimelineEvent(event)
                val canBatch = cat == TimelineEventCategory.READ_SEARCH ||
                               cat == TimelineEventCategory.THINKING_PROGRESS ||
                               cat == TimelineEventCategory.FILE_WRITE ||
                               cat == TimelineEventCategory.COMMAND

                if (currentBatch.isNotEmpty() && canBatch && currentCategory == cat) {
                    currentBatch.add(event)
                } else {
                    flushBatch()
                    currentBatch.add(event)
                    currentCategory = cat
                }
            }
            flushBatch()
            return result
        }
    }







    private fun isOnlyTailMarkdownDelta(prev: ChatMessageItem, next: ChatMessageItem): Boolean {
        if (prev.activityTimeline != next.activityTimeline ||
            prev.activeToolStatus != next.activeToolStatus ||
            prev.citations != next.citations ||
            prev.fileModifications != next.fileModifications
        ) return false
        if (prev.blocks.isEmpty() && next.blocks.isEmpty()) return true
        if (prev.blocks.size != next.blocks.size) return false
        val lastIdx = prev.blocks.lastIndex
        for (i in 0 until lastIdx) {
            if (prev.blocks[i] != next.blocks[i]) return false
        }
        return prev.blocks[lastIdx] is AssistantBlock.MarkdownSegment &&
            next.blocks[lastIdx] is AssistantBlock.MarkdownSegment
    }

    /**
     * Pre-parses Markdown blocks and rendered spans off the main thread (Dispatchers.Default)
     * so RecyclerView onBindViewHolder hits LRU cache directly without scroll jank.
     */
    fun prewarmMarkdownCache(ctx: Context, messages: List<ChatMessageItem>) {
        if (messages.isEmpty()) return
        fun warmSegment(msgId: String, markdownText: String) {
            if (markdownText.isBlank() || markdownText.length > 32_000) return
            val blocks = getCachedMarkdownBlocks(markdownText)
            for (b in blocks) {
                if (b is MarkdownBlock.TextBlock && b.text.isNotBlank() && b.text.length <= 16_000) {
                    val key = buildMarkdownSpanCacheKey(ctx, b.text, msgId)
                    if (renderedFileSpannableCache.get(key) == null) {
                        val rendered = runCatching {
                            ChatMarkdownRenderer.renderTextSpannable(
                                rawText = b.text,
                                context = ctx,
                                onFileClick = onOpenFile,
                                isKnownProjectFile = isKnownProjectFile
                            )
                        }.getOrNull()
                        if (rendered != null) {
                            renderedFileSpannableCache.put(key, SpannedString(rendered))
                        }
                    }
                } else if (b is MarkdownBlock.TableBlock) {
                    for (h in b.headers) {
                        val k = buildMarkdownSpanCacheKey(ctx, h, null)
                        if (h.isNotBlank() && renderedFileSpannableCache.get(k) == null) {
                            runCatching {
                                ChatMarkdownRenderer.renderTextSpannable(h, context = ctx, onFileClick = onOpenFile, isKnownProjectFile = isKnownProjectFile)
                            }.getOrNull()?.let { renderedFileSpannableCache.put(k, SpannedString(it)) }
                        }
                    }
                    for (row in b.rows) {
                        for (cell in row) {
                            val k = buildMarkdownSpanCacheKey(ctx, cell, null)
                            if (cell.isNotBlank() && renderedFileSpannableCache.get(k) == null) {
                                runCatching {
                                    ChatMarkdownRenderer.renderTextSpannable(cell, context = ctx, onFileClick = onOpenFile, isKnownProjectFile = isKnownProjectFile)
                                }.getOrNull()?.let { renderedFileSpannableCache.put(k, SpannedString(it)) }
                            }
                        }
                    }
                }
            }
        }
        for (msg in messages) {
            if (msg.role != ChatRole.ASSISTANT || msg.isStreaming) continue
            val content = msg.content
            if (content.isNotBlank() && content.length <= 64_000) {
                val (_, cleanBody) = extractThoughtContent(content)
                if (msg.blocks.isNotEmpty()) {
                    for (blk in msg.blocks) {
                        if (blk is AssistantBlock.MarkdownSegment) {
                            warmSegment(msg.id, blk.text.trim())
                        }
                    }
                }
                warmSegment(msg.id, cleanBody)
            }
        }
    }

    fun submitMessages(newItems: List<ChatMessageItem>, remainingEarlier: Int = 0) {
        val prevHeader = hasLoadEarlierHeader
        val prevRemaining = remainingEarlierCount
        val nextRemaining = remainingEarlier.coerceAtLeast(0)
        val nextHeader = nextRemaining > 0
        val offset = if (nextHeader) 1 else 0

        if (prevHeader != nextHeader) {
            remainingEarlierCount = nextRemaining
            if (nextHeader) {
                notifyItemInserted(0)
            } else {
                notifyItemRemoved(0)
            }
        } else if (prevRemaining != nextRemaining && nextHeader) {
            remainingEarlierCount = nextRemaining
            notifyItemChanged(0)
        } else {
            remainingEarlierCount = nextRemaining
        }

        if (items.isEmpty()) {
            if (newItems.isNotEmpty()) {
                items.addAll(newItems)
                recomputeRevertibleUserMessages()
                notifyItemRangeInserted(offset, newItems.size)
            }
            return
        }

        if (items.size == newItems.size) {
            val lastIdx = items.size - 1
            var onlyLastChanged = true
            for (i in 0 until lastIdx) {
                if (items[i].id != newItems[i].id) {
                    onlyLastChanged = false
                    break
                }
            }
            if (onlyLastChanged) {
                if (items[lastIdx] != newItems[lastIdx]) {
                    val prevItem = items[lastIdx]
                    val nextItem = newItems[lastIdx]
                    items[lastIdx] = nextItem
                    if (nextItem.isStreaming) {
                        val activityChanged = !isOnlyTailMarkdownDelta(prevItem, nextItem)
                        val telemetryOnlyChanged = !activityChanged &&
                            prevItem.content == nextItem.content &&
                            (prevItem.outputTokens != nextItem.outputTokens ||
                             prevItem.tokensPerSecond != nextItem.tokensPerSecond)
                        notifyItemChanged(
                            lastIdx + offset,
                            when {
                                activityChanged -> PAYLOAD_STREAM_UPDATE
                                telemetryOnlyChanged -> PAYLOAD_TELEMETRY_TICK
                                else -> PAYLOAD_STREAM_DELTA
                            }
                        )
                    } else {
                        val prevRevertible = revertibleUserMessageIds.toSet()
                        recomputeRevertibleUserMessages()
                        notifyItemChanged(lastIdx + offset)
                        if (prevRevertible != revertibleUserMessageIds) {
                            for (i in 0 until lastIdx) {
                                val m = items[i]
                                if (m.role == ChatRole.USER &&
                                    (prevRevertible.contains(m.id) != revertibleUserMessageIds.contains(m.id))
                                ) {
                                    notifyItemChanged(i + offset)
                                }
                            }
                        }
                    }
                }
                return
            }
        }

        if (items.size + 1 == newItems.size) {
            var prefixIdentical = true
            for (i in items.indices) {
                if (items[i].id != newItems[i].id) {
                    prefixIdentical = false
                    break
                }
            }
            if (prefixIdentical) {
                items.add(newItems.last())
                recomputeRevertibleUserMessages()
                notifyItemInserted(items.size - 1 + offset)
                return
            }
        }

        val prevRevertible = revertibleUserMessageIds.toSet()
        val oldCopy = items.toList()
        items.clear()
        items.addAll(newItems)
        recomputeRevertibleUserMessages()
        val newRevertible = revertibleUserMessageIds.toSet()

        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldCopy.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                return oldCopy[oldItemPosition].id == newItems[newItemPosition].id
            }
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val oldM = oldCopy[oldItemPosition]
                val newM = newItems[newItemPosition]
                if (oldM != newM) return false
                if (oldM.role == ChatRole.USER &&
                    prevRevertible.contains(oldM.id) != newRevertible.contains(newM.id)
                ) {
                    return false
                }
                return true
            }
            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                val oldItem = oldCopy[oldItemPosition]
                val newItem = newItems[newItemPosition]
                if (oldItem.role == newItem.role && oldItem.isStreaming && newItem.isStreaming) {
                    val activityChanged = !isOnlyTailMarkdownDelta(oldItem, newItem)
                    val telemetryOnlyChanged = !activityChanged &&
                        oldItem.content == newItem.content &&
                        (oldItem.outputTokens != newItem.outputTokens ||
                         oldItem.tokensPerSecond != newItem.tokensPerSecond)
                    return when {
                        activityChanged -> PAYLOAD_STREAM_UPDATE
                        telemetryOnlyChanged -> PAYLOAD_TELEMETRY_TICK
                        else -> PAYLOAD_STREAM_DELTA
                    }
                }
                return null
            }
        })

        diff.dispatchUpdatesTo(object : androidx.recyclerview.widget.ListUpdateCallback {
            override fun onInserted(position: Int, count: Int) {
                notifyItemRangeInserted(position + offset, count)
            }
            override fun onRemoved(position: Int, count: Int) {
                notifyItemRangeRemoved(position + offset, count)
            }
            override fun onMoved(fromPosition: Int, toPosition: Int) {
                notifyItemMoved(fromPosition + offset, toPosition + offset)
            }
            override fun onChanged(position: Int, count: Int, payload: Any?) {
                notifyItemRangeChanged(position + offset, count, payload)
            }
        })
    }







    private var lastStreamNotifyMs = 0L

    fun updateSingleMessage(updated: ChatMessageItem) {
        val offset = headerOffset()
        val idx = items.indexOfFirst { it.id == updated.id }
        if (idx >= 0) {
            val prev = items[idx]
            items[idx] = updated
            val now = System.currentTimeMillis()
            if (updated.isStreaming) {
                val activityOrStatusChanged = !isOnlyTailMarkdownDelta(prev, updated)
                if (activityOrStatusChanged) {
                    lastStreamNotifyMs = now
                    notifyItemChanged(idx + offset, PAYLOAD_STREAM_UPDATE)
                } else if (prev.content != updated.content) {
                    if (now - lastStreamNotifyMs >= STREAM_COALESCE_MS) {
                        lastStreamNotifyMs = now
                        notifyItemChanged(idx + offset, PAYLOAD_STREAM_DELTA)
                    }
                } else if (prev.outputTokens != updated.outputTokens || prev.tokensPerSecond != updated.tokensPerSecond) {
                    if (now - lastStreamNotifyMs >= STREAM_COALESCE_MS) {
                        lastStreamNotifyMs = now
                        notifyItemChanged(idx + offset, PAYLOAD_TELEMETRY_TICK)
                    }
                }
            } else {
                lastStreamNotifyMs = 0L
                val prevRevertible = revertibleUserMessageIds.toSet()
                recomputeRevertibleUserMessages()
                notifyItemChanged(idx + offset)
                if (prevRevertible != revertibleUserMessageIds) {
                    for (i in 0 until idx) {
                        val m = items[i]
                        if (m.role == ChatRole.USER &&
                            (prevRevertible.contains(m.id) != revertibleUserMessageIds.contains(m.id))
                        ) {
                            notifyItemChanged(i + offset)
                        }
                    }
                }
            }
        } else {
            items.add(updated)
            notifyItemInserted(items.size - 1 + offset)
        }
    }







    override fun getItemCount(): Int = items.size + headerOffset()

    override fun getItemId(position: Int): Long {
        if (hasLoadEarlierHeader && position == 0) return -2L
        val msgIdx = position - headerOffset()
        if (msgIdx in items.indices) {
            return stableIdMap.getOrPut(items[msgIdx].id) { nextStableId++ }
        }
        return RecyclerView.NO_ID
    }

    override fun getItemViewType(position: Int): Int {
        return if (hasLoadEarlierHeader && position == 0) VIEW_TYPE_LOAD_EARLIER else VIEW_TYPE_MESSAGE
    }

    class LoadEarlierViewHolder(val button: TextView) : RecyclerView.ViewHolder(button)







    class MessageItemRootLayout(context: Context) : LinearLayout(context) {
        init {
            orientation = VERTICAL
        }
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val specSize = MeasureSpec.getSize(widthMeasureSpec)
            val p = parent as? View
            val pWidth = p?.measuredWidth?.takeIf { it > 0 }
                ?: p?.width?.takeIf { it > 0 }
                ?: (p?.parent as? View)?.measuredWidth?.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            val rvPadding = if (p is RecyclerView) (p.paddingLeft + p.paddingRight) else 0
            val displayW = resources.displayMetrics.widthPixels
            val targetWidth = if (specSize > 0) {
                specSize
            } else {
                val available = pWidth - rvPadding
                if (available > 0) available else displayW
            }
            val exactWidthSpec = MeasureSpec.makeMeasureSpec(targetWidth.coerceAtLeast(1), MeasureSpec.EXACTLY)
            super.onMeasure(exactWidthSpec, heightMeasureSpec)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val context = parent.context
        if (viewType == VIEW_TYPE_LOAD_EARLIER) {
            val tv = TextView(context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(dp(context, 16), dp(context, 8), dp(context, 16), dp(context, 4))
                }
                gravity = android.view.Gravity.CENTER
                setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(context))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    context,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(context),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.accent(context),
                    strokeDp = 1
                )
                setOnClickListener { onLoadEarlierMessages?.invoke() }
            }
            return LoadEarlierViewHolder(tv)
        }
        val rootLayout = MessageItemRootLayout(context).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(context, 8)
                bottomMargin = dp(context, 8)
            }
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), 0, dp(context, 12), 0)
        }
        return MessageViewHolder(rootLayout)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is LoadEarlierViewHolder) {
            holder.button.text = "Load earlier messages ($remainingEarlierCount remaining)"
            return
        }
        val msgIdx = position - headerOffset()
        if (msgIdx in items.indices && holder is MessageViewHolder) {
            holder.bind(items[msgIdx])
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (holder is LoadEarlierViewHolder) {
            holder.button.text = "Load earlier messages ($remainingEarlierCount remaining)"
            return
        }
        val msgIdx = position - headerOffset()
        if (holder is MessageViewHolder && msgIdx in items.indices) {
            when {
                payloads.contains(PAYLOAD_STREAM_UPDATE) -> holder.updateStreamingContent(items[msgIdx])
                payloads.contains(PAYLOAD_STREAM_DELTA) -> holder.updateStreamingDelta(items[msgIdx])
                payloads.contains(PAYLOAD_TELEMETRY_TICK) -> holder.updateStreamingTelemetry(items[msgIdx])
                else -> super.onBindViewHolder(holder, position, payloads)
            }
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is MessageViewHolder) {
            if (holder.wasDetached) {
                refreshSelectableTextViews(holder.itemView)
                holder.wasDetached = false
            }
            holder.resumeLiveStatusTimerIfNeeded()
        }
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        if (holder is MessageViewHolder) {
            holder.stopLiveStatusTimer()
            clearSelectableTextSelection(holder.itemView)
            holder.wasDetached = true
        }
        super.onViewDetachedFromWindow(holder)
    }

    private var imageDecodeScope: CoroutineScope? = null
    private val activeImageJobs = java.util.WeakHashMap<ImageView, Job>()

    private fun getImageDecodeScope(): CoroutineScope {
        val current = imageDecodeScope
        if (current != null) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also {
            imageDecodeScope = it
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        activeImageJobs.values.forEach { it.cancel() }
        activeImageJobs.clear()
        imageDecodeScope?.cancel()
        imageDecodeScope = null
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is MessageViewHolder) {
            holder.recycleHeavyViews()
            clearSelectableTextSelection(holder.itemView)
            clearPendingImageLoads(holder.itemView)
            holder.wasDetached = false
        }
        super.onViewRecycled(holder)
    }

    private fun createChevronIconView(
        ctx: Context,
        tintColor: Int = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx),
        sizeDp: Int = 14
    ): ImageView {
        val sz = dp(ctx, sizeDp)
        return ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_chevron_right)
            imageTintList = android.content.res.ColorStateList.valueOf(tintColor)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
    }

    private fun setChevronExpanded(iv: ImageView?, expanded: Boolean, animate: Boolean = false) {
        iv ?: return
        val target = if (expanded) 90f else 0f
        if (animate && !com.tom.rv2ide.ui.design.MotionHelper.isReduceMotionEnabled(iv.context)) {
            iv.animate().rotation(target).setDuration(150L).start()
        } else {
            iv.animate().cancel()
            iv.rotation = target
        }
    }

    private fun clearPendingImageLoads(view: View) {
        if (view is ImageView) {
            activeImageJobs.remove(view)?.cancel()
            view.tag = null
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearPendingImageLoads(view.getChildAt(i))
            }
        }
    }

    private fun clearSelectableTextSelection(view: View) {
        if (view is TextView && view.isTextSelectable) {
            (view.text as? Spannable)?.let { Selection.removeSelection(it) }
            if (view.hasFocus()) {
                view.clearFocus()
            }
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearSelectableTextSelection(view.getChildAt(i))
            }
        }
    }

    private fun refreshSelectableTextViews(view: View) {
        if (view is TextView && view.isTextSelectable) {
            val prevMovement = view.movementMethod
            val prevLinksClickable = view.linksClickable
            view.setTextIsSelectable(false)
            view.setTextIsSelectable(true)
            if (prevMovement != null) {
                view.movementMethod = prevMovement
            }
            view.linksClickable = prevLinksClickable
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                refreshSelectableTextViews(view.getChildAt(i))
            }
        }
    }

    private fun applySelectableText(tv: TextView, handleLinks: Boolean = false) {
        tv.setTextIsSelectable(true)
        if (handleLinks) {
            tv.movementMethod = SelectableLinkMovementMethod.getInstance()
            tv.linksClickable = true
        }
    }

    /**
     * Preserves native TextView selection handles and Copy ActionMode (ArrowKeyMovementMethod)
     * while still dispatching short taps on ClickableSpans/URLSpans.
     */
    private class SelectableLinkMovementMethod : ArrowKeyMovementMethod() {
        private var downX = 0f
        private var downY = 0f

        override fun onTouchEvent(widget: TextView, buffer: Spannable, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    val touchSlop = ViewConfiguration.get(widget.context).scaledTouchSlop
                    val dx = event.x - downX
                    val dy = event.y - downY
                    val isTap = (dx * dx + dy * dy) <= (touchSlop * touchSlop) &&
                        (event.eventTime - event.downTime) < ViewConfiguration.getLongPressTimeout()
                    if (isTap && !widget.hasSelection()) {
                        val layout = widget.layout
                        if (layout != null) {
                            val x = (event.x - widget.totalPaddingLeft + widget.scrollX).toInt()
                            val y = (event.y - widget.totalPaddingTop + widget.scrollY).toInt()
                            if (y >= 0 && y < layout.height && x >= 0) {
                                val line = layout.getLineForVertical(y)
                                if (x.toFloat() in layout.getLineLeft(line)..layout.getLineRight(line)) {
                                    val offset = layout.getOffsetForHorizontal(line, x.toFloat())
                                    val links = buffer.getSpans(offset, offset, ClickableSpan::class.java)
                                    if (links.isNotEmpty()) {
                                        links[0].onClick(widget)
                                        Selection.removeSelection(buffer)
                                        return true
                                    }
                                }
                            }
                        }
                    }
                }
            }
            return super.onTouchEvent(widget, buffer, event)
        }

        companion object {
            private val sharedInstance by lazy { SelectableLinkMovementMethod() }
            fun getInstance(): SelectableLinkMovementMethod = sharedInstance
        }
    }







    open class BoundedNestedScrollView @JvmOverloads constructor(
        context: Context,
        var maxHeightPx: Int = Int.MAX_VALUE
    ) : androidx.core.widget.NestedScrollView(context) {

        private var downX = 0f
        private var downY = 0f

        init {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            isNestedScrollingEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val mode = MeasureSpec.getMode(heightMeasureSpec)
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val newH = when (mode) {
                MeasureSpec.EXACTLY -> MeasureSpec.makeMeasureSpec(size.coerceAtMost(maxHeightPx), MeasureSpec.EXACTLY)
                MeasureSpec.AT_MOST -> MeasureSpec.makeMeasureSpec(size.coerceAtMost(maxHeightPx), MeasureSpec.AT_MOST)
                else -> MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            }
            super.onMeasure(widthMeasureSpec, newH)
        }

        override fun requestChildRectangleOnScreen(child: View, rectangle: Rect?, immediate: Boolean): Boolean {
            // Prevent nested content scrolling/selection from causing parent RecyclerView to jump/scroll up
            return false
        }

        override fun requestChildFocus(child: View, focused: View) {
            // Prevent nested focus changes from yanking parent RecyclerView position
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    if (canScrollVertically(-1) || canScrollVertically(1)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = Math.abs(ev.y - downY)
                    val dx = Math.abs(ev.x - downX)
                    if (dy > dx && (canScrollVertically(-1) || canScrollVertically(1))) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.dispatchTouchEvent(ev)
        }
    }

    sealed class TimelineItem {
        data class Single(val event: AgentActivityEvent) : TimelineItem()
        data class Batched(
            val id: String,
            val eventType: ActivityEventType,
            val events: List<AgentActivityEvent>
        ) : TimelineItem()
    }

    enum class TimelineEventCategory {
        READ_SEARCH,
        THINKING_PROGRESS,
        FILE_WRITE,
        COMMAND,
        OTHER
    }

    data class TimelineTheme(
        val isDark: Boolean,
        val cardBg: Int,
        val cardStroke: Int,
        val subCardBg: Int,
        val subCardStroke: Int,
        val primaryText: Int,
        val secondaryText: Int,
        val dividerColor: Int,
        val accentColor: Int,
        val runningColor: Int,
        val successColor: Int,
        val errorColor: Int,
        val codeBg: Int
    )

    private val expandedLongMessageIds = mutableSetOf<String>()

    private tailrec fun findBaseEditorActivity(ctx: Context): com.tom.rv2ide.activities.editor.BaseEditorActivity? =
        when (ctx) {
            is com.tom.rv2ide.activities.editor.BaseEditorActivity -> ctx
            is android.content.ContextWrapper -> findBaseEditorActivity(ctx.baseContext)
            else -> null
        }

    private fun resolveTimelineTheme(ctx: Context): TimelineTheme {
        val isDark = com.tom.rv2ide.ui.design.DesignTokens.isDarkTheme(ctx)
        return TimelineTheme(
            isDark = isDark,
            cardBg = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
            cardStroke = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
            subCardBg = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
            subCardStroke = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
            primaryText = com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx),
            secondaryText = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx),
            dividerColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
            accentColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
            runningColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
            successColor = com.tom.rv2ide.ui.design.DesignTokens.success(ctx),
            errorColor = com.tom.rv2ide.ui.design.DesignTokens.error(ctx),
            codeBg = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx)
        )
    }

    private fun getBadgeThemeColors(eventType: ActivityEventType, isDark: Boolean): Pair<Int, Int> {
        return when (eventType) {
            ActivityEventType.THINKING -> if (isDark) Pair(Color.parseColor("#251F38"), Color.parseColor("#A78BFA")) else Pair(Color.parseColor("#EDE9FE"), Color.parseColor("#6D28D9"))
            ActivityEventType.SEARCH -> if (isDark) Pair(Color.parseColor("#152E3C"), Color.parseColor("#38BDF8")) else Pair(Color.parseColor("#E0F2FE"), Color.parseColor("#0284C7"))
            ActivityEventType.FILE_READ -> if (isDark) Pair(Color.parseColor("#1E293B"), Color.parseColor("#94A3B8")) else Pair(Color.parseColor("#F1F5F9"), Color.parseColor("#475569"))
            ActivityEventType.FILE_WRITE -> if (isDark) Pair(Color.parseColor("#143328"), Color.parseColor("#34D399")) else Pair(Color.parseColor("#ECFDF5"), Color.parseColor("#059669"))
            ActivityEventType.TERMINAL_COMMAND -> if (isDark) Pair(Color.parseColor("#332714"), Color.parseColor("#FBBF24")) else Pair(Color.parseColor("#FEF3C7"), Color.parseColor("#D97706"))
            ActivityEventType.VERIFICATION -> if (isDark) Pair(Color.parseColor("#143328"), Color.parseColor("#34D399")) else Pair(Color.parseColor("#ECFDF5"), Color.parseColor("#059669"))
            ActivityEventType.TASK_PROGRESS -> if (isDark) Pair(Color.parseColor("#1E293B"), Color.parseColor("#818CF8")) else Pair(Color.parseColor("#EEF2FF"), Color.parseColor("#4F46E5"))
            ActivityEventType.APPROVAL -> if (isDark) Pair(Color.parseColor("#332714"), Color.parseColor("#FBBF24")) else Pair(Color.parseColor("#FEF3C7"), Color.parseColor("#D97706"))
            ActivityEventType.ARTIFACT -> if (isDark) Pair(Color.parseColor("#162D34"), Color.parseColor("#2DD4BF")) else Pair(Color.parseColor("#CCFBF1"), Color.parseColor("#0D9488"))
            else -> if (isDark) Pair(Color.parseColor("#1E293B"), Color.parseColor("#94A3B8")) else Pair(Color.parseColor("#F1F5F9"), Color.parseColor("#475569"))
        }
    }

    private fun createMinimalistBadge(
        ctx: Context,
        label: String,
        badgeBgColor: Int,
        badgeTextColor: Int
    ): TextView {
        return TextView(ctx).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(badgeTextColor)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 4).toFloat()
                setColor(badgeBgColor)
            }
            setPadding(dp(ctx, 6), dp(ctx, 2), dp(ctx, 6), dp(ctx, 2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(ctx, 8)
            }
        }
    }

    interface ActivityCardViewHolder {
        val cardView: View
        fun update(event: AgentActivityEvent)
        fun updateBatch(batch: TimelineItem.Batched) {}
    }

    inner class MessageViewHolder(private val root: LinearLayout) : RecyclerView.ViewHolder(root) {

        internal var wasDetached = false
        private var boundMessageId: String? = null
        private var boundIsInlineStyle: Boolean = true
        private var streamingTextView: TextView? = null
        private var streamingTelemetryView: TextView? = null
        private var lastTelemetryUiUpdateMs: Long = 0L
        private var thinkingPlaceholderView: TextView? = null
        private var lastRenderedStreamText: String? = null
        private var activityBarContainer: LinearLayout? = null
        private var activityBarIndicator: View? = null
        private var activityBarStatusView: TextView? = null
        private var activityBarChevronView: ImageView? = null
        private var activityStepCounterView: TextView? = null
        private var activityBarDivider: View? = null
        private var checklistCardView: LinearLayout? = null
        private var activityStepsContainer: LinearLayout? = null
        private var inlineBodyContainer: LinearLayout? = null
        private var inlineGuideLineView: View? = null
        private var inlineThinkingTextView: TextView? = null
        private var lastRenderedInlineThinking: String? = null
        private var currentBoundEvents: List<AgentActivityEvent> = emptyList()
        private var currentBoundThoughtText: String? = null
        private var currentBoundTheme: TimelineTheme? = null
        private var stepsPopulatedFingerprint = 0
        private var lastRenderedEventCount = -1
        private var lastRenderedEventFingerprint = 0
        private var lastRenderedStatusText: String? = null
        private val thinkingContentViewsById = mutableMapOf<String, Pair<TextView, BoundedNestedScrollView>>()
        private val thinkingWrappersById = mutableMapOf<String, LinearLayout>()
        private var liveStatusRow: LinearLayout? = null
        private var liveStatusDot: View? = null
        private var liveStatusLabel: TextView? = null
        private var liveDotAnimator: android.animation.ObjectAnimator? = null
        private var activeThinkingTitleTv: TextView? = null
        private var masterHeaderTitleGroup: LinearLayout? = null
        private var masterHeaderChevronView: ImageView? = null
        private val masterPreReplyViews = mutableListOf<View>()
        private var boundIsStreaming: Boolean = false
        private var boundStartMs: Long = 0L
        private var currentBoundItem: ChatMessageItem? = null
        private var liveTimerScheduled: Boolean = false

        private val liveTimerRunnable = object : Runnable {
            override fun run() {
                liveTimerScheduled = false
                if (!boundIsStreaming || !root.isAttachedToWindow) {
                    stopLiveStatusTimer()
                    return
                }
                val item = currentBoundItem
                if (item == null || !item.isStreaming) {
                    stopLiveStatusTimer()
                    return
                }
                val elapsedMs = (System.currentTimeMillis() - boundStartMs).coerceAtLeast(0L)
                val secStr = String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
                if (liveStatusRow?.visibility == View.VISIBLE) {
                    liveStatusLabel?.text = resolveLiveStatusLabel(item, secStr)
                }
                activeThinkingTitleTv?.text = "Thinking · $secStr"
                liveTimerScheduled = true
                root.postDelayed(this, 450L)
            }
        }

        private fun resolveLiveStatusLabel(item: ChatMessageItem, secStr: String): String {
            val activeTool = item.activityTimeline.lastOrNull {
                it.eventType != ActivityEventType.THINKING && it.status == ActivityEventStatus.RUNNING
            }
            if (activeTool != null) {
                val step = conciseStepTitle(activeTool)
                return "$step · $secStr"
            }
            val rawToolStatus = item.activeToolStatus?.trim().orEmpty()
            val isGenericStatus = rawToolStatus.isBlank() ||
                rawToolStatus.equals("Analyzing your request...", ignoreCase = true) ||
                rawToolStatus.equals("Thinking...", ignoreCase = true) ||
                rawToolStatus.equals("Thinking…", ignoreCase = true)
            if (!isGenericStatus) {
                return "$rawToolStatus · $secStr"
            }
            return "Thinking · $secStr"
        }

        private fun startLiveStatusTimerIfNeeded() {
            if (!boundIsStreaming) return
            val needsTick = liveStatusRow?.visibility == View.VISIBLE || activeThinkingTitleTv != null
            if (!needsTick) return
            if (liveDotAnimator == null &&
                liveStatusDot != null &&
                liveStatusDot !is com.tom.rv2ide.ui.design.TypingDotsView &&
                liveStatusRow?.visibility == View.VISIBLE &&
                !com.tom.rv2ide.ui.design.MotionHelper.isReduceMotionEnabled(root.context)
            ) {
                liveDotAnimator = android.animation.ObjectAnimator.ofFloat(liveStatusDot, View.ALPHA, 1f, 0.30f).apply {
                    duration = 700L
                    repeatMode = android.animation.ValueAnimator.REVERSE
                    repeatCount = android.animation.ValueAnimator.INFINITE
                    start()
                }
            }
            if (!liveTimerScheduled && root.isAttachedToWindow) {
                liveTimerScheduled = true
                root.postDelayed(liveTimerRunnable, 450L)
            }
        }

        fun resumeLiveStatusTimerIfNeeded() {
            if (boundIsStreaming) {
                startLiveStatusTimerIfNeeded()
            }
        }

        fun stopLiveStatusTimer() {
            liveTimerScheduled = false
            root.removeCallbacks(liveTimerRunnable)
            liveDotAnimator?.cancel()
            liveDotAnimator = null
            liveStatusDot?.alpha = 1f
        }

        fun recycleHeavyViews() {
            stopLiveStatusTimer()
            boundMessageId = null
            currentBoundItem = null
            currentBoundEvents = emptyList()
            currentBoundThoughtText = null
            streamingTextView = null
            streamingTelemetryView = null
            thinkingPlaceholderView = null
            activityBarContainer = null
            activityBarIndicator = null
            activityBarStatusView = null
            activityBarChevronView = null
            activityStepCounterView = null
            activityBarDivider = null
            checklistCardView = null
            activityStepsContainer = null
            inlineBodyContainer = null
            inlineGuideLineView = null
            inlineThinkingTextView = null
            liveStatusRow = null
            liveStatusDot = null
            liveStatusLabel = null
            activeThinkingTitleTv = null
            masterHeaderTitleGroup = null
            masterHeaderChevronView = null
            masterPreReplyViews.clear()
            thinkingContentViewsById.clear()
            thinkingWrappersById.clear()
            root.setTag(R.id.tag_activity_event_id, null)
            root.removeAllViews()
        }

        private fun refreshLiveStatusRow(item: ChatMessageItem, visibleStreamText: String) {
            currentBoundItem = item
            val row = liveStatusRow ?: return
            if (!item.isStreaming) {
                row.visibility = View.GONE
                stopLiveStatusTimer()
                return
            }
            val ctx = root.context
            val tlTheme = currentBoundTheme ?: resolveTimelineTheme(ctx).also { currentBoundTheme = it }
            val isTimelineHidden = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(ctx)
            val activeTool = item.activityTimeline.lastOrNull {
                it.eventType != ActivityEventType.THINKING && it.status == ActivityEventStatus.RUNNING
            }
            val lastBlk = item.blocks.lastOrNull()
            val hasVisibleThinkingBlock = !isTimelineHidden &&
                lastBlk is AssistantBlock.ThinkingSegment &&
                lastBlk.text.isNotBlank()
            val hasVisibleRunningGroup = !isTimelineHidden &&
                lastBlk is AssistantBlock.TimelineGroup &&
                lastBlk.steps.any { it.status == ActivityEventStatus.RUNNING }
            val hasProseStreaming = visibleStreamText.isNotBlank()

            val shouldShowLiveRow = (activeTool != null && !hasVisibleRunningGroup) ||
                (!hasProseStreaming && !hasVisibleThinkingBlock && !hasVisibleRunningGroup)

            if (shouldShowLiveRow) {
                val dotColor = if (activeTool != null) tlTheme.runningColor else com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                (liveStatusDot?.background as? GradientDrawable)?.setColor(dotColor)
                val elapsedMs = (System.currentTimeMillis() - boundStartMs).coerceAtLeast(0L)
                val secStr = String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
                liveStatusLabel?.text = resolveLiveStatusLabel(item, secStr)
                if (row.visibility != View.VISIBLE) {
                    row.visibility = View.VISIBLE
                }
                startLiveStatusTimerIfNeeded()
            } else {
                if (row.visibility != View.GONE) {
                    row.visibility = View.GONE
                }
                if (activeThinkingTitleTv == null) {
                    stopLiveStatusTimer()
                } else {
                    startLiveStatusTimerIfNeeded()
                }
            }
        }

        private fun computeEventsFingerprint(events: List<AgentActivityEvent>): Int {
            var hash = events.size
            for (ev in events) {
                hash = ((hash * 31 + ev.id.hashCode()) * 31 + ev.status.hashCode()) * 31 + (ev.content?.length ?: 0)
                hash = hash * 31 + ev.title.hashCode() + ev.durationMs.toInt()
            }
            return hash
        }

        private fun singleEventFingerprint(ev: AgentActivityEvent): Int {
            var hash = ev.id.hashCode()
            hash = hash * 31 + ev.status.hashCode()
            hash = hash * 31 + ev.title.hashCode()
            hash = hash * 31 + (ev.subtitle?.hashCode() ?: 0)
            hash = hash * 31 + (ev.content?.length ?: 0)
            hash = hash * 31 + ev.linesAdded
            hash = hash * 31 + ev.linesRemoved
            hash = hash * 31 + (if (ev.durationMs >= 200L) (ev.durationMs / 100L).toInt() else 0)
            return hash
        }

        private fun formatAntigravityDuration(durationMs: Long): String {
            if (durationMs <= 0L) return ""
            if (durationMs < 1000L) return "<1s"
            val totalSecs = durationMs / 1000L
            return if (totalSecs < 60L) {
                "${totalSecs}s"
            } else {
                val mins = totalSecs / 60L
                val secs = totalSecs % 60L
                if (secs > 0L) "${mins}m ${secs}s" else "${mins}m"
            }
        }

        private fun sanitizeChecklistLabel(raw: String): String {
            var s = raw.trim()
                .replace(Regex("""\s*\[verif_[^\]]+\]"""), "")
                .replace("OFFLINE_NDK", "Offline NDK")
                .replace("GRADLE", "Gradle")
                .trim()
            val modMatch = Regex("""^Applied file modifications \((\d+)\s+files?\)$""", RegexOption.IGNORE_CASE).find(s)
            if (modMatch != null) {
                val n = modMatch.groupValues[1].toIntOrNull() ?: 1
                s = "Edited $n ${if (n == 1) "file" else "files"}"
            }
            if (s.startsWith("Project Build: PASSED", ignoreCase = true)) s = "Build succeeded"
            if (s.startsWith("Project Build: FAILED", ignoreCase = true)) s = "Build failed"
            if (s.startsWith("Test Execution: PASSED", ignoreCase = true)) s = "Tests passed"
            if (s.startsWith("Test Execution: FAILED", ignoreCase = true)) s = "Tests failed"
            return s
        }

        private fun getCachedChecklistSteps(
            item: ChatMessageItem,
            events: List<AgentActivityEvent>
        ): List<ChecklistStep> {
            if (item.isStreaming) return extractChecklistSteps(item, events)
            val key = "${item.id}_${events.size}_${item.completionReport?.hashCode() ?: 0}_${item.isError}_${item.isCancelled}"
            checklistStepsCache.get(key)?.let { return it }
            return extractChecklistSteps(item, events).also {
                checklistStepsCache.put(key, it)
            }
        }

        private fun extractChecklistSteps(
            item: ChatMessageItem,
            events: List<AgentActivityEvent>
        ): List<ChecklistStep> {
            val hasRealToolsOrPlan = events.any { it.eventType != ActivityEventType.THINKING } ||
                events.any { !it.metadata["planStepsJson"].isNullOrBlank() }
            if (!hasRealToolsOrPlan) {
                return emptyList()
            }

            val planChecklistEv = events.lastOrNull {
                !it.metadata["planStepsJson"].isNullOrBlank()
            }
            if (planChecklistEv != null) {
                try {
                    val arr = org.json.JSONArray(planChecklistEv.metadata["planStepsJson"])
                    val parsed = mutableListOf<ChecklistStep>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val title = sanitizeChecklistLabel(obj.optString("title", ""))
                        if (title.isBlank()) continue
                        val st = obj.optString("status", "pending").lowercase(Locale.ROOT)
                        val isDone = st == "completed" || st == "done" || (!item.isStreaming && !item.isError && !item.isCancelled && st == "in_progress")
                        val isActive = item.isStreaming && st == "in_progress"
                        parsed.add(ChecklistStep(label = title, isDone = isDone, isActive = isActive))
                    }
                    if (parsed.isNotEmpty()) {
                        val existingLabels = parsed.map { it.label.lowercase(Locale.ROOT) }.toSet()
                        val extraChecks = item.completionReport?.validationChecksRun.orEmpty()
                            .map { sanitizeChecklistLabel(it) }
                            .filter { it.isNotBlank() }
                            .distinctBy { it.lowercase(Locale.ROOT).removeSuffix("(stale)").trim() }
                            .filter { chk ->
                                val low = chk.lowercase(Locale.ROOT)
                                existingLabels.none { it.contains(low) || low.contains(it) }
                            }
                        for (chk in extraChecks) {
                            if (parsed.size >= 10) break
                            parsed.add(
                                ChecklistStep(
                                    label = chk,
                                    isDone = !item.isStreaming && item.completionReport?.validationPassed != false,
                                    isActive = false
                                )
                            )
                        }
                        return parsed.take(10)
                    }
                } catch (_: Throwable) {}
            }

            val taskEvents = events.filter {
                it.eventType == ActivityEventType.TASK_PROGRESS &&
                    it.title.isNotBlank() &&
                    !it.title.equals("Operation Cancelled", ignoreCase = true) &&
                    it.metadata["planStepsJson"].isNullOrBlank()
            }
            if (taskEvents.size >= 2) {
                return taskEvents.take(8).map { ev ->
                    ChecklistStep(
                        label = sanitizeChecklistLabel(ev.title),
                        isDone = ev.status == ActivityEventStatus.COMPLETED || !item.isStreaming,
                        isActive = item.isStreaming && ev.status == ActivityEventStatus.RUNNING
                    )
                }
            }

            val planEvent = events.firstOrNull {
                it.eventType == ActivityEventType.THINKING &&
                    it.title.contains("plan", ignoreCase = true) &&
                    !it.content.isNullOrBlank()
            }
            if (planEvent != null) {
                val numbered = Regex("""^\s*\d+\.\s+(.+)$""", RegexOption.MULTILINE)
                    .findAll(planEvent.content.orEmpty())
                    .map { sanitizeChecklistLabel(it.groupValues[1]) }
                    .filter { it.isNotBlank() }
                    .toList()
                if (numbered.size >= 2) {
                    val allDone = !item.isStreaming && !item.isError && !item.isCancelled
                    return numbered.take(8).mapIndexed { idx, step ->
                        ChecklistStep(
                            label = step,
                            isDone = allDone || (!item.isStreaming && idx < numbered.lastIndex),
                            isActive = item.isStreaming && idx == 0
                        )
                    }
                }
            }

            val checks = item.completionReport?.validationChecksRun.orEmpty()
                .map { sanitizeChecklistLabel(it) }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase(Locale.ROOT).removeSuffix("(stale)").trim() }
            if (checks.size >= 2) {
                return checks.take(8).map { step ->
                    ChecklistStep(
                        label = step,
                        isDone = !item.isStreaming && item.completionReport?.validationPassed != false,
                        isActive = false
                    )
                }
            }
            return emptyList()
        }

        private fun populateChecklistCard(
            ctx: Context,
            card: LinearLayout,
            steps: List<ChecklistStep>
        ) {
            if (steps.size < 2) {
                card.visibility = View.GONE
                return
            }
            card.visibility = View.VISIBLE
            card.removeAllViews()

            val doneCount = steps.count { it.isDone }
            val progressBar = com.google.android.material.progressindicator.LinearProgressIndicator(ctx).apply {
                isIndeterminate = false
                max = steps.size.coerceAtLeast(1)
                progress = doneCount
                setIndicatorColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                trackColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                trackThickness = dp(ctx, 4)
                trackCornerRadius = dp(ctx, 4)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(ctx, 8) }
            }
            card.addView(progressBar)

            for ((idx, step) in steps.withIndex()) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) topMargin = dp(ctx, 5)
                    }
                }
                val iconView = ImageView(ctx).apply {
                    val res = when {
                        step.isDone -> com.tom.rv2ide.resources.R.drawable.ic_lucide_check_circle_2
                        step.isActive -> com.tom.rv2ide.resources.R.drawable.ic_lucide_sparkles
                        else -> com.tom.rv2ide.resources.R.drawable.ic_lucide_square
                    }
                    setImageResource(res)
                    val c = when {
                        step.isDone -> com.tom.rv2ide.ui.design.DesignTokens.success(ctx)
                        step.isActive -> com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                        else -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                    }
                    imageTintList = android.content.res.ColorStateList.valueOf(c)
                    layoutParams = LinearLayout.LayoutParams(dp(ctx, 14), dp(ctx, 14)).apply {
                        marginEnd = dp(ctx, 8)
                    }
                }
                val labelTv = TextView(ctx).apply {
                    text = step.label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = if (step.isActive) com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    else com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                    setTextColor(
                        when {
                            step.isDone || step.isActive -> com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
                            else -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                        }
                    )
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                row.addView(iconView)
                row.addView(labelTv)
                card.addView(row)
            }
        }

        private fun formatStepCounterText(steps: List<ChecklistStep>): Pair<String, Int>? {
            if (steps.size < 2) return null
            val doneCount = steps.count { it.isDone }
            val allDone = doneCount == steps.size
            val prefix = if (allDone) "✓" else "○"
            val color = Color.parseColor(if (allDone) "#3FB950" else "#8B949E")
            return "$prefix $doneCount/${steps.size} steps" to color
        }

        private fun formatDurationIfSignificant(durationMs: Long): String? {
            if (durationMs < 200L) return null
            return String.format(Locale.US, "%.1fs", durationMs / 1000.0)
        }

        private fun conciseStepTitle(event: AgentActivityEvent): String {
            val (verb, target, _) = splitStepVerbAndTarget(event)
            return if (target.isNotBlank()) "$verb $target" else verb
        }

        private fun resolveCombinedThoughtText(
            thoughtText: String?,
            events: List<AgentActivityEvent>
        ): String? {
            val fromEvents = events
                .filter { it.eventType == ActivityEventType.THINKING }
                .mapNotNull { ev ->
                    ev.content?.takeIf { it.isNotBlank() }
                        ?: ev.subtitle?.takeIf { it.isNotBlank() }
                }
                .joinToString("\n\n")
                .trim()
            if (fromEvents.isNotBlank()) return fromEvents
            return thoughtText?.trim()?.takeIf { it.isNotBlank() }
        }

        private fun mergeEffectiveEventsWithInlineThought(
            item: ChatMessageItem,
            events: List<AgentActivityEvent>,
            thoughtText: String?
        ): List<AgentActivityEvent> {
            val hasThinkingEv = events.any { it.eventType == ActivityEventType.THINKING }
            if (hasThinkingEv || thoughtText.isNullOrBlank()) return events
            val synthetic = AgentActivityEvent(
                id = "thought_${item.id}",
                eventType = ActivityEventType.THINKING,
                title = if (item.isStreaming) "Thinking..." else "Thought",
                content = thoughtText,
                status = if (item.isStreaming) ActivityEventStatus.RUNNING else ActivityEventStatus.COMPLETED,
                timestamp = item.timestamp
            )
            return listOf(synthetic) + events
        }

        private fun formatMasterTurnSummary(
            item: ChatMessageItem,
            events: List<AgentActivityEvent>,
            combinedThought: String?
        ): String {
            val thinkingEvents = events.filter { it.eventType == ActivityEventType.THINKING }
            val toolEvents = events.filter { it.eventType != ActivityEventType.THINKING }

            if (item.isStreaming) {
                val activeTool = toolEvents.lastOrNull { it.status == ActivityEventStatus.RUNNING }
                val activeThink = thinkingEvents.lastOrNull { it.status == ActivityEventStatus.RUNNING }
                val elapsedMs = (System.currentTimeMillis() - item.timestamp).coerceAtLeast(0L)
                val durStr = if (elapsedMs >= 1000L) formatAntigravityDuration(elapsedMs) else ""
                if (activeTool != null) {
                    val stepTitle = conciseStepTitle(activeTool)
                    return if (durStr.isNotEmpty()) "Working · $stepTitle · $durStr" else "Working · $stepTitle"
                }
                if (activeThink != null || (!combinedThought.isNullOrBlank() && toolEvents.isEmpty())) {
                    return if (durStr.isNotEmpty()) "Thinking · $durStr" else "Thinking..."
                }
                return if (durStr.isNotEmpty()) "Working · $durStr" else "Working..."
            }

            val hasFailed = hasTurnFailed(item, events)
            val isCancelled = item.isCancelled || events.any { it.status == ActivityEventStatus.CANCELLED }
            val totalDurationMs = events.sumOf { it.durationMs }.takeIf { it > 0L } ?: 0L
            val durStr = formatAntigravityDuration(totalDurationMs)

            return when {
                hasFailed -> if (durStr.isNotEmpty()) "Failed · $durStr" else "Failed"
                isCancelled -> if (durStr.isNotEmpty()) "Stopped · $durStr" else "Stopped"
                toolEvents.isEmpty() -> if (durStr.isNotEmpty()) "Thought for $durStr" else "Thought"
                durStr.isNotEmpty() -> "Worked for $durStr"
                else -> "Worked"
            }
        }

        private fun hasTurnFailed(item: ChatMessageItem, events: List<AgentActivityEvent>): Boolean {
            if (item.isError) return true
            val report = item.completionReport
            if (report != null) {
                return report.verificationLevel == VerificationLevel.FAILED_WITH_ERRORS ||
                    report.remainingErrors.isNotEmpty() ||
                    (!report.validationPassed && !report.isRolledBack)
            }
            val lastToolEvent = events.lastOrNull { it.eventType != ActivityEventType.THINKING }
            return lastToolEvent?.status == ActivityEventStatus.FAILED && item.content.isBlank()
        }

        private fun resolveActivityIndicatorColor(item: ChatMessageItem, events: List<AgentActivityEvent>, tlTheme: TimelineTheme): Int {
            return when {
                item.isStreaming -> tlTheme.runningColor
                hasTurnFailed(item, events) -> tlTheme.errorColor
                else -> tlTheme.successColor
            }
        }

        private fun stripStreamingThoughts(raw: String): String {
            return if (raw.indexOf('<') >= 0 || raw.indexOf('[') >= 0) {
                val (_, cleanBody) = extractThoughtContent(raw)
                cleanBody
            } else {
                raw
            }
        }

        private fun applyStreamTextDelta(tv: TextView, clean: String) {
            if (thinkingPlaceholderView?.visibility != View.GONE) {
                thinkingPlaceholderView?.visibility = View.GONE
            }
            val prev = lastRenderedStreamText
            if (prev != clean) {
                if (prev != null && prev.isNotEmpty() && clean.startsWith(prev) && tv.text.length == prev.length) {
                    tv.append(clean, prev.length, clean.length)
                } else {
                    tv.setText(clean, TextView.BufferType.EDITABLE)
                }
                lastRenderedStreamText = clean
            }
            if (tv.visibility != View.VISIBLE) {
                tv.visibility = View.VISIBLE
            }
        }

        private fun updateInlineThinkingTextInPlace(
            thought: String?,
            isStreaming: Boolean
        ) {
            // Handled per-phase inside updateActivityTreeRows via thinkingContentViewsById
            val tv = inlineThinkingTextView ?: return
            tv.visibility = View.GONE
        }

        private fun splitStepVerbAndTarget(event: AgentActivityEvent): Triple<String, String, String> {
            val canonical = event.metadata["canonicalTool"].orEmpty()
            val fileName = event.filePath?.let { File(it).name }?.takeIf { it.isNotBlank() }
            val verb: String
            val target: String
            when {
                event.metadata.containsKey("mcpServer") || event.title.startsWith("MCP · ") -> {
                    verb = "MCP ·"
                    val srv = event.metadata["mcpServer"].orEmpty()
                    val tool = event.metadata["mcpTool"].orEmpty()
                    target = if (srv.isNotBlank() && tool.isNotBlank()) "$srv/$tool"
                    else event.title.removePrefix("MCP · ").ifBlank { "tool" }
                }
                canonical == "get_file_outline" || canonical == "file_outline" -> {
                    verb = "Outlined"
                    target = fileName ?: event.title.removePrefix("Outline ").ifBlank { "file" }
                }
                canonical == "inspect_project" || canonical == "project_info" -> {
                    verb = "Inspected"
                    target = event.subtitle?.takeIf { it.isNotBlank() }
                        ?: event.title.removePrefix("Inspect ").ifBlank { "project" }
                }
                canonical == "inspect_file_info" || canonical == "file_info" -> {
                    verb = "Inspected"
                    target = fileName ?: event.title.removePrefix("Info ").ifBlank { "file" }
                }
                canonical == "list_directory" || canonical == "list_dir" ||
                canonical == "list_project_files" || canonical == "list_files" -> {
                    verb = "Listed"
                    target = event.subtitle?.takeIf { it.isNotBlank() && !it.endsWith("items") && !it.endsWith("item") }
                        ?: event.input?.takeIf { it.isNotBlank() }
                        ?: event.title.removePrefix("List ").ifBlank { "." }
                }
                canonical == "get_build_diagnostics" || canonical == "get_diagnostics" -> {
                    verb = "Checked diagnostics"
                    target = event.metadata["countText"]
                        ?: event.subtitle?.takeIf { it.isNotBlank() && it != "workspace" }
                        ?: "workspace"
                }
                canonical == "web_search" || canonical == "open_url" -> {
                    verb = "Searched web"
                    target = event.input?.takeIf { it.isNotBlank() }
                        ?: event.title.removePrefix("Web ").ifBlank { "web" }
                }
                event.eventType == ActivityEventType.FILE_READ -> {
                    val isRunningNow = event.status == ActivityEventStatus.RUNNING && boundIsStreaming
                    verb = when {
                        event.status == ActivityEventStatus.FAILED -> if (event.title.startsWith("Outline ")) "Outline failed" else "Read failed"
                        event.status == ActivityEventStatus.CANCELLED -> if (event.title.startsWith("Outline ")) "Outline cancelled" else "Read cancelled"
                        isRunningNow -> if (event.title.startsWith("Outline ")) "Outlining" else "Reading"
                        event.title.startsWith("Outline ") -> "Outlined"
                        else -> "Read"
                    }
                    val baseName = fileName ?: event.title.removePrefix("Reading ").removePrefix("Read ").removePrefix("Outline ").ifBlank { "file" }
                    target = baseName.substringBefore(':')
                }
                event.eventType == ActivityEventType.FILE_WRITE -> {
                    val isRunningNow = event.status == ActivityEventStatus.RUNNING && boundIsStreaming
                    val isDenied = (event.title + " " + event.subtitle.orEmpty() + " " + event.output.orEmpty())
                        .let { it.contains("denied", ignoreCase = true) || it.contains("rejected", ignoreCase = true) || it.contains("plan mode", ignoreCase = true) }
                    verb = when {
                        event.status == ActivityEventStatus.FAILED -> if (isDenied) "Edit denied" else "Edit failed"
                        isRunningNow -> when {
                            canonical == "delete_file" || canonical == "remove_file" || event.title.startsWith("Delete", ignoreCase = true) -> "Deleting"
                            event.isNewFile -> "Creating"
                            event.title.contains("patch", ignoreCase = true) -> "Patching"
                            else -> "Editing"
                        }
                        canonical == "delete_file" || canonical == "remove_file" || event.title.startsWith("Delete", ignoreCase = true) -> "Deleted"
                        event.isNewFile -> "Created"
                        else -> "Edited"
                    }
                    target = fileName ?: event.title
                        .removePrefix("Modifying ").removePrefix("Modified ")
                        .removePrefix("Editing ").removePrefix("Edit denied: ").removePrefix("Edit not applied: ").removePrefix("Edit ")
                        .removePrefix("Patching ").removePrefix("Writing ")
                        .removePrefix("Creating ").removePrefix("Create ")
                        .removePrefix("Deleting ").removePrefix("Delete ")
                        .removeSuffix("...")
                        .ifBlank { "file" }
                }
                event.eventType == ActivityEventType.TERMINAL_COMMAND -> {
                    verb = if (event.status == ActivityEventStatus.RUNNING && boundIsStreaming) "Running command" else "Ran command"
                    val statusWords = setOf("completed", "in_progress", "pending", "running", "done", "success", "failed", "error", "tool")
                    val candidateCmd = sequenceOf(event.command, event.subtitle, event.title)
                        .mapNotNull { it?.removePrefix("Run ")?.removePrefix("Ran ")?.removePrefix("Running ")?.trim() }
                        .firstOrNull { it.isNotBlank() && it.lowercase(Locale.ROOT) !in statusWords }
                    target = candidateCmd?.take(48).orEmpty()
                }
                event.eventType == ActivityEventType.SEARCH -> {
                    verb = if (event.status == ActivityEventStatus.RUNNING && boundIsStreaming) "Searching" else "Searched"
                    val statusWords = setOf("completed", "in_progress", "pending", "running", "done", "success", "failed", "error", "tool")
                    val q = sequenceOf(
                        event.input,
                        event.subtitle?.takeIf { !it.endsWith("matches") && !it.endsWith("match") },
                        event.title.removePrefix("Searching ").removePrefix("Searched ").removePrefix("Search completed").removePrefix("Search ")
                    ).mapNotNull { it?.trim()?.trim('"', '\'') }
                        .firstOrNull { it.isNotBlank() && it.lowercase(Locale.ROOT) !in statusWords }
                        ?: "workspace"
                    target = if (q.startsWith("\"") || q == "workspace") q else "\"$q\""
                }
                event.eventType == ActivityEventType.VERIFICATION -> {
                    val rawMode = event.metadata["buildMode"]?.takeIf { it.isNotBlank() }
                        ?: event.title.removePrefix("Build ").ifBlank { "project" }
                    val modeUi = when (rawMode.trim().uppercase(Locale.ROOT)) {
                        "OFFLINE_NDK", "OFFLINE NDK" -> "Offline NDK"
                        "GRADLE" -> "Gradle"
                        else -> rawMode
                    }
                    val isSkipped = event.metadata["buildSkipped"] == "true" ||
                        event.title.contains("skipped", ignoreCase = true)
                    when {
                        event.status == ActivityEventStatus.RUNNING -> {
                            verb = "Building project"
                            target = "($modeUi)…"
                        }
                        isSkipped -> {
                            verb = "Build skipped by user"
                            target = ""
                        }
                        event.status == ActivityEventStatus.FAILED -> {
                            verb = "Build failed"
                            target = "· $modeUi"
                        }
                        else -> {
                            verb = "Build succeeded"
                            target = "· $modeUi"
                        }
                    }
                }
                else -> {
                    val toolLabel = event.toolName?.trim()?.takeIf { it.isNotBlank() && !it.equals("tool", ignoreCase = true) }
                    val detailTarget = sequenceOf(
                        fileName,
                        event.command?.trim(),
                        event.subtitle?.trim(),
                        event.input?.trim()?.replace('\n', ' ')
                    ).firstOrNull { !it.isNullOrBlank() }?.take(64).orEmpty()
                    val t = event.title.trim()
                    when {
                        toolLabel != null && detailTarget.isNotBlank() && !detailTarget.equals(toolLabel, ignoreCase = true) -> {
                            verb = toolLabel
                            target = detailTarget
                        }
                        t.isNotBlank() && !t.equals("tool", ignoreCase = true) -> {
                            val parts = t.split(' ', limit = 2)
                            if (parts.size == 2) {
                                verb = parts[0]
                                target = parts[1]
                            } else if (detailTarget.isNotBlank() && !detailTarget.equals(t, ignoreCase = true)) {
                                verb = t
                                target = detailTarget
                            } else {
                                verb = if (event.eventType == ActivityEventType.TOOL_CALL) "Tool" else "Step"
                                target = t
                            }
                        }
                        detailTarget.isNotBlank() -> {
                            verb = toolLabel ?: "Tool"
                            target = detailTarget
                        }
                        else -> {
                            verb = "Tool"
                            target = toolLabel ?: t.ifBlank { "action" }
                        }
                    }
                }
            }
            val durStr = formatDurationIfSignificant(event.durationMs)
            val rightStatus = when {
                event.status == ActivityEventStatus.RUNNING -> "…"
                event.status == ActivityEventStatus.FAILED && event.eventType == ActivityEventType.VERIFICATION ->
                    event.metadata["buildOutcome"] ?: "failed"
                event.status == ActivityEventStatus.FAILED -> "failed"
                event.eventType == ActivityEventType.VERIFICATION ->
                    event.metadata["buildOutcome"] ?: "Passed"
                !event.metadata["countText"].isNullOrBlank() ->
                    if (durStr != null) "${event.metadata["countText"]} · $durStr" else event.metadata["countText"]!!
                durStr != null -> durStr
                else -> ""
            }
            return Triple(verb, target, rightStatus)
        }

        private fun updateInlineStepRowsInPlace(
            ctx: Context,
            container: LinearLayout,
            rawEvents: List<AgentActivityEvent>,
            tlTheme: TimelineTheme,
            isMessageStreaming: Boolean,
            capScopeId: String = "default"
        ) {
            val allEvents = rawEvents.filter { it.metadata["planStepsJson"].isNullOrBlank() }
            if (allEvents.isEmpty()) {
                if (container.visibility != View.GONE) container.visibility = View.GONE
                return
            }
            if (container.visibility != View.VISIBLE) container.visibility = View.VISIBLE

            val showAll = userExpandedEarlierStepsGroupIds.contains(capScopeId)
            val hiddenCount = if (!showAll && allEvents.size > MAX_INLINE_VISIBLE_STEPS) {
                allEvents.size - MAX_INLINE_VISIBLE_STEPS
            } else 0
            val events = if (hiddenCount > 0) allEvents.takeLast(MAX_INLINE_VISIBLE_STEPS) else allEvents

            if (hiddenCount > 0) {
                container.removeAllViews()
                thinkingContentViewsById.clear()
                val expandEarlierChip = TextView(ctx).apply {
                    text = "Show $hiddenCount earlier step${if (hiddenCount == 1) "" else "s"}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#6E8BFF"))
                    setPadding(dp(ctx, 8), dp(ctx, 5), dp(ctx, 8), dp(ctx, 5))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(ctx, 6).toFloat()
                        setColor(Color.parseColor("#161D2F"))
                        setStroke(dp(ctx, 1), Color.parseColor("#2B3B66"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(ctx, 6)
                    }
                    setOnClickListener {
                        userExpandedEarlierStepsGroupIds.add(capScopeId)
                        updateInlineStepRowsInPlace(ctx, container, rawEvents, tlTheme, isMessageStreaming, capScopeId)
                    }
                }
                container.addView(expandEarlierChip)
                for (ev in events) {
                    val wrapper = createActivityEventWrapper(ctx, ev, tlTheme, isMessageStreaming)
                    wrapper.setTag(R.id.tag_activity_event_id, ev.id)
                    wrapper.setTag(R.id.tag_activity_event_fp, singleEventFingerprint(ev))
                    container.addView(wrapper)
                }
                return
            }

            // Rebuild cleanly only if event IDs/order changed, otherwise update existing wrapper views in-place
            // so expanded drawers & O(1) thinking TextViews stay completely intact!
            val existingIds = (0 until container.childCount).mapNotNull { idx ->
                container.getChildAt(idx).getTag(R.id.tag_activity_event_id) as? String
            }
            val targetIds = events.map { it.id }

            if (existingIds == targetIds) {
                events.forEachIndexed { idx, ev ->
                    val wrapper = container.getChildAt(idx) as? LinearLayout ?: return@forEachIndexed
                    val prevFp = wrapper.getTag(R.id.tag_activity_event_fp) as? Int
                    val newFp = singleEventFingerprint(ev)
                    if (prevFp != newFp) {
                        wrapper.setTag(R.id.tag_activity_event_fp, newFp)
                        if (ev.eventType == ActivityEventType.THINKING) {
                            updateThinkingWrapper(ctx, wrapper, ev, isMessageStreaming)
                        } else {
                            updateToolWrapper(ctx, wrapper, ev, tlTheme)
                        }
                    }
                }
                return
            }

            // Incremental append optimization: if new list extends existing prefix identically, only update last & append new
            val isPrefixMatch = existingIds.isNotEmpty() &&
                targetIds.size > existingIds.size &&
                targetIds.subList(0, existingIds.size) == existingIds

            if (isPrefixMatch) {
                for (idx in existingIds.indices) {
                    val ev = events[idx]
                    val wrapper = container.getChildAt(idx) as? LinearLayout ?: continue
                    val prevFp = wrapper.getTag(R.id.tag_activity_event_fp) as? Int
                    val newFp = singleEventFingerprint(ev)
                    if (prevFp != newFp) {
                        wrapper.setTag(R.id.tag_activity_event_fp, newFp)
                        if (ev.eventType == ActivityEventType.THINKING) {
                            updateThinkingWrapper(ctx, wrapper, ev, isMessageStreaming)
                        } else {
                            updateToolWrapper(ctx, wrapper, ev, tlTheme)
                        }
                    }
                }
                for (idx in existingIds.size until events.size) {
                    val ev = events[idx]
                    val wrapper = createActivityEventWrapper(ctx, ev, tlTheme, isMessageStreaming)
                    wrapper.setTag(R.id.tag_activity_event_id, ev.id)
                    wrapper.setTag(R.id.tag_activity_event_fp, singleEventFingerprint(ev))
                    container.addView(wrapper)
                }
                return
            }

            container.removeAllViews()
            thinkingContentViewsById.clear()
            for (ev in events) {
                val wrapper = createActivityEventWrapper(ctx, ev, tlTheme, isMessageStreaming)
                wrapper.setTag(R.id.tag_activity_event_id, ev.id)
                wrapper.setTag(R.id.tag_activity_event_fp, singleEventFingerprint(ev))
                container.addView(wrapper)
            }
        }

        private fun createActivityEventWrapper(
            ctx: Context,
            ev: AgentActivityEvent,
            tlTheme: TimelineTheme,
            isMessageStreaming: Boolean
        ): LinearLayout {
            return if (ev.eventType == ActivityEventType.THINKING) {
                createThinkingPhaseWrapper(ctx, ev, isMessageStreaming)
            } else {
                createToolRowWrapper(ctx, ev, tlTheme)
            }
        }

        private fun ensureThinkingBodyInflated(
            ctx: Context,
            wrapper: LinearLayout,
            eventId: String
        ): LinearLayout {
            if (wrapper.childCount >= 2) {
                return wrapper.getChildAt(1) as LinearLayout
            }
            val bodyBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, com.tom.rv2ide.ui.design.DesignTokens.RADIUS_INPUT_DP).toFloat()
                    setColor(com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 4)
                    bottomMargin = dp(ctx, 6)
                }
            }
            val leftAccent = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 2), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginEnd = dp(ctx, 8)
                }
                setBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.border(ctx))
            }
            val scrollView = BoundedNestedScrollView(ctx, dp(ctx, 130)).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val contentTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                setLineSpacing(0f, 1.26f)
                setText("", TextView.BufferType.EDITABLE)
                setPadding(0, dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            scrollView.addView(contentTv)
            bodyBox.addView(leftAccent)
            bodyBox.addView(scrollView)
            wrapper.addView(bodyBox)
            thinkingContentViewsById[eventId] = contentTv to scrollView
            return bodyBox
        }

        private fun createThinkingPhaseWrapper(
            ctx: Context,
            ev: AgentActivityEvent,
            isMessageStreaming: Boolean
        ): LinearLayout {
            val wrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(ctx, 2)
                }
            }

            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 28)
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                setPadding(0, dp(ctx, 2), dp(ctx, 4), dp(ctx, 2))
            }

            val iconTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                gravity = Gravity.CENTER_HORIZONTAL
                text = "✦"
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 14), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 5)
                }
            }
            val titleTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 4)
                    gravity = Gravity.CENTER_VERTICAL
                }
            }
            val chevronIv = createChevronIconView(ctx, com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx), 14)
            headerRow.addView(iconTv)
            headerRow.addView(titleTv)
            headerRow.addView(chevronIv)
            wrapper.addView(headerRow)

            thinkingWrappersById[ev.id] = wrapper

            headerRow.setOnClickListener {
                val curEv = wrapper.getTag(R.id.tag_activity_event_obj) as? AgentActivityEvent ?: ev
                val existingBody = if (wrapper.childCount >= 2) wrapper.getChildAt(1) as LinearLayout else null
                val currentlyVisible = existingBody != null && existingBody.visibility == View.VISIBLE
                if (currentlyVisible) {
                    expandedActivityEventIds.remove(curEv.id)
                    userCollapsedActivityEventIds.add(curEv.id)
                    existingBody?.visibility = View.GONE
                    setChevronExpanded(chevronIv, false, animate = true)
                } else {
                    userCollapsedActivityEventIds.remove(curEv.id)
                    expandedActivityEventIds.add(curEv.id)
                    val bodyBox = ensureThinkingBodyInflated(ctx, wrapper, curEv.id)
                    val scrollView = bodyBox.getChildAt(1) as BoundedNestedScrollView
                    val contentTv = scrollView.getChildAt(0) as TextView
                    val thoughtText = curEv.content?.trim().orEmpty()
                    val isRunning = curEv.status == ActivityEventStatus.RUNNING && boundIsStreaming
                    scrollView.maxHeightPx = dp(ctx, if (isRunning) 130 else 240)
                    if (contentTv.text?.toString() != thoughtText) {
                        contentTv.setText(thoughtText, TextView.BufferType.EDITABLE)
                    }
                    contentTv.setTextIsSelectable(!isRunning)
                    bodyBox.visibility = if (thoughtText.isNotBlank()) View.VISIBLE else View.GONE
                    setChevronExpanded(chevronIv, bodyBox.visibility == View.VISIBLE, animate = true)
                }
            }

            updateThinkingWrapper(ctx, wrapper, ev, isMessageStreaming)
            return wrapper
        }

        private fun updateThinkingWrapper(
            ctx: Context,
            wrapper: LinearLayout,
            ev: AgentActivityEvent,
            isMessageStreaming: Boolean
        ) {
            wrapper.setTag(R.id.tag_activity_event_obj, ev)
            val headerRow = wrapper.getChildAt(0) as LinearLayout
            val iconTv = headerRow.getChildAt(0) as TextView
            val titleTv = headerRow.getChildAt(1) as TextView
            val chevronIv = headerRow.getChildAt(2) as ImageView

            val isRunning = ev.status == ActivityEventStatus.RUNNING && isMessageStreaming
            iconTv.setTextColor(
                if (isRunning) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
            )

            val durStr = formatDurationIfSignificant(ev.durationMs)
            val displayTitle = when {
                isRunning -> {
                    val elapsedMs = (System.currentTimeMillis() - boundStartMs).coerceAtLeast(ev.durationMs)
                    val secStr = String.format(Locale.US, "%.1fs", elapsedMs / 1000.0)
                    "Thinking · $secStr"
                }
                durStr != null -> "Thought for $durStr"
                else -> "Thought"
            }
            if (isRunning) {
                activeThinkingTitleTv = titleTv
            } else if (activeThinkingTitleTv === titleTv) {
                activeThinkingTitleTv = null
            }
            if (titleTv.text?.toString() != displayTitle) titleTv.text = displayTitle

            val shouldShowBody = if (isRunning) {
                !userCollapsedActivityEventIds.contains(ev.id)
            } else {
                expandedActivityEventIds.contains(ev.id)
            }

            if (!shouldShowBody || ev.content.isNullOrBlank()) {
                if (wrapper.childCount >= 2) {
                    wrapper.getChildAt(1).visibility = View.GONE
                }
                setChevronExpanded(chevronIv, false)
                return
            }

            val thoughtText = ev.content.trim()
            val bodyBox = ensureThinkingBodyInflated(ctx, wrapper, ev.id)
            val scrollView = bodyBox.getChildAt(1) as BoundedNestedScrollView
            val contentTv = scrollView.getChildAt(0) as TextView
            scrollView.maxHeightPx = dp(ctx, if (isRunning) 130 else 240)

            val prevText = contentTv.text?.toString().orEmpty()
            if (prevText != thoughtText) {
                if (prevText.isNotEmpty() && thoughtText.startsWith(prevText) && contentTv.text.length == prevText.length) {
                    contentTv.append(thoughtText, prevText.length, thoughtText.length)
                } else {
                    contentTv.setText(thoughtText, TextView.BufferType.EDITABLE)
                }
                if (isRunning) {
                    scrollView.post {
                        scrollView.fullScroll(View.FOCUS_DOWN)
                    }
                }
            }
            contentTv.setTextIsSelectable(!isRunning)
            bodyBox.visibility = View.VISIBLE
            setChevronExpanded(chevronIv, true)
        }

        private fun ensureToolDrawerInflated(ctx: Context, wrapper: LinearLayout): LinearLayout {
            if (wrapper.childCount >= 2) {
                return wrapper.getChildAt(1) as LinearLayout
            }
            val drawerContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 6).toFloat()
                    setColor(Color.parseColor("#12151B"))
                    setStroke(dp(ctx, 1), Color.parseColor("#232936"))
                }
                setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 2)
                    bottomMargin = dp(ctx, 5)
                }
            }
            wrapper.addView(drawerContainer)
            return drawerContainer
        }

        private fun createToolRowWrapper(
            ctx: Context,
            ev: AgentActivityEvent,
            tlTheme: TimelineTheme
        ): LinearLayout {
            val wrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 28)
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                setPadding(0, dp(ctx, 2), dp(ctx, 2), dp(ctx, 2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val iconTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 14), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 4)
                }
            }
            val verbTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(tlTheme.secondaryText)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(ctx, 5)
                }
            }
            val langIconIv = ImageView(ctx).apply {
                val sz = dp(ctx, 16)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginEnd = dp(ctx, 6)
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
            }
            val targetTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(ctx, 4)
                }
            }
            val rangeTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                maxLines = 1
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(ctx, 6)
                }
            }
            val addedTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
                maxLines = 1
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 4)
                }
            }
            val removedTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                maxLines = 1
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 5)
                }
            }
            val spacerView = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
            }
            val statusTv = TextView(ctx).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 4)
                }
            }
            val chevronIv = createChevronIconView(ctx, com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx), 14)
            row.addView(iconTv)
            row.addView(verbTv)
            row.addView(langIconIv)
            row.addView(targetTv)
            row.addView(rangeTv)
            row.addView(addedTv)
            row.addView(removedTv)
            row.addView(spacerView)
            row.addView(statusTv)
            row.addView(chevronIv)
            wrapper.addView(row)

            row.setOnClickListener {
                val curEv = wrapper.getTag(R.id.tag_activity_event_obj) as? AgentActivityEvent ?: ev
                val existingDrawer = if (wrapper.childCount >= 2) wrapper.getChildAt(1) as LinearLayout else null
                val willExpand = existingDrawer == null || existingDrawer.visibility != View.VISIBLE
                if (willExpand) {
                    expandedActivityEventIds.add(curEv.id)
                    val drawerContainer = ensureToolDrawerInflated(ctx, wrapper)
                    populateToolInspectorDrawer(ctx, drawerContainer, curEv, tlTheme)
                    drawerContainer.visibility = View.VISIBLE
                    setChevronExpanded(chevronIv, true, animate = true)
                } else {
                    expandedActivityEventIds.remove(curEv.id)
                    existingDrawer?.visibility = View.GONE
                    existingDrawer?.removeAllViews()
                    setChevronExpanded(chevronIv, false, animate = true)
                }
            }

            updateToolWrapper(ctx, wrapper, ev, tlTheme)
            return wrapper
        }

        private fun updateToolWrapper(
            ctx: Context,
            wrapper: LinearLayout,
            ev: AgentActivityEvent,
            tlTheme: TimelineTheme
        ) {
            wrapper.setTag(R.id.tag_activity_event_obj, ev)
            val row = wrapper.getChildAt(0) as LinearLayout
            val iconTv = row.getChildAt(0) as TextView
            val verbTv = row.getChildAt(1) as TextView
            val langIconIv = row.getChildAt(2) as ImageView
            val targetTv = row.getChildAt(3) as TextView
            val rangeTv = row.getChildAt(4) as TextView
            val addedTv = row.getChildAt(5) as TextView
            val removedTv = row.getChildAt(6) as TextView
            val spacerView = row.getChildAt(7)
            val statusTv = row.getChildAt(8) as TextView
            val chevronIv = row.getChildAt(9) as ImageView

            val canonical = ev.metadata["canonicalTool"].orEmpty()
            val fp = ev.filePath?.takeIf { it.isNotBlank() }
            val isDirTarget = fp != null && File(fp).isDirectory
            val isFileRow = fp != null && !isDirTarget &&
                canonical != "list_directory" && canonical != "list_dir" &&
                canonical != "list_files" && canonical != "list_project_files" &&
                (ev.eventType == ActivityEventType.FILE_READ ||
                    ev.eventType == ActivityEventType.FILE_WRITE ||
                    canonical == "get_file_outline" ||
                    canonical == "inspect_file_info")

            val isRunningNow = ev.status == ActivityEventStatus.RUNNING && boundIsStreaming
            if (isFileRow && fp != null) {
                if (isRunningNow || ev.status == ActivityEventStatus.FAILED) {
                    iconTv.visibility = View.VISIBLE
                    iconTv.text = if (isRunningNow) "◦" else "✕"
                    iconTv.setTextColor(if (isRunningNow) tlTheme.runningColor else tlTheme.errorColor)
                } else {
                    iconTv.visibility = View.GONE
                }
            } else {
                iconTv.visibility = View.VISIBLE
                val isBuildSkipped = ev.metadata["buildSkipped"] == "true" ||
                    ev.title.contains("skipped", ignoreCase = true)
                val glyph = when {
                    isRunningNow -> "◦"
                    ev.status == ActivityEventStatus.FAILED -> "✕"
                    isBuildSkipped -> "○"
                    canonical == "list_directory" || canonical == "list_project_files" || canonical == "get_file_outline" -> "≡"
                    ev.eventType == ActivityEventType.TERMINAL_COMMAND -> "•"
                    ev.eventType == ActivityEventType.SEARCH -> "?"
                    ev.eventType == ActivityEventType.VERIFICATION -> "✓"
                    else -> "•"
                }
                val glyphColor = when {
                    isRunningNow -> tlTheme.runningColor
                    ev.status == ActivityEventStatus.FAILED -> tlTheme.errorColor
                    isBuildSkipped -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                    ev.eventType == ActivityEventType.VERIFICATION -> tlTheme.successColor
                    else -> tlTheme.secondaryText
                }
                if (iconTv.text?.toString() != glyph) iconTv.text = glyph
                if (iconTv.currentTextColor != glyphColor) iconTv.setTextColor(glyphColor)
            }

            val (verb, target, rightStatus) = splitStepVerbAndTarget(ev)
            if (verbTv.text?.toString() != verb) verbTv.text = verb

            if (isFileRow && fp != null) {
                langIconIv.visibility = View.VISIBLE
                FileTypeIconHelper.bindIconView(langIconIv, fp)
                targetTv.maxWidth = dp(ctx, 185)
                (targetTv.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    if (lp.width != ViewGroup.LayoutParams.WRAP_CONTENT || lp.weight != 0f) {
                        lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                        lp.weight = 0f
                        targetTv.layoutParams = lp
                    }
                }
                spacerView.visibility = View.VISIBLE
                val parsed = FileTypeIconHelper.parseFileReference(fp)
                val rangeMeta = ev.metadata["range"]?.takeIf { it.isNotBlank() }
                val normalizedRangeMeta = rangeMeta?.let { raw ->
                    val cleaned = raw.trim().removePrefix("#")
                    val parts = cleaned.split('-', limit = 2)
                    if (parts.size == 2) {
                        val s = parts[0].trim().removePrefix("L").removePrefix("l")
                        val e = parts[1].trim().removePrefix("L").removePrefix("l")
                        if (s.isNotEmpty() && e.isNotEmpty()) "#L$s-$e" else "#L$cleaned"
                    } else {
                        val s = cleaned.removePrefix("L").removePrefix("l")
                        "#L$s"
                    }
                }
                val rangeDisplay = when {
                    normalizedRangeMeta != null -> normalizedRangeMeta
                    parsed.lineSuffix != null -> parsed.lineSuffix
                    else -> null
                }
                val openRef = if (rangeDisplay != null && parsed.startLine == null) {
                    "${parsed.cleanPath}$rangeDisplay"
                } else {
                    parsed.openTarget
                }

                targetTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.info(ctx))
                if (targetTv.text?.toString() != parsed.fileName) targetTv.text = parsed.fileName
                if (!rangeDisplay.isNullOrBlank()) {
                    rangeTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    if (rangeTv.text?.toString() != rangeDisplay) rangeTv.text = rangeDisplay
                    rangeTv.visibility = View.VISIBLE
                    rangeTv.setOnClickListener { onOpenFile(openRef) }
                } else {
                    rangeTv.visibility = View.GONE
                    rangeTv.setOnClickListener(null)
                }
                targetTv.isClickable = true
                targetTv.isFocusable = true
                targetTv.setOnClickListener { onOpenFile(openRef) }
                langIconIv.setOnClickListener { onOpenFile(openRef) }
            } else {
                langIconIv.visibility = View.GONE
                langIconIv.setOnClickListener(null)
                rangeTv.visibility = View.GONE
                rangeTv.setOnClickListener(null)
                targetTv.maxWidth = Int.MAX_VALUE
                (targetTv.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                    if (lp.width != 0 || lp.weight != 1f) {
                        lp.width = 0
                        lp.weight = 1f
                        targetTv.layoutParams = lp
                    }
                }
                spacerView.visibility = View.GONE
                targetTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                if (targetTv.text?.toString() != target) targetTv.text = target
                targetTv.setOnClickListener(null)
                targetTv.isClickable = false
                targetTv.isFocusable = false
            }

            if (ev.eventType == ActivityEventType.FILE_WRITE && ev.status == ActivityEventStatus.COMPLETED && (ev.linesAdded > 0 || ev.linesRemoved > 0)) {
                addedTv.text = "+${ev.linesAdded}"
                addedTv.visibility = View.VISIBLE
                if (ev.linesRemoved > 0) {
                    removedTv.text = "-${ev.linesRemoved}"
                    removedTv.visibility = View.VISIBLE
                } else {
                    removedTv.visibility = View.GONE
                }
            } else {
                addedTv.visibility = View.GONE
                removedTv.visibility = View.GONE
            }

            if (rightStatus.isNotEmpty()) {
                statusTv.visibility = View.VISIBLE
                if (statusTv.text?.toString() != rightStatus) statusTv.text = rightStatus
                val rightColor = when {
                    ev.status == ActivityEventStatus.RUNNING -> tlTheme.runningColor
                    ev.status == ActivityEventStatus.FAILED -> tlTheme.errorColor
                    ev.eventType == ActivityEventType.VERIFICATION && rightStatus == "Passed" -> tlTheme.successColor
                    else -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                }
                if (statusTv.currentTextColor != rightColor) statusTv.setTextColor(rightColor)
            } else {
                statusTv.visibility = View.GONE
            }

            val isExpanded = expandedActivityEventIds.contains(ev.id)
            setChevronExpanded(chevronIv, isExpanded)
            if (isExpanded) {
                val drawerContainer = ensureToolDrawerInflated(ctx, wrapper)
                populateToolInspectorDrawer(ctx, drawerContainer, ev, tlTheme)
                drawerContainer.visibility = View.VISIBLE
            } else if (wrapper.childCount >= 2) {
                val existingDrawer = wrapper.getChildAt(1) as LinearLayout
                existingDrawer.visibility = View.GONE
                if (existingDrawer.childCount > 0) existingDrawer.removeAllViews()
            }
        }

        private fun populateToolInspectorDrawer(
            ctx: Context,
            drawer: LinearLayout,
            ev: AgentActivityEvent,
            tlTheme: TimelineTheme
        ) {
            drawer.removeAllViews()

            val headerBar = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(ctx, 4)
                }
            }
            val metaLabel = TextView(ctx).apply {
                val inputVal = ev.input?.takeIf { it.isNotBlank() }
                    ?: ev.command?.takeIf { it.isNotBlank() }
                    ?: ev.filePath?.takeIf { it.isNotBlank() }
                    ?: ev.subtitle?.takeIf { it.isNotBlank() }
                    ?: ev.toolName
                    ?: ev.title
                text = inputVal
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(ctx, 6)
                }
            }
            headerBar.addView(metaLabel)

            val rawCopyPayload = ev.output?.takeIf { it.isNotBlank() }
                ?: ev.content?.takeIf { it.isNotBlank() }
                ?: ev.input.orEmpty()
            if (rawCopyPayload.isNotBlank()) {
                val copyBtn = TextView(ctx).apply {
                    text = "Copy"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    setPadding(dp(ctx, 10), dp(ctx, 3), dp(ctx, 10), dp(ctx, 3))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        strokeDp = 1
                    )
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (!ev.filePath.isNullOrBlank()) marginEnd = dp(ctx, 5)
                    }
                    setOnClickListener {
                        copyToClipboard(ctx, ev.title.ifBlank { "Tool output" }, rawCopyPayload)
                    }
                }
                headerBar.addView(copyBtn)
            }

            val fp = ev.filePath?.takeIf { it.isNotBlank() }
            if (fp != null) {
                val openBtn = TextView(ctx).apply {
                    text = "Open"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setPadding(dp(ctx, 10), dp(ctx, 3), dp(ctx, 10), dp(ctx, 3))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
                        strokeDp = 1
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onOpenFile(fp) }
                }
                headerBar.addView(openBtn)
            }
            drawer.addView(headerBar)

            val unifiedDiff = ev.metadata["unifiedDiff"]?.takeIf { it.isNotBlank() }
                ?: ev.content?.takeIf {
                    ev.eventType == ActivityEventType.FILE_WRITE &&
                        (it.contains("\n@@ ") || it.startsWith("--- "))
                }
            if (!unifiedDiff.isNullOrBlank()) {
                drawer.addView(createColorCodedDiffView(ctx, unifiedDiff))
                return
            }

            val rawOutputStr = (ev.output?.takeIf { it.isNotBlank() } ?: ev.content?.takeIf { it.isNotBlank() } ?: "").trim()
            val rawInputStr = ev.input?.trim()?.takeIf { it.isNotBlank() }
            val isMcp = ev.metadata.containsKey("mcpServer") || ev.title.startsWith("MCP · ")
            val showInputSection = rawInputStr != null && (
                isMcp ||
                    ev.metadata["openCodeTool"] == "true" ||
                    ev.eventType == ActivityEventType.TOOL_CALL ||
                    rawOutputStr.isEmpty() ||
                    rawInputStr.length > 60 ||
                    rawInputStr.contains('\n')
                )
            val bodyStr = if (showInputSection && rawInputStr != null) {
                buildString {
                    append(if (isMcp) "Arguments:\n" else "Input:\n").append(rawInputStr.take(1500))
                    if (rawOutputStr.isNotEmpty()) {
                        append("\n\nOutput:\n").append(rawOutputStr)
                    }
                }
            } else {
                rawOutputStr
            }
            if (bodyStr.isEmpty()) {
                val emptyTv = TextView(ctx).apply {
                    text = if (ev.status == ActivityEventStatus.RUNNING) "Running..." else "No output"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                }
                drawer.addView(emptyTv)
                return
            }

            val canonical = ev.metadata["canonicalTool"].orEmpty()
            val isDiagOrBuild = ev.eventType == ActivityEventType.VERIFICATION ||
                canonical == "get_build_diagnostics" ||
                canonical == "get_diagnostics"

            val capped = if (bodyStr.length > 4000) bodyStr.take(4000) + "\n… [truncated]" else bodyStr
            val scroll = BoundedNestedScrollView(ctx, dp(ctx, 180)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            if (isDiagOrBuild) {
                val diagList = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                val fileLineRegex = Regex("""([A-Za-z0-9_./\\-]+\.[A-Za-z0-9]+):(\d+)""")
                for (line in capped.lines()) {
                    val tv = TextView(ctx).apply {
                        text = line
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE
                        setPadding(0, dp(ctx, 1), 0, dp(ctx, 1))
                        val lineColor = when {
                            line.contains("error", ignoreCase = true) || line.contains("FAILED") -> com.tom.rv2ide.ui.design.DesignTokens.error(ctx)
                            line.contains("warn", ignoreCase = true) -> com.tom.rv2ide.ui.design.DesignTokens.warning(ctx)
                            line.contains("PASSED") || line.contains("succeeded", ignoreCase = true) -> com.tom.rv2ide.ui.design.DesignTokens.success(ctx)
                            else -> com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
                        }
                        setTextColor(lineColor)
                        val m = fileLineRegex.find(line)
                        if (m != null) {
                            val matchPath = m.groupValues[1]
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { onOpenFile(matchPath) }
                        } else {
                            setTextIsSelectable(true)
                        }
                    }
                    diagList.addView(tv)
                }
                scroll.addView(diagList)
            } else {
                val outTv = TextView(ctx).apply {
                    text = capped
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    setLineSpacing(0f, 1.24f)
                    setTextIsSelectable(true)
                }
                scroll.addView(outTv)
            }
            drawer.addView(scroll)
        }

        private fun createColorCodedDiffView(ctx: Context, unifiedDiff: String): View {
            val scroll = BoundedNestedScrollView(ctx, dp(ctx, 220)).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val hScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val hunkRegex = Regex("""^@@\s*-(\d+)(?:,\d+)?\s*\+(\d+)(?:,\d+)?\s*@@""")
            var oldLine = 0
            var newLine = 0
            val lines = unifiedDiff.lines().take(240)
            val fullSsb = android.text.SpannableStringBuilder()
            lines.forEachIndexed { idx, line ->
                val isAdd = line.startsWith("+") && !line.startsWith("+++")
                val isDel = line.startsWith("-") && !line.startsWith("---")
                val isHunk = line.startsWith("@@")
                val isHeader = line.startsWith("---") || line.startsWith("+++")

                if (isHunk) {
                    val m = hunkRegex.find(line)
                    if (m != null) {
                        oldLine = m.groupValues[1].toIntOrNull() ?: 1
                        newLine = m.groupValues[2].toIntOrNull() ?: 1
                    }
                }

                val lineNumPrefix = when {
                    isHunk || isHeader -> ""
                    isAdd -> String.format(Locale.US, "%4d ", newLine++)
                    isDel -> String.format(Locale.US, "%4d ", oldLine++)
                    else -> {
                        val cur = if (newLine > 0) newLine++ else oldLine
                        if (oldLine > 0) oldLine++
                        if (cur > 0) String.format(Locale.US, "%4d ", cur) else "     "
                    }
                }

                val lineStart = fullSsb.length
                if (lineNumPrefix.isNotEmpty()) {
                    fullSsb.append(lineNumPrefix)
                    fullSsb.setSpan(
                        android.text.style.ForegroundColorSpan(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)),
                        lineStart,
                        fullSsb.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                val contentStart = fullSsb.length
                fullSsb.append(line.ifEmpty { " " })
                val contentColor = when {
                    isAdd -> com.tom.rv2ide.ui.design.DesignTokens.success(ctx)
                    isDel -> com.tom.rv2ide.ui.design.DesignTokens.error(ctx)
                    isHunk -> com.tom.rv2ide.ui.design.DesignTokens.info(ctx)
                    isHeader -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                    else -> com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
                }
                fullSsb.setSpan(
                    android.text.style.ForegroundColorSpan(contentColor),
                    contentStart,
                    fullSsb.length,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                val bgHex = when {
                    isAdd -> com.tom.rv2ide.ui.design.DesignTokens.successTint(ctx)
                    isDel -> com.tom.rv2ide.ui.design.DesignTokens.errorTint(ctx)
                    isHunk -> com.tom.rv2ide.ui.design.DesignTokens.infoTint(ctx)
                    else -> 0
                }
                if (bgHex != 0) {
                    fullSsb.setSpan(
                        DiffLineBgSpan(bgHex),
                        lineStart,
                        fullSsb.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                if (idx < lines.lastIndex) {
                    fullSsb.append('\n')
                }
            }

            val diffTv = TextView(ctx).apply {
                text = fullSsb
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setLineSpacing(0f, 1.24f)
                setPadding(dp(ctx, 6), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                setTextIsSelectable(true)
            }
            hScroll.addView(diffTv)
            scroll.addView(hScroll)
            return scroll
        }

        fun updateStreamingDelta(item: ChatMessageItem) {
            if (boundMessageId != item.id || !item.isStreaming) {
                bind(item)
                return
            }
            val tv = streamingTextView
            if (tv == null) {
                bind(item)
                return
            }
            val (thoughtText, clean) = if (item.content.indexOf('<') >= 0 || item.content.indexOf('[') >= 0) {
                extractThoughtContent(item.content)
            } else {
                ExtractedThoughts(null, item.content)
            }
            if (!thoughtText.isNullOrBlank()) {
                currentBoundThoughtText = thoughtText
                val bar = activityBarContainer
                if (bar != null && bar.visibility != View.VISIBLE) {
                    bar.visibility = View.VISIBLE
                }
                if (thinkingPlaceholderView?.visibility != View.GONE) {
                    thinkingPlaceholderView?.visibility = View.GONE
                }
                val activeThinkId = item.activityTimeline
                    .lastOrNull { it.eventType == ActivityEventType.THINKING && it.status == ActivityEventStatus.RUNNING }
                    ?.id ?: "thought_${item.id}"
                thinkingContentViewsById[activeThinkId]?.let { (thinkTv, thinkScroll) ->
                    val prev = thinkTv.text?.toString().orEmpty()
                    if (prev != thoughtText) {
                        if (prev.isNotEmpty() && thoughtText.startsWith(prev) && thinkTv.text.length == prev.length) {
                            thinkTv.append(thoughtText, prev.length, thoughtText.length)
                        } else {
                            thinkTv.setText(thoughtText, TextView.BufferType.EDITABLE)
                        }
                        if (thinkScroll.visibility == View.VISIBLE) {
                            thinkScroll.post { thinkScroll.fullScroll(View.FOCUS_DOWN) }
                        }
                    }
                }
            }
            val lastMdTail = (item.blocks.lastOrNull() as? AssistantBlock.MarkdownSegment)?.text?.trimStart('\n')
            val effectiveStreamBody = lastMdTail ?: clean
            if (effectiveStreamBody.isNotEmpty()) {
                applyStreamTextDelta(tv, effectiveStreamBody)
            }
            refreshLiveStatusRow(item, effectiveStreamBody)
            updateStreamingTelemetry(item)
        }

        fun updateStreamingTelemetry(item: ChatMessageItem) {
            if (boundMessageId != item.id || !item.isStreaming) return
            val telemTv = streamingTelemetryView ?: return
            if (item.outputTokens <= 0 || item.tokensPerSecond <= 0.0) return
            val now = System.currentTimeMillis()
            if (telemTv.visibility == View.VISIBLE && (now - lastTelemetryUiUpdateMs) < 200L) return
            lastTelemetryUiUpdateMs = now
            val formatted = buildStyledTelemetryText(
                ctx = root.context,
                tokensPerSecond = item.tokensPerSecond,
                ttftSec = 0.0,
                outputTokens = item.outputTokens
            ) ?: return
            if (telemTv.text?.toString() != formatted.toString()) {
                telemTv.text = formatted
            }
            if (telemTv.visibility != View.VISIBLE) {
                telemTv.visibility = View.VISIBLE
            }
        }

        fun updateStreamingContent(item: ChatMessageItem) {
            if (boundMessageId != item.id || !item.isStreaming) {
                bind(item)
                return
            }
            val useInterleavedBlocks = item.blocks.isNotEmpty() &&
                !com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(root.context) &&
                item.blocks.any { it is AssistantBlock.TimelineGroup || it is AssistantBlock.ThinkingSegment }
            if (useInterleavedBlocks) {
                val blockShapeSig = item.blocks.joinToString("|") { blk ->
                    when (blk) {
                        is AssistantBlock.TimelineGroup -> "G:${blk.id}"
                        is AssistantBlock.ThinkingSegment -> "T:${blk.id}"
                        is AssistantBlock.MarkdownSegment -> "M:${blk.id}"
                    }
                }
                val activeShapeSig = root.getTag(R.id.tag_activity_event_id) as? String
                if (activeShapeSig != blockShapeSig) {
                    bind(item)
                    return
                }
                val lastBlock = item.blocks.lastOrNull()
                if (lastBlock is AssistantBlock.TimelineGroup) {
                    val ctx = root.context
                    val tlTheme = currentBoundTheme ?: resolveTimelineTheme(ctx).also { currentBoundTheme = it }
                    val summaryTv = activityBarStatusView
                    val lastStep = lastBlock.steps.lastOrNull()
                    val summaryText = if (lastStep != null && lastStep.status != ActivityEventStatus.RUNNING &&
                        (lastBlock.summaryLabel.startsWith("Reading ", ignoreCase = true) ||
                            lastBlock.summaryLabel.startsWith("Read ", ignoreCase = true) ||
                            lastBlock.summaryLabel.startsWith("List ", ignoreCase = true))
                    ) {
                        val readOrSearchCount = lastBlock.steps.count {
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
                        if (readOrSearchCount == lastBlock.steps.size) {
                            "Inspected $readOrSearchCount item${if (readOrSearchCount == 1) "" else "s"}"
                        } else {
                            conciseStepTitle(lastStep)
                        }
                    } else {
                        lastBlock.summaryLabel.ifBlank { "Working..." }
                    }
                    if (summaryTv != null && lastRenderedStatusText != summaryText) {
                        lastRenderedStatusText = summaryText
                        summaryTv.text = summaryText
                    }
                    val stepsContainer = activityStepsContainer
                    if (stepsContainer != null && stepsContainer.visibility == View.VISIBLE) {
                        val fp = computeEventsFingerprint(lastBlock.steps)
                        if (stepsPopulatedFingerprint != fp) {
                            updateInlineStepRowsInPlace(ctx, stepsContainer, lastBlock.steps, tlTheme, isMessageStreaming = true, capScopeId = lastBlock.id)
                            stepsPopulatedFingerprint = fp
                        }
                    }
                } else if (lastBlock is AssistantBlock.MarkdownSegment) {
                    val tv = streamingTextView
                    val rawTail = lastBlock.text.trimStart('\n')
                    val tail = if (containsUpdatedTag(rawTail)) {
                        MAIN_UPDATED_REGEX.replace(rawTail, "")
                    } else rawTail
                    if (tv != null && tail.isNotEmpty()) {
                        applyStreamTextDelta(tv, tail)
                    } else if (tail.isNotEmpty()) {
                        bind(item)
                        return
                    }
                } else if (lastBlock is AssistantBlock.ThinkingSegment) {
                    val wrap = thinkingWrappersById[lastBlock.id]
                    if (wrap != null) {
                        val thinkEv = AgentActivityEvent(
                            id = lastBlock.id,
                            eventType = ActivityEventType.THINKING,
                            title = "Thinking...",
                            content = lastBlock.text,
                            status = ActivityEventStatus.RUNNING,
                            durationMs = lastBlock.durationMs
                        )
                        updateThinkingWrapper(root.context, wrap, thinkEv, isMessageStreaming = true)
                    } else {
                        thinkingContentViewsById[lastBlock.id]?.let { (thinkTv, _) ->
                            val prev = thinkTv.text?.toString().orEmpty()
                            if (prev != lastBlock.text) {
                                if (prev.isNotEmpty() && lastBlock.text.startsWith(prev) && thinkTv.text.length == prev.length) {
                                    thinkTv.append(lastBlock.text, prev.length, lastBlock.text.length)
                                } else {
                                    thinkTv.setText(lastBlock.text, TextView.BufferType.EDITABLE)
                                }
                            }
                        }
                    }
                }
                val tailMd = (lastBlock as? AssistantBlock.MarkdownSegment)?.text?.trimStart('\n').orEmpty()
                    .let { if (containsUpdatedTag(it)) MAIN_UPDATED_REGEX.replace(it, "") else it }
                refreshLiveStatusRow(item, tailMd)
                updateStreamingTelemetry(item)
                syncMasterCollapseUi(item.id, animateChevron = false)
                return
            }

            val (thoughtText, clean) = if (item.content.indexOf('<') >= 0 || item.content.indexOf('[') >= 0) {
                extractThoughtContent(item.content)
            } else {
                ExtractedThoughts(null, item.content)
            }
            val rawEvents = getEffectiveEvents(item)
            val events = mergeEffectiveEventsWithInlineThought(item, rawEvents, thoughtText)
            val ctx = root.context
            val isTimelineHidden = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(ctx)
            val isInlineStyle = boundIsInlineStyle

            val barContainer = activityBarContainer
            if (isTimelineHidden) {
                if (barContainer != null && barContainer.visibility != View.GONE) {
                    barContainer.visibility = View.GONE
                }
            } else if (barContainer != null) {
                val combinedThought = resolveCombinedThoughtText(thoughtText, events)
                currentBoundThoughtText = combinedThought
                if (events.isNotEmpty() || !combinedThought.isNullOrBlank()) {
                    if (barContainer.visibility != View.VISIBLE) {
                        barContainer.visibility = View.VISIBLE
                    }
                    currentBoundEvents = events
                    val tlTheme = currentBoundTheme ?: resolveTimelineTheme(ctx).also { currentBoundTheme = it }
                    val summaryText = formatMasterTurnSummary(item, events, combinedThought)
                    if (lastRenderedStatusText != summaryText) {
                        lastRenderedStatusText = summaryText
                        activityBarStatusView?.text = summaryText
                    }
                    val steps = extractChecklistSteps(item, events)
                    val stepCounter = formatStepCounterText(steps)
                    activityStepCounterView?.let { counterTv ->
                        if (stepCounter != null) {
                            counterTv.text = stepCounter.first
                            counterTv.setTextColor(stepCounter.second)
                            counterTv.visibility = View.VISIBLE
                        } else {
                            counterTv.visibility = View.GONE
                        }
                    }
                    val isInlineExpanded = if (isInlineStyle) !userCollapsedTimelineMessageIds.contains(item.id) else userExpandedTimelineMessageIds.contains(item.id)
                    checklistCardView?.let { card ->
                        if (isInlineExpanded) {
                            populateChecklistCard(ctx, card, steps)
                        } else if (card.childCount > 0) {
                            card.removeAllViews()
                            card.visibility = View.GONE
                        }
                    }
                    (activityBarIndicator?.background as? GradientDrawable)?.setColor(
                        resolveActivityIndicatorColor(item, events, tlTheme)
                    )

                    val fingerprint = computeEventsFingerprint(events)
                    lastRenderedEventCount = events.size
                    lastRenderedEventFingerprint = fingerprint

                    if (isInlineStyle) {
                        val isExpanded = !userCollapsedTimelineMessageIds.contains(item.id)
                        inlineBodyContainer?.let { body ->
                            body.visibility = if (isExpanded) View.VISIBLE else View.GONE
                        }
                        setChevronExpanded(activityBarChevronView, isExpanded)
                        if (isExpanded) {
                            activityStepsContainer?.let { stepsContainer ->
                                if (stepsPopulatedFingerprint != fingerprint || stepsContainer.childCount == 0) {
                                    updateInlineStepRowsInPlace(ctx, stepsContainer, events, tlTheme, isMessageStreaming = true)
                                    stepsPopulatedFingerprint = fingerprint
                                }
                            }
                        }
                    } else {
                        val stepsContainer = activityStepsContainer
                        if (stepsContainer != null &&
                            stepsContainer.visibility == View.VISIBLE &&
                            stepsPopulatedFingerprint != fingerprint
                        ) {
                            updateInlineStepRowsInPlace(ctx, stepsContainer, events, tlTheme, isMessageStreaming = true)
                            stepsPopulatedFingerprint = fingerprint
                        }
                    }
                } else if (barContainer.visibility != View.GONE) {
                    barContainer.visibility = View.GONE
                }
            }

            syncMasterCollapseUi(item.id, animateChevron = false)

            val tv = streamingTextView
            if (tv != null) {
                if (clean.isNotEmpty()) {
                    applyStreamTextDelta(tv, clean)
                } else if ((events.isNotEmpty() || !thoughtText.isNullOrBlank()) && thinkingPlaceholderView?.visibility != View.GONE) {
                    thinkingPlaceholderView?.visibility = View.GONE
                }
            } else if (clean.isNotEmpty()) {
                bind(item)
                return
            }
            refreshLiveStatusRow(item, clean)
            updateStreamingTelemetry(item)
        }

        private fun isLightBackground(ctx: Context): Boolean {



            val surface = resolveAttrColor(ctx, com.google.android.material.R.attr.colorSurface, Color.BLACK)



            return androidx.core.graphics.ColorUtils.calculateLuminance(surface) > 0.45



        }







        fun bind(item: ChatMessageItem) {
            wasDetached = false
            stopLiveStatusTimer()
            clearPendingImageLoads(root)
            root.removeAllViews()
            (root.layoutParams as? RecyclerView.LayoutParams)?.let {
                it.width = ViewGroup.LayoutParams.MATCH_PARENT
            } ?: run {
                root.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }



            val ctx = root.context



            if (item.role == ChatRole.USER) {
                bindUserMessage(ctx, item)
            } else if (item.role == ChatRole.SYSTEM) {
                bindSystemNoticePill(ctx, item)
            } else {
                bindAssistantMessage(ctx, item)
            }



        }







        private fun bindSystemNoticePill(ctx: Context, item: ChatMessageItem) {
            root.gravity = Gravity.CENTER
            (root.layoutParams as? RecyclerView.LayoutParams)?.let {
                it.width = ViewGroup.LayoutParams.MATCH_PARENT
            } ?: run {
                root.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val pill = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 6).toFloat()
                    setColor(Color.parseColor("#141822"))
                    setStroke(dp(ctx, 1), Color.parseColor("#262D3B"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 4)
                    bottomMargin = dp(ctx, 4)
                }
            }

            val dot = View(ctx).apply {
                val sz = dp(ctx, 6)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginEnd = dp(ctx, 7)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#6E8BFF"))
                }
            }

            val tv = TextView(ctx).apply {
                text = item.content.ifBlank { "Context compacted" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#9AA3B2"))
                maxLines = 2
            }

            pill.addView(dot)
            pill.addView(tv)
            root.addView(pill)
        }

        private fun bindUserMessage(ctx: Context, item: ChatMessageItem) {
            root.gravity = Gravity.END or Gravity.RIGHT
            root.layoutDirection = View.LAYOUT_DIRECTION_LOCALE
            (root.layoutParams as? RecyclerView.LayoutParams)?.let {
                it.width = ViewGroup.LayoutParams.MATCH_PARENT
            } ?: run {
                root.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val bubbleColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx)
            val bubbleStroke = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
            val primaryTextColor = com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
            val mutedTextColor = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
            val maxBubbleWidth = (ctx.resources.displayMetrics.widthPixels * 0.86f).toInt()

            val card = MaterialCardView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.END or Gravity.RIGHT
                }
                radius = dp(ctx, com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(bubbleColor)
                strokeColor = bubbleStroke
                strokeWidth = dp(ctx, 1)
            }

            val inner = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            }

            val imgBase64 = item.imageBase64
            if (!imgBase64.isNullOrBlank()) {
                val thumbW = dp(ctx, 128)
                val thumbH = dp(ctx, 96)
                val decodeBoundPx = thumbW.coerceAtLeast(384)
                val requestTag = "${item.id}_${imgBase64.length}_${imgBase64.hashCode()}"
                val cacheKey = "${requestTag}_$decodeBoundPx"

                val thumbStripScroll = HorizontalScrollView(ctx).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (item.attachedMentions.isNotEmpty() || item.content.isNotBlank()) {
                            bottomMargin = dp(ctx, 8)
                        }
                    }
                }
                val thumbStrip = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val imgFrame = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(thumbW, thumbH)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(ctx, 8).toFloat()
                        setColor(Color.parseColor("#16191F"))
                        setStroke(dp(ctx, 1), Color.parseColor("#2E3545"))
                    }
                    setPadding(dp(ctx, 1), dp(ctx, 1), dp(ctx, 1), dp(ctx, 1))
                }

                val imgView = com.google.android.material.imageview.ShapeableImageView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                        .setAllCornerSizes(dp(ctx, 7).toFloat())
                        .build()
                    setBackgroundColor(Color.parseColor("#16191F"))
                    tag = requestTag
                }
                imgFrame.addView(imgView)
                thumbStrip.addView(imgFrame)
                thumbStripScroll.addView(thumbStrip)
                inner.addView(thumbStripScroll)

                val cachedBmp = imageBitmapCache.get(cacheKey)
                if (cachedBmp != null && !cachedBmp.isRecycled) {
                    imgView.setImageBitmap(cachedBmp)
                    imgView.isClickable = true
                    imgView.isFocusable = true
                    imgView.setOnClickListener {
                        showFullScreenZoomableImageDialog(ctx, imgBase64)
                    }
                } else {
                    val job = getImageDecodeScope().launch {
                        val decoded = withContext(Dispatchers.IO) {
                            try {
                                decodeDownsampledBitmap(imgBase64, decodeBoundPx, decodeBoundPx)
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (decoded != null && !decoded.isRecycled) {
                            imageBitmapCache.put(cacheKey, decoded)
                            if (imgView.tag == requestTag && imgView.parent != null) {
                                imgView.setImageBitmap(decoded)
                                imgView.isClickable = true
                                imgView.isFocusable = true
                                imgView.setOnClickListener {
                                    showFullScreenZoomableImageDialog(imgView.context, imgBase64)
                                }
                            }
                        }
                        activeImageJobs.remove(imgView)
                    }
                    activeImageJobs[imgView] = job
                }
            }

            if (item.attachedMentions.isNotEmpty()) {
                val wrapContainer = com.google.android.material.chip.ChipGroup(ctx).apply {
                    chipSpacingHorizontal = dp(ctx, 6)
                    chipSpacingVertical = dp(ctx, 5)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (item.content.isNotBlank()) bottomMargin = dp(ctx, 8)
                    }
                }
                for (m in item.attachedMentions) {
                    val chipBox = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(ctx, 8), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(ctx, 6).toFloat()
                            setColor(Color.parseColor("#1D212A"))
                            setStroke(dp(ctx, 1), Color.parseColor("#2E3545"))
                        }
                        val targetToOpen = m.relativePath ?: m.label.removePrefix("@")
                        val upperType = m.type.uppercase(Locale.ROOT)
                        val canOpen = (upperType == "FILE" || upperType == "ACTIVE" || upperType == "EXTERNAL_FILE") && targetToOpen.isNotBlank()
                        if (canOpen) {
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { onOpenFile(targetToOpen) }
                        }
                    }

                    val iconIv = ImageView(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(ctx, 14), dp(ctx, 14)).apply {
                            marginEnd = dp(ctx, 5)
                        }
                        when (m.type.uppercase(Locale.ROOT)) {
                            "ERRORS" -> {
                                setImageResource(R.drawable.ic_error)
                                imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F85149"))
                            }
                            "LOGCAT" -> {
                                setImageResource(R.drawable.ic_terminal)
                                imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#D29922"))
                            }
                            else -> {
                                val pathForIcon = m.relativePath ?: m.label.removePrefix("@")
                                if (pathForIcon.contains('.')) {
                                    FileTypeIconHelper.bindIconView(this, pathForIcon)
                                } else {
                                    setImageResource(R.drawable.ic_code)
                                    imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
                                }
                            }
                        }
                    }
                    chipBox.addView(iconIv)

                    val chipLabelTv = TextView(ctx).apply {
                        text = m.label.ifBlank { m.relativePath?.let { File(it).name } ?: "file" }
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE
                        setTextColor(Color.parseColor("#E2E8F0"))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (!m.summaryBadge.isNullOrBlank()) marginEnd = dp(ctx, 5)
                        }
                    }
                    chipBox.addView(chipLabelTv)

                    if (!m.summaryBadge.isNullOrBlank()) {
                        val sizeTv = TextView(ctx).apply {
                            text = m.summaryBadge
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            typeface = Typeface.MONOSPACE
                            setTextColor(Color.parseColor("#8B949E"))
                            maxLines = 1
                        }
                        chipBox.addView(sizeTv)
                    }
                    wrapContainer.addView(chipBox)
                }
                inner.addView(wrapContainer)
            }

            if (item.content.isNotBlank()) {
                val contentView = TextView(ctx).apply {
                    text = item.content
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    setTextColor(primaryTextColor)
                    maxWidth = maxBubbleWidth - dp(ctx, 24)
                    applySelectableText(this, handleLinks = true)
                    setLineSpacing(0f, 1.28f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                inner.addView(contentView)
            }

            card.addView(inner)

            val actionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 4)
                    gravity = Gravity.END or Gravity.RIGHT
                }
            }
            val timeTv = TextView(ctx).apply {
                text = timeFormatter.format(Date(item.timestamp))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setTextColor(mutedTextColor)
                setPadding(0, 0, dp(ctx, 8), 0)
            }
            actionRow.addView(timeTv)
            if (onRevertToBeforeMessage != null && revertibleUserMessageIds.contains(item.id)) {
                actionRow.addView(
                    createQuietIconButton(ctx, com.tom.rv2ide.resources.R.drawable.ic_lucide_undo_2, "Revert to before this message") {
                        onRevertToBeforeMessage.invoke(item)
                    }
                )
            }
            actionRow.addView(
                createQuietIconButton(ctx, com.tom.rv2ide.resources.R.drawable.ic_lucide_pencil, "Edit & resend prompt") {
                    onEditMessage?.invoke(item)
                }
            )
            actionRow.addView(
                createQuietIconButton(ctx, com.tom.rv2ide.resources.R.drawable.ic_lucide_copy, "Copy prompt") {
                    copyToClipboard(ctx, "User prompt", item.content)
                }
            )

            val userCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END or Gravity.RIGHT
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.END or Gravity.RIGHT
                    marginStart = dp(ctx, 40)
                    leftMargin = dp(ctx, 40)
                }
            }
            userCol.addView(card)
            userCol.addView(actionRow)

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.RIGHT
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val leftSpacer = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
            }
            row.addView(leftSpacer)
            row.addView(userCol)
            root.addView(row)
        }







        private fun syncMasterCollapseUi(messageId: String, animateChevron: Boolean = false) {
            val hasPreReply = masterPreReplyViews.isNotEmpty()
            val isMasterCollapsed = hasPreReply && userMasterCollapsedMessageIds.contains(messageId)
            masterHeaderChevronView?.let { chev ->
                chev.visibility = if (hasPreReply) View.VISIBLE else View.GONE
                if (hasPreReply) {
                    setChevronExpanded(chev, expanded = !isMasterCollapsed, animate = animateChevron)
                }
            }
            masterHeaderTitleGroup?.let { grp ->
                grp.isClickable = hasPreReply
                grp.isFocusable = hasPreReply
            }
            for (v in masterPreReplyViews) {
                if (v === activityBarContainer) {
                    val hasActivity = currentBoundEvents.isNotEmpty() || !currentBoundThoughtText.isNullOrBlank()
                    v.visibility = if (!isMasterCollapsed && hasActivity) View.VISIBLE else View.GONE
                } else {
                    v.visibility = if (isMasterCollapsed) View.GONE else View.VISIBLE
                }
            }
        }

        private fun bindAssistantMessage(ctx: Context, item: ChatMessageItem) {
            root.gravity = Gravity.START or Gravity.LEFT
            root.layoutDirection = View.LAYOUT_DIRECTION_LOCALE

            val tlTheme = resolveTimelineTheme(ctx)
            val onSurfaceColor = com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
            val mutedColor = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)

            // Cardless editorial full-width flat layout directly on #0D0F12
            val inner = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
            }

            // 1. Quiet 11.5sp Header Row: Colorful Cached Logo + Model Name + Subtle Master Collapse Chevron + Optional Streaming/Error Dot + Timestamp
            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val modelDisplay = formatModelDisplayName(item.providerId, item.modelId)

            val logoView = ImageView(ctx).apply {
                val logoSize = dp(ctx, 15)
                layoutParams = LinearLayout.LayoutParams(logoSize, logoSize).apply {
                    marginEnd = dp(ctx, 6)
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, item.providerId, item.modelId)
            }
            headerRow.addView(logoView)

            if (item.isStreaming || item.isError) {
                val statusDot = View(ctx).apply {
                    val dotSize = dp(ctx, 5)
                    layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                        marginEnd = dp(ctx, 6)
                    }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (item.isStreaming) tlTheme.runningColor else tlTheme.errorColor)
                    }
                }
                headerRow.addView(statusDot)
            }

            val titleGroup = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val headerTitle = TextView(ctx).apply {
                text = modelDisplay
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(tlTheme.secondaryText)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(ctx, 210)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            titleGroup.addView(headerTitle)

            val masterChevronIv = createChevronIconView(ctx, Color.parseColor("#8B949E"), 12).apply {
                (layoutParams as LinearLayout.LayoutParams).marginStart = dp(ctx, 4)
                alpha = 0.78f
                visibility = View.GONE
            }
            titleGroup.addView(masterChevronIv)
            headerRow.addView(titleGroup)

            val headerTime = TextView(ctx).apply {
                text = timeFormatter.format(Date(item.timestamp))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(mutedColor)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(ctx, 8)
                }
            }
            headerRow.addView(headerTime)
            inner.addView(headerRow)

            // 2. Collapsible Thinking & Activity Stream (Inline Stream default vs Compact Bar)
            val isInlineStyle = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)
            boundMessageId = item.id
            boundIsInlineStyle = isInlineStyle
            boundIsStreaming = item.isStreaming
            boundStartMs = item.requestStartMs.takeIf { it > 0L } ?: item.timestamp
            currentBoundItem = item
            streamingTextView = null
            streamingTelemetryView = null
            lastTelemetryUiUpdateMs = 0L
            thinkingPlaceholderView = null
            lastRenderedStreamText = null
            activityBarContainer = null
            activityBarIndicator = null
            activityBarStatusView = null
            activityBarChevronView = null
            activityBarDivider = null
            activityStepsContainer = null
            inlineBodyContainer = null
            inlineGuideLineView = null
            inlineThinkingTextView = null
            lastRenderedInlineThinking = null
            currentBoundEvents = emptyList()
            currentBoundThoughtText = null
            currentBoundTheme = tlTheme
            stepsPopulatedFingerprint = 0
            lastRenderedEventCount = -1
            lastRenderedEventFingerprint = 0
            lastRenderedStatusText = null
            thinkingContentViewsById.clear()
            thinkingWrappersById.clear()
            liveStatusRow = null
            liveStatusDot = null
            liveStatusLabel = null
            activeThinkingTitleTv = null
            masterHeaderTitleGroup = titleGroup
            masterHeaderChevronView = masterChevronIv
            masterPreReplyViews.clear()

            titleGroup.setOnClickListener {
                if (masterPreReplyViews.isEmpty()) return@setOnClickListener
                if (userMasterCollapsedMessageIds.contains(item.id)) {
                    userMasterCollapsedMessageIds.remove(item.id)
                } else {
                    userMasterCollapsedMessageIds.add(item.id)
                }
                syncMasterCollapseUi(item.id, animateChevron = true)
            }

            val contentBody = item.content.trim()
            val (thoughtText, cleanBody) = extractThoughtContent(contentBody)

            val rawEvents = getEffectiveEvents(item)
            val events = mergeEffectiveEventsWithInlineThought(item, rawEvents, thoughtText)
            val combinedThought = resolveCombinedThoughtText(thoughtText, events)
            var chronologicalActivityView: View? = null
            val isTimelineHidden = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isTimelineHidden(ctx)
            val hasActivityContent = events.isNotEmpty() || !combinedThought.isNullOrBlank()
            val useInterleavedBlocks = !isTimelineHidden && item.blocks.isNotEmpty() &&
                item.blocks.any { it is AssistantBlock.TimelineGroup || it is AssistantBlock.ThinkingSegment }

            var streamTvRef: TextView? = null

            if (useInterleavedBlocks) {
                val blockShapeSig = item.blocks.joinToString("|") { blk ->
                    when (blk) {
                        is AssistantBlock.TimelineGroup -> "G:${blk.id}"
                        is AssistantBlock.ThinkingSegment -> "T:${blk.id}"
                        is AssistantBlock.MarkdownSegment -> "M:${blk.id}"
                    }
                }
                root.setTag(R.id.tag_activity_event_id, blockShapeSig)
                val lastBlockIdx = item.blocks.lastIndex
                val lastActivityBlockIdx = item.blocks.indexOfLast {
                    it is AssistantBlock.ThinkingSegment || it is AssistantBlock.TimelineGroup
                }
                var renderedInterleavedChars = 0
                item.blocks.forEachIndexed { bIdx, blk ->
                    val isLastBlock = bIdx == lastBlockIdx
                    val isBeforeFinalReply = lastActivityBlockIdx >= 0 && bIdx <= lastActivityBlockIdx
                    when (blk) {
                        is AssistantBlock.ThinkingSegment -> {
                            val thinkEv = AgentActivityEvent(
                                id = blk.id,
                                eventType = ActivityEventType.THINKING,
                                title = if (item.isStreaming && isLastBlock) "Thinking..." else {
                                    if (blk.durationMs >= 200L) String.format(Locale.US, "Thought for %.1fs", blk.durationMs / 1000.0) else "Thought"
                                },
                                content = blk.text,
                                status = if (item.isStreaming && isLastBlock) ActivityEventStatus.RUNNING else ActivityEventStatus.COMPLETED,
                                durationMs = blk.durationMs
                            )
                            val wrap = createThinkingPhaseWrapper(ctx, thinkEv, isMessageStreaming = item.isStreaming && isLastBlock)
                            if (isBeforeFinalReply) masterPreReplyViews.add(wrap)
                            inner.addView(wrap)
                        }
                        is AssistantBlock.TimelineGroup -> {
                            val groupKey = "${item.id}_${blk.id}"
                            val isActiveGroup = item.isStreaming && isLastBlock
                            val isExpanded = if (isActiveGroup && isInlineStyle) {
                                !userCollapsedInterleavedGroupIds.contains(groupKey)
                            } else {
                                userExpandedInterleavedGroupIds.contains(groupKey)
                            }

                            val groupContainer = LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    topMargin = dp(ctx, 5)
                                    bottomMargin = dp(ctx, 3)
                                }
                                if (!isInlineStyle) {
                                    background = GradientDrawable().apply {
                                        shape = GradientDrawable.RECTANGLE
                                        cornerRadius = dp(ctx, 6).toFloat()
                                        setColor(tlTheme.cardBg)
                                        setStroke(dp(ctx, 1), tlTheme.cardStroke)
                                    }
                                }
                            }

                            val headerRowClick = LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                minimumHeight = dp(ctx, 32)
                                isClickable = true
                                isFocusable = true
                                setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                                if (isInlineStyle) {
                                    setPadding(0, dp(ctx, 3), dp(ctx, 4), dp(ctx, 3))
                                } else {
                                    setPadding(dp(ctx, 10), dp(ctx, 5), dp(ctx, 10), dp(ctx, 5))
                                }
                            }
                            val hasGroupFail = blk.steps.any { it.status == ActivityEventStatus.FAILED }
                            val failedWrites = blk.steps.count { it.eventType == ActivityEventType.FILE_WRITE && it.status == ActivityEventStatus.FAILED }
                            val okWrites = blk.steps.count { it.eventType == ActivityEventType.FILE_WRITE && it.status == ActivityEventStatus.COMPLETED }
                            val dotColor = when {
                                isActiveGroup -> tlTheme.runningColor
                                hasGroupFail -> tlTheme.errorColor
                                else -> tlTheme.successColor
                            }
                            headerRowClick.addView(View(ctx).apply {
                                val s = dp(ctx, 6)
                                layoutParams = LinearLayout.LayoutParams(s, s).apply { marginEnd = dp(ctx, 7) }
                                background = GradientDrawable().apply {
                                    shape = GradientDrawable.OVAL
                                    setColor(dotColor)
                                }
                            })
                            val rawGroupLabel = blk.summaryLabel.ifBlank { "${blk.steps.size} step(s)" }
                            val lastGroupStep = blk.steps.lastOrNull()
                            val sanitizedGroupLabel = if (
                                (!isActiveGroup || (lastGroupStep != null && lastGroupStep.status != ActivityEventStatus.RUNNING)) &&
                                (rawGroupLabel.startsWith("Reading ", ignoreCase = true) ||
                                    rawGroupLabel.startsWith("Read ", ignoreCase = true) ||
                                    rawGroupLabel.startsWith("List ", ignoreCase = true))
                            ) {
                                val readOrSearchCount = blk.steps.count {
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
                                if (readOrSearchCount == blk.steps.size) {
                                    "Inspected $readOrSearchCount item${if (readOrSearchCount == 1) "" else "s"}"
                                } else {
                                    "${blk.steps.size} step${if (blk.steps.size == 1) "" else "s"}"
                                }
                            } else {
                                rawGroupLabel
                            }
                            val groupLabel = if (!isActiveGroup && failedWrites > 0 && okWrites == 0) {
                                val wasDenied = blk.steps.any {
                                    val txt = "${it.title} ${it.subtitle.orEmpty()} ${it.output.orEmpty()}"
                                    txt.contains("denied", ignoreCase = true) || txt.contains("rejected", ignoreCase = true) || txt.contains("plan mode", ignoreCase = true)
                                }
                                if (wasDenied) "Edit denied" else "Edit failed"
                            } else if (!isActiveGroup && failedWrites > 0 && sanitizedGroupLabel.startsWith("Edited ")) {
                                "Edited $okWrites file${if (okWrites == 1) "" else "s"} ($failedWrites failed)"
                            } else {
                                sanitizedGroupLabel
                            }
                            val labelTv = TextView(ctx).apply {
                                text = groupLabel
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                                setTextColor(tlTheme.secondaryText)
                                includeFontPadding = false
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.END
                                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = dp(ctx, 4)
                                    gravity = Gravity.CENTER_VERTICAL
                                }
                            }
                            headerRowClick.addView(labelTv)
                            val chevIv = createChevronIconView(ctx, Color.parseColor("#8B949E"), 14)
                            setChevronExpanded(chevIv, isExpanded)
                            headerRowClick.addView(chevIv)
                            groupContainer.addView(headerRowClick)

                            val stepsBox = LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                visibility = if (isExpanded) View.VISIBLE else View.GONE
                                val leftPad = if (isInlineStyle) dp(ctx, 14) else dp(ctx, 10)
                                setPadding(leftPad, dp(ctx, 4), dp(ctx, 8), dp(ctx, 4))
                            }
                            if (isExpanded) {
                                updateInlineStepRowsInPlace(ctx, stepsBox, blk.steps, tlTheme, isMessageStreaming = isActiveGroup, capScopeId = blk.id)
                            }
                            groupContainer.addView(stepsBox)

                            if (isActiveGroup) {
                                activityBarStatusView = labelTv
                                lastRenderedStatusText = groupLabel
                                activityStepsContainer = stepsBox
                                stepsPopulatedFingerprint = computeEventsFingerprint(blk.steps)
                            }

                            headerRowClick.setOnClickListener {
                                val willExpand = stepsBox.visibility != View.VISIBLE
                                if (willExpand) {
                                    if (isActiveGroup && isInlineStyle) {
                                        userCollapsedInterleavedGroupIds.remove(groupKey)
                                    } else {
                                        userExpandedInterleavedGroupIds.add(groupKey)
                                    }
                                    if (stepsBox.childCount == 0) {
                                        updateInlineStepRowsInPlace(ctx, stepsBox, blk.steps, tlTheme, isMessageStreaming = isActiveGroup, capScopeId = blk.id)
                                    }
                                    stepsBox.visibility = View.VISIBLE
                                    setChevronExpanded(chevIv, true, animate = true)
                                } else {
                                    if (isActiveGroup && isInlineStyle) {
                                        userCollapsedInterleavedGroupIds.add(groupKey)
                                    } else {
                                        userExpandedInterleavedGroupIds.remove(groupKey)
                                    }
                                    stepsBox.visibility = View.GONE
                                    if (!isActiveGroup) {
                                        stepsBox.removeAllViews()
                                    }
                                    setChevronExpanded(chevIv, false, animate = true)
                                }
                            }
                            if (isBeforeFinalReply) masterPreReplyViews.add(groupContainer)
                            inner.addView(groupContainer)
                        }
                        is AssistantBlock.MarkdownSegment -> {
                            val rawSeg = blk.text.trimStart('\n')
                            val segText = if (containsUpdatedTag(rawSeg)) {
                                MAIN_UPDATED_REGEX.replace(rawSeg, "").trimStart('\n')
                            } else rawSeg
                            if (segText.isBlank()) return@forEachIndexed
                            renderedInterleavedChars += segText.length
                            val childCountBefore = inner.childCount
                            if (item.isStreaming && isLastBlock) {
                                val streamTv = TextView(ctx).apply {
                                    setText(segText, TextView.BufferType.EDITABLE)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                    setTextColor(onSurfaceColor)
                                    setLineSpacing(0f, 1.32f)
                                    setTextIsSelectable(false)
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply {
                                        topMargin = dp(ctx, 5)
                                    }
                                }
                                inner.addView(streamTv)
                                streamTvRef = streamTv
                                lastRenderedStreamText = segText
                            } else {
                                renderCollapsibleMarkdownSection(ctx, inner, segText.trim(), "${item.id}_seg_$bIdx", tlTheme, onSurfaceColor)
                            }
                            if (isBeforeFinalReply) {
                                for (cIdx in childCountBefore until inner.childCount) {
                                    masterPreReplyViews.add(inner.getChildAt(cIdx))
                                }
                            }
                        }
                    }
                }
                if (!item.isStreaming && !item.isError && renderedInterleavedChars == 0 && cleanBody.isNotBlank()) {
                    renderMarkdownBodyInto(ctx, inner, cleanBody, item.id, tlTheme, onSurfaceColor)
                }
            } else {
                root.setTag(R.id.tag_activity_event_id, null)
            }

            if (!useInterleavedBlocks && !isTimelineHidden && (hasActivityContent || item.isStreaming)) {
                currentBoundEvents = events
                currentBoundThoughtText = combinedThought
                val fingerprint = computeEventsFingerprint(events)
                lastRenderedEventCount = events.size
                lastRenderedEventFingerprint = fingerprint

                if (isInlineStyle) {
                    // Inline Stream mode (3-level cardless tree with 2dp #2A3242 left guide rail)
                    val inlineRoot = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = if (hasActivityContent) View.VISIBLE else View.GONE
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(ctx, 6)
                            bottomMargin = if (cleanBody.isNotBlank()) dp(ctx, 4) else dp(ctx, 2)
                        }
                    }

                    val headerClickRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(ctx, 34)
                        isClickable = true
                        isFocusable = true
                        setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                        setPadding(0, dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
                    }

                    val indicatorView = View(ctx).apply {
                        val dotSize = dp(ctx, 6)
                        layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                            marginEnd = dp(ctx, 7)
                        }
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(resolveActivityIndicatorColor(item, events, tlTheme))
                        }
                    }
                    activityBarIndicator = indicatorView
                    headerClickRow.addView(indicatorView)

                    val summaryStr = if (hasActivityContent) formatMasterTurnSummary(item, events, combinedThought) else ""
                    lastRenderedStatusText = summaryStr
                    val barStatusTv = TextView(ctx).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(tlTheme.secondaryText)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        text = summaryStr
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = dp(ctx, 4)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }
                    activityBarStatusView = barStatusTv
                    headerClickRow.addView(barStatusTv)

                    val barChevron = createChevronIconView(ctx, Color.parseColor("#8B949E"), 14).apply {
                        (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(ctx, 4)
                    }
                    activityBarChevronView = barChevron
                    headerClickRow.addView(barChevron)

                    headerClickRow.addView(View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                    })

                    val checklistSteps = getCachedChecklistSteps(item, events)
                    val stepCounterInfo = formatStepCounterText(checklistSteps)
                    val stepCounterTv = TextView(ctx).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        maxLines = 1
                        if (stepCounterInfo != null) {
                            text = stepCounterInfo.first
                            setTextColor(stepCounterInfo.second)
                            visibility = View.VISIBLE
                        } else {
                            visibility = View.GONE
                        }
                    }
                    activityStepCounterView = stepCounterTv
                    headerClickRow.addView(stepCounterTv)
                    inlineRoot.addView(headerClickRow)

                    // Subtle 2dp vertical left guide rail (#2A3242) indented 6dp, with 12dp left padding
                    val bodyRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(ctx, 2)
                            bottomMargin = dp(ctx, 4)
                        }
                    }

                    val guideLine = View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            dp(ctx, 2),
                            ViewGroup.LayoutParams.MATCH_PARENT
                        ).apply {
                            marginStart = dp(ctx, 6)
                            marginEnd = dp(ctx, 12)
                            topMargin = dp(ctx, 2)
                            bottomMargin = dp(ctx, 2)
                        }
                        setBackgroundColor(if (item.isStreaming) tlTheme.accentColor else Color.parseColor("#2A3242"))
                    }
                    inlineGuideLineView = guideLine
                    bodyRow.addView(guideLine)

                    val bodyCol = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val thoughtTv = TextView(ctx).apply {
                        visibility = View.GONE
                    }
                    inlineThinkingTextView = thoughtTv
                    bodyCol.addView(thoughtTv)

                    val checklistCard = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(ctx, 8).toFloat()
                            setColor(Color.parseColor("#16191F"))
                            setStroke(dp(ctx, 1), Color.parseColor("#282E3A"))
                        }
                        setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = dp(ctx, 6)
                        }
                        visibility = View.GONE
                    }
                    checklistCardView = checklistCard
                    bodyCol.addView(checklistCard)

                    val stepsContainer = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = View.GONE
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    activityStepsContainer = stepsContainer
                    bodyCol.addView(stepsContainer)

                    bodyRow.addView(bodyCol)
                    inlineBodyContainer = bodyRow
                    inlineRoot.addView(bodyRow)

                    val isExpanded = if (item.isStreaming) {
                        !userCollapsedTimelineMessageIds.contains(item.id)
                    } else {
                        userExpandedTimelineMessageIds.contains(item.id)
                    }
                    bodyRow.visibility = if (isExpanded) View.VISIBLE else View.GONE
                    setChevronExpanded(barChevron, isExpanded)

                    if (isExpanded && hasActivityContent) {
                        populateChecklistCard(ctx, checklistCard, checklistSteps)
                        updateInlineStepRowsInPlace(ctx, stepsContainer, events, tlTheme, isMessageStreaming = item.isStreaming)
                        stepsPopulatedFingerprint = fingerprint
                    }

                    headerClickRow.setOnClickListener {
                        val willExpand = bodyRow.visibility != View.VISIBLE
                        if (willExpand) {
                            if (item.isStreaming) {
                                userCollapsedTimelineMessageIds.remove(item.id)
                            } else {
                                userExpandedTimelineMessageIds.add(item.id)
                            }
                            if (checklistCard.childCount == 0 && checklistSteps.size >= 2) {
                                populateChecklistCard(ctx, checklistCard, checklistSteps)
                            }
                            val latestEvents = currentBoundEvents
                            val latestFingerprint = computeEventsFingerprint(latestEvents)
                            if (stepsPopulatedFingerprint != latestFingerprint || stepsContainer.childCount == 0) {
                                updateInlineStepRowsInPlace(ctx, stepsContainer, latestEvents, tlTheme, isMessageStreaming = item.isStreaming)
                                stepsPopulatedFingerprint = latestFingerprint
                            }
                            bodyRow.visibility = View.VISIBLE
                            setChevronExpanded(barChevron, true, animate = true)
                        } else {
                            if (item.isStreaming) {
                                userCollapsedTimelineMessageIds.add(item.id)
                            } else {
                                userExpandedTimelineMessageIds.remove(item.id)
                            }
                            bodyRow.visibility = View.GONE
                            if (!item.isStreaming) {
                                stepsContainer.removeAllViews()
                                checklistCard.removeAllViews()
                                stepsPopulatedFingerprint = 0
                            }
                            setChevronExpanded(barChevron, false, animate = true)
                        }
                    }

                    activityBarContainer = inlineRoot
                    if (hasActivityContent) {
                        chronologicalActivityView = inlineRoot
                    }
                    masterPreReplyViews.add(inlineRoot)
                    inner.addView(inlineRoot)
                } else {
                    // Compact Bar mode (6dp rounded-square summary strip, expands to full Level 2 + Level 3 tree)
                    val barShell = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = if (hasActivityContent) View.VISIBLE else View.GONE
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(ctx, 6).toFloat()
                            setColor(tlTheme.cardBg)
                            setStroke(dp(ctx, 1), tlTheme.cardStroke)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(ctx, 6)
                            bottomMargin = if (cleanBody.isNotBlank()) dp(ctx, 4) else dp(ctx, 2)
                        }
                    }

                    val headerClickRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(ctx, 36)
                        isClickable = true
                        isFocusable = true
                        setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                        setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                    }

                    val indicatorView = View(ctx).apply {
                        val dotSize = dp(ctx, 6)
                        layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                            marginEnd = dp(ctx, 8)
                        }
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(resolveActivityIndicatorColor(item, events, tlTheme))
                        }
                    }
                    activityBarIndicator = indicatorView
                    headerClickRow.addView(indicatorView)

                    val summaryStr = if (hasActivityContent) formatMasterTurnSummary(item, events, combinedThought) else ""
                    lastRenderedStatusText = summaryStr
                    val barStatusTv = TextView(ctx).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(tlTheme.secondaryText)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        text = summaryStr
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = dp(ctx, 4)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }
                    activityBarStatusView = barStatusTv
                    headerClickRow.addView(barStatusTv)

                    val barChevron = createChevronIconView(ctx, Color.parseColor("#9AA3B2"), 14).apply {
                        (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(ctx, 4)
                    }
                    activityBarChevronView = barChevron
                    headerClickRow.addView(barChevron)

                    headerClickRow.addView(View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                    })

                    val checklistSteps = getCachedChecklistSteps(item, events)
                    val stepCounterInfo = formatStepCounterText(checklistSteps)
                    val stepCounterTv = TextView(ctx).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        maxLines = 1
                        if (stepCounterInfo != null) {
                            text = stepCounterInfo.first
                            setTextColor(stepCounterInfo.second)
                            visibility = View.VISIBLE
                        } else {
                            visibility = View.GONE
                        }
                    }
                    activityStepCounterView = stepCounterTv
                    headerClickRow.addView(stepCounterTv)
                    barShell.addView(headerClickRow)

                    val barDivider = View(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(ctx, 1)
                        )
                        setBackgroundColor(tlTheme.dividerColor)
                    }
                    activityBarDivider = barDivider
                    barShell.addView(barDivider)

                    val stepsContainer = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                    val checklistCard = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(ctx, 8).toFloat()
                            setColor(Color.parseColor("#16191F"))
                            setStroke(dp(ctx, 1), Color.parseColor("#282E3A"))
                        }
                        setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            setMargins(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), 0)
                        }
                        visibility = View.GONE
                    }
                    checklistCardView = checklistCard
                    barShell.addView(checklistCard)
                    activityStepsContainer = stepsContainer
                    barShell.addView(stepsContainer)

                    // Collapsed by default during and after execution; only inflate rows when user expands
                    val isExpanded = userExpandedTimelineMessageIds.contains(item.id)
                    checklistCard.visibility = if (isExpanded && checklistSteps.size >= 2) View.VISIBLE else View.GONE
                    stepsContainer.visibility = if (isExpanded) View.VISIBLE else View.GONE
                    barDivider.visibility = if (isExpanded) View.VISIBLE else View.GONE
                    setChevronExpanded(barChevron, isExpanded)

                    if (isExpanded && hasActivityContent) {
                        populateChecklistCard(ctx, checklistCard, checklistSteps)
                        updateInlineStepRowsInPlace(ctx, stepsContainer, events, tlTheme, isMessageStreaming = item.isStreaming)
                        stepsPopulatedFingerprint = fingerprint
                    }

                    headerClickRow.setOnClickListener {
                        val willExpand = stepsContainer.visibility != View.VISIBLE
                        if (willExpand) {
                            userExpandedTimelineMessageIds.add(item.id)
                            if (checklistCard.childCount == 0 && checklistSteps.size >= 2) {
                                populateChecklistCard(ctx, checklistCard, checklistSteps)
                            }
                            val latestEvents = currentBoundEvents
                            val latestFingerprint = computeEventsFingerprint(latestEvents)
                            if (stepsPopulatedFingerprint != latestFingerprint || stepsContainer.childCount == 0) {
                                updateInlineStepRowsInPlace(ctx, stepsContainer, latestEvents, tlTheme, isMessageStreaming = item.isStreaming)
                                stepsPopulatedFingerprint = latestFingerprint
                            }
                            if (checklistCard.childCount > 0) checklistCard.visibility = View.VISIBLE
                            stepsContainer.visibility = View.VISIBLE
                            barDivider.visibility = View.VISIBLE
                            setChevronExpanded(barChevron, true, animate = true)
                        } else {
                            userExpandedTimelineMessageIds.remove(item.id)
                            checklistCard.visibility = View.GONE
                            stepsContainer.visibility = View.GONE
                            barDivider.visibility = View.GONE
                            if (!item.isStreaming) {
                                stepsContainer.removeAllViews()
                                checklistCard.removeAllViews()
                                stepsPopulatedFingerprint = 0
                            }
                            setChevronExpanded(barChevron, false, animate = true)
                        }
                    }

                    activityBarContainer = barShell
                    if (hasActivityContent) {
                        chronologicalActivityView = barShell
                    }
                    masterPreReplyViews.add(barShell)
                    inner.addView(barShell)
                }
            }

            if (item.isStreaming) {
                val statusRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(ctx, 8)
                        bottomMargin = dp(ctx, 4)
                    }
                }
                val typingDots = com.tom.rv2ide.ui.design.TypingDotsView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(ctx, 8) }
                }
                val statusLabelTv = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                statusRow.addView(typingDots)
                statusRow.addView(statusLabelTv)
                inner.addView(statusRow)
                liveStatusRow = statusRow
                liveStatusDot = typingDots
                liveStatusLabel = statusLabelTv

                val streamBodyInit = if (useInterleavedBlocks) {
                    (item.blocks.lastOrNull() as? AssistantBlock.MarkdownSegment)?.text?.trimStart('\n').orEmpty()
                } else {
                    cleanBody
                }
                if (streamTvRef == null) {
                    val streamTv = TextView(ctx).apply {
                        setText(streamBodyInit, TextView.BufferType.EDITABLE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                        setTextColor(onSurfaceColor)
                        setLineSpacing(0f, 1.32f)
                        setTextIsSelectable(false)
                        visibility = if (streamBodyInit.isNotEmpty()) View.VISIBLE else View.GONE
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dp(ctx, 6)
                        }
                    }
                    inner.addView(streamTv)
                    streamTvRef = streamTv
                    lastRenderedStreamText = streamBodyInit
                }

                refreshLiveStatusRow(item, streamBodyInit)

                val telemTv = TextView(ctx).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(ctx, 4)
                    }
                    val styledTelem = if (item.outputTokens > 0 && item.tokensPerSecond > 0.0) {
                        buildStyledTelemetryText(ctx, item.tokensPerSecond, 0.0, item.outputTokens)
                    } else null
                    if (styledTelem != null) {
                        text = styledTelem
                        visibility = View.VISIBLE
                    } else {
                        visibility = View.GONE
                    }
                }
                inner.addView(telemTv)
                streamingTelemetryView = telemTv
                lastTelemetryUiUpdateMs = System.currentTimeMillis()
            } else if (item.isError) {
                val errorBannerBody = if (useInterleavedBlocks && cleanBody.contains("\n\n---\n")) {
                    cleanBody.substringAfterLast("\n\n---\n").trim().ifBlank { cleanBody }
                } else {
                    cleanBody
                }
                inner.addView(createSubtleErrorBanner(ctx, errorBannerBody, tlTheme, onSurfaceColor) {
                    onRetryMessage(item)
                })
            } else if (!useInterleavedBlocks && cleanBody.isNotEmpty()) {
                renderCollapsibleMarkdownSection(ctx, inner, cleanBody, item.id, tlTheme, onSurfaceColor)
            }

            // 5. Sleek 8dp Inline Status Bar (Build passed / Build failed / Reverted)
            item.completionReport?.let { report ->
                val isBuildCompleteOrFailed = report.verificationLevel == VerificationLevel.BUILT_AND_VERIFIED ||
                        report.verificationLevel == VerificationLevel.FAILED_WITH_ERRORS ||
                        report.isRolledBack ||
                        report.validationChecksRun.any {
                            it.contains("build", ignoreCase = true) ||
                            it.contains("gradle", ignoreCase = true) ||
                            it.contains("compile", ignoreCase = true) ||
                            it.contains("aapt", ignoreCase = true)
                        }
                if (isBuildCompleteOrFailed) {
                    inner.addView(createCompletionReportCard(ctx, report, item))
                }
            }

            // 6. Verified Web Citations
            if (item.citations.isNotEmpty()) {
                inner.addView(createCitationsCard(ctx, item.citations))
            }

            // 7. Collapsible "Edited Files" Diff Summary Strip (Cursor Style) + Quiet Assistant Footer
            this.streamingTextView = streamTvRef
            syncMasterCollapseUi(item.id, animateChevron = false)
            root.addView(inner)
            if (!item.isStreaming) {
                val compReport = item.completionReport
                val editedModItems = buildResolvedEditedFiles(item, events)
                if (editedModItems.isNotEmpty()) {
                    val canRollback = compReport != null &&
                        compReport.rollbackSessionId != null &&
                        !compReport.isRolledBack
                    root.addView(
                        createCollapsibleEditedFilesStrip(
                            ctx = ctx,
                            messageId = item.id,
                            editedFiles = editedModItems,
                            isRolledBack = compReport?.isRolledBack == true,
                            onReview = if (compReport?.rollbackSessionId != null) {
                                {
                                    onReviewSessionChanges?.invoke(
                                        item.id,
                                        compReport.rollbackSessionId!!,
                                        editedModItems.map { it.filePath }
                                    )
                                }
                            } else null,
                            onRevert = if (canRollback && compReport != null) {
                                {
                                    onRollbackSession?.invoke(
                                        item.id,
                                        compReport.rollbackSessionId!!,
                                        editedModItems.map { it.filePath }
                                    )
                                }
                            } else null
                        )
                    )
                }

                val footerRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(ctx, 8)
                        bottomMargin = dp(ctx, 2)
                    }
                }
                if (item.content.isNotBlank()) {
                    footerRow.addView(
                        createQuietIconButton(ctx, com.tom.rv2ide.resources.R.drawable.ic_lucide_copy, "Copy response") {
                            copyToClipboard(ctx, "AI Response", item.content)
                        }
                    )
                }
                val retryLabel = if (item.isError || item.isCancelled) "Retry" else "Regenerate"
                footerRow.addView(
                    createQuietIconButton(ctx, com.tom.rv2ide.resources.R.drawable.ic_lucide_rotate_ccw, retryLabel) {
                        onRetryMessage(item)
                    }
                )
                val finalTelemetryLabel = formatCompletedTurnTelemetry(ctx, item)
                if (finalTelemetryLabel != null) {
                    footerRow.addView(
                        TextView(ctx).apply {
                            text = finalTelemetryLabel
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            gravity = Gravity.END or Gravity.CENTER_VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginStart = dp(ctx, 8)
                            }
                        }
                    )
                }
                root.addView(footerRow)
            }
        }

        private fun renderCollapsibleMarkdownSection(
            ctx: Context,
            container: LinearLayout,
            cleanBody: String,
            collapseKey: String,
            tlTheme: TimelineTheme,
            onSurfaceColor: Int
        ) {
            val isLongMsg = cleanBody.length > 900 || cleanBody.count { it == '\n' } >= 24
            if (!isLongMsg) {
                renderMarkdownBodyInto(ctx, container, cleanBody, collapseKey, tlTheme, onSurfaceColor)
                return
            }

            fun bindPreviewOnly(box: LinearLayout) {
                box.removeAllViews()
                val previewSlice = cleanBody
                    .lineSequence()
                    .take(14)
                    .joinToString("\n")
                    .let { if (it.length > 620) it.take(620) + "…" else it }
                box.addView(
                    TextView(ctx).apply {
                        text = previewSlice
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                        setTextColor(onSurfaceColor)
                        maxLines = 14
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setLineSpacing(0f, 1.30f)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(ctx, 6) }
                    }
                )
            }

            val isInitiallyExpanded = expandedLongMessageIds.contains(collapseKey)
            val bodyWrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            val scrollOrBox = BoundedNestedScrollView(ctx, if (isInitiallyExpanded) Int.MAX_VALUE else dp(ctx, 260))
            val proseBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            if (isInitiallyExpanded) {
                renderMarkdownBodyInto(ctx, proseBox, cleanBody, collapseKey, tlTheme, onSurfaceColor)
            } else {
                bindPreviewOnly(proseBox)
            }
            scrollOrBox.addView(proseBox)
            bodyWrap.addView(scrollOrBox)

            lateinit var toggleBtn: com.google.android.material.button.MaterialButton
            toggleBtn = com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(
                ctx,
                if (isInitiallyExpanded) "Show less" else "Show more",
                com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.SECONDARY,
                heightDp = 36
            ) {
                val next = !expandedLongMessageIds.contains(collapseKey)
                if (next) {
                    expandedLongMessageIds.add(collapseKey)
                    proseBox.removeAllViews()
                    renderMarkdownBodyInto(ctx, proseBox, cleanBody, collapseKey, tlTheme, onSurfaceColor)
                    scrollOrBox.maxHeightPx = Int.MAX_VALUE
                } else {
                    expandedLongMessageIds.remove(collapseKey)
                    bindPreviewOnly(proseBox)
                    scrollOrBox.maxHeightPx = dp(ctx, 260)
                }
                scrollOrBox.requestLayout()
                toggleBtn.text = if (next) "Show less" else "Show more"
            }
            (toggleBtn.layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(ctx, 6)
            }
            bodyWrap.addView(toggleBtn)
            container.addView(bodyWrap)
        }

        private fun renderMarkdownBodyInto(
            ctx: Context,
            container: LinearLayout,
            cleanBody: String,
            messageId: String,
            tlTheme: TimelineTheme,
            onSurfaceColor: Int
        ) {
            if (cleanBody.isBlank()) return
            val blocks = getCachedMarkdownBlocks(cleanBody)
            for (block in blocks) {
                when (block) {
                    is MarkdownBlock.TextBlock -> {
                        val textContent = block.text
                        val isEditDirective = textContent.contains("/edit", ignoreCase = true) &&
                            (textContent.contains("reply with", ignoreCase = true) ||
                             textContent.contains("To apply", ignoreCase = true) ||
                             textContent.contains("apply these", ignoreCase = true))

                        if (isEditDirective) {
                            val highlightCard = MaterialCardView(ctx).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    topMargin = dp(ctx, 8)
                                    bottomMargin = dp(ctx, 4)
                                }
                                radius = dp(ctx, 8).toFloat()
                                cardElevation = 0f
                                setCardBackgroundColor(Color.parseColor("#1A2238"))
                                strokeColor = Color.parseColor("#3A4D8F")
                                strokeWidth = dp(ctx, 1)
                            }
                            val tv = TextView(ctx).apply {
                                text = getCachedRenderedSpannable(ctx, textContent, messageId)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                                setTextColor(onSurfaceColor)
                                applySelectableText(this, handleLinks = true)
                                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                                setTypeface(typeface, Typeface.BOLD)
                                setLineSpacing(0f, 1.28f)
                            }
                            highlightCard.addView(tv)
                            container.addView(highlightCard)
                        } else {
                            if (textContent.isBlank()) continue
                            val tv = TextView(ctx).apply {
                                text = getCachedRenderedSpannable(ctx, textContent, messageId)
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                                setTextColor(onSurfaceColor)
                                applySelectableText(this, handleLinks = true)
                                setLineSpacing(0f, 1.32f)
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply {
                                    topMargin = dp(ctx, 6)
                                }
                            }
                            container.addView(tv)
                        }
                    }
                    is MarkdownBlock.CodeBlock -> container.addView(createCodeBlockView(ctx, block, tlTheme))
                    is MarkdownBlock.TableBlock -> container.addView(createTableBlockView(ctx, block, tlTheme))
                    is MarkdownBlock.HorizontalRuleBlock -> container.addView(createHorizontalRuleView(ctx, tlTheme))
                }
            }
        }

        private fun buildStyledTelemetryText(
            ctx: Context,
            tokensPerSecond: Double,
            ttftSec: Double,
            outputTokens: Int
        ): CharSequence? {
            if (outputTokens <= 0 && tokensPerSecond <= 0.0) return null
            val isDark = com.tom.rv2ide.ui.design.DesignTokens.isDarkTheme(ctx)
            val accentColor = if (isDark) Color.parseColor("#A78BFA") else Color.parseColor("#7C3AED")
            val bgFill = androidx.core.graphics.ColorUtils.setAlphaComponent(accentColor, if (isDark) 36 else 24)
            val strokeColor = androidx.core.graphics.ColorUtils.setAlphaComponent(accentColor, if (isDark) 96 else 72)
            val mutedColor = com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)

            val ssb = SpannableStringBuilder()
            if (tokensPerSecond > 0.0) {
                val speedStr = String.format(Locale.US, "%.1f tok/s", tokensPerSecond)
                val start = ssb.length
                ssb.append(speedStr)
                ssb.setSpan(
                    SpeedBadgePillSpan(
                        bgColor = bgFill,
                        borderColor = strokeColor,
                        textColor = accentColor,
                        cornerPx = dp(ctx, 6).toFloat(),
                        padHPx = dp(ctx, 6).toFloat(),
                        strokePx = dp(ctx, 1).toFloat()
                    ),
                    start,
                    ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (ttftSec > 0.05) {
                val s = ssb.length
                if (s > 0) ssb.append(" · ")
                ssb.append(String.format(Locale.US, "TTFT %.1fs", ttftSec))
                ssb.setSpan(ForegroundColorSpan(mutedColor), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (outputTokens > 0) {
                val s = ssb.length
                if (s > 0) ssb.append(" · ")
                ssb.append("$outputTokens tok")
                ssb.setSpan(ForegroundColorSpan(mutedColor), s, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return ssb.takeIf { it.isNotBlank() }
        }

        private fun formatCompletedTurnTelemetry(ctx: Context, item: ChatMessageItem): CharSequence? {
            if (item.outputTokens <= 0 && item.tokensPerSecond <= 0.0) return null
            val ttftSec = if (item.requestStartMs > 0L && item.firstTokenMs > item.requestStartMs) {
                (item.firstTokenMs - item.requestStartMs) / 1000.0
            } else 0.0
            return buildStyledTelemetryText(ctx, item.tokensPerSecond, ttftSec, item.outputTokens)
        }







        private fun formatProviderDisplayName(providerId: String?, providerName: String?): String {
            if (!providerName.isNullOrBlank() && !providerName.equals("null", ignoreCase = true)) {
                return providerName
            }
            return when (providerId?.lowercase()?.trim()) {
                "antigravity", "agy", "google-antigravity" -> "Google Antigravity"
                "openai", "chatgpt" -> "ChatGPT"
                "claude", "anthropic" -> "Claude"
                "grok", "xai" -> "xAI Grok"
                "kimi", "moonshot" -> "Moonshot Kimi"
                "gemini", "google" -> "Google Gemini"
                "deepseek" -> "DeepSeek"
                "localllm" -> "Local LLM"
                else -> providerId?.replaceFirstChar { if (it.isLowerCase()) it.titlecase(java.util.Locale.ROOT) else it.toString() } ?: "AI Assistant"
            }
        }

        private fun formatModelDisplayName(providerId: String?, modelId: String?): String {
            if (modelId.isNullOrBlank()) return "Default Model"
            val clean = modelId.trim()
            return when {
                clean.contains("gemini-3.8-flash-tiered", ignoreCase = true) -> "Gemini 3.8 Flash"
                clean.contains("gemini-3.8-flash-high", ignoreCase = true) -> "Gemini 3.8 Flash (High)"
                clean.contains("gemini-3.8-flash-medium", ignoreCase = true) -> "Gemini 3.8 Flash (Medium)"
                clean.contains("gemini-3.8-flash-low", ignoreCase = true) -> "Gemini 3.8 Flash (Low)"
                clean.contains("claude-sonnet-4-6", ignoreCase = true) -> "Claude Sonnet 4.6"
                clean.contains("claude-opus-4-6", ignoreCase = true) -> "Claude Opus 4.6"
                clean.contains("gpt-oss-120b", ignoreCase = true) -> "GPT-OSS 120B"
                clean.contains("gemini-2.5-pro", ignoreCase = true) -> "Gemini 2.5 Pro"
                clean.contains("gemini-2.5-flash", ignoreCase = true) -> "Gemini 2.5 Flash"
                else -> clean
            }
        }

        private fun createHorizontalRuleView(ctx: Context, tlTheme: TimelineTheme): View {
            return View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(ctx, 1)
                ).apply {
                    topMargin = dp(ctx, 10)
                    bottomMargin = dp(ctx, 10)
                }
                setBackgroundColor(tlTheme.dividerColor)
                alpha = 0.6f
            }
        }

        private fun createTableBlockView(ctx: Context, block: MarkdownBlock.TableBlock, tlTheme: TimelineTheme): View {
            val hScroll = HorizontalScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                    bottomMargin = dp(ctx, 8)
                }
            }

            val table = TableLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CODE_DP).toFloat()
                    setStroke(dp(ctx, 1), com.tom.rv2ide.ui.design.DesignTokens.border(ctx))
                    setColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
                }
                setPadding(dp(ctx, 1), dp(ctx, 1), dp(ctx, 1), dp(ctx, 1))
            }

            if (block.headers.isNotEmpty()) {
                val headerRow = TableRow(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx))
                    }
                }
                for (header in block.headers) {
                    val tv = TextView(ctx).apply {
                        text = getCachedRenderedSpannable(ctx, header)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(tlTheme.primaryText)
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                    }
                    headerRow.addView(tv)
                }
                table.addView(headerRow)
            }

            for ((rowIndex, rowData) in block.rows.withIndex()) {
                val dataRow = TableRow(ctx).apply {
                    if (rowIndex % 2 == 1) {
                        setBackgroundColor(androidx.core.graphics.ColorUtils.setAlphaComponent(tlTheme.subCardBg, 110))
                    }
                }
                for (cell in rowData) {
                    val tv = TextView(ctx).apply {
                        text = getCachedRenderedSpannable(ctx, cell)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(tlTheme.primaryText)
                        setPadding(dp(ctx, 10), dp(ctx, 7), dp(ctx, 10), dp(ctx, 7))
                        applySelectableText(this, handleLinks = true)
                    }
                    dataRow.addView(tv)
                }
                table.addView(dataRow)
            }

            hScroll.addView(table)
            return hScroll
        }

        private fun getEffectiveEvents(item: ChatMessageItem): List<AgentActivityEvent> {
            if (item.activityTimeline.isNotEmpty()) {
                return item.activityTimeline
            }
            val legacyEvents = mutableListOf<AgentActivityEvent>()
            val (thoughtText, _) = extractThoughtContent(item.content)
            if (!thoughtText.isNullOrBlank()) {
                legacyEvents.add(
                    AgentActivityEvent(
                        id = "thought_${item.id}",
                        eventType = ActivityEventType.THINKING,
                        title = "Thought",
                        status = if (item.isStreaming) ActivityEventStatus.RUNNING else ActivityEventStatus.COMPLETED,
                        content = thoughtText,
                        timestamp = item.timestamp
                    )
                )
            }
            item.toolStatusHistory
                .filter { it.isNotBlank() && it != "Analyzing your request..." }
                .forEachIndexed { idx, status ->
                    val type = when {
                        status.contains("read", true) || status.contains("file", true) -> ActivityEventType.FILE_READ
                        status.contains("edit", true) || status.contains("write", true) || status.contains("patch", true) -> ActivityEventType.FILE_WRITE
                        status.contains("command", true) || status.contains("exec", true) || status.contains("terminal", true) -> ActivityEventType.TERMINAL_COMMAND
                        status.contains("search", true) || status.contains("grep", true) || status.contains("find", true) -> ActivityEventType.SEARCH
                        status.contains("build", true) || status.contains("test", true) || status.contains("verify", true) -> ActivityEventType.VERIFICATION
                        else -> ActivityEventType.TASK_PROGRESS
                    }
                    legacyEvents.add(
                        AgentActivityEvent(
                            id = "legacy_${item.id}_$idx",
                            eventType = type,
                            title = status,
                            status = ActivityEventStatus.COMPLETED,
                            timestamp = item.timestamp + (idx + 1) * 100
                        )
                    )
                }
            return legacyEvents
        }

        private fun populateFlatStepList(
            ctx: Context,
            container: LinearLayout,
            events: List<AgentActivityEvent>,
            tlTheme: TimelineTheme
        ) {
            container.removeAllViews()
            if (events.isEmpty()) return

            val mutedColor = Color.parseColor("#6B7280")
            val targetTextColor = Color.parseColor("#CBD5E1")

            for (ev in events) {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(ctx, 2), dp(ctx, 3), dp(ctx, 2), dp(ctx, 3))
                    if (!ev.filePath.isNullOrBlank()) {
                        isClickable = true
                        isFocusable = true
                        setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                        setOnClickListener { onOpenFile(ev.filePath) }
                    }
                }

                val iconGlyph = when {
                    ev.status == ActivityEventStatus.RUNNING -> "◦"
                    ev.status == ActivityEventStatus.FAILED -> "✕"
                    ev.eventType == ActivityEventType.FILE_READ -> "↗"
                    ev.eventType == ActivityEventType.FILE_WRITE -> "✎"
                    ev.eventType == ActivityEventType.TERMINAL_COMMAND -> "•"
                    ev.eventType == ActivityEventType.SEARCH -> "?"
                    ev.eventType == ActivityEventType.VERIFICATION -> "✓"
                    ev.eventType == ActivityEventType.THINKING -> "~"
                    else -> "•"
                }
                val iconColor = when {
                    ev.status == ActivityEventStatus.RUNNING -> tlTheme.runningColor
                    ev.status == ActivityEventStatus.FAILED -> tlTheme.errorColor
                    ev.eventType == ActivityEventType.VERIFICATION -> tlTheme.successColor
                    else -> tlTheme.secondaryText
                }

                val iconTv = TextView(ctx).apply {
                    text = iconGlyph
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    setTextColor(iconColor)
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(dp(ctx, 14), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(ctx, 5)
                    }
                }
                row.addView(iconTv)

                val (verb, target, rightStatus) = splitStepVerbAndTarget(ev)

                val verbTv = TextView(ctx).apply {
                    text = verb
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(tlTheme.secondaryText)
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = dp(ctx, 6)
                    }
                }
                row.addView(verbTv)

                val targetTv = TextView(ctx).apply {
                    text = target
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.MONOSPACE
                    setTextColor(targetTextColor)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(ctx, 6)
                    }
                }
                row.addView(targetTv)

                val statusTv = TextView(ctx).apply {
                    text = rightStatus
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    setTextColor(
                        when {
                            ev.status == ActivityEventStatus.RUNNING -> tlTheme.runningColor
                            ev.status == ActivityEventStatus.FAILED -> tlTheme.errorColor
                            rightStatus == "✓" -> tlTheme.successColor
                            else -> mutedColor
                        }
                    )
                    maxLines = 1
                }
                row.addView(statusTv)

                container.addView(row)
            }
        }

        private fun createCodeBlockView(
            ctx: Context,
            block: MarkdownBlock.CodeBlock,
            tlTheme: TimelineTheme
        ): View {
            val codeBg = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx)
            val codeHeaderBg = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx)
            val codeBorder = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
            val radiusPx = dp(ctx, com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CODE_DP).toFloat()

            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
                    setColor(codeBg)
                    setStroke(dp(ctx, 1).coerceAtLeast(1), codeBorder)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                    bottomMargin = dp(ctx, 8)
                }
            }

            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 36)
                setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 8), dp(ctx, 4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadii = floatArrayOf(
                        radiusPx, radiusPx,
                        radiusPx, radiusPx,
                        0f, 0f, 0f, 0f
                    )
                    setColor(codeHeaderBg)
                }
            }

            val langLabel = TextView(ctx).apply {
                text = block.language.ifBlank { "code" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            header.addView(langLabel)

            // "Insert into Active File" pill button
            val insertBtn = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 28)
                setPadding(dp(ctx, 10), dp(ctx, 3), dp(ctx, 10), dp(ctx, 3))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(ctx, 6) }
                isClickable = true
                isFocusable = true
                contentDescription = "Insert into Active File"
                com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                setOnClickListener {
                    val inserted = findBaseEditorActivity(ctx)?.insertCodeAtCursor(block.code) == true
                    if (!inserted) {
                        com.tom.rv2ide.ui.design.CursedToast.info(ctx, "Open a file in the Editor to insert")
                    }
                }
            }
            insertBtn.addView(
                ImageView(ctx).apply {
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_corner_down_right)
                    imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                    layoutParams = LinearLayout.LayoutParams(dp(ctx, 13), dp(ctx, 13)).apply {
                        marginEnd = dp(ctx, 4)
                    }
                }
            )
            insertBtn.addView(
                TextView(ctx).apply {
                    text = "Insert"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                }
            )
            header.addView(insertBtn)

            val copyActionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 28)
                setPadding(dp(ctx, 10), dp(ctx, 3), dp(ctx, 10), dp(ctx, 3))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                    strokeColor = codeBorder,
                    strokeDp = 1
                )
                isClickable = true
                isFocusable = true
                contentDescription = "Copy code"
                com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                setOnClickListener {
                    copyToClipboard(ctx, "Code snippet", block.code)
                }
            }
            val copyIcon = ImageView(ctx).apply {
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_copy)
                imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 13), dp(ctx, 13)).apply {
                    marginEnd = dp(ctx, 4)
                }
            }
            val copyLabel = TextView(ctx).apply {
                text = "Copy"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
            }
            copyActionRow.addView(copyIcon)
            copyActionRow.addView(copyLabel)
            header.addView(copyActionRow)

            container.addView(header)

            val headerDivider = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1).coerceAtLeast(1))
                setBackgroundColor(codeBorder)
            }
            container.addView(headerDivider)

            val hScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val codeTv = TextView(ctx).apply {
                text = block.code
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                setTextIsSelectable(true)
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                setLineSpacing(0f, 1.32f)
            }

            hScroll.addView(codeTv)
            container.addView(hScroll)

            return container
        }







        private fun createModifiedFilesCard(
            ctx: Context,
            files: List<ChatFileModification>
        ): View {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(ctx, 8).toFloat()
                    setColor(Color.parseColor("#16191F"))
                    setStroke(dp(ctx, 1), Color.parseColor("#282E3A"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val title = TextView(ctx).apply {
                text = "${files.size} file${if (files.size == 1) "" else "s"} changed"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#9AA3B2"))
                setTypeface(typeface, Typeface.BOLD)
            }
            box.addView(title)

            for (mod in files) {
                val fileBtn = TextView(ctx).apply {
                    val prefix = if (mod.success) (if (mod.isNewFile) "+" else "~") else "✕"
                    text = "$prefix  ${mod.fileName}"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(if (mod.success) Color.parseColor("#CBD5E1") else Color.parseColor("#F85149"))
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = dp(ctx, 32)
                    setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(ctx, 6).toFloat()
                        setColor(Color.parseColor("#1D212A"))
                        setStroke(dp(ctx, 1), Color.parseColor("#282E3A"))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(ctx, 5)
                    }
                    setOnClickListener {
                        onOpenFile(mod.filePath)
                    }
                }
                box.addView(fileBtn)
            }
            return box
        }

        private fun createSubtleErrorBanner(
            ctx: Context,
            errorBody: String,
            tlTheme: TimelineTheme,
            onSurfaceColor: Int,
            onRetry: (() -> Unit)? = null
        ): View {
            val errorAccent = com.tom.rv2ide.ui.design.DesignTokens.error(ctx)
            val tintBg = com.tom.rv2ide.ui.design.DesignTokens.errorTint(ctx)

            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12))
                background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                    ctx,
                    fillColor = tintBg,
                    strokeColor = errorAccent,
                    cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP,
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconView = ImageView(ctx).apply {
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_circle)
                imageTintList = android.content.res.ColorStateList.valueOf(errorAccent)
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)).apply {
                    marginEnd = dp(ctx, 8)
                }
            }
            val titleTv = TextView(ctx).apply {
                text = "Request failed"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.soraMedium(ctx)
                setTextColor(errorAccent)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            topRow.addView(iconView)
            topRow.addView(titleTv)
            if (onRetry != null) {
                topRow.addView(
                    com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(
                        ctx,
                        "Retry",
                        com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.DANGER,
                        iconRes = com.tom.rv2ide.resources.R.drawable.ic_lucide_rotate_ccw,
                        heightDp = 32
                    ) { onRetry() }
                )
            }
            box.addView(topRow)

            if (errorBody.isNotBlank()) {
                val msgTv = TextView(ctx).apply {
                    text = getCachedRenderedSpannable(ctx, errorBody)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                    setTextColor(onSurfaceColor)
                    applySelectableText(this, handleLinks = true)
                    setLineSpacing(0f, 1.3f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = dp(ctx, 6)
                    }
                }
                box.addView(msgTv)
            }
            return box
        }

        private fun createCompletionReportCard(
            ctx: Context,
            report: AgentCompletionReport,
            item: ChatMessageItem
        ): View {
            val isVerifiedOk = report.validationPassed && !report.isRolledBack
            val isRolledBack = report.isRolledBack || report.verificationLevel == VerificationLevel.ROLLED_BACK
            val isFailed = report.verificationLevel == VerificationLevel.FAILED_WITH_ERRORS

            val (accentColor, bgColor, borderColor) = when {
                isRolledBack -> Triple(
                    com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                )
                isVerifiedOk -> Triple(
                    com.tom.rv2ide.ui.design.DesignTokens.success(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.successTint(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.success(ctx)
                )
                isFailed -> Triple(
                    com.tom.rv2ide.ui.design.DesignTokens.error(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.errorTint(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.error(ctx)
                )
                else -> Triple(
                    com.tom.rv2ide.ui.design.DesignTokens.warning(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.warningTint(ctx),
                    com.tom.rv2ide.ui.design.DesignTokens.warning(ctx)
                )
            }

            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
                background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                    ctx,
                    fillColor = bgColor,
                    strokeColor = borderColor,
                    cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP,
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val errCount = report.remainingErrors.size
            val statusLabel = when {
                isRolledBack -> "Changes reverted"
                isFailed && errCount > 0 -> "Build failed · $errCount error${if (errCount == 1) "" else "s"}"
                isFailed -> "Build failed"
                isVerifiedOk -> "Build passed"
                else -> report.verificationLevel.label
            }
            var isReportExpanded = false

            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val statusIcon = ImageView(ctx).apply {
                val res = when {
                    isRolledBack -> com.tom.rv2ide.resources.R.drawable.ic_lucide_rotate_ccw
                    isVerifiedOk -> com.tom.rv2ide.resources.R.drawable.ic_lucide_check_circle_2
                    isFailed -> com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_circle
                    else -> com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_triangle
                }
                setImageResource(res)
                imageTintList = android.content.res.ColorStateList.valueOf(accentColor)
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 17), dp(ctx, 17)).apply {
                    marginEnd = dp(ctx, 8)
                }
            }
            headerRow.addView(statusIcon)

            val titleTv = TextView(ctx).apply {
                text = statusLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(accentColor)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.soraMedium(ctx)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            headerRow.addView(titleTv)

            var detailsTv: TextView? = null
            val hasReportDetails = report.isRolledBack ||
                report.validationPassed ||
                report.remainingErrors.isNotEmpty() ||
                report.filesModified.isNotEmpty() ||
                report.mainChangesSummary.isNotBlank() ||
                report.goalOrRootCause.isNotBlank()

            if (hasReportDetails) {
                val detailsBtn = TextView(ctx).apply {
                    text = "Details"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    gravity = Gravity.CENTER
                    setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        strokeDp = 1
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        isReportExpanded = !isReportExpanded
                        if (isReportExpanded && detailsTv == null) {
                            val summary = report.formatSummaryText()
                            if (summary.isNotBlank()) {
                                val tv = TextView(ctx).apply {
                                    text = summary
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                                    setLineSpacing(0f, 1.28f)
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply {
                                        topMargin = dp(ctx, 8)
                                    }
                                }
                                box.addView(tv)
                                detailsTv = tv
                            }
                        }
                        detailsTv?.visibility = if (isReportExpanded) View.VISIBLE else View.GONE
                        text = if (isReportExpanded) "Hide" else "Details"
                    }
                }
                headerRow.addView(detailsBtn)
            }

            box.addView(headerRow)
            return box
        }

        private fun buildResolvedEditedFiles(
            item: ChatMessageItem,
            events: List<AgentActivityEvent>
        ): List<ChatFileModification> {
            val writeEventsByName = events
                .filter {
                    it.eventType == ActivityEventType.FILE_WRITE &&
                        it.status == ActivityEventStatus.COMPLETED &&
                        !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it.filePath ?: it.title)
                }
                .groupBy { File(it.filePath ?: it.title).name }

            if (item.fileModifications.isNotEmpty()) {
                return item.fileModifications.filter {
                    it.success && !com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(
                        it.filePath.ifBlank { it.fileName }
                    )
                }.map { mod ->
                    if (mod.linesAdded == 0 && mod.linesRemoved == 0 && mod.unifiedDiff.isNullOrBlank()) {
                        val matching = writeEventsByName[mod.fileName].orEmpty()
                        val sumAdded = matching.sumOf { it.linesAdded }
                        val sumRemoved = matching.sumOf { it.linesRemoved }
                        val diff = matching.lastOrNull { !it.metadata["unifiedDiff"].isNullOrBlank() }?.metadata?.get("unifiedDiff")
                        mod.copy(linesAdded = sumAdded, linesRemoved = sumRemoved, unifiedDiff = diff)
                    } else {
                        mod
                    }
                }
            }
            val reportFiles = item.completionReport?.filesModified.orEmpty().filterNot {
                com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isIgnoredBuildArtifact(it)
            }
            if (reportFiles.isNotEmpty()) {
                return reportFiles.map { path ->
                    val name = File(path).name
                    val matching = writeEventsByName[name].orEmpty()
                    ChatFileModification(
                        filePath = path,
                        fileName = name,
                        isNewFile = matching.any { it.isNewFile },
                        success = true,
                        linesAdded = matching.sumOf { it.linesAdded },
                        linesRemoved = matching.sumOf { it.linesRemoved },
                        unifiedDiff = matching.lastOrNull { !it.metadata["unifiedDiff"].isNullOrBlank() }?.metadata?.get("unifiedDiff")
                    )
                }
            }
            return emptyList()
        }

        private fun createCollapsibleEditedFilesStrip(
            ctx: Context,
            messageId: String,
            editedFiles: List<ChatFileModification>,
            isRolledBack: Boolean,
            onReview: (() -> Unit)?,
            onRevert: (() -> Unit)?
        ): View {
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                    cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP,
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val totalAdded = editedFiles.sumOf { it.linesAdded }
            val totalRemoved = editedFiles.sumOf { it.linesRemoved }
            val isExpanded = expandedEditedFilesMessageIds.contains(messageId)

            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(ctx, 44)
                setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
            }

            val count = editedFiles.size
            val labelTv = TextView(ctx).apply {
                text = "$count file${if (count == 1) "" else "s"} changed"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                includeFontPadding = false
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(ctx, 8)
                    gravity = Gravity.CENTER_VERTICAL
                }
            }
            headerRow.addView(labelTv)

            if (totalAdded > 0 || totalRemoved > 0) {
                if (totalAdded > 0) {
                    val addTv = TextView(ctx).apply {
                        text = "+$totalAdded"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                        setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
                        maxLines = 1
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(ctx, 5)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }
                    headerRow.addView(addTv)
                }
                if (totalRemoved > 0) {
                    val remTv = TextView(ctx).apply {
                        text = "-$totalRemoved"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                        setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                        maxLines = 1
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(ctx, 6)
                            gravity = Gravity.CENTER_VERTICAL
                        }
                    }
                    headerRow.addView(remTv)
                }
            }

            val chevronIv = createChevronIconView(ctx, com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx), 14)
            setChevronExpanded(chevronIv, isExpanded)
            headerRow.addView(chevronIv)

            val spacer = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
            }
            headerRow.addView(spacer)

            if (onReview != null) {
                val reviewBtn = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(ctx, 32)
                    setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        strokeDp = 1
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (onRevert != null || isRolledBack) marginEnd = dp(ctx, 6)
                    }
                    isClickable = true
                    isFocusable = true
                    com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                    setOnClickListener { onReview() }
                }
                val reviewIcon = ImageView(ctx).apply {
                    val sz = dp(ctx, 13)
                    layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                        marginEnd = dp(ctx, 5)
                    }
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_git_branch)
                    imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val reviewLabel = TextView(ctx).apply {
                    text = "Review"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                }
                reviewBtn.addView(reviewIcon)
                reviewBtn.addView(reviewLabel)
                headerRow.addView(reviewBtn)
            }

            if (isRolledBack) {
                val revertedTag = TextView(ctx).apply {
                    text = "Reverted"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                    setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        strokeDp = 1
                    )
                }
                headerRow.addView(revertedTag)
            } else if (onRevert != null) {
                val revertBtn = TextView(ctx).apply {
                    text = "Revert"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    gravity = Gravity.CENTER
                    minHeight = dp(ctx, 32)
                    setPadding(dp(ctx, 12), dp(ctx, 5), dp(ctx, 12), dp(ctx, 5))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.errorTint(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.error(ctx),
                        strokeDp = 1
                    )
                    isClickable = true
                    isFocusable = true
                    com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                    setOnClickListener { onRevert() }
                }
                headerRow.addView(revertBtn)
            }

            container.addView(headerRow)

            val listDivider = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1))
                setBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.border(ctx))
                visibility = if (isExpanded) View.VISIBLE else View.GONE
            }
            container.addView(listDivider)

            val filesListCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (isExpanded) View.VISIBLE else View.GONE
            }

            fun populateFilesList() {
                filesListCol.removeAllViews()
                editedFiles.forEachIndexed { idx, mod ->
                    if (idx > 0) {
                        filesListCol.addView(View(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 1))
                            setBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.border(ctx))
                        })
                    }

                    val fileKey = "${messageId}_${mod.filePath}"
                    val hasDiff = !mod.unifiedDiff.isNullOrBlank()
                    val isDiffOpen = hasDiff && expandedEditedFileDiffKeys.contains(fileKey)

                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(ctx, 36)
                        setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                        isClickable = true
                        isFocusable = true
                        setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                    }

                    val langIcon = ImageView(ctx).apply {
                        val sz = dp(ctx, 15)
                        layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                            marginEnd = dp(ctx, 8)
                        }
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        FileTypeIconHelper.bindIconView(this, mod.filePath.ifBlank { mod.fileName })
                    }
                    row.addView(langIcon)

                    val nameTv = TextView(ctx).apply {
                        text = mod.fileName
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                        typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                        maxLines = 1
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(ctx, 6)
                        }
                    }
                    row.addView(nameTv)

                    val normalizedPath = mod.filePath.replace('\\', '/').trimStart('/')
                    val parentDir = File(normalizedPath).parent?.replace('\\', '/').orEmpty()
                    val dirTv = TextView(ctx).apply {
                        text = if (parentDir.isNotBlank()) "...$parentDir" else ""
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.START
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(ctx, 8)
                        }
                    }
                    row.addView(dirTv)

                    if (mod.linesAdded > 0) {
                        val aTv = TextView(ctx).apply {
                            text = "+${mod.linesAdded}"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(ctx, 5)
                            }
                        }
                        row.addView(aTv)
                    }
                    if (mod.linesRemoved > 0) {
                        val rTv = TextView(ctx).apply {
                            text = "-${mod.linesRemoved}"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoMedium(ctx)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(ctx, 4)
                            }
                        }
                        row.addView(rTv)
                    }

                    val diffHolder = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        visibility = View.GONE
                        background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                            ctx,
                            fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                            strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                            cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CODE_DP,
                            strokeDp = 1
                        )
                        setPadding(dp(ctx, 6), dp(ctx, 6), dp(ctx, 6), dp(ctx, 6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            setMargins(dp(ctx, 10), dp(ctx, 2), dp(ctx, 10), dp(ctx, 8))
                        }
                    }

                    fun populateDiffHolder() {
                        if (diffHolder.childCount > 0 || mod.unifiedDiff.isNullOrBlank()) return
                        val bar = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(ctx, 4), 0, dp(ctx, 4), dp(ctx, 4))
                        }
                        val pathHint = TextView(ctx).apply {
                            text = mod.filePath
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.START
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(ctx, 8)
                            }
                        }
                        val openBtn = TextView(ctx).apply {
                            text = "Open"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                            setPadding(dp(ctx, 10), dp(ctx, 3), dp(ctx, 10), dp(ctx, 3))
                            background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                                ctx,
                                fillColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx),
                                strokeColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
                                strokeDp = 1
                            )
                            isClickable = true
                            isFocusable = true
                            setOnClickListener { onOpenFile(mod.filePath) }
                        }
                        bar.addView(pathHint)
                        bar.addView(openBtn)
                        diffHolder.addView(bar)
                        diffHolder.addView(createColorCodedDiffView(ctx, mod.unifiedDiff))
                    }

                    if (isDiffOpen) {
                        populateDiffHolder()
                        diffHolder.visibility = View.VISIBLE
                    }

                    row.setOnClickListener {
                        if (hasDiff) {
                            if (diffHolder.visibility == View.VISIBLE) {
                                expandedEditedFileDiffKeys.remove(fileKey)
                                diffHolder.visibility = View.GONE
                            } else {
                                expandedEditedFileDiffKeys.add(fileKey)
                                populateDiffHolder()
                                diffHolder.visibility = View.VISIBLE
                            }
                        } else {
                            onOpenFile(mod.filePath)
                        }
                    }

                    filesListCol.addView(row)
                    filesListCol.addView(diffHolder)
                }
            }

            if (isExpanded) {
                populateFilesList()
            }

            headerRow.setOnClickListener {
                val willExpand = filesListCol.visibility != View.VISIBLE
                if (willExpand) {
                    expandedEditedFilesMessageIds.add(messageId)
                    if (filesListCol.childCount == 0) populateFilesList()
                    listDivider.visibility = View.VISIBLE
                    filesListCol.visibility = View.VISIBLE
                    setChevronExpanded(chevronIv, true, animate = true)
                } else {
                    expandedEditedFilesMessageIds.remove(messageId)
                    listDivider.visibility = View.GONE
                    filesListCol.visibility = View.GONE
                    setChevronExpanded(chevronIv, false, animate = true)
                }
            }

            container.addView(filesListCol)
            return container
        }

        private fun createDiffActionStrip(
            ctx: Context,
            fileCount: Int,
            onReview: () -> Unit,
            onRevert: () -> Unit
        ): View {
            val strip = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                    cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP,
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val labelTv = TextView(ctx).apply {
                text = "$fileCount file${if (fileCount == 1) "" else "s"} edited"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            strip.addView(labelTv)

            val reviewBtn = TextView(ctx).apply {
                text = "Review"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                gravity = Gravity.CENTER
                minHeight = dp(ctx, 32)
                setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(ctx, 6)
                }
                isClickable = true
                isFocusable = true
                com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                setOnClickListener { onReview() }
            }
            strip.addView(reviewBtn)

            val revertBtn = TextView(ctx).apply {
                text = "Revert"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                gravity = Gravity.CENTER
                minHeight = dp(ctx, 32)
                setPadding(dp(ctx, 12), dp(ctx, 4), dp(ctx, 12), dp(ctx, 4))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.errorTint(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.error(ctx),
                    strokeDp = 1
                )
                isClickable = true
                isFocusable = true
                com.tom.rv2ide.ui.design.MotionHelper.attachPressSpring(this)
                setOnClickListener { onRevert() }
            }
            strip.addView(revertBtn)

            return strip
        }







        private fun createCitationsCard(
            ctx: Context,
            citations: List<CitationItem>
        ): View {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                    cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP,
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(ctx, 8)
                }
            }

            val citationsList = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }

            val headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(ctx, 2), 0, dp(ctx, 2))
                isClickable = true
                isFocusable = true
            }
            val chevronIv = createChevronIconView(ctx, com.tom.rv2ide.ui.design.DesignTokens.accent(ctx), 14).apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(ctx, 4)
            }
            val headerTitle = TextView(ctx).apply {
                text = "Sources (${citations.size})"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                includeFontPadding = false
            }
            headerRow.addView(chevronIv)
            headerRow.addView(headerTitle)

            headerRow.setOnClickListener {
                if (citationsList.visibility == View.VISIBLE) {
                    citationsList.visibility = View.GONE
                    setChevronExpanded(chevronIv, false, animate = true)
                } else {
                    if (citationsList.childCount == 0) {
                        citations.forEachIndexed { idx, citation ->
                            val itemTv = TextView(ctx).apply {
                                text = "[${idx + 1}] ${citation.title}\n${citation.url}"
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(ctx, 4), dp(ctx, 6), dp(ctx, 4), dp(ctx, 6))
                                setOnClickListener {
                                    try {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(citation.url))
                                        ctx.startActivity(intent)
                                    } catch (_: Exception) {
                                        copyToClipboard(ctx, "Source URL", citation.url)
                                    }
                                }
                            }
                            citationsList.addView(itemTv)
                        }
                    }
                    citationsList.visibility = View.VISIBLE
                    setChevronExpanded(chevronIv, true, animate = true)
                }
            }

            box.addView(headerRow)
            box.addView(citationsList)
            return box
        }







        private fun createQuietIconButton(
            ctx: Context,
            @androidx.annotation.DrawableRes iconRes: Int,
            tooltip: String,
            onClick: () -> Unit
        ): View {
            val sizePx = dp(ctx, 32)
            return ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    marginEnd = dp(ctx, 6)
                }
                setImageResource(iconRes)
                val iconPadding = dp(ctx, 7)
                setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
                scaleType = ImageView.ScaleType.FIT_CENTER
                imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                contentDescription = tooltip
                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, tooltip)

                val rippleColor = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx))
                val mask = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.WHITE)
                }
                background = android.graphics.drawable.RippleDrawable(rippleColor, null, mask)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }

        private fun createIconButtonChip(



            ctx: Context,



            @androidx.annotation.DrawableRes iconRes: Int,



            tooltip: String,



            onClick: () -> Unit



        ): View {



            val sizePx = dp(ctx, 28)



            return android.widget.ImageView(ctx).apply {



                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {



                    marginStart = dp(ctx, 6)



                }



                setImageResource(iconRes)



                val iconPadding = dp(ctx, 5)



                setPadding(iconPadding, iconPadding, iconPadding, iconPadding)



                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER



                val primaryColor = resolveAttrColor(



                    ctx,



                    android.R.attr.colorPrimary,



                    Color.parseColor("#8AB4F8")



                )



                imageTintList = android.content.res.ColorStateList.valueOf(primaryColor)



                contentDescription = tooltip



                androidx.appcompat.widget.TooltipCompat.setTooltipText(this, tooltip)







                val chipBg = resolveAttrColor(



                    ctx,



                    com.google.android.material.R.attr.colorSecondaryContainer,



                    getStatusColor(ctx, R.color.status_in_progress_container, "#188AB4F8")



                )



                val shape = GradientDrawable().apply {



                    shape = GradientDrawable.RECTANGLE



                    cornerRadius = dp(ctx, 6).toFloat()



                    setColor(chipBg)



                }



                val rippleColor = android.content.res.ColorStateList.valueOf(
                    resolveAttrColor(ctx, android.R.attr.colorControlHighlight, Color.parseColor("#338AB4F8"))
                )
                background = android.graphics.drawable.RippleDrawable(rippleColor, shape, shape)



                isClickable = true



                isFocusable = true



                setOnClickListener { onClick() }



            }



        }







        private fun createCompactActionChip(



            ctx: Context,



            label: String,



            onClick: () -> Unit



        ): View {



            return TextView(ctx).apply {



                text = label



                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)



                val primaryColor = resolveAttrColor(



                    ctx,



                    android.R.attr.colorPrimary,



                    Color.parseColor("#8AB4F8")



                )



                setTextColor(primaryColor)



                setTypeface(typeface, Typeface.BOLD)



                gravity = Gravity.CENTER



                minHeight = dp(ctx, 36)



                setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))



                background = GradientDrawable().apply {



                    shape = GradientDrawable.RECTANGLE



                    cornerRadius = dp(ctx, 6).toFloat()



                    val chipBg = resolveAttrColor(



                        ctx,



                        com.google.android.material.R.attr.colorSecondaryContainer,



                        getStatusColor(ctx, R.color.status_in_progress_container, "#188AB4F8")



                    )



                    setColor(chipBg)



                }



                layoutParams = LinearLayout.LayoutParams(



                    ViewGroup.LayoutParams.WRAP_CONTENT,



                    ViewGroup.LayoutParams.WRAP_CONTENT



                ).apply {



                    marginStart = dp(ctx, 6)



                }



                setOnClickListener { onClick() }



            }



        }



    }


    private fun copyToClipboard(context: Context, label: String, text: String) {



        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager



        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))



        Toast.makeText(context, "$label copied to clipboard", Toast.LENGTH_SHORT).show()



    }







    private fun resolveAttrResource(context: Context, attr: Int): Int {



        val tv = TypedValue()



        return if (context.theme.resolveAttribute(attr, tv, true)) {



            tv.resourceId



        } else {



            0



        }



    }







    private fun resolveAttrColor(context: Context, attr: Int, fallback: Int): Int {



        val tv = TypedValue()



        return if (context.theme.resolveAttribute(attr, tv, true)) {



            tv.data



        } else {



            fallback



        }



    }







    private fun getStatusColor(context: Context, colorResId: Int, fallbackHex: String): Int {



        return try {



            androidx.core.content.ContextCompat.getColor(context, colorResId)



        } catch (_: Throwable) {



            Color.parseColor(fallbackHex)



        }



    }







    private class DiffLineBgSpan(private val bgColor: Int) : android.text.style.LineBackgroundSpan {
        override fun drawBackground(
            canvas: android.graphics.Canvas,
            paint: android.graphics.Paint,
            left: Int,
            right: Int,
            top: Int,
            baseline: Int,
            bottom: Int,
            text: CharSequence,
            start: Int,
            end: Int,
            lineNumber: Int
        ) {
            val oldColor = paint.color
            paint.color = bgColor
            canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
            paint.color = oldColor
        }
    }

    private class ZoomableImageView(context: Context) : androidx.appcompat.widget.AppCompatImageView(context) {
        private val imgMatrix = android.graphics.Matrix()
        private val savedMatrix = android.graphics.Matrix()
        private val matrixVals = FloatArray(9)
        private var baseScale = 1f
        private var currentScale = 1f
        private var lastX = 0f
        private var lastY = 0f
        private var isDragging = false

        private val scaleDetector = android.view.ScaleGestureDetector(
            context,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val prevScale = currentScale
                    val desired = (currentScale * detector.scaleFactor).coerceIn(1f, 5f)
                    val factor = desired / prevScale
                    currentScale = desired
                    imgMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    clampTranslation()
                    imageMatrix = imgMatrix
                    return true
                }
            }
        )

        private val gestureDetector = android.view.GestureDetector(
            context,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val targetScale = if (currentScale > 1.25f) 1f else 2.5f
                    val factor = targetScale / currentScale
                    currentScale = targetScale
                    if (targetScale == 1f) {
                        fitToView()
                    } else {
                        imgMatrix.postScale(factor, factor, e.x, e.y)
                        clampTranslation()
                        imageMatrix = imgMatrix
                    }
                    return true
                }
            }
        )

        init {
            scaleType = ScaleType.MATRIX
        }

        override fun setImageBitmap(bm: Bitmap?) {
            super.setImageBitmap(bm)
            post { fitToView() }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            fitToView()
        }

        private fun fitToView() {
            val d = drawable ?: return
            val vw = width.toFloat()
            val vh = height.toFloat()
            val dw = d.intrinsicWidth.toFloat()
            val dh = d.intrinsicHeight.toFloat()
            if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return
            imgMatrix.reset()
            baseScale = minOf(vw / dw, vh / dh)
            currentScale = 1f
            val dx = (vw - dw * baseScale) / 2f
            val dy = (vh - dh * baseScale) / 2f
            imgMatrix.postScale(baseScale, baseScale)
            imgMatrix.postTranslate(dx, dy)
            imageMatrix = imgMatrix
        }

        private fun clampTranslation() {
            val d = drawable ?: return
            val vw = width.toFloat()
            val vh = height.toFloat()
            val contentW = d.intrinsicWidth * baseScale * currentScale
            val contentH = d.intrinsicHeight * baseScale * currentScale
            imgMatrix.getValues(matrixVals)
            var tx = matrixVals[android.graphics.Matrix.MTRANS_X]
            var ty = matrixVals[android.graphics.Matrix.MTRANS_Y]
            tx = if (contentW <= vw) (vw - contentW) / 2f else tx.coerceIn(vw - contentW, 0f)
            ty = if (contentH <= vh) (vh - contentH) / 2f else ty.coerceIn(vh - contentH, 0f)
            matrixVals[android.graphics.Matrix.MTRANS_X] = tx
            matrixVals[android.graphics.Matrix.MTRANS_Y] = ty
            imgMatrix.setValues(matrixVals)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    savedMatrix.set(imgMatrix)
                    lastX = event.x
                    lastY = event.y
                    isDragging = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDragging && !scaleDetector.isInProgress && currentScale > 1.01f) {
                        val dx = event.x - lastX
                        val dy = event.y - lastY
                        imgMatrix.postTranslate(dx, dy)
                        clampTranslation()
                        imageMatrix = imgMatrix
                        lastX = event.x
                        lastY = event.y
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                }
            }
            return true
        }
    }

    private fun showFullScreenZoomableImageDialog(context: Context, imageBase64: String) {
        val dialog = android.app.Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val rootFrame = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#F2090B0F"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val zoomView = ZoomableImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val spinner = android.widget.ProgressBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val closeBtn = FrameLayout(context).apply {
            val sz = dp(context, 38)
            layoutParams = FrameLayout.LayoutParams(sz, sz, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(context, 16)
                marginEnd = dp(context, 16)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 8).toFloat()
                setColor(Color.parseColor("#CC1D212A"))
                setStroke(dp(context, 1), Color.parseColor("#3E485C"))
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Close image preview"
            setOnClickListener { dialog.dismiss() }
        }
        closeBtn.addView(ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(context, 18), dp(context, 18), Gravity.CENTER)
            setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_x)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F1F3F5"))
        })
        val hintTv = TextView(context).apply {
            text = "Pinch or double-tap to zoom"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#9AA3B2"))
            setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 6).toFloat()
                setColor(Color.parseColor("#AA16191F"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(context, 20)
            }
        }

        rootFrame.addView(zoomView)
        rootFrame.addView(spinner)
        rootFrame.addView(closeBtn)
        rootFrame.addView(hintTv)
        dialog.setContentView(rootFrame)

        val dm = context.resources.displayMetrics
        val maxDim = maxOf(dm.widthPixels, dm.heightPixels).coerceIn(1080, 2048)
        val fullCacheKey = "full_${imageBase64.length}_${imageBase64.hashCode()}_$maxDim"
        val cachedFull = imageBitmapCache.get(fullCacheKey)
        if (cachedFull != null && !cachedFull.isRecycled) {
            spinner.visibility = View.GONE
            zoomView.setImageBitmap(cachedFull)
        } else {
            val decodeJob = getImageDecodeScope().launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { decodeDownsampledBitmap(imageBase64, maxDim, maxDim) }.getOrNull()
                }
                if (bmp != null && !bmp.isRecycled) {
                    imageBitmapCache.put(fullCacheKey, bmp)
                    if (dialog.isShowing) {
                        spinner.visibility = View.GONE
                        zoomView.setImageBitmap(bmp)
                    }
                } else if (dialog.isShowing) {
                    spinner.visibility = View.GONE
                    Toast.makeText(context, "Unable to decode image", Toast.LENGTH_SHORT).show()
                }
            }
            dialog.setOnDismissListener { decodeJob.cancel() }
        }
        dialog.show()
    }

    private fun dp(context: Context, value: Int): Int {



        return TypedValue.applyDimension(



            TypedValue.COMPLEX_UNIT_DIP,



            value.toFloat(),



            context.resources.displayMetrics



        ).toInt()



    }
}

private class SpeedBadgePillSpan(
    private val bgColor: Int,
    private val borderColor: Int,
    private val textColor: Int,
    private val cornerPx: Float,
    private val padHPx: Float,
    private val strokePx: Float
) : ReplacementSpan() {
    private val rect = RectF()

    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?
    ): Int {
        val prevFakeBold = paint.isFakeBoldText
        paint.isFakeBoldText = true
        val w = paint.measureText(text, start, end)
        paint.isFakeBoldText = prevFakeBold
        if (fm != null) {
            val pfm = paint.fontMetricsInt
            fm.ascent = pfm.ascent
            fm.descent = pfm.descent
            fm.top = pfm.top
            fm.bottom = pfm.bottom
        }
        return (w + padHPx * 2f).toInt()
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint
    ) {
        val prevColor = paint.color
        val prevStyle = paint.style
        val prevStroke = paint.strokeWidth
        val prevBold = paint.isFakeBoldText

        paint.isFakeBoldText = true
        val textW = paint.measureText(text, start, end)
        val fm = paint.fontMetrics
        val boxTop = (y + fm.ascent - 2f).coerceAtLeast(top.toFloat())
        val boxBottom = (y + fm.descent + 2f).coerceAtMost(bottom.toFloat())
        rect.set(x, boxTop, x + textW + padHPx * 2f, boxBottom)

        paint.style = Paint.Style.FILL
        paint.color = bgColor
        canvas.drawRoundRect(rect, cornerPx, cornerPx, paint)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = strokePx
        paint.color = borderColor
        canvas.drawRoundRect(rect, cornerPx, cornerPx, paint)

        paint.style = Paint.Style.FILL
        paint.color = textColor
        canvas.drawText(text, start, end, x + padHPx, y.toFloat(), paint)

        paint.color = prevColor
        paint.style = prevStyle
        paint.strokeWidth = prevStroke
        paint.isFakeBoldText = prevBold
    }
}






