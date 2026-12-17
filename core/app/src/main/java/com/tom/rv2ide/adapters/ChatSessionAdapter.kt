/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *  Adapter for persistent AI chat conversations.
 */

package com.tom.rv2ide.adapters

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.chat.ChatConversation
import com.tom.rv2ide.artificial.transport.ChatRole
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatSessionAdapter(
    private val onSessionClick: (ChatConversation) -> Unit,
    private val onSessionRename: (ChatConversation) -> Unit,
    private val onSessionDelete: (ChatConversation) -> Unit,
    private val onSessionExport: (ChatConversation) -> Unit = {}
) : RecyclerView.Adapter<ChatSessionAdapter.SessionViewHolder>() {

    private val items = mutableListOf<ChatConversation>()
    private var activeConversationId: String? = null
    private val selectedConversationIds = mutableSetOf<String>()
    var isMultiSelectMode: Boolean = false
        private set
    var onSelectionChanged: ((count: Int) -> Unit)? = null
    var onSelectionModeToggled: ((active: Boolean) -> Unit)? = null

    private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("MMM d", Locale.getDefault())

    fun submitData(newItems: List<ChatConversation>, activeId: String?) {
        items.clear()
        items.addAll(newItems)
        activeConversationId = activeId
        // Prune any selected IDs that no longer exist
        val existingIds = items.map { it.id }.toSet()
        selectedConversationIds.retainAll(existingIds)
        notifyDataSetChanged()
    }

    fun setMultiSelectMode(enabled: Boolean) {
        if (isMultiSelectMode == enabled) return
        isMultiSelectMode = enabled
        if (!enabled) {
            selectedConversationIds.clear()
        }
        notifyDataSetChanged()
        onSelectionModeToggled?.invoke(enabled)
        onSelectionChanged?.invoke(selectedConversationIds.size)
    }

    fun selectAll() {
        if (!isMultiSelectMode) {
            isMultiSelectMode = true
            onSelectionModeToggled?.invoke(true)
        }
        selectedConversationIds.clear()
        selectedConversationIds.addAll(items.map { it.id })
        notifyDataSetChanged()
        onSelectionChanged?.invoke(selectedConversationIds.size)
    }

    fun clearSelection() {
        selectedConversationIds.clear()
        notifyDataSetChanged()
        onSelectionChanged?.invoke(0)
    }

    fun getSelectedIds(): Set<String> = selectedConversationIds.toSet()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SessionViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_chat_session, parent, false)
        return SessionViewHolder(view)
    }

    override fun onBindViewHolder(holder: SessionViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class SessionViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val card: MaterialCardView = itemView.findViewById(R.id.chatSessionCard)
        private val checkbox: com.google.android.material.checkbox.MaterialCheckBox? = itemView.findViewById(R.id.sessionCheckbox)
        private val icon: ImageView = itemView.findViewById(R.id.sessionIcon)
        private val titleText: TextView = itemView.findViewById(R.id.sessionTitleText)
        private val timeText: TextView = itemView.findViewById(R.id.sessionTimeText)
        private val activeBadge: TextView = itemView.findViewById(R.id.sessionActiveBadge)
        private val menuBtn: MaterialButton = itemView.findViewById(R.id.sessionMenuBtn)
        private val snippetText: TextView = itemView.findViewById(R.id.sessionSnippetText)
        private val turnBadge: TextView = itemView.findViewById(R.id.sessionTurnBadge)
        private val projectText: TextView = itemView.findViewById(R.id.sessionProjectText)

        fun bind(item: ChatConversation) {
            val context = itemView.context
            val isActive = item.id == activeConversationId
            val isRunning = try {
                com.tom.rv2ide.artificial.chat.ConversationSessionManager.getInstance(context).isSessionRunning(item.id)
            } catch (_: Throwable) { false }
            val isSelected = selectedConversationIds.contains(item.id)

            titleText.text = item.title.ifBlank { "Untitled Conversation" }
            timeText.text = formatTimestamp(item.updatedAt)

            // Selection Mode vs Normal Mode Styling (Obsidian 8dp Rounded Square)
            if (isMultiSelectMode) {
                checkbox?.visibility = View.VISIBLE
                checkbox?.isChecked = isSelected
                menuBtn.visibility = View.GONE
                activeBadge.visibility = View.GONE
                card.strokeColor = Color.parseColor(if (isSelected) "#6E8BFF" else "#282E3A")
                card.setCardBackgroundColor(Color.parseColor(if (isSelected) "#1A2238" else "#16191F"))
            } else {
                checkbox?.visibility = View.GONE
                menuBtn.visibility = View.VISIBLE
                if (isRunning) {
                    activeBadge.visibility = View.VISIBLE
                    activeBadge.text = "● Running"
                    activeBadge.setTextColor(Color.parseColor("#3FB950"))
                    card.strokeColor = Color.parseColor(if (isActive) "#3A4D8F" else "#234E2E")
                    card.setCardBackgroundColor(Color.parseColor(if (isActive) "#1A2238" else "#121C16"))
                } else if (isActive) {
                    activeBadge.visibility = View.VISIBLE
                    activeBadge.text = "Active"
                    activeBadge.setTextColor(Color.parseColor("#6E8BFF"))
                    card.strokeColor = Color.parseColor("#3A4D8F")
                    card.setCardBackgroundColor(Color.parseColor("#1A2238"))
                } else {
                    activeBadge.visibility = View.GONE
                    card.strokeColor = Color.parseColor("#282E3A")
                    card.setCardBackgroundColor(Color.parseColor("#16191F"))
                }
            }

            titleText.setTextColor(Color.parseColor("#F1F3F5"))
            timeText.setTextColor(Color.parseColor("#6B7280"))
            snippetText.setTextColor(Color.parseColor("#9AA3B2"))

            // Session Model Logo (Cached colorful VectorDrawable)
            val lastModelMsg = item.messages.findLast { !it.modelId.isNullOrBlank() || !it.providerId.isNullOrBlank() }
            if (lastModelMsg != null) {
                com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(
                    icon,
                    lastModelMsg.providerId,
                    lastModelMsg.modelId
                )
            } else {
                com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(icon, null, null)
            }

            // Message Snippet
            val lastAssistantMsg = item.messages.findLast { it.role == ChatRole.ASSISTANT && it.content.isNotBlank() }
            val lastUserMsg = item.messages.findLast { it.role == ChatRole.USER && it.content.isNotBlank() }
            val effectiveSnippet = when {
                lastAssistantMsg != null -> {
                    val raw = lastAssistantMsg.content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                    if (raw.length > 120) raw.take(117) + "..." else raw
                }
                lastUserMsg != null -> {
                    val raw = lastUserMsg.content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                    "User: " + if (raw.length > 120) raw.take(117) + "..." else raw
                }
                else -> "No messages yet"
            }
            snippetText.text = effectiveSnippet

            // Turn Badge
            val turnCount = item.messages.count { it.role == ChatRole.USER }
            val msgCount = item.messages.size
            turnBadge.text = if (turnCount > 0) "$turnCount turn${if (turnCount == 1) "" else "s"}" else "$msgCount msg"

            // Project badge
            val projName = if (item.projectPath.isNotBlank()) {
                File(item.projectPath).name
            } else {
                "Global"
            }
            projectText.text = projName

            // Checkbox and card click behavior
            checkbox?.setOnClickListener {
                toggleSelection(item.id)
            }

            card.setOnClickListener {
                if (isMultiSelectMode) {
                    toggleSelection(item.id)
                } else {
                    onSessionClick(item)
                }
            }

            card.setOnLongClickListener {
                if (!isMultiSelectMode) {
                    setMultiSelectMode(true)
                    selectedConversationIds.add(item.id)
                    notifyDataSetChanged()
                    onSelectionChanged?.invoke(selectedConversationIds.size)
                    true
                } else {
                    false
                }
            }

            // Overflow popup menu (Obsidian 8dp)
            menuBtn.setOnClickListener { anchor ->
                val themedCtx = androidx.appcompat.view.ContextThemeWrapper(context, R.style.ThemedPopupMenu)
                val popup = PopupMenu(themedCtx, anchor)
                popup.menu.add(0, 1, 0, "Rename Conversation")
                popup.menu.add(0, 2, 1, "Copy Transcript")
                popup.menu.add(0, 3, 2, "Export Transcript to TXT")
                popup.menu.add(0, 4, 3, "Delete Conversation")
                popup.setOnMenuItemClickListener { menuItem ->
                    when (menuItem.itemId) {
                        1 -> {
                            onSessionRename(item)
                            true
                        }
                        2 -> {
                            copyTranscriptToClipboard(context, item)
                            true
                        }
                        3 -> {
                            onSessionExport(item)
                            true
                        }
                        4 -> {
                            onSessionDelete(item)
                            true
                        }
                        else -> false
                    }
                }
                popup.show()
            }
        }

        private fun toggleSelection(id: String) {
            if (selectedConversationIds.contains(id)) {
                selectedConversationIds.remove(id)
            } else {
                selectedConversationIds.add(id)
            }
            notifyDataSetChanged()
            onSelectionChanged?.invoke(selectedConversationIds.size)
        }

        private fun formatTimestamp(timestamp: Long): String {
            val now = System.currentTimeMillis()
            val diff = now - timestamp
            return when {
                diff < 60_000L -> "Just now"
                diff < 3600_000L -> "${diff / 60_000L}m ago"
                DateUtils.isToday(timestamp) -> "Today, ${timeFormat.format(Date(timestamp))}"
                DateUtils.isToday(timestamp + DateUtils.DAY_IN_MILLIS) -> "Yesterday, ${timeFormat.format(Date(timestamp))}"
                else -> dateFormat.format(Date(timestamp))
            }
        }

        private fun copyTranscriptToClipboard(context: Context, item: ChatConversation) {
            val transcript = buildString {
                appendLine("# Conversation: ${item.title}")
                appendLine("Project: ${item.projectPath}")
                appendLine("Date: ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.updatedAt))}")
                appendLine()
                for (msg in item.messages) {
                    val role = if (msg.role == ChatRole.USER) "User" else "Assistant"
                    appendLine("## $role:")
                    appendLine(msg.content)
                    appendLine()
                }
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Chat Transcript", transcript))
        }
    }
}
