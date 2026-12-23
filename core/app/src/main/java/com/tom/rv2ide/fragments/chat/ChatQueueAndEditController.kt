package com.tom.rv2ide.fragments.chat

import android.content.Context
import android.content.Intent
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.chat.AgentEngineType
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.chat.MessageQueueManager
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.artificial.hermes.AcpAgentClient
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.handlers.AIRequestHandler
import com.tom.rv2ide.ui.ChatComposerEditText

/**
 * Self-contained UI controller for:
 * - Persistent follow-up queue strip (expand, **Edit**, **Interrupt/Send Now** ⚡, **Remove**, **Clear**)
 * - Composer `+↑ Queue` and `⚡ Steer` (Antigravity-style live interrupt/steering for CURSED + Hermes)
 * - Pencil-to-chatbox inline `editingMessageBanner` draft-restore flow
 *
 * Call [release] in `Fragment.onDestroyView()` to avoid holding view/context references.
 */
internal class ChatQueueAndEditController(
    private val aiRequestHandler: AIRequestHandler,
    private val sessionManager: ConversationSessionManager,
    private val activeSessionIdProvider: () -> String,
    private val userRootProjectProvider: () -> String,
    private val explicitWebSearchProvider: () -> Boolean,
    private val onSetRestoringDraft: (Boolean) -> Unit,
    private val onHideSlashPopup: () -> Unit,
    private val onApplyComposerState: (Boolean) -> Unit,
    private val onShowSnackbar: (String) -> Unit,
    private val onScrollToLatest: () -> Unit,
    private val onResetUserScrolledUp: () -> Unit,
    private val onMaybeRequestNotifPermission: () -> Unit,
    private val onExecuteWithMentions: (
        item: ChatMessageItem,
        edited: String,
        preservedImg: String?,
        preservedMime: String?,
        preservedMentions: List<com.tom.rv2ide.artificial.chat.AttachedMentionRef>
    ) -> Unit
) {
    private var promptInput: ChatComposerEditText? = null
    private var btnSteerQueue: TextView? = null
    private var btnSteerInterrupt: TextView? = null
    private var steeringQueueBanner: LinearLayout? = null
    private var tvSteeringQueueText: TextView? = null
    private var btnCancelQueuedSteer: View? = null

    private var persistentQueueStrip: LinearLayout? = null
    private var persistentQueueHeader: View? = null
    private var tvPersistentQueueCount: TextView? = null
    private var tvPersistentQueuePreview: TextView? = null
    private var tvPersistentQueueExpandHint: TextView? = null
    private var btnPersistentQueueClear: View? = null
    private var btnPersistentQueueRemoveNext: View? = null
    private var persistentQueueItemsContainer: LinearLayout? = null
    private var isPersistentQueueExpanded: Boolean = false

    private var editingMessageBanner: View? = null
    private var tvEditingMessagePreview: TextView? = null
    private var btnCancelEditMessage: View? = null
    var editingTargetMessage: ChatMessageItem? = null
        private set
    private var savedDraftBeforeEdit: String? = null

    private var activeQueueEditDialog: AlertDialog? = null

    fun bindViews(root: View, composerInput: ChatComposerEditText) {
        promptInput = composerInput
        btnSteerQueue = root.findViewById(R.id.btnSteerQueue)
        btnSteerInterrupt = root.findViewById(R.id.btnSteerInterrupt)
        steeringQueueBanner = root.findViewById(R.id.steeringQueueBanner)
        tvSteeringQueueText = root.findViewById(R.id.tvSteeringQueueText)
        btnCancelQueuedSteer = root.findViewById(R.id.btnCancelQueuedSteer)

        persistentQueueStrip = root.findViewById(R.id.persistentQueueStrip)
        persistentQueueHeader = root.findViewById(R.id.persistentQueueHeader)
        tvPersistentQueueCount = root.findViewById(R.id.tvPersistentQueueCount)
        tvPersistentQueuePreview = root.findViewById(R.id.tvPersistentQueuePreview)
        tvPersistentQueueExpandHint = root.findViewById(R.id.tvPersistentQueueExpandHint)
        btnPersistentQueueClear = root.findViewById(R.id.btnPersistentQueueClear)
        btnPersistentQueueRemoveNext = root.findViewById(R.id.btnPersistentQueueRemoveNext)
        persistentQueueItemsContainer = root.findViewById(R.id.persistentQueueItemsContainer)

        editingMessageBanner = root.findViewById(R.id.editingMessageBanner)
        tvEditingMessagePreview = root.findViewById(R.id.tvEditingMessagePreview)
        btnCancelEditMessage = root.findViewById(R.id.btnCancelEditMessage)

        btnSteerQueue?.setOnClickListener { enqueuePromptFromComposer() }
        btnSteerInterrupt?.setOnClickListener { interruptAndSendFromComposer() }

        persistentQueueHeader?.setOnClickListener {
            val sid = activeSessionIdProvider()
            val items = aiRequestHandler.getQueuedPrompts(sid)
            if (items.isEmpty()) return@setOnClickListener
            isPersistentQueueExpanded = !isPersistentQueueExpanded
            renderPersistentQueueStrip(items)
        }
        btnPersistentQueueRemoveNext?.setOnClickListener {
            aiRequestHandler.removeQueuedPromptAt(0, activeSessionIdProvider())
        }
        btnPersistentQueueClear?.setOnClickListener {
            isPersistentQueueExpanded = false
            aiRequestHandler.clearQueuedPrompts(activeSessionIdProvider())
        }
        btnCancelQueuedSteer?.setOnClickListener {
            aiRequestHandler.clearSteeringQueue()
        }
        btnCancelEditMessage?.setOnClickListener {
            exitInlineEditMode(restoreDraft = true)
        }
    }

    fun updateSteeringBanner(queued: List<String>) {
        if (queued.isEmpty()) {
            steeringQueueBanner?.visibility = View.GONE
        } else {
            val preview = queued.last()
            tvSteeringQueueText?.text = if (queued.size == 1) {
                "Queued for next step: \"$preview\""
            } else {
                "Queued (${queued.size}): \"$preview\""
            }
            steeringQueueBanner?.visibility = View.VISIBLE
        }
    }

    fun updateComposerQueueButtons(isRunning: Boolean, hasTextInput: Boolean) {
        val sid = activeSessionIdProvider()
        val queuedCount = if (sid.isNotBlank()) aiRequestHandler.getQueuedPrompts(sid).size else 0
        val showSteer = isRunning && hasTextInput
        val showQueue = (isRunning && hasTextInput) || (!hasTextInput && queuedCount > 0)
        btnSteerInterrupt?.visibility = if (showSteer) View.VISIBLE else View.GONE
        btnSteerQueue?.apply {
            visibility = if (showQueue) View.VISIBLE else View.GONE
            text = if (hasTextInput) {
                if (queuedCount > 0) "+ Queue ($queuedCount)" else "+ Queue"
            } else {
                "Queue ($queuedCount)"
            }
        }
    }

    fun enqueuePromptFromComposer() {
        val input = promptInput ?: return
        val text = input.text?.toString()?.trim().orEmpty()
        val sid = activeSessionIdProvider().takeIf { it.isNotBlank() } ?: return
        if (text.isEmpty()) {
            val existing = aiRequestHandler.getQueuedPrompts(sid)
            if (existing.isNotEmpty()) {
                isPersistentQueueExpanded = !isPersistentQueueExpanded
                renderPersistentQueueStrip(existing)
            }
            return
        }
        val added = aiRequestHandler.enqueuePrompt(text, sid)
        if (!added) {
            onShowSnackbar("Queue is full (max ${MessageQueueManager.MAX_QUEUE_PER_SESSION} items)")
            return
        }
        clearComposerDraft(input)
        onApplyComposerState(aiRequestHandler.isSessionGenerating(sid))
    }

    fun interruptAndSendFromComposer() {
        val input = promptInput ?: return
        val text = input.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val sid = activeSessionIdProvider().takeIf { it.isNotBlank() } ?: return
        clearComposerDraft(input)
        onResetUserScrolledUp()
        onMaybeRequestNotifPermission()
        aiRequestHandler.interruptAndSendNow(
            text = text,
            sessionId = sid,
            explicitWebSearch = explicitWebSearchProvider()
        )
        onScrollToLatest()
        onShowSnackbar("Interrupted & sent steering prompt")
    }

    fun renderPersistentQueueStrip(items: List<String>) {
        val strip = persistentQueueStrip ?: return
        if (items.isEmpty()) {
            isPersistentQueueExpanded = false
            strip.visibility = View.GONE
            persistentQueueItemsContainer?.visibility = View.GONE
            persistentQueueItemsContainer?.removeAllViews()
            return
        }
        strip.visibility = View.VISIBLE
        tvPersistentQueueCount?.text = "Queued (${items.size})"
        tvPersistentQueuePreview?.text = items.first()
        tvPersistentQueueExpandHint?.visibility = View.VISIBLE
        tvPersistentQueueExpandHint?.text = if (isPersistentQueueExpanded) "▴" else "▾"

        val container = persistentQueueItemsContainer ?: return
        if (!isPersistentQueueExpanded) {
            container.visibility = View.GONE
            container.removeAllViews()
            return
        }
        val ctx = strip.context ?: return
        val d = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val sid = activeSessionIdProvider().takeIf { it.isNotBlank() } ?: return

        container.removeAllViews()
        container.visibility = View.VISIBLE
        items.forEachIndexed { idx, itemText ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(4), 0, px(4))
            }
            val label = TextView(ctx).apply {
                text = "${idx + 1}. $itemText"
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(ctx, R.color.ai_text_secondary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                isFocusable = true
                setOnClickListener { showEditQueuedMessageDialog(ctx, sid, idx, itemText) }
            }
            val editBtn = makeQueueActionChip(ctx, "Edit", R.color.ai_text_secondary, d) {
                showEditQueuedMessageDialog(ctx, sid, idx, itemText)
            }
            val sendNowBtn = makeQueueActionChip(ctx, "⚡", R.color.ai_accent_indigo, d) {
                val removed = aiRequestHandler.removeQueuedPromptAt(idx, sid) ?: return@makeQueueActionChip
                onResetUserScrolledUp()
                onMaybeRequestNotifPermission()
                aiRequestHandler.interruptAndSendNow(
                    text = removed,
                    sessionId = sid,
                    explicitWebSearch = explicitWebSearchProvider()
                )
                onScrollToLatest()
                onShowSnackbar("Interrupted & sent queued message")
            }
            val delBtn = makeQueueActionChip(ctx, "✕", R.color.ai_text_muted, d) {
                aiRequestHandler.removeQueuedPromptAt(idx, sid)
            }
            row.addView(label)
            row.addView(editBtn)
            row.addView(sendNowBtn)
            row.addView(delBtn)
            container.addView(row)
        }
    }

    private fun makeQueueActionChip(
        ctx: Context,
        label: String,
        colorRes: Int,
        density: Float,
        onClick: () -> Unit
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 10.5f
        setTextColor(ContextCompat.getColor(ctx, colorRes))
        setPadding((6 * density).toInt(), (2 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = (4 * density).toInt() }
        background = ContextCompat.getDrawable(ctx, R.drawable.bg_ai_icon_flat_6dp)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    private fun showEditQueuedMessageDialog(ctx: Context, sessionId: String, index: Int, currentText: String) {
        activeQueueEditDialog?.dismiss()
        var dlg: AlertDialog? = null
        val shell = ObsidianDialogHelper.createDialogShell(ctx, 14)
        shell.addView(
            ObsidianDialogHelper.createHeader(
                ctx = ctx,
                title = "Edit Queued Message #${index + 1}",
                subtitle = "Updates in place without losing queue order",
                onClose = { dlg?.dismiss() }
            )
        )
        val input = ObsidianDialogHelper.createInput(
            ctx = ctx,
            hintText = "Edit queued prompt...",
            initialText = currentText,
            minLines = 2,
            maxLines = 8
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ObsidianDialogHelper.dp(ctx, 10) }
        }
        shell.addView(input)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ObsidianDialogHelper.dp(ctx, 12) }
        }
        btnRow.addView(ObsidianDialogHelper.createButton(ctx, "Send Now ⚡", primary = false, heightDp = 34) {
            val edited = input.text?.toString()?.trim().orEmpty()
            if (edited.isEmpty()) {
                onShowSnackbar("Message cannot be empty")
                return@createButton
            }
            dlg?.dismiss()
            aiRequestHandler.removeQueuedPromptAt(index, sessionId)
            onResetUserScrolledUp()
            onMaybeRequestNotifPermission()
            aiRequestHandler.interruptAndSendNow(
                text = edited,
                sessionId = sessionId,
                explicitWebSearch = explicitWebSearchProvider()
            )
            onScrollToLatest()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ObsidianDialogHelper.dp(ctx, 34)
            ).apply { marginEnd = ObsidianDialogHelper.dp(ctx, 8) }
        })
        btnRow.addView(ObsidianDialogHelper.createButton(ctx, "Save", primary = true, heightDp = 34) {
            val edited = input.text?.toString()?.trim().orEmpty()
            if (edited.isEmpty()) {
                onShowSnackbar("Message cannot be empty")
                return@createButton
            }
            val ok = aiRequestHandler.updateQueuedPromptAt(index, edited, sessionId)
            dlg?.dismiss()
            if (ok) onShowSnackbar("Queued message updated")
        })
        shell.addView(btnRow)
        dlg = ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
        activeQueueEditDialog = dlg
    }

    fun enterInlineEdit(item: ChatMessageItem) {
        val input = promptInput ?: return
        if (editingTargetMessage == null) {
            savedDraftBeforeEdit = input.text?.toString().orEmpty()
        }
        editingTargetMessage = item
        tvEditingMessagePreview?.text = if (!item.imageBase64.isNullOrBlank()) {
            "Editing message (image attached)"
        } else {
            "Editing message"
        }
        editingMessageBanner?.visibility = View.VISIBLE

        onSetRestoringDraft(true)
        input.setText(item.content)
        input.setSelection(input.text?.length ?: 0)
        onSetRestoringDraft(false)
        input.requestFocus()
        onApplyComposerState(aiRequestHandler.isGenerating())
        val imm = input.context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        input.post { imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
    }

    fun exitInlineEditMode(restoreDraft: Boolean) {
        val prevDraft = savedDraftBeforeEdit
        editingTargetMessage = null
        savedDraftBeforeEdit = null
        editingMessageBanner?.visibility = View.GONE
        val input = promptInput
        if (restoreDraft && input != null) {
            onSetRestoringDraft(true)
            input.setText(prevDraft.orEmpty())
            input.setSelection(input.text?.length ?: 0)
            onSetRestoringDraft(false)
        }
        onApplyComposerState(aiRequestHandler.isGenerating())
    }

    fun commitInlineEditAndResend(item: ChatMessageItem, edited: String) {
        exitInlineEditMode(restoreDraft = false)
        onHideSlashPopup()
        promptInput?.let { clearComposerDraft(it) }

        if (aiRequestHandler.isGenerating()) {
            ActionPolicyGate.cancelHold()
            aiRequestHandler.cancel()
        }
        aiRequestHandler.clearSteeringQueue()

        val sid = activeSessionIdProvider()
        when (sessionManager.getConversationEngine(sid)) {
            AgentEngineType.HERMES -> {
                Thread({ runCatching { AcpAgentClient.shutdownDaemon() } }, "hermes-rebranch").apply {
                    isDaemon = true
                    start()
                }
            }
            AgentEngineType.OPENCODE -> {
                promptInput?.context?.applicationContext?.let { ctx ->
                    Thread({ runCatching { com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx).stopDaemon() } }, "opencode-rebranch").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
            else -> {}
        }

        val removedItem = sessionManager.truncateConversationFromMessage(item.id, userRootProjectProvider())
        val preservedImg = removedItem?.imageBase64 ?: item.imageBase64
        val preservedMime = removedItem?.imageMimeType ?: item.imageMimeType
        val preservedMentions = removedItem?.attachedMentions ?: item.attachedMentions
        onResetUserScrolledUp()
        onMaybeRequestNotifPermission()

        if (preservedMentions.isEmpty()) {
            aiRequestHandler.execute(
                userRequest = edited,
                explicitWebSearch = explicitWebSearchProvider(),
                appendUserTurn = true,
                imageBase64 = preservedImg,
                imageMimeType = preservedMime
            )
            onScrollToLatest()
        } else {
            onExecuteWithMentions(item, edited, preservedImg, preservedMime, preservedMentions)
        }
    }

    private fun clearComposerDraft(input: ChatComposerEditText) {
        onSetRestoringDraft(true)
        input.text?.clear()
        onSetRestoringDraft(false)
        sessionManager.saveDraftText("", userRootProjectProvider())
    }

    fun release() {
        activeQueueEditDialog?.dismiss()
        activeQueueEditDialog = null
        promptInput = null
        btnSteerQueue = null
        btnSteerInterrupt = null
        steeringQueueBanner = null
        tvSteeringQueueText = null
        btnCancelQueuedSteer = null
        persistentQueueStrip = null
        persistentQueueHeader = null
        tvPersistentQueueCount = null
        tvPersistentQueuePreview = null
        tvPersistentQueueExpandHint = null
        btnPersistentQueueClear = null
        btnPersistentQueueRemoveNext = null
        persistentQueueItemsContainer = null
        editingMessageBanner = null
        tvEditingMessagePreview = null
        btnCancelEditMessage = null
        editingTargetMessage = null
        savedDraftBeforeEdit = null
    }
}
