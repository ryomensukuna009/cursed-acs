/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *  Persistent AI Conversation History Fragment.
 */

package com.tom.rv2ide.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.tom.rv2ide.R
import com.tom.rv2ide.adapters.ChatSessionAdapter
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.chat.ChatConversation
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.fragments.sidebar.ArtificialFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AIHistoryFragment : Fragment() {

    private lateinit var aiAgent: AIAgentManager
    private val sessionManager by lazy { ConversationSessionManager.getInstance(requireContext()) }

    private lateinit var historyRecyclerView: RecyclerView
    private lateinit var emptyHistoryContainer: View
    private lateinit var historyHeaderTitle: TextView
    private lateinit var newChatHistoryBtn: MaterialButton
    private lateinit var startNewChatEmptyBtn: MaterialButton
    private var etHistorySearch: EditText? = null
    private var currentSearchQuery: String = ""

    private lateinit var chatSessionAdapter: ChatSessionAdapter

    private val currentProjectRoot: String
        get() {
            return try {
                val pr = com.tom.rv2ide.utils.ProjectHelper.getProjectRoot().absolutePath
                if (pr.isNotBlank()) pr else (com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.absolutePath ?: "")
            } catch (_: Throwable) {
                com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.absolutePath ?: ""
            }
        }

    private val sessionListener = object : ConversationSessionManager.SessionListener {
        override fun onConversationUpdated(conversation: ChatConversation) {
            activity?.runOnUiThread {
                if (isAdded && view != null) {
                    loadConversations()
                }
            }
        }
    }

    companion object {
        fun newInstance(aiAgent: AIAgentManager): AIHistoryFragment {
            return AIHistoryFragment().apply {
                this.aiAgent = aiAgent
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!::aiAgent.isInitialized) {
            aiAgent = AIAgentManager(requireContext())
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_ai_history, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        historyRecyclerView = view.findViewById(R.id.historyRecyclerView)
        emptyHistoryContainer = view.findViewById(R.id.emptyHistoryContainer)
        historyHeaderTitle = view.findViewById(R.id.historyHeaderTitle)
        newChatHistoryBtn = view.findViewById(R.id.newChatHistoryBtn)
        startNewChatEmptyBtn = view.findViewById(R.id.startNewChatEmptyBtn)
        etHistorySearch = view.findViewById(R.id.etHistorySearch)

        etHistorySearch?.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentSearchQuery = s?.toString()?.trim().orEmpty()
                loadConversations()
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })

        val btnBackToChat: View? = view.findViewById(R.id.btnBackToChat)
        val btnToggleSelect: MaterialButton = view.findViewById(R.id.btnToggleSelect)
        val selectionActionBar: View = view.findViewById(R.id.selectionActionBar)
        val btnCancelSelection: MaterialButton = view.findViewById(R.id.btnCancelSelection)
        val tvSelectionCount: TextView = view.findViewById(R.id.tvSelectionCount)
        val btnSelectAll: MaterialButton = view.findViewById(R.id.btnSelectAll)
        val btnBulkDelete: MaterialButton = view.findViewById(R.id.btnBulkDelete)

        btnBackToChat?.setOnClickListener {
            (parentFragment as? ArtificialFragment)?.selectTab(0)
        }

        chatSessionAdapter = ChatSessionAdapter(
            onSessionClick = { conversation ->
                openConversation(conversation)
            },
            onSessionRename = { conversation ->
                showRenameDialog(conversation)
            },
            onSessionDelete = { conversation ->
                showDeleteDialog(conversation)
            },
            onSessionExport = { conversation ->
                exportTranscript(conversation)
            }
        )

        chatSessionAdapter.onSelectionModeToggled = { active ->
            selectionActionBar.visibility = if (active) View.VISIBLE else View.GONE
            btnBackToChat?.visibility = if (active) View.GONE else View.VISIBLE
            historyHeaderTitle.visibility = if (active) View.GONE else View.VISIBLE
            newChatHistoryBtn.visibility = if (active) View.GONE else View.VISIBLE
            btnToggleSelect.visibility = if (active) View.GONE else View.VISIBLE
        }

        chatSessionAdapter.onSelectionChanged = { count ->
            tvSelectionCount.text = "$count selected"
            btnBulkDelete.isEnabled = count > 0
        }

        btnToggleSelect.setOnClickListener {
            chatSessionAdapter.setMultiSelectMode(!chatSessionAdapter.isMultiSelectMode)
        }

        btnCancelSelection.setOnClickListener {
            chatSessionAdapter.setMultiSelectMode(false)
        }

        btnSelectAll.setOnClickListener {
            chatSessionAdapter.selectAll()
        }

        btnBulkDelete.setOnClickListener {
            val selectedIds = chatSessionAdapter.getSelectedIds()
            if (selectedIds.isEmpty()) return@setOnClickListener

            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Delete Selected Chats")
                .setMessage("Are you sure you want to delete ${selectedIds.size} selected conversation(s)? This action cannot be undone.")
                .setPositiveButton("Delete (${selectedIds.size})") { _, _ ->
                    sessionManager.deleteConversations(selectedIds, currentProjectRoot)
                    chatSessionAdapter.setMultiSelectMode(false)
                    loadConversations()
                    view?.let {
                        Snackbar.make(it, "Deleted ${selectedIds.size} conversations", Snackbar.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        historyRecyclerView.apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = chatSessionAdapter
        }

        newChatHistoryBtn.setOnClickListener {
            startNewChat()
        }

        startNewChatEmptyBtn.setOnClickListener {
            startNewChat()
        }

        sessionManager.addListener(sessionListener)
        loadConversations()
    }

    override fun onResume() {
        super.onResume()
        loadConversations()
    }

    override fun onDestroyView() {
        sessionManager.removeListener(sessionListener)
        super.onDestroyView()
    }

    private fun loadConversations() {
        val projectPath = currentProjectRoot
        val allConversations = sessionManager.listConversations(projectPath)
        val q = currentSearchQuery.lowercase()
        val conversations = if (q.isEmpty()) {
            allConversations
        } else {
            allConversations.filter { conv ->
                conv.title.lowercase().contains(q) ||
                    conv.messages.any { it.content.lowercase().contains(q) }
            }
        }
        val activeId = sessionManager.getActiveConversation(projectPath).id

        historyHeaderTitle.text = "Chat Sessions (${conversations.size})"

        val isEmpty = conversations.isEmpty()
        historyRecyclerView.visibility = if (isEmpty) View.GONE else View.VISIBLE
        emptyHistoryContainer.visibility = if (isEmpty) View.VISIBLE else View.GONE

        chatSessionAdapter.submitData(conversations, activeId)
    }

    private fun openConversation(conversation: ChatConversation) {
        sessionManager.switchConversation(conversation.id, currentProjectRoot)
        loadConversations()
        (parentFragment as? ArtificialFragment)?.selectTab(0)
    }

    private fun startNewChat() {
        sessionManager.startNewConversation(currentProjectRoot)
        loadConversations()
        (parentFragment as? ArtificialFragment)?.selectTab(0)
    }

    private fun showRenameDialog(conversation: ChatConversation) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx, "Rename Conversation", null
        ) { dialog?.dismiss() })

        val input = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx, "Conversation Title", conversation.title
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        shell.addView(input)

        val btnAiSuggest = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "AI Suggest Title", indigo = true, heightDp = 34
        ) {}
        btnAiSuggest.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(34)).apply {
            topMargin = px(8)
        }
        btnAiSuggest.setOnClickListener {
            btnAiSuggest.isEnabled = false
            btnAiSuggest.text = "Thinking..."
            viewLifecycleOwner.lifecycleScope.launch {
                val suggested = withContext(Dispatchers.IO) {
                    com.tom.rv2ide.artificial.chat.SmartTitleGenerator.generateAiTitleWithFallback(conversation, aiAgent)
                }
                if (suggested.isNotBlank()) {
                    input.setText(suggested)
                    input.setSelection(suggested.length)
                }
                btnAiSuggest.isEnabled = true
                btnAiSuggest.text = "AI Suggest Title"
            }
        }
        shell.addView(btnAiSuggest)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
            dialog?.dismiss()
        }
        cancelBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        val saveBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save", primary = true) {
            val newTitle = input.text?.toString()?.trim().orEmpty()
            if (newTitle.isNotEmpty()) {
                sessionManager.renameConversation(conversation.id, newTitle)
                loadConversations()
            }
            dialog?.dismiss()
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        shell.addView(btnRow)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(
            ctx, shell, 0.90f, softInputAdjustResize = true
        )
    }

    private fun showDeleteDialog(conversation: ChatConversation) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Delete Conversation?",
            "Permanently deletes '${conversation.title}'"
        ) { dialog?.dismiss() })

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(16) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
            dialog?.dismiss()
        }
        cancelBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        val delBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Delete", danger = true) {
            dialog?.dismiss()
            sessionManager.deleteConversation(conversation.id, currentProjectRoot)
            loadConversations()
            view?.let {
                Snackbar.make(it, "Conversation deleted", Snackbar.LENGTH_SHORT).show()
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(delBtn)
        shell.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.88f)
    }

    private fun exportTranscript(conversation: ChatConversation) {
        val projectRootFile = if (currentProjectRoot.isNotBlank()) java.io.File(currentProjectRoot) else null
        val exportedFile = sessionManager.exportConversationToTxt(conversation, projectRootFile)
        if (exportedFile != null && exportedFile.exists()) {
            view?.let {
                Snackbar.make(it, "Exported transcript to: ${exportedFile.name}", Snackbar.LENGTH_LONG)
                    .setAction("Dismiss") {}
                    .show()
            }
        } else {
            view?.let {
                Snackbar.make(it, "Failed to export transcript (project root not found)", Snackbar.LENGTH_SHORT).show()
            }
        }
    }
}