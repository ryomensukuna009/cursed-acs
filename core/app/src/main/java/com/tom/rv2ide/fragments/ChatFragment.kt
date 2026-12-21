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



package com.tom.rv2ide.fragments



import android.content.Context
import android.widget.ImageView

import android.graphics.Color

import android.util.TypedValue

import android.content.Intent

import android.content.SharedPreferences

import android.net.Uri

import android.os.Bundle

import android.text.Editable

import android.text.TextWatcher

import android.view.LayoutInflater

import android.view.View

import android.view.ViewGroup

import android.view.inputmethod.InputMethodManager

import android.widget.EditText

import android.widget.LinearLayout

import android.widget.TextView

import android.graphics.Typeface

import android.view.Gravity

import android.widget.FrameLayout

import android.widget.ScrollView

import com.google.android.material.card.MaterialCardView

import androidx.activity.OnBackPressedCallback

import androidx.core.view.ViewCompat

import androidx.core.view.WindowCompat

import androidx.core.view.WindowInsetsAnimationCompat

import androidx.core.view.WindowInsetsCompat

import androidx.fragment.app.Fragment

import androidx.lifecycle.lifecycleScope

import androidx.recyclerview.widget.LinearLayoutManager

import androidx.recyclerview.widget.RecyclerView

import com.google.android.material.button.MaterialButton

import com.google.android.material.dialog.MaterialAlertDialogBuilder

import com.google.android.material.progressindicator.CircularProgressIndicator

import com.google.android.material.snackbar.Snackbar

import com.google.android.material.textfield.TextInputEditText

import com.google.android.material.textfield.TextInputLayout

import com.google.android.material.textview.MaterialTextView

import com.tom.rv2ide.R

import com.tom.rv2ide.activities.editor.EditorHandlerActivity

import com.tom.rv2ide.adapters.ChatMessageAdapter

import com.tom.rv2ide.adapters.FileModificationAdapter

import com.tom.rv2ide.artificial.agents.AIAgentManager

import com.tom.rv2ide.artificial.agents.Agents

import com.tom.rv2ide.artificial.chat.ChatConversation

import com.tom.rv2ide.artificial.chat.ChatMessageItem

import com.tom.rv2ide.artificial.chat.ConversationSessionManager

import com.tom.rv2ide.artificial.chat.FileTypeIconHelper

import com.tom.rv2ide.artificial.dialogs.ProviderProfileDialogs

import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.ProviderConnectionStatus
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager

import com.tom.rv2ide.artificial.providers.TriStateCapability

import com.tom.rv2ide.artificial.tools.WebSearchManager

import com.tom.rv2ide.artificial.tools.WebSearchStatus

import com.tom.rv2ide.artificial.transport.CitationItem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

import com.tom.rv2ide.handlers.AIRequestHandler

import com.tom.rv2ide.managers.CodeCompletionManager

import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.ui.ChatComposerEditText

import com.tom.rv2ide.utils.ProjectHelper.getProjectRoot

import java.io.File

import java.text.SimpleDateFormat

import java.util.Date

import java.util.Locale

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.Job

import kotlinx.coroutines.delay

import kotlinx.coroutines.launch

import kotlinx.coroutines.withContext



class ChatFragment : Fragment() {



    private lateinit var aiAgent: AIAgentManager

    private var currentPendingImageBase64: String? = null
    private var currentPendingImageMime: String? = null
    private var currentAttachedFile: File? = null
    private var attachedFileContainer: View? = null
    private var attachedFileIcon: ImageView? = null
    private var attachedFileName: TextView? = null
    private var btnRemoveAttachedFile: View? = null

    private val pickImageLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        if (uri != null) {
            handleImagePicked(uri)
        }
    }

    private val pickAnyFileLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        if (uri != null) {
            handleGenericFilePicked(uri)
        }
    }

    private var pendingRuleImportCallback: ((String, String) -> Unit)? = null

    private val openRuleDocumentLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: android.net.Uri? ->
        val cb = pendingRuleImportCallback
        pendingRuleImportCallback = null
        if (uri == null || cb == null) return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val result = try {
                var displayName = "imported_rules.md"
                ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            displayName = cursor.getString(idx)?.takeIf { it.isNotBlank() } ?: displayName
                        }
                    }
                }
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                Pair(text, displayName)
            } catch (_: Throwable) {
                null
            }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                if (result == null) {
                    showSnackbar("Failed to read selected rule file")
                } else {
                    cb.invoke(result.first, result.second)
                }
            }
        }
    }

    private val requestNotificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Foreground service gracefully handles denied POST_NOTIFICATIONS without crashing
    }

    private var composerCard: LinearLayout? = null
    private var attachmentStrip: LinearLayout? = null
    private var btnChatHistory: View? = null
    private var btnChatSettings: View? = null
    private var starterExplainBtn: View? = null

    private lateinit var promptInput: ChatComposerEditText

    private lateinit var activeModelChipBtn: View
    private var ivActiveModelLogo: ImageView? = null
    private lateinit var tvActiveModelName: TextView
    private var agentSwitcherPill: LinearLayout? = null
    private var tvAgentCursedOption: TextView? = null
    private var tvAgentHermesOption: TextView? = null

    private lateinit var webSearchToggleBtn: View
    private lateinit var ivWebSearchIcon: ImageView

    private lateinit var newChatBtn: View

    private lateinit var chatOverflowMenuBtn: View

    private lateinit var conversationTitleText: MaterialTextView

    private lateinit var modeSwitcherChipBtn: View
    private lateinit var modeStatusDot: View
    private lateinit var tvModeName: TextView

    private lateinit var liveTokenBadge: MaterialTextView

    private lateinit var chatRecyclerView: RecyclerView

    private lateinit var emptyStateContainer: LinearLayout

    private lateinit var starterInspectBtn: View

    private lateinit var starterFixErrorsBtn: View

    private lateinit var jumpToLatestBtn: View

    private lateinit var composerContainer: LinearLayout

    private lateinit var btnReasoningEffort: View
    private lateinit var tvReasoningName: TextView

    private lateinit var toolStatusBanner: MaterialTextView

    private lateinit var btnComposerAttach: View
    private lateinit var btnComposerSend: View
    private lateinit var ivComposerSendIcon: ImageView
    private var btnSteerQueue: TextView? = null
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
    private var editingTargetMessage: ChatMessageItem? = null
    private var savedDraftBeforeEdit: String? = null

    private var slashAutocompletePopup: View? = null
    private var slashCommandRecyclerView: RecyclerView? = null
    private var tvSlashPopupHeader: TextView? = null
    private var etMentionSearch: android.widget.EditText? = null
    private var btnBrowseAllMentionFiles: View? = null
    private var isMentionPopupShowing = false
    private var activeSkillChipRow: View? = null
    private var tvArmedSkillName: TextView? = null
    private var btnClearArmedSkill: View? = null
    private var armedSkillRecord: com.tom.rv2ide.artificial.skills.SkillRecord? = null
    private var slashCommandAdapter: SlashCommandAdapter? = null

    private var mentionChipsScroll: View? = null
    private var mentionChipsContainer: LinearLayout? = null
    private var backupFailoverBanner: View? = null
    private var tvBackupFailoverText: TextView? = null
    private var btnBackupContinue: View? = null
    private var btnBackupDismiss: View? = null
    private var pendingBackupFailover: Triple<String, String, String>? = null

    private enum class MentionKind { ACTIVE, ERRORS, LOGCAT, FILE }

    private data class MentionChip(
        val id: String,
        val kind: MentionKind,
        val label: String,
        val relativePath: String? = null
    )

    private val attachedMentions = mutableListOf<MentionChip>()

    private lateinit var progressIndicator: CircularProgressIndicator

    private lateinit var holdRequestBanner: LinearLayout

    private lateinit var btnResumeHeldRequest: View

    private lateinit var chatMessageAdapter: ChatMessageAdapter



    private lateinit var codeCompletionManager: CodeCompletionManager

    private lateinit var aiRequestHandler: AIRequestHandler



    private val registryManager by lazy { ProviderRegistryManager.getInstance(requireContext()) }

    private val webSearchManager by lazy { WebSearchManager(requireContext()) }

    private val agentsHelper by lazy { Agents(requireContext()) }

    private val sessionManager by lazy { ConversationSessionManager.getInstance(requireContext()) }



    private var explicitWebSearchActive = false

    private var userScrolledUp = false

    private var isUserDragging = false

    private var isRestoringDraft = false

    private var baseComposerBottomPadding = 0

    private var lastKnownActivityStyle: String? = null



    private var typingJob: Job? = null

    private var fileMonitorJob: Job? = null

    private var completionStateMonitorJob: Job? = null

    private var lastMonitoredFile: File? = null

    private var isSettingUpCompletion = false

    @Volatile
    private var indexedProjectBasenames: Set<String> = emptySet()

    @Volatile
    private var indexedProjectRelativePaths: Set<String> = emptySet()

    private fun refreshProjectFileIndexAsync() {
        val rootPath = userRootProject.takeIf { it.isNotBlank() } ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val root = File(rootPath)
                if (!root.exists() || !root.isDirectory) return@launch
                val basenames = HashSet<String>(1024)
                val relPaths = LinkedHashSet<String>(1024)
                val rootAbs = root.absolutePath.trimEnd('/', '\\')
                val skippedDirs = setOf(
                    ".git", ".gradle", "build", ".idea", "captures", ".cxx", ".externalNativeBuild"
                )
                val binaryExts = setOf(
                    "so", "apk", "aab", "png", "jpg", "jpeg", "webp", "gif", "ico",
                    "o", "a", "dex", "odex", "vdex", "art", "class", "jar",
                    "zip", "tar", "gz", "xz", "7z", "ttf", "otf", "woff", "woff2",
                    "mp3", "mp4", "wav", "ogg", "bin", "dat", "db", "lock", "exe", "dll", "dylib"
                )
                root.walkTopDown()
                    .onEnter { dir ->
                        val name = dir.name
                        if (skippedDirs.contains(name)) return@onEnter false
                        val normPath = dir.absolutePath.replace('\\', '/')
                        !normPath.contains("/obj/local")
                    }
                    .forEach { f ->
                        if (f.isFile) {
                            val ext = f.extension.lowercase(Locale.ROOT)
                            if (!binaryExts.contains(ext)) {
                                basenames.add(f.name)
                                val rel = f.absolutePath.removePrefix(rootAbs).trimStart('/', '\\').replace('\\', '/')
                                if (rel.isNotEmpty()) relPaths.add(rel)
                            }
                        }
                    }
                indexedProjectBasenames = basenames
                indexedProjectRelativePaths = relPaths.sorted().toCollection(LinkedHashSet())
            } catch (_: Throwable) {
            }
        }
    }

    private fun isKnownProjectFile(cleanPath: String): Boolean {
        val norm = cleanPath.replace('\\', '/').trimStart('/')
        if (norm.isEmpty()) return false
        val relSet = indexedProjectRelativePaths
        if (relSet.isEmpty()) return true
        if (relSet.contains(norm)) return true
        val base = File(norm).name
        if (indexedProjectBasenames.contains(base)) return true
        return relSet.any { it.endsWith("/$norm") }
    }

    private val draftSaveRunnable = Runnable {
        if (!isRestoringDraft && isAdded) {
            val text = promptInput.text?.toString() ?: ""
            sessionManager.saveDraftText(text, userRootProject)
        }
    }



    private var cachedUserRootProject: String? = null

    private val userRootProject: String

        get() {

            cachedUserRootProject?.let { if (it.isNotBlank()) return it }

            return try {

                val pr = getProjectRoot().absolutePath

                if (pr.isNotBlank()) {

                    cachedUserRootProject = pr

                    com.tom.rv2ide.builder.SharedBuildOrchestrator.setActiveProjectDir(File(pr))

                    return pr

                }

                com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.absolutePath ?: ""

            } catch (_: Throwable) {

                com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.absolutePath ?: ""

            }

        }



    /**

     * Intercepts Back presses when the software keyboard (IME) is visible inside ChatFragment

     * so the first Back press hides only the keyboard without closing the AI chat drawer.

     */

    private val imeBackPressedCallback = object : OnBackPressedCallback(false) {

        override fun handleOnBackPressed() {

            hideKeyboardKeepChatOpen()

        }

    }



    @Volatile
    private var currentDisplayedSessionId: String = ""

    @Volatile
    private var pendingConversationUpdate: ChatConversation? = null

    private var visibleMessageLimit: Int = CHAT_PAGE_SIZE
    private var isLoadingEarlierMessages: Boolean = false

    private val conversationUpdateRunnable = Runnable {
        if (!isAdded || view == null) return@Runnable
        val conversation = pendingConversationUpdate ?: return@Runnable
        pendingConversationUpdate = null
        if (currentDisplayedSessionId.isNotBlank() && conversation.id != currentDisplayedSessionId) {
            return@Runnable
        }
        val lastMsg = conversation.messages.lastOrNull()
        val expectedVisibleCount = conversation.messages.size.coerceAtMost(visibleMessageLimit)
        conversationTitleText.text = conversation.title.ifBlank { "New Conversation" }
        if (lastMsg != null && lastMsg.isStreaming && chatMessageAdapter.displayedMessageCount == expectedVisibleCount) {
            // Read follow state before the streamed row changes height; otherwise a
            // layout update may look like a user-requested jump to the newest item.
            val shouldFollowStream = !chatRecyclerView.canScrollVertically(1) &&
                !userScrolledUp && !isUserDragging
            chatMessageAdapter.updateSingleMessage(lastMsg)
            if (::liveTokenBadge.isInitialized) {
                val providerId = agentsHelper.getProvider()
                val modelId = agentsHelper.getAgent()
                val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)
                val estTokens = sessionManager.getEffectiveContextTokens(conversation)
                val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT
                val estStr = if (estTokens >= 1000) String.format(Locale.US, "%.1fk", estTokens / 1000.0) else "$estTokens"
                val limitStr = if (limit >= 1000) String.format(Locale.US, "%dk", limit / 1000) else "$limit"
                liveTokenBadge.text = "$estStr / $limitStr"
            }
            if (shouldFollowStream) {
                scrollToLatest(smooth = false)
            }
        } else {
            renderConversationState(conversation)
        }
    }

    private val sessionListener = object : ConversationSessionManager.SessionListener {

        override fun onConversationUpdated(conversation: ChatConversation) {
            if (!isAdded || view == null) return
            if (currentDisplayedSessionId.isNotBlank() && conversation.id != currentDisplayedSessionId) {
                return
            }
            pendingConversationUpdate = conversation
            view?.let { v ->
                v.removeCallbacks(conversationUpdateRunnable)
                v.post(conversationUpdateRunnable)
            }
        }

    }



    private val sharedPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->

        if (key == "code_completion_enabled") {

            val isEnabled = prefs.getBoolean(key, true)

            lifecycleScope.launch {

                handleCompletionStateChange(isEnabled)

            }

        }

    }



    companion object {

        private const val ACTIVE_PROVIDER_PING_TTL_MS = 5 * 60 * 1000L
        private const val CHAT_PAGE_SIZE = 20

        @Volatile
        private var lastLazyVerifiedProviderId: String? = null

        @Volatile
        private var lastLazyVerifiedAtMs: Long = 0L

        @Volatile
        var activeInstance: ChatFragment? = null

        @Volatile
        var pendingFixPrompt: String? = null

        @Volatile
        var pendingPrefillPrompt: String? = null

        @Volatile
        var pendingAttachedFile: File? = null

        @JvmStatic
        fun openAiSidebarDrawer() {
            com.tom.rv2ide.utils.EditorSidebarActions.switchToSecondaryAction(
                com.tom.rv2ide.actions.sidebar.AIAgentSidebarAction.ID
            )
            try {
                val top = com.blankj.utilcode.util.ActivityUtils.getTopActivity()
                if (top is com.tom.rv2ide.activities.editor.BaseEditorActivity) {
                    top.runOnUiThread {
                        try {
                            top.binding.root.openDrawer(androidx.core.view.GravityCompat.START)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        @JvmStatic
        fun attachFileToAgent(file: File) {
            pendingAttachedFile = file
            openAiSidebarDrawer()
            activeInstance?.let { fragment ->
                fragment.view?.post {
                    fragment.consumePendingAttachedFile()
                }
            }
        }

        @JvmStatic
        fun requestAiFix(prompt: String) {
            pendingFixPrompt = prompt
            openAiSidebarDrawer()
            activeInstance?.let { fragment ->
                fragment.view?.post {
                    fragment.consumePendingFixPrompt()
                }
            }
        }

        @JvmStatic
        fun prefillComposer(prompt: String) {
            pendingPrefillPrompt = prompt
            openAiSidebarDrawer()
            activeInstance?.let { fragment ->
                fragment.view?.post {
                    fragment.consumePendingPrefillPrompt()
                }
            }
        }



        fun newInstance(aiAgent: AIAgentManager): ChatFragment {

            return ChatFragment().apply {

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

        return inflater.inflate(R.layout.fragment_chat, container, false)

    }



    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {

        super.onViewCreated(view, savedInstanceState)



        requireActivity().onBackPressedDispatcher.addCallback(

            viewLifecycleOwner,

            imeBackPressedCallback

        )



        initializeViews(view)

        setupKeyboardAndWindowInsets(view)

        setupRecyclerViews()

        setupManagers()

        setupListeners()

        refreshHeaderBar()

        loadProject()

        refreshProjectFileIndexAsync()

        registerPreferenceListener()



        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val lastProj = prefs.getString("last_opened_project_path", null)
        val currentNorm = sessionManager.normalizeProjectKey(userRootProject)
        if (lastProj != null && currentNorm.isNotEmpty() && lastProj != currentNorm) {
            sessionManager.startNewConversation(userRootProject)
        }
        if (currentNorm.isNotEmpty()) {
            prefs.edit().putString("last_opened_project_path", currentNorm).apply()
        }

        sessionManager.setActiveProjectPath(userRootProject)

        sessionManager.addListener(sessionListener)

        restoreDraftText()

        lastKnownActivityStyle = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getActivityDisplayStyle(requireContext())

        renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }



        com.tom.rv2ide.artificial.policy.ActionPolicyGate.onHoldStateChanged = { isHeld, _ ->

            setChatInputBlockedForHold(isHeld)

        }

        // Lazily verify only the active provider if untested or stale (avoids pinging all providers on every chat open)
        val activeProfile = registryManager.getActiveProfile()
        val connState = registryManager.getConnectionState(activeProfile)
        val hasCreds = registryManager.hasValidCredentials(activeProfile) ||
            activeProfile.authStyle.name == "NONE"
        val nowMs = System.currentTimeMillis()
        val isUntestedOrStaleFailure =
            connState == com.tom.rv2ide.artificial.providers.ProviderConnectionStatus.CONFIGURED_UNTESTED ||
                (connState == com.tom.rv2ide.artificial.providers.ProviderConnectionStatus.TEST_FAILED &&
                    (lastLazyVerifiedProviderId != activeProfile.id ||
                        (nowMs - lastLazyVerifiedAtMs) > ACTIVE_PROVIDER_PING_TTL_MS))
        if (hasCreds && isUntestedOrStaleFailure) {
            lastLazyVerifiedProviderId = activeProfile.id
            lastLazyVerifiedAtMs = nowMs
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    registryManager.testProviderConnection(activeProfile.id)
                    withContext(Dispatchers.Main) {
                        if (isAdded) refreshHeaderBar()
                    }
                } catch (_: Exception) {}
            }
        }

    }



    override fun onResume() {

        super.onResume()
        cachedUserRootProject = null

        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(requireContext())
        val lastProj = prefs.getString("last_opened_project_path", null)
        val currentNorm = sessionManager.normalizeProjectKey(userRootProject)
        if (lastProj != null && currentNorm.isNotEmpty() && lastProj != currentNorm) {
            sessionManager.startNewConversation(userRootProject)
            prefs.edit().putString("last_opened_project_path", currentNorm).apply()
        }

        refreshHeaderBar()

        val currentStyle = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getActivityDisplayStyle(requireContext())
        if (lastKnownActivityStyle != null && lastKnownActivityStyle != currentStyle) {
            refreshActivityDisplayStyle()
        } else {
            lastKnownActivityStyle = currentStyle
        }

        renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }

        startFileMonitoring()

        startCompletionStateMonitoring()



        activeInstance = this
        consumePendingFixPrompt()
        consumePendingPrefillPrompt()
        consumePendingAttachedFile()
    }

    fun consumePendingFixPrompt() {
        val pending = pendingFixPrompt ?: return
        if (!isAdded || view == null) return
        pendingFixPrompt = null
        promptInput.setText(pending)
        submitPrompt(pending)
    }

    fun consumePendingPrefillPrompt() {
        val pending = pendingPrefillPrompt ?: return
        if (!isAdded || view == null) return
        pendingPrefillPrompt = null
        isRestoringDraft = true
        promptInput.setText(pending)
        promptInput.setSelection(pending.length)
        isRestoringDraft = false
        applyComposerSendStopState(aiRequestHandler.isGenerating())
        promptInput.requestFocus()
        promptInput.post {
            try {
                val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.showSoftInput(promptInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Throwable) {}
        }
    }

    fun consumePendingAttachedFile() {
        val file = pendingAttachedFile ?: return
        pendingAttachedFile = null
        if (!isAdded || view == null) return
        if (file.isFile) {
            addMentionChipForFile(file)
            promptInput.requestFocus()
        } else {
            attachFile(file)
        }
    }

    fun attachFile(file: File) {
        currentAttachedFile = file
        attachedFileContainer?.visibility = View.VISIBLE
        attachmentStrip?.visibility = View.VISIBLE
        attachedFileName?.text = file.name + (if (file.isDirectory) "/" else "")
        attachedFileIcon?.setImageResource(if (file.isDirectory) R.drawable.ic_folder else R.drawable.ic_file)
        applyComposerSendStopState(aiRequestHandler.isGenerating())
        showSnackbar("Attached '${file.name}' to Agent context")
    }

    fun clearAttachedFile() {
        currentAttachedFile = null
        attachedFileContainer?.visibility = View.GONE
        updateAttachmentStripVisibility()
        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }
    }

    private fun updateAttachmentStripVisibility() {
        val hasImg = view?.findViewById<View>(R.id.attachedImageContainer)?.visibility == View.VISIBLE
        val hasFile = attachedFileContainer?.visibility == View.VISIBLE
        attachmentStrip?.visibility = if (hasImg || hasFile) View.VISIBLE else View.GONE
    }

    private fun attachFolderFromProjectDialog() {
        try {
            if (userRootProject.isBlank()) {
                showSnackbar("No open project to select folders from")
                return
            }
            val root = File(userRootProject)
            val dirs = root.walkTopDown()
                .maxDepth(3)
                .filter { it.isDirectory && !it.name.startsWith(".") && it.name !in setOf("build", ".git", ".gradle", ".idea", ".cxx") }
                .take(35)
                .toList()
            if (dirs.isEmpty()) {
                showSnackbar("No subdirectories found in project")
                return
            }
            val ctx = requireContext()
            val d = resources.displayMetrics.density
            fun px(v: Int) = (v * d).toInt()
            var folderDlg: androidx.appcompat.app.AlertDialog? = null
            val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 14)
            shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx, "Attach Project Folder", "Include directory layout in prompt"
            ) { folderDlg?.dismiss() })
            val scroll = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (300 * d).toInt()
                ).apply { topMargin = px(10) }
            }
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(list)
            dirs.forEach { dir ->
                val rel = try { dir.relativeTo(root).path.replace('\\', '/') } catch (_: Exception) { dir.name }
                val label = if (rel.isBlank()) "[Project Root] ${root.name}" else "$rel/"
                val row = TextView(ctx).apply {
                    text = label
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    setPadding(px(12), px(10), px(12), px(10))
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                        ctx,
                        com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                        com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                        8
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        folderDlg?.dismiss()
                        attachFile(dir)
                    }
                }
                list.addView(row)
            }
            shell.addView(scroll)
            folderDlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
        } catch (e: Exception) {
            showSnackbar("Failed to list project folders: ${e.message}")
        }
    }



    override fun onPause() {

        super.onPause()

        if (::promptInput.isInitialized) {
            promptInput.removeCallbacks(draftSaveRunnable)
            if (!isRestoringDraft && isAdded) {
                sessionManager.saveDraftText(promptInput.text?.toString() ?: "", userRootProject)
            }
        }

        stopFileMonitoring()

        stopCompletionStateMonitoring()

    }



    private fun initializeViews(view: View) {
        composerCard = view.findViewById(R.id.composerCard)
        attachmentStrip = view.findViewById(R.id.attachmentStrip)
        btnChatHistory = view.findViewById(R.id.btnChatHistory)
        btnChatSettings = view.findViewById(R.id.btnChatSettings)
        starterExplainBtn = view.findViewById(R.id.starterExplainBtn)

        promptInput = view.findViewById(R.id.anyText)

        activeModelChipBtn = view.findViewById(R.id.activeModelChipBtn)
        ivActiveModelLogo = view.findViewById(R.id.ivActiveModelLogo)
        tvActiveModelName = view.findViewById(R.id.tvActiveModelName)
        injectAgentSwitcherPill()

        webSearchToggleBtn = view.findViewById(R.id.webSearchToggleBtn)
        ivWebSearchIcon = view.findViewById(R.id.ivWebSearchIcon)

        newChatBtn = view.findViewById(R.id.newChatBtn)

        chatOverflowMenuBtn = view.findViewById(R.id.chatOverflowMenuBtn)

        conversationTitleText = view.findViewById(R.id.conversationTitleText)

        modeSwitcherChipBtn = view.findViewById(R.id.modeSwitcherChipBtn)
        modeStatusDot = view.findViewById(R.id.modeStatusDot)
        tvModeName = view.findViewById(R.id.tvModeName)

        liveTokenBadge = view.findViewById(R.id.liveTokenBadge)

        chatRecyclerView = view.findViewById(R.id.chatRecyclerView)

        emptyStateContainer = view.findViewById(R.id.emptyStateContainer)

        starterInspectBtn = view.findViewById(R.id.starterInspectBtn)

        starterFixErrorsBtn = view.findViewById(R.id.starterFixErrorsBtn)

        jumpToLatestBtn = view.findViewById(R.id.jumpToLatestBtn)

        composerContainer = view.findViewById(R.id.composerContainer)

        btnReasoningEffort = view.findViewById(R.id.btnReasoningEffort)
        tvReasoningName = view.findViewById(R.id.tvReasoningName)

        btnComposerAttach = view.findViewById(R.id.btnComposerAttach)
        btnComposerSend = view.findViewById(R.id.btnComposerSend)
        ivComposerSendIcon = view.findViewById(R.id.ivComposerSendIcon)
        btnSteerQueue = view.findViewById(R.id.btnSteerQueue)
        steeringQueueBanner = view.findViewById(R.id.steeringQueueBanner)
        tvSteeringQueueText = view.findViewById(R.id.tvSteeringQueueText)
        btnCancelQueuedSteer = view.findViewById(R.id.btnCancelQueuedSteer)
        persistentQueueStrip = view.findViewById(R.id.persistentQueueStrip)
        persistentQueueHeader = view.findViewById(R.id.persistentQueueHeader)
        tvPersistentQueueCount = view.findViewById(R.id.tvPersistentQueueCount)
        tvPersistentQueuePreview = view.findViewById(R.id.tvPersistentQueuePreview)
        tvPersistentQueueExpandHint = view.findViewById(R.id.tvPersistentQueueExpandHint)
        btnPersistentQueueClear = view.findViewById(R.id.btnPersistentQueueClear)
        btnPersistentQueueRemoveNext = view.findViewById(R.id.btnPersistentQueueRemoveNext)
        persistentQueueItemsContainer = view.findViewById(R.id.persistentQueueItemsContainer)
        editingMessageBanner = view.findViewById(R.id.editingMessageBanner)
        tvEditingMessagePreview = view.findViewById(R.id.tvEditingMessagePreview)
        btnCancelEditMessage = view.findViewById(R.id.btnCancelEditMessage)

        slashAutocompletePopup = view.findViewById(R.id.slashAutocompletePopup)
        slashCommandRecyclerView = view.findViewById(R.id.slashCommandRecyclerView)
        tvSlashPopupHeader = view.findViewById(R.id.tvSlashPopupHeader)
        etMentionSearch = view.findViewById(R.id.etMentionSearch)
        btnBrowseAllMentionFiles = view.findViewById(R.id.btnBrowseAllMentionFiles)
        activeSkillChipRow = view.findViewById(R.id.activeSkillChipRow)
        tvArmedSkillName = view.findViewById(R.id.tvArmedSkillName)
        btnClearArmedSkill = view.findViewById(R.id.btnClearArmedSkill)
        mentionChipsScroll = view.findViewById(R.id.mentionChipsScroll)
        mentionChipsContainer = view.findViewById(R.id.mentionChipsContainer)
        backupFailoverBanner = view.findViewById(R.id.backupFailoverBanner)
        tvBackupFailoverText = view.findViewById(R.id.tvBackupFailoverText)
        btnBackupContinue = view.findViewById(R.id.btnBackupContinue)
        btnBackupDismiss = view.findViewById(R.id.btnBackupDismiss)
        setupSlashAutocomplete()

        attachedFileContainer = view.findViewById(R.id.attachedFileContainer)
        attachedFileIcon = view.findViewById(R.id.attachedFileIcon)
        attachedFileName = view.findViewById(R.id.attachedFileName)
        btnRemoveAttachedFile = view.findViewById(R.id.btnRemoveAttachedFile)
        btnRemoveAttachedFile?.setOnClickListener {
            clearAttachedFile()
        }

        toolStatusBanner = view.findViewById(R.id.toolStatusBanner)

        progressIndicator = view.findViewById(R.id.progressIndicator)

        holdRequestBanner = view.findViewById(R.id.holdRequestBanner)

        btnResumeHeldRequest = view.findViewById(R.id.btnResumeHeldRequest)

        baseComposerBottomPadding = composerContainer.paddingBottom
    }



    private fun setupKeyboardAndWindowInsets(rootView: View) {

        (promptInput as? ChatComposerEditText)?.onImeDismissRequested = {

            imeBackPressedCallback.isEnabled = false

        }

        promptInput.setOnFocusChangeListener { _, hasFocus ->

            composerCard?.setBackgroundResource(
                if (hasFocus) R.drawable.bg_ai_composer_box_focused else R.drawable.bg_ai_composer_box
            )

            if (hasFocus) {

                imeBackPressedCallback.isEnabled = true

            }

        }



        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->

            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            val sysBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom



            val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

            val isAccepting = imm?.isAcceptingText() == true

            imeBackPressedCallback.isEnabled = imeVisible || (imeBottom > sysBottom + 80) || promptInput.hasFocus() || isAccepting



            composerContainer.setPadding(

                composerContainer.paddingLeft,

                composerContainer.paddingTop,

                composerContainer.paddingRight,

                baseComposerBottomPadding

            )



            if (imeVisible && !userScrolledUp) {

                scrollToLatest(smooth = false)

            }

            insets

        }

        ViewCompat.setWindowInsetsAnimationCallback(
            rootView,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                private var startImeBottom = 0
                private var endImeBottom = 0

                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        val insets = ViewCompat.getRootWindowInsets(rootView)
                        startImeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
                    }
                }

                override fun onStart(
                    animation: WindowInsetsAnimationCompat,
                    bounds: WindowInsetsAnimationCompat.BoundsCompat
                ): WindowInsetsAnimationCompat.BoundsCompat {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        endImeBottom = bounds.upperBound.bottom
                    }
                    return bounds
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val imeAnim = runningAnimations.firstOrNull {
                        (it.typeMask and WindowInsetsCompat.Type.ime()) != 0
                    } ?: return insets
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val sysBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
                    val delta = (imeBottom - sysBottom).coerceAtLeast(0)
                    val targetShift = (endImeBottom - sysBottom).coerceAtLeast(0)
                    val offsetY = (targetShift - delta).coerceAtLeast(0).toFloat()
                    if (imeAnim.interpolatedFraction < 1f && endImeBottom > startImeBottom) {
                        composerContainer.translationY = offsetY * 0.15f
                        chatRecyclerView.translationY = offsetY * 0.15f
                    }
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if ((animation.typeMask and WindowInsetsCompat.Type.ime()) != 0) {
                        composerContainer.translationY = 0f
                        chatRecyclerView.translationY = 0f
                        if (!userScrolledUp) {
                            scrollToLatest(smooth = false)
                        }
                    }
                }
            }
        )

    }



    private fun hideKeyboardKeepChatOpen() {

        val act = activity ?: return

        val decor = act.window?.decorView ?: return

        WindowCompat.getInsetsController(act.window, decor).hide(WindowInsetsCompat.Type.ime())

        val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager

        val token = promptInput.windowToken ?: decor.windowToken

        imm?.hideSoftInputFromWindow(token, 0)

        promptInput.clearFocus()

        imeBackPressedCallback.isEnabled = false

    }



    private fun setupRecyclerViews() {

        val chatLayoutManager = LinearLayoutManager(requireContext()).apply {

            stackFromEnd = false

        }

        chatMessageAdapter = ChatMessageAdapter(

            onRetryMessage = { msgItem -> handleRetryOrRegenerate(msgItem) },

            onOpenFile = { filePathOrName -> openFileInEditor(filePathOrName) },

            onRollbackSession = { messageId, sessionId, files ->

                showRollbackConfirmationDialog(messageId, sessionId, files)

            },

            onReviewSessionChanges = { messageId, sessionId, files ->

                showReviewChangesDialog(messageId, sessionId, files)

            },

            onEditMessage = { msgItem ->

                showEditMessageDialog(msgItem)

            },

            isKnownProjectFile = { ref -> isKnownProjectFile(ref) },

            onRevertToBeforeMessage = { msgItem ->

                showRevertToBeforeMessageDialog(msgItem)

            },

            onLoadEarlierMessages = {

                loadEarlierMessages()

            }

        )



        chatRecyclerView.apply {

            layoutManager = chatLayoutManager

            adapter = chatMessageAdapter

            itemAnimator = (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.apply {
                supportsChangeAnimations = false
            } ?: androidx.recyclerview.widget.DefaultItemAnimator().apply {
                supportsChangeAnimations = false
            }

            addOnScrollListener(object : RecyclerView.OnScrollListener() {

                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {

                    super.onScrollStateChanged(recyclerView, newState)

                    isUserDragging = (newState == RecyclerView.SCROLL_STATE_DRAGGING)

                    if (newState == RecyclerView.SCROLL_STATE_IDLE) {

                        if (!recyclerView.canScrollVertically(1)) {

                            userScrolledUp = false

                            jumpToLatestBtn.visibility = View.GONE

                        }

                    }

                }



                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {

                    val total = chatLayoutManager.itemCount

                    if (total == 0) {

                        userScrolledUp = false

                        jumpToLatestBtn.visibility = View.GONE

                        return

                    }

                    val canScrollDown = recyclerView.canScrollVertically(1)

                    if (!canScrollDown) {

                        // User reached bottom

                        userScrolledUp = false

                        jumpToLatestBtn.visibility = View.GONE

                    } else {

                        // User is scrolled away from bottom - protect reading position against auto-scroll yanks only when dragging upwards
                        if (isUserDragging && dy < -2) {
                            userScrolledUp = true
                        }

                        jumpToLatestBtn.visibility = if (userScrolledUp && total > 1) View.VISIBLE else View.GONE

                    }

                }

            })

        }

    }



    private fun setupManagers() {

        codeCompletionManager = CodeCompletionManager.getInstance(

            requireContext(),

            lifecycleScope,

            aiAgent

        )



        aiRequestHandler = AIRequestHandler(
            lifecycleScope = lifecycleScope,
            aiAgent = aiAgent,
            progressIndicator = progressIndicator,
            onFileOpen = { fileName -> openFileInEditor(fileName) },
            onTypeText = { text, delay -> typeText(text, delay) },
            getCurrentFile = { getCurrentFile() },
            refreshEditor = { refreshCurrentEditor() },
            toolStatusBanner = toolStatusBanner,
            sessionManager = sessionManager,
            getActiveModelId = { agentsHelper.getAgent() },
            hostContext = requireContext().applicationContext
        )



        aiRequestHandler.onGenerationStateChanged = { isRunning ->

            updateStopButtonState(isRunning)

        }

        aiRequestHandler.onSteeringQueueChanged = { queued ->
            if (isAdded && view != null) {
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
        }

        aiRequestHandler.onSteeringConsumed = { instructions ->
            if (isAdded && view != null && instructions.isNotEmpty()) {
                showSnackbar("Steered agent with ${instructions.size} queued instruction${if (instructions.size == 1) "" else "s"}")
            }
        }

        aiRequestHandler.onMessageQueueChanged = { sessionId, items ->
            if (isAdded && view != null) {
                val activeId = sessionManager.getActiveConversation()?.id
                if (activeId == null || activeId == sessionId) {
                    renderPersistentQueueStrip(items)
                }
            }
        }

        aiRequestHandler.onContextCompacted = { _, _, _, _, _ ->
            if (isAdded && view != null) {
                refreshHeaderBar()
            }
        }

        aiRequestHandler.onBackupFailoverAvailable = { primaryLabel, backupProv, backupModel, _, continuationPrompt ->
            if (isAdded && view != null) {
                pendingBackupFailover = Triple(backupProv, backupModel, continuationPrompt)
                tvBackupFailoverText?.text = "Limit/outage on ${formatShortModelLabel(primaryLabel)}. Continue with ${formatShortModelLabel(backupModel)}?"
                backupFailoverBanner?.visibility = View.VISIBLE
            }
        }

        updateStopButtonState(aiRequestHandler.isGenerating())

    }



    private fun setupListeners() {
        btnChatHistory?.setOnClickListener {
            val parent = parentFragment
            if (parent is com.tom.rv2ide.fragments.sidebar.ArtificialFragment) {
                parent.selectTab(1)
            } else {
                showConversationsPickerDialog()
            }
        }

        btnChatSettings?.setOnClickListener {
            val parent = parentFragment
            if (parent is com.tom.rv2ide.fragments.sidebar.ArtificialFragment) {
                parent.openAIPreferences()
            }
        }

        conversationTitleText.setOnClickListener {
            showConversationsPickerDialog()
        }

        activeModelChipBtn.setOnClickListener {
            openObsidianModelPicker()
        }

        activeModelChipBtn.setOnLongClickListener {
            showModelInformationDialog()
            true
        }

        modeSwitcherChipBtn.setOnClickListener {
            showAgentModePickerDialog()
        }

        liveTokenBadge.setOnClickListener {
            showContextInspectorDialog()
        }

        webSearchToggleBtn.setOnClickListener {
            val currentProv = agentsHelper.getProvider()
            val profile = registryManager.getProfile(currentProv)
            val geminiGrounding = profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableGeminiNativeGrounding
            val cfg = webSearchManager.getConfig()

            if (!explicitWebSearchActive && !cfg.enabled) {
                val statusWhenEnabled = webSearchManager.getSearchStatus(cfg.copy(enabled = true), geminiGrounding)
                if (statusWhenEnabled == WebSearchStatus.NEEDS_CONFIG) {
                    ProviderProfileDialogs.showWebSearchConfigDialog(
                        context = requireContext(),
                        scope = viewLifecycleOwner.lifecycleScope
                    ) { newCfg ->
                        explicitWebSearchActive = newCfg.enabled
                        refreshHeaderBar()
                    }
                    return@setOnClickListener
                }
            }

            explicitWebSearchActive = !explicitWebSearchActive
            webSearchManager.saveConfig(cfg.copy(enabled = explicitWebSearchActive))
            refreshHeaderBar()
            showSnackbar(if (explicitWebSearchActive) "Web Search enabled" else "Web Search disabled")
        }

        webSearchToggleBtn.setOnLongClickListener {
            ProviderProfileDialogs.showWebSearchConfigDialog(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope
            ) { newCfg ->
                explicitWebSearchActive = newCfg.enabled
                refreshHeaderBar()
            }
            true
        }

        chatOverflowMenuBtn.setOnClickListener { anchor ->
            showChatOverflowMenu(anchor)
        }

        newChatBtn.setOnClickListener {
            resetToNewChatCleanly()
        }

        jumpToLatestBtn.setOnClickListener {
            userScrolledUp = false
            jumpToLatestBtn.visibility = View.GONE
            scrollToLatest(smooth = true, force = true)
        }

        starterInspectBtn.setOnClickListener {
            submitPrompt("Inspect this project's structure, active build mode, and key source files, and summarize how it works.")
        }

        starterFixErrorsBtn.setOnClickListener {
            submitPrompt("Check the project files for any compilation, resource, or NDK/Gradle issues and fix them.")
        }

        starterExplainBtn?.setOnClickListener {
            submitPrompt("Summarize the recent changes, key modules, and architecture of this project.")
        }

        promptInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!isRestoringDraft) {
                    promptInput.removeCallbacks(draftSaveRunnable)
                    promptInput.postDelayed(draftSaveRunnable, 300)
                }
                updateComposerAutocomplete(s?.toString().orEmpty())
                applyComposerSendStopState(aiRequestHandler.isGenerating())
            }
        })

        promptInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEND && aiRequestHandler.isGenerating()) {
                enqueuePromptFromComposer()
                true
            } else {
                false
            }
        }

        btnBackupContinue?.setOnClickListener {
            val failover = pendingBackupFailover ?: return@setOnClickListener
            pendingBackupFailover = null
            backupFailoverBanner?.visibility = View.GONE
            aiRequestHandler.executeBackupContinuation(failover.first, failover.second, failover.third)
            scrollToLatest(smooth = true, force = true)
        }

        btnBackupDismiss?.setOnClickListener {
            pendingBackupFailover = null
            backupFailoverBanner?.visibility = View.GONE
        }

        btnReasoningEffort.setOnClickListener {
            showReasoningEffortDialog()
        }

        holdRequestBanner.setOnClickListener {
            com.tom.rv2ide.artificial.policy.ActionPolicyGate.resumeHeldRequest()
        }

        btnResumeHeldRequest.setOnClickListener {
            com.tom.rv2ide.artificial.policy.ActionPolicyGate.resumeHeldRequest()
        }

        btnComposerAttach.setOnClickListener {
            showAttachmentOptionsDialog()
        }

        btnSteerQueue?.setOnClickListener {
            if (!aiRequestHandler.isGenerating()) return@setOnClickListener
            enqueuePromptFromComposer()
        }

        persistentQueueHeader?.setOnClickListener {
            val items = aiRequestHandler.getQueuedPrompts(sessionManager.getActiveConversation()?.id)
            if (items.size > 1) {
                isPersistentQueueExpanded = !isPersistentQueueExpanded
                renderPersistentQueueStrip(items)
            }
        }

        btnPersistentQueueRemoveNext?.setOnClickListener {
            val sid = sessionManager.getActiveConversation()?.id ?: return@setOnClickListener
            aiRequestHandler.removeQueuedPromptAt(0, sid)
        }

        btnPersistentQueueClear?.setOnClickListener {
            val sid = sessionManager.getActiveConversation()?.id ?: return@setOnClickListener
            isPersistentQueueExpanded = false
            aiRequestHandler.clearQueuedPrompts(sid)
        }

        btnCancelQueuedSteer?.setOnClickListener {
            aiRequestHandler.clearSteeringQueue()
        }

        btnCancelEditMessage?.setOnClickListener {
            exitInlineEditMode(restoreDraft = true)
        }

        btnComposerSend.setOnClickListener {
            if (aiRequestHandler.isGenerating()) {
                com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                aiRequestHandler.cancel()
                showSnackbar("Stopped generation")
            } else {
                val rawRequest = promptInput.text?.toString()?.trim() ?: ""
                val pendingEdit = editingTargetMessage
                if (pendingEdit != null) {
                    if (rawRequest.isBlank()) {
                        showSnackbar("Prompt cannot be empty")
                        return@setOnClickListener
                    }
                    commitInlineEditAndResend(pendingEdit, rawRequest)
                    return@setOnClickListener
                }
                val armed = armedSkillRecord
                if (rawRequest.isBlank() && armed == null && attachedMentions.isEmpty() && currentAttachedFile == null && currentPendingImageBase64 == null) {
                    showSnackbar("Please enter a message")
                    return@setOnClickListener
                }
                slashAutocompletePopup?.visibility = View.GONE
                if (handleBuiltInSlashCommand(rawRequest)) {
                    return@setOnClickListener
                }
                val finalRequest = if (armed != null && !rawRequest.startsWith("/")) {
                    if (rawRequest.isBlank()) "/${armed.id}" else "/${armed.id} $rawRequest"
                } else {
                    rawRequest
                }
                clearArmedSkill(removePrefixFromInput = false)
                submitPrompt(finalRequest)
            }
        }

        view?.findViewById<android.view.View>(R.id.btnRemoveAttachedImage)?.setOnClickListener {
            clearAttachedImage()
        }
        updateReasoningEffortButton()
        updateVisionButtonState()
    }



    private fun resetToNewChatCleanly() {
        exitInlineEditMode(restoreDraft = false)
        com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
        clearAttachedImage()
        clearAttachedFile()
        clearAllMentions()
        clearArmedSkill(removePrefixFromInput = false)
        pendingBackupFailover = null
        backupFailoverBanner?.visibility = View.GONE
        slashAutocompletePopup?.visibility = View.GONE
        isRestoringDraft = true
        promptInput.text?.clear()
        isRestoringDraft = false
        sessionManager.saveDraftText("", userRootProject)
        userScrolledUp = false
        jumpToLatestBtn.visibility = View.GONE
        val created = sessionManager.startNewConversation(userRootProject)
        renderConversationState(created)
        refreshHeaderBar()
        promptInput.requestFocus()
        showSnackbar("Started new conversation")
    }

    // =========================================================================
    // Obsidian `/` Slash-Command & `/skills` Autocomplete System
    // =========================================================================

    private sealed class SlashSuggestion {
        abstract val command: String
        abstract val description: String

        data class SkillItem(
            val skill: com.tom.rv2ide.artificial.skills.SkillRecord
        ) : SlashSuggestion() {
            override val command: String = "/${skill.id}"
            override val description: String = skill.description
        }

        data class BuiltInItem(
            override val command: String,
            override val description: String,
            val badge: String = "CMD"
        ) : SlashSuggestion()

        data class MentionItem(
            val kind: MentionKind,
            val label: String,
            val subtitle: String,
            val relativePath: String? = null,
            val badge: String = "FILE"
        ) : SlashSuggestion() {
            override val command: String = label
            override val description: String = subtitle
        }
    }

    private fun setupSlashAutocomplete() {
        val rv = slashCommandRecyclerView ?: return
        val ctx = context ?: return
        val maxH = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 220f, resources.displayMetrics).toInt()
        rv.layoutManager = LinearLayoutManager(ctx)
        slashCommandAdapter = SlashCommandAdapter { item ->
            onSlashSuggestionClicked(item)
        }
        rv.adapter = slashCommandAdapter
        rv.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.height > maxH) {
                v.layoutParams = v.layoutParams.apply { height = maxH }
            }
        }

        btnClearArmedSkill?.setOnClickListener {
            clearArmedSkill(removePrefixFromInput = true)
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }

        etMentionSearch?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isMentionPopupShowing) {
                    updateAtMentionAutocomplete(s?.toString().orEmpty(), fromSearchInput = true)
                }
            }
        })

        btnBrowseAllMentionFiles?.setOnClickListener {
            slashAutocompletePopup?.visibility = View.GONE
            isMentionPopupShowing = false
            showBrowseAllProjectFilesDialog()
        }
    }

    private fun updateComposerAutocomplete(text: String) {
        if (text.startsWith("/") && !text.any { it.isWhitespace() }) {
            updateSlashAutocompleteForText(text)
            return
        }
        val activeMention = findActiveAtMention(promptInput)
        if (activeMention != null) {
            updateAtMentionAutocomplete(activeMention.second, fromSearchInput = false)
            return
        }
        if (etMentionSearch?.hasFocus() == true && isMentionPopupShowing) {
            return
        }
        if (slashAutocompletePopup?.visibility != View.GONE) {
            slashAutocompletePopup?.visibility = View.GONE
        }
        isMentionPopupShowing = false
    }

    private fun findActiveAtMention(editText: ChatComposerEditText): Pair<Int, String>? {
        val text = editText.text?.toString().orEmpty()
        val cursor = editText.selectionStart.coerceIn(0, text.length)
        if (cursor <= 0) return null
        val beforeCursor = text.substring(0, cursor)
        val atIdx = beforeCursor.lastIndexOf('@')
        if (atIdx < 0) return null
        if (atIdx > 0 && !beforeCursor[atIdx - 1].isWhitespace()) return null
        val query = beforeCursor.substring(atIdx + 1)
        if (query.any { it.isWhitespace() }) return null
        return atIdx to query
    }

    private fun updateAtMentionAutocomplete(rawQuery: String, fromSearchInput: Boolean = false) {
        val popup = slashAutocompletePopup ?: return
        val adapter = slashCommandAdapter ?: return
        if (!fromSearchInput && etMentionSearch?.hasFocus() != true && !etMentionSearch?.text.isNullOrEmpty()) {
            etMentionSearch?.setText("")
        }
        val effectiveRaw = if (fromSearchInput) {
            rawQuery
        } else {
            etMentionSearch?.text?.toString()?.takeIf { it.isNotBlank() } ?: rawQuery
        }
        val query = effectiveRaw.trim().lowercase(Locale.ROOT)
        if (indexedProjectRelativePaths.isEmpty()) {
            refreshProjectFileIndexAsync()
        }

        val activeFile = try {
            getCurrentFile() ?: com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
        } catch (_: Throwable) {
            null
        }
        val errCount = try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getAllProblemFileGroups().sumOf { it.errorCount }
        } catch (_: Throwable) {
            0
        }

        val pinned = listOf(
            SlashSuggestion.MentionItem(
                kind = MentionKind.ACTIVE,
                label = "@active",
                subtitle = activeFile?.name?.let { "Current file: $it" } ?: "Currently active editor file",
                relativePath = activeFile?.name,
                badge = "PINNED"
            ),
            SlashSuggestion.MentionItem(
                kind = MentionKind.ERRORS,
                label = "@errors",
                subtitle = if (errCount > 0) "Attach $errCount build/LSP error(s)" else "Attach latest build & LSP diagnostics",
                badge = "PINNED"
            ),
            SlashSuggestion.MentionItem(
                kind = MentionKind.LOGCAT,
                label = "@logcat",
                subtitle = "Filtered runtime crashes, tombstones & E/ logs",
                badge = "PINNED"
            )
        ).filter { item ->
            query.isEmpty() || item.label.removePrefix("@").contains(query) || item.subtitle.lowercase(Locale.ROOT).contains(query)
        }

        val fileCandidates = if (indexedProjectRelativePaths.isNotEmpty()) {
            indexedProjectRelativePaths
                .asSequence()
                .filter { rel ->
                    if (query.isEmpty()) true
                    else {
                        val name = File(rel).name.lowercase(Locale.ROOT)
                        name.contains(query) || rel.lowercase(Locale.ROOT).contains(query)
                    }
                }
                .sortedWith(
                    compareBy<String>(
                        { rel -> !File(rel).name.lowercase(Locale.ROOT).startsWith(query) },
                        { rel -> !File(rel).name.lowercase(Locale.ROOT).contains(query) },
                        { rel -> rel.length },
                        { rel -> rel }
                    )
                )
                .take(40)
                .map { rel ->
                    val name = File(rel).name
                    val parentRel = rel.substringBeforeLast('/', "").ifBlank { "." }
                    SlashSuggestion.MentionItem(
                        kind = MentionKind.FILE,
                        label = name,
                        subtitle = parentRel,
                        relativePath = rel,
                        badge = "FILE"
                    )
                }
                .toList()
        } else {
            emptyList()
        }

        val combined = pinned + fileCandidates
        isMentionPopupShowing = true
        etMentionSearch?.visibility = View.VISIBLE
        btnBrowseAllMentionFiles?.visibility = View.VISIBLE
        tvSlashPopupHeader?.text = "Mentions & Project Files (${indexedProjectRelativePaths.size} indexed)"
        slashCommandRecyclerView?.layoutParams = slashCommandRecyclerView?.layoutParams?.apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        adapter.submitItems(combined)
        popup.visibility = View.VISIBLE
    }

    private fun updateSlashAutocompleteForText(text: String) {
        val popup = slashAutocompletePopup ?: return
        val adapter = slashCommandAdapter ?: return
        val ctx = context ?: return

        isMentionPopupShowing = false
        etMentionSearch?.visibility = View.GONE
        btnBrowseAllMentionFiles?.visibility = View.GONE

        if (text.isEmpty() || !text.startsWith("/") || text.any { it.isWhitespace() }) {
            if (popup.visibility != View.GONE) {
                popup.visibility = View.GONE
            }
            return
        }

        tvSlashPopupHeader?.text = "Skills & Commands"

        val query = text.removePrefix("/").lowercase()
        val projectDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isDirectory }
        val enabledSkills = try {
            com.tom.rv2ide.artificial.skills.SkillManager.getInstance(ctx)
                .discoverSkills(projectDir)
                .filter { it.enabled }
        } catch (_: Throwable) {
            emptyList()
        }

        val builtIns = listOf(
            SlashSuggestion.BuiltInItem("/build", "Build project and check compiler errors"),
            SlashSuggestion.BuiltInItem("/rules", "Manage global, project (.acsrules), and scoped rules"),
            SlashSuggestion.BuiltInItem("/compact", "Compact conversation context now"),
            SlashSuggestion.BuiltInItem("/clear", "Start a new clean conversation"),
            SlashSuggestion.BuiltInItem("/mcp", "Open MCP Server Manager in AI Settings"),
            SlashSuggestion.BuiltInItem("/skills", "Open Skills Manager in AI Settings")
        )

        val matchedSkills = enabledSkills.filter { sk ->
            query.isEmpty() ||
                sk.id.lowercase().contains(query) ||
                sk.name.lowercase().contains(query) ||
                sk.description.lowercase().contains(query) ||
                sk.aliases.any { it.lowercase().contains(query) }
        }.map { SlashSuggestion.SkillItem(it) }

        val matchedBuiltIns = builtIns.filter { cmd ->
            query.isEmpty() ||
                cmd.command.removePrefix("/").contains(query) ||
                cmd.description.lowercase().contains(query)
        }

        val combined = matchedSkills + matchedBuiltIns
        if (combined.isEmpty()) {
            popup.visibility = View.GONE
            return
        }

        slashCommandRecyclerView?.layoutParams = slashCommandRecyclerView?.layoutParams?.apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        adapter.submitItems(combined)
        popup.visibility = View.VISIBLE
    }

    private fun onSlashSuggestionClicked(item: SlashSuggestion) {
        slashAutocompletePopup?.visibility = View.GONE
        when (item) {
            is SlashSuggestion.SkillItem -> {
                armSkill(item.skill)
                val inserted = "/${item.skill.id} "
                isRestoringDraft = true
                promptInput.setText(inserted)
                promptInput.setSelection(inserted.length)
                isRestoringDraft = false
                promptInput.requestFocus()
                applyComposerSendStopState(aiRequestHandler.isGenerating())
            }
            is SlashSuggestion.BuiltInItem -> {
                if (!handleBuiltInSlashCommand(item.command)) {
                    isRestoringDraft = true
                    promptInput.setText("${item.command} ")
                    promptInput.setSelection(item.command.length + 1)
                    isRestoringDraft = false
                }
            }
            is SlashSuggestion.MentionItem -> {
                val active = findActiveAtMention(promptInput)
                if (active != null) {
                    val text = promptInput.text?.toString().orEmpty()
                    val cursor = promptInput.selectionStart.coerceIn(0, text.length)
                    val newText = text.removeRange(active.first, cursor)
                    isRestoringDraft = true
                    promptInput.setText(newText)
                    promptInput.setSelection(active.first.coerceIn(0, newText.length))
                    isRestoringDraft = false
                }
                val chipId = when (item.kind) {
                    MentionKind.ACTIVE -> "active"
                    MentionKind.ERRORS -> "errors"
                    MentionKind.LOGCAT -> "logcat"
                    MentionKind.FILE -> "file:${item.relativePath ?: item.label}"
                }
                addMentionChip(
                    MentionChip(
                        id = chipId,
                        kind = item.kind,
                        label = item.label,
                        relativePath = item.relativePath
                    )
                )
                promptInput.requestFocus()
                applyComposerSendStopState(aiRequestHandler.isGenerating())
            }
        }
    }

    private fun addMentionChipForFile(file: File) {
        val root = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        val relPath = root?.let {
            try { file.relativeTo(it).path.replace('\\', '/') } catch (_: Throwable) { null }
        } ?: file.absolutePath
        addMentionChip(
            MentionChip(
                id = "file:$relPath",
                kind = MentionKind.FILE,
                label = file.name,
                relativePath = relPath
            )
        )
        showSnackbar("Added @${file.name} to context")
    }

    private fun addMentionChip(chip: MentionChip) {
        if (attachedMentions.any { it.id == chip.id }) return
        attachedMentions.add(chip)
        renderMentionChips()
    }

    private fun clearAllMentions() {
        if (attachedMentions.isEmpty()) return
        attachedMentions.clear()
        renderMentionChips()
    }

    private fun renderMentionChips() {
        val scroll = mentionChipsScroll ?: return
        val container = mentionChipsContainer ?: return
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        container.removeAllViews()
        if (attachedMentions.isEmpty()) {
            scroll.visibility = View.GONE
            return
        }
        scroll.visibility = View.VISIBLE

        for (chip in attachedMentions.toList()) {
            val chipLayout = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(8), px(4), px(4), px(4))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                    ctx,
                    Color.parseColor("#1D212A"),
                    Color.parseColor("#282E3A"),
                    6,
                    1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    px(26)
                ).apply { marginEnd = px(6) }
            }

            val iconIv = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(14), px(14)).apply { marginEnd = px(5) }
                when (chip.kind) {
                    MentionKind.ACTIVE -> {
                        val rel = chip.relativePath
                        if (!rel.isNullOrBlank()) {
                            FileTypeIconHelper.bindIconView(this, rel)
                        } else {
                            setImageResource(R.drawable.ic_code)
                            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
                        }
                    }
                    MentionKind.ERRORS -> {
                        setImageResource(R.drawable.ic_error)
                        imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F85149"))
                    }
                    MentionKind.LOGCAT -> {
                        setImageResource(R.drawable.ic_terminal)
                        imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#D29922"))
                    }
                    MentionKind.FILE -> {
                        FileTypeIconHelper.bindIconView(this, chip.relativePath ?: chip.label)
                    }
                }
            }
            chipLayout.addView(iconIv)

            val labelTv = TextView(ctx).apply {
                text = chip.label
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#F1F3F5"))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                maxWidth = px(150)
            }
            chipLayout.addView(labelTv)

            val removeBtn = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginStart = px(3) }
                isClickable = true
                isFocusable = true
                contentDescription = "Remove ${chip.label}"
                setOnClickListener {
                    attachedMentions.removeAll { it.id == chip.id }
                    renderMentionChips()
                    applyComposerSendStopState(aiRequestHandler.isGenerating())
                }
            }
            removeBtn.addView(ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(px(11), px(11), Gravity.CENTER)
                setImageResource(R.drawable.ic_clear)
                imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#9AA3B2"))
            })
            chipLayout.addView(removeBtn)
            container.addView(chipLayout)
        }
    }

    private fun armSkill(skill: com.tom.rv2ide.artificial.skills.SkillRecord) {
        armedSkillRecord = skill
        tvArmedSkillName?.text = "⚡ /${skill.id}"
        activeSkillChipRow?.visibility = View.VISIBLE
    }

    private fun clearArmedSkill(removePrefixFromInput: Boolean) {
        val prev = armedSkillRecord
        armedSkillRecord = null
        activeSkillChipRow?.visibility = View.GONE
        if (removePrefixFromInput && prev != null) {
            val cur = promptInput.text?.toString().orEmpty()
            val prefix = "/${prev.id}"
            if (cur.startsWith(prefix, ignoreCase = true)) {
                val remainder = cur.substring(prefix.length).trimStart()
                isRestoringDraft = true
                promptInput.setText(remainder)
                promptInput.setSelection(remainder.length)
                isRestoringDraft = false
            }
        }
    }

    private fun handleBuiltInSlashCommand(rawInput: String): Boolean {
        val cmd = rawInput.trim().lowercase()
        return when {
            cmd == "/compact" -> {
                clearComposerTextCleanly()
                performManualContextCompaction()
                true
            }
            cmd == "/clear" -> {
                resetToNewChatCleanly()
                true
            }
            cmd == "/mcp" -> {
                clearComposerTextCleanly()
                (parentFragment as? com.tom.rv2ide.fragments.sidebar.ArtificialFragment)?.openAIPreferences(2)
                true
            }
            cmd == "/skills" -> {
                clearComposerTextCleanly()
                (parentFragment as? com.tom.rv2ide.fragments.sidebar.ArtificialFragment)?.openAIPreferences(3)
                true
            }
            cmd == "/build" -> {
                clearComposerTextCleanly()
                submitPrompt("Run build_current_project to build the active project, inspect any compiler or linker diagnostics with get_build_diagnostics, and report or fix errors.")
                true
            }
            cmd == "/rules" -> {
                clearComposerTextCleanly()
                openRulesManagerDialog()
                true
            }
            else -> false
        }
    }

    private fun openRulesManagerDialog() {
        val ctx = context ?: return
        val projectDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx).showObsidianRulesManagerDialog(
            context = ctx,
            projectDir = projectDir,
            onOpenFileInIde = { file -> openFileInEditor(file.absolutePath) },
            onRulesUpdated = { showSnackbar("Project rules updated") },
            onRequestImportFile = { onImported ->
                pendingRuleImportCallback = onImported
                try {
                    openRuleDocumentLauncher.launch(arrayOf("text/*", "text/markdown", "*/*"))
                } catch (_: Throwable) {
                    pendingRuleImportCallback = null
                    showSnackbar("Unable to open system file picker")
                }
            }
        )
    }

    private fun showBrowseAllProjectFilesDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        if (rootDir == null || !rootDir.exists()) {
            showSnackbar("No active project open")
            return
        }

        val preAttached = attachedMentions
            .filter { it.kind == MentionKind.FILE && !it.relativePath.isNullOrBlank() }
            .mapNotNull { it.relativePath }
            .toSet()
        val selectedPaths = LinkedHashSet<String>(preAttached)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Browse Project Files",
                "Select one or more files across ${rootDir.name}"
            ) { dialog?.dismiss() }
        )

        val searchInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Search any project file (name or path)...",
            "",
            minLines = 1,
            maxLines = 1
        ).apply {
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(8) }
        }
        shell.addView(searchInput)

        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            itemAnimator = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (300 * d).toInt()
            )
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        shell.addView(rv)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Cancel", primary = false
        ) { dialog?.dismiss() }
        cancelBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        lateinit var attachBtn: com.google.android.material.button.MaterialButton
        fun updateAttachLabel() {
            attachBtn.text = "Attach (${selectedPaths.size})"
        }
        attachBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Attach (${selectedPaths.size})", primary = true
        ) {
            val activeMention = findActiveAtMention(promptInput)
            if (activeMention != null) {
                val t = promptInput.text?.toString().orEmpty()
                val cur = promptInput.selectionStart.coerceIn(0, t.length)
                val newText = t.removeRange(activeMention.first, cur)
                isRestoringDraft = true
                promptInput.setText(newText)
                promptInput.setSelection(activeMention.first.coerceIn(0, newText.length))
                isRestoringDraft = false
            }
            for (rel in selectedPaths) {
                val name = File(rel).name
                addMentionChip(
                    MentionChip(
                        id = "file:$rel",
                        kind = MentionKind.FILE,
                        label = name,
                        relativePath = rel
                    )
                )
            }
            applyComposerSendStopState(aiRequestHandler.isGenerating())
            dialog?.dismiss()
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(attachBtn)
        shell.addView(btnRow)

        var allFiles = indexedProjectRelativePaths.toList()
        var filteredFiles = allFiles

        val fileAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            inner class FileVH(
                val row: LinearLayout,
                val cb: android.widget.CheckBox,
                val icon: ImageView,
                val nameTv: TextView,
                val pathTv: TextView
            ) : RecyclerView.ViewHolder(row)

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(8), px(7), px(8), px(7))
                    setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    isClickable = true
                    isFocusable = true
                }
                val cb = android.widget.CheckBox(ctx).apply {
                    buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
                    isClickable = false
                    isFocusable = false
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = px(6)
                    }
                }
                val icon = ImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(px(16), px(16)).apply { marginEnd = px(8) }
                }
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val nameTv = TextView(ctx).apply {
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor("#F1F3F5"))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                val pathTv = TextView(ctx).apply {
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(Color.parseColor("#9AA3B2"))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.START
                }
                col.addView(nameTv)
                col.addView(pathTv)
                row.addView(cb)
                row.addView(icon)
                row.addView(col)
                return FileVH(row, cb, icon, nameTv, pathTv)
            }

            override fun getItemCount(): Int = filteredFiles.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val vh = holder as FileVH
                val rel = filteredFiles[position]
                val f = File(rel)
                vh.nameTv.text = f.name
                vh.pathTv.text = rel.substringBeforeLast('/', "").ifBlank { "." }
                vh.cb.isChecked = selectedPaths.contains(rel)
                vh.icon.imageTintList = null
                FileTypeIconHelper.bindIconView(vh.icon, rel)
                vh.row.setOnClickListener {
                    if (selectedPaths.contains(rel)) {
                        selectedPaths.remove(rel)
                    } else {
                        selectedPaths.add(rel)
                    }
                    vh.cb.isChecked = selectedPaths.contains(rel)
                    updateAttachLabel()
                }
            }
        }
        rv.adapter = fileAdapter

        fun applyFilter(q: String) {
            val low = q.trim().lowercase(Locale.ROOT)
            filteredFiles = if (low.isEmpty()) {
                allFiles
            } else {
                allFiles.filter { it.lowercase(Locale.ROOT).contains(low) }
            }
            fileAdapter.notifyDataSetChanged()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyFilter(s?.toString().orEmpty())
            }
        })

        if (allFiles.isEmpty()) {
            lifecycleScope.launch {
                val scanned = withContext(Dispatchers.IO) {
                    val skippedDirs = setOf(".git", ".gradle", "build", ".idea", "captures", ".cxx", ".externalNativeBuild")
                    val binaryExts = setOf("so", "apk", "aab", "png", "jpg", "jpeg", "webp", "gif", "ico", "o", "a", "dex", "odex", "vdex", "art", "class", "jar", "zip", "tar", "gz", "xz", "7z", "ttf", "otf", "woff", "woff2", "mp3", "mp4", "wav", "ogg", "bin", "dat", "db", "lock", "exe", "dll", "dylib")
                    val rootAbs = rootDir.absolutePath.trimEnd('/', '\\')
                    val list = mutableListOf<String>()
                    rootDir.walkTopDown()
                        .onEnter { dir -> !skippedDirs.contains(dir.name) && !dir.absolutePath.replace('\\', '/').contains("/obj/local") }
                        .forEach { f ->
                            if (f.isFile && !binaryExts.contains(f.extension.lowercase(Locale.ROOT))) {
                                val rel = f.absolutePath.removePrefix(rootAbs).trimStart('/', '\\').replace('\\', '/')
                                if (rel.isNotEmpty()) list.add(rel)
                            }
                        }
                    list.sorted()
                }
                if (isAdded) {
                    indexedProjectRelativePaths = scanned.toCollection(LinkedHashSet())
                    allFiles = scanned
                    applyFilter(searchInput.text?.toString().orEmpty())
                }
            }
        }

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(
            ctx, shell, 0.94f, softInputAdjustResize = true
        )
    }

    private fun clearComposerTextCleanly() {
        isRestoringDraft = true
        promptInput.text?.clear()
        isRestoringDraft = false
        sessionManager.saveDraftText("", userRootProject)
        slashAutocompletePopup?.visibility = View.GONE
        applyComposerSendStopState(aiRequestHandler.isGenerating())
    }

    private inner class SlashCommandAdapter(
        private val onClick: (SlashSuggestion) -> Unit
    ) : RecyclerView.Adapter<SlashCommandAdapter.VH>() {

        private val items = mutableListOf<SlashSuggestion>()

        fun submitItems(newItems: List<SlashSuggestion>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        inner class VH(
            val root: LinearLayout,
            val iconIv: ImageView,
            val cmdTv: TextView,
            val badgeTv: TextView,
            val scopeTv: TextView,
            val descTv: TextView
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val d = ctx.resources.displayMetrics.density
            fun dp(v: Int) = (v * d).toInt()

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(7), dp(12), dp(7))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_ai_icon_flat_6dp)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val topLine = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }

            val iconIv = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(7) }
                visibility = View.GONE
            }
            topLine.addView(iconIv)

            val cmdTv = TextView(ctx).apply {
                textSize = 12.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#F1F3F5"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            topLine.addView(cmdTv)

            val scopeTv = TextView(ctx).apply {
                textSize = 9.5f
                setPadding(dp(5), dp(1), dp(5), dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(4) }
            }
            topLine.addView(scopeTv)

            val badgeTv = TextView(ctx).apply {
                textSize = 9.5f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(1), dp(6), dp(1))
            }
            topLine.addView(badgeTv)

            val descTv = TextView(ctx).apply {
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(Color.parseColor("#9AA3B2"))
                setPadding(0, dp(2), 0, 0)
            }

            row.addView(topLine)
            row.addView(descTv)
            return VH(row, iconIv, cmdTv, badgeTv, scopeTv, descTv)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val ctx = holder.root.context
            val d = ctx.resources.displayMetrics.density
            holder.cmdTv.text = item.command
            holder.descTv.text = item.description

            when (item) {
                is SlashSuggestion.SkillItem -> {
                    holder.iconIv.visibility = View.GONE
                    holder.badgeTv.text = "SKILL"
                    holder.badgeTv.setTextColor(Color.parseColor("#6E8BFF"))
                    holder.badgeTv.background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * d
                        setColor(Color.parseColor("#1A2238"))
                        setStroke(d.toInt(), Color.parseColor("#3A4D8F"))
                    }
                    holder.scopeTv.visibility = View.VISIBLE
                    val isProject = item.skill.scope == com.tom.rv2ide.artificial.skills.SkillScope.WORKSPACE
                    holder.scopeTv.text = if (isProject) "Project" else "Global"
                    holder.scopeTv.setTextColor(Color.parseColor(if (isProject) "#3FB950" else "#9AA3B2"))
                    holder.scopeTv.background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * d
                        setColor(Color.parseColor(if (isProject) "#112419" else "#1D212A"))
                    }
                }
                is SlashSuggestion.BuiltInItem -> {
                    holder.iconIv.visibility = View.GONE
                    holder.scopeTv.visibility = View.GONE
                    holder.badgeTv.text = item.badge
                    holder.badgeTv.setTextColor(Color.parseColor("#CBD5E1"))
                    holder.badgeTv.background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * d
                        setColor(Color.parseColor("#1D212A"))
                        setStroke(d.toInt(), Color.parseColor("#282E3A"))
                    }
                }
                is SlashSuggestion.MentionItem -> {
                    holder.scopeTv.visibility = View.GONE
                    holder.iconIv.visibility = View.VISIBLE
                    holder.iconIv.imageTintList = null
                    when (item.kind) {
                        MentionKind.ACTIVE -> {
                            if (!item.relativePath.isNullOrBlank()) {
                                FileTypeIconHelper.bindIconView(holder.iconIv, item.relativePath)
                            } else {
                                holder.iconIv.setImageResource(R.drawable.ic_code)
                                holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#6E8BFF"))
                            }
                        }
                        MentionKind.ERRORS -> {
                            holder.iconIv.setImageResource(R.drawable.ic_error)
                            holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#F85149"))
                        }
                        MentionKind.LOGCAT -> {
                            holder.iconIv.setImageResource(R.drawable.ic_terminal)
                            holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#D29922"))
                        }
                        MentionKind.FILE -> {
                            FileTypeIconHelper.bindIconView(holder.iconIv, item.relativePath ?: item.label)
                        }
                    }
                    val isPinned = item.kind != MentionKind.FILE
                    holder.badgeTv.text = item.badge
                    holder.badgeTv.setTextColor(Color.parseColor(if (isPinned) "#6E8BFF" else "#CBD5E1"))
                    holder.badgeTv.background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 4 * d
                        setColor(Color.parseColor(if (isPinned) "#1A2238" else "#1D212A"))
                        setStroke(d.toInt(), Color.parseColor(if (isPinned) "#3A4D8F" else "#282E3A"))
                    }
                }
            }

            holder.root.setOnClickListener { onClick(item) }
        }
    }

    private fun injectAgentSwitcherPill() {
        val parentRow = activeModelChipBtn.parent as? LinearLayout ?: return
        if (agentSwitcherPill != null) return
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(2), px(2), px(2), px(2))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 6 * d
                setColor(Color.parseColor("#16191F"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                px(30)
            ).apply { marginEnd = px(6) }
        }

        val cursedTv = TextView(ctx).apply {
            text = "CURSED"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(px(7), px(3), px(7), px(3))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val sid = currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
                sessionManager.setConversationEngine(sid, com.tom.rv2ide.artificial.chat.AgentEngineType.CURSED)
                updateAgentSwitcherPillUi(com.tom.rv2ide.artificial.chat.AgentEngineType.CURSED)
                showSnackbar("Switched chat to CURSED Default Agent")
            }
        }
        val hermesTv = TextView(ctx).apply {
            text = "Hermes"
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(px(7), px(3), px(7), px(3))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val hermesMgr = com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(ctx)
                if (!hermesMgr.isReady()) {
                    showHermesSetupPromptDialog()
                    return@setOnClickListener
                }
                val sid = currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
                sessionManager.setConversationEngine(sid, com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES)
                updateAgentSwitcherPillUi(com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES)
                showSnackbar("Switched chat to Hermes Agent (ACP)")
            }
        }

        pill.addView(cursedTv)
        pill.addView(hermesTv)
        tvAgentCursedOption = cursedTv
        tvAgentHermesOption = hermesTv
        agentSwitcherPill = pill

        val modelIdx = parentRow.indexOfChild(activeModelChipBtn).coerceAtLeast(0)
        parentRow.addView(pill, modelIdx + 1)
        val activeEngine = sessionManager.getConversationEngine(
            currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
        )
        updateAgentSwitcherPillUi(activeEngine)
    }

    private fun updateAgentSwitcherPillUi(engineType: com.tom.rv2ide.artificial.chat.AgentEngineType) {
        val d = resources.displayMetrics.density
        val isHermes = engineType == com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES
        fun styleOption(tv: TextView?, active: Boolean, hermesAccent: Boolean) {
            if (tv == null) return
            if (active) {
                tv.setTextColor(Color.WHITE)
                tv.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 5 * d
                    setColor(Color.parseColor(if (hermesAccent) "#1E3A8A" else "#282E3A"))
                }
            } else {
                tv.setTextColor(Color.parseColor("#9AA3B2"))
                tv.background = null
            }
        }
        styleOption(tvAgentCursedOption, !isHermes, false)
        styleOption(tvAgentHermesOption, isHermes, true)
    }

    private fun showHermesSetupPromptDialog() {
        val ctx = context ?: return
        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
        val shell = helper.createDialogShell(ctx)
        var dRef: androidx.appcompat.app.AlertDialog? = null
        shell.addView(
            helper.createHeader(
                ctx = ctx,
                title = "Hermes Agent Not Installed",
                subtitle = "On-Demand Download · 0 MB APK Bloat",
                onClose = { dRef?.dismiss() }
            )
        )
        shell.addView(TextView(ctx).apply {
            text = "Hermes Agent downloads cleanly into ~/.acs/engines/hermes/ on demand and automatically connects to your active CURSED ACS provider, OAuth accounts, Rules, Skills, Plugins, and MCP tools."
            textSize = 12.5f
            setTextColor(helper.TEXT_SECONDARY)
            setPadding(0, helper.dp(ctx, 10), 0, helper.dp(ctx, 14))
        })
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        row.addView(helper.createButton(ctx, "Cancel", heightDp = 36) { dRef?.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                helper.dp(ctx, 36)
            ).apply { marginEnd = helper.dp(ctx, 8) }
        })
        row.addView(helper.createButton(ctx, "Download & Setup Hermes", primary = true, heightDp = 36) {
            dRef?.dismiss()
            val intent = android.content.Intent(ctx, com.tom.rv2ide.activities.IDEConfigurations::class.java).apply {
                putExtra(com.tom.rv2ide.activities.IDEConfigurations.EXTRA_TARGET_TAB, 3)
            }
            startActivity(intent)
        })
        shell.addView(row)
        dRef = helper.showCustomDialog(ctx, shell)
    }

    private fun openObsidianModelPicker() {
        val providerId = agentsHelper.getProvider()
        ProviderProfileDialogs.showSearchableModelPickerDialog(
            context = requireContext(),
            scope = viewLifecycleOwner.lifecycleScope,
            providerId = providerId,
            onShowModelInfo = { _ ->
                showModelInformationDialog()
            },
            onSwitchProviderClick = {
                showDualTabSwitchProviderDialog()
            }
        ) { selectedModel ->
            agentsHelper.setAgent(selectedModel)
            aiAgent.reinitializeWithSelectedModel()
            updateVisionButtonState()
            updateReasoningEffortButton()
            refreshHeaderBar()
            showSnackbar("Model: $selectedModel")
        }
    }

    private fun showAgentModePickerDialog() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val current = com.tom.rv2ide.artificial.policy.AgentExecutionMode.getSavedMode(ctx)
        var dialog: androidx.appcompat.app.AlertDialog? = null

        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Agent Execution Mode",
            "Control autonomy and workspace write permissions"
        ) { dialog?.dismiss() })

        data class ModeOption(
            val mode: com.tom.rv2ide.artificial.policy.AgentExecutionMode,
            val title: String,
            val desc: String,
            val dotColor: Int
        )

        val options = listOf(
            ModeOption(
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS,
                "Turbo",
                "Autonomous file edits, builds, and tool runs with checkpoints.",
                Color.parseColor("#3FB950")
            ),
            ModeOption(
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT,
                "Approve",
                "Prompts for your approval before editing files or running commands.",
                Color.parseColor("#D29922")
            ),
            ModeOption(
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE,
                "Plan",
                "Read-only workspace inspection and architecture planning only.",
                Color.parseColor("#8B949E")
            )
        )

        val listCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }

        for (opt in options) {
            val isSelected = opt.mode == current
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(11), px(12), px(11))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    if (isSelected) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    if (isSelected) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
                isClickable = true
                isFocusable = true
            }

            val dot = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(8), px(8)).apply { marginEnd = px(10) }
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = px(3).toFloat()
                    setColor(opt.dotColor)
                }
            }
            card.addView(dot)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(ctx).apply {
                text = opt.title
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            })
            textCol.addView(TextView(ctx).apply {
                text = opt.desc
                textSize = 11.5f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            })
            card.addView(textCol)

            if (isSelected) {
                card.addView(TextView(ctx).apply {
                    text = "✓"
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                    setPadding(px(8), 0, 0, 0)
                })
            }

            card.setOnClickListener {
                dialog?.dismiss()
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.saveMode(ctx, opt.mode)
                val approvalMode = when (opt.mode) {
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                        com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_TURBO
                    else ->
                        com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_APPROVE
                }
                com.tom.rv2ide.artificial.policy.ApprovalManager.setApprovalMode(ctx, approvalMode)
                updateModeSwitcherButton(opt.mode)
                showSnackbar("${opt.title} mode active")
            }
            listCol.addView(card)
        }
        shell.addView(listCol)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
    }

    private fun showChatOverflowMenu(anchorView: View) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val isInline = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)

        data class OverflowRow(val id: Int, val iconRes: Int, val title: String, val isDanger: Boolean = false)

        val rows = listOf(
            OverflowRow(R.id.action_plan_mode, R.drawable.ic_search, "Execution Mode"),
            OverflowRow(R.id.action_activity_style, R.drawable.ic_ai_agent, if (isInline) "Activity: Inline Stream" else "Activity: Compact Bar"),
            OverflowRow(R.id.action_rollback_edits, R.drawable.ic_undo_checkpoint, "Rollback Last Run"),
            OverflowRow(R.id.action_project_rules, R.drawable.ic_edit, "Project Rules (AGENTS.md)"),
            OverflowRow(R.id.action_compact_context, R.drawable.ic_clear, "Compact Context"),
            OverflowRow(R.id.action_export_transcript, R.drawable.ic_copy, "Export Transcript"),
            OverflowRow(R.id.action_export_debug_bundle, R.drawable.ic_copy, "Export Debug Bundle"),
            OverflowRow(R.id.action_developer_stats, R.drawable.ic_ai_agent, "Agent Diagnostics"),
            OverflowRow(R.id.action_dismiss_keyboard, R.drawable.ic_keyboard_hide, "Hide Keyboard"),
            OverflowRow(R.id.action_clear_chat, R.drawable.ic_delete, "Clear Conversation", isDanger = true)
        )

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(6), px(6), px(6), px(6))
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                ctx,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                8,
                1
            )
            elevation = px(8).toFloat()
        }

        val popup = android.widget.PopupWindow(
            container,
            px(236),
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            isOutsideTouchable = true
            elevation = px(10).toFloat()
        }

        for (r in rows) {
            val rowView = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(9), px(10), px(9))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    Color.TRANSPARENT,
                    0,
                    6
                )
                isClickable = true
                isFocusable = true
            }
            val iv = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(16), px(16)).apply { marginEnd = px(10) }
                setImageResource(r.iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (r.isDanger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY
                )
            }
            val tv = TextView(ctx).apply {
                text = r.title
                textSize = 12.5f
                setTextColor(
                    if (r.isDanger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY
                )
            }
            rowView.addView(iv)
            rowView.addView(tv)
            rowView.setOnClickListener {
                popup.dismiss()
                when (r.id) {
                    R.id.action_plan_mode -> showAgentModePickerDialog()
                    R.id.action_activity_style -> showActivityStyleDialog()
                    R.id.action_rollback_edits -> triggerLastSessionRollback()
                    R.id.action_project_rules -> showProjectRulesDialog()
                    R.id.action_compact_context -> performManualContextCompaction()
                    R.id.action_export_transcript -> exportCurrentTranscript()
                    R.id.action_export_debug_bundle -> exportRedactedDebugBundle()
                    R.id.action_developer_stats -> com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(ctx).showTelemetryDialog(ctx)
                    R.id.action_dismiss_keyboard -> hideKeyboardKeepChatOpen()
                    R.id.action_clear_chat -> confirmClearConversation()
                }
            }
            container.addView(rowView)
        }

        popup.showAsDropDown(anchorView, -px(180), px(4))
    }

    private fun exportCurrentTranscript() {
        val current = sessionManager.getActiveConversation(userRootProject)
        val projectRootFile = if (userRootProject.isNotBlank()) File(userRootProject) else null
        val exportedFile = sessionManager.exportConversationToTxt(current, projectRootFile)
        if (exportedFile != null && exportedFile.exists()) {
            showSnackbar("Exported transcript to: ${exportedFile.name}")
        } else {
            showSnackbar("Failed to export transcript (project root not found)")
        }
    }

    private fun exportRedactedDebugBundle() {
        val ctx = context ?: return
        val current = sessionManager.getActiveConversation(userRootProject)
        val projectRootFile = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val exported = com.tom.rv2ide.artificial.chat.DebugBundleExporter.exportToCacheAndClipboard(
                    context = ctx,
                    conversation = current,
                    projectRoot = projectRootFile
                )
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    showSnackbar("Debug bundle copied & saved: ${exported.file.name}")
                    try {
                        com.tom.rv2ide.artificial.chat.DebugBundleExporter.shareBundle(requireContext(), exported.file)
                    } catch (_: Throwable) {}
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (isAdded) showSnackbar("Debug export failed: ${e.message}")
                }
            }
        }
    }



    private fun updateReasoningEffortButton() {
        val currentModel = agentsHelper.getAgent()
        val effort = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getEffectiveReasoningEffort(requireContext(), currentModel)
        val effortText = when (effort) {
            com.tom.rv2ide.artificial.models.ReasoningEffort.AUTO -> "Auto"
            com.tom.rv2ide.artificial.models.ReasoningEffort.OFF -> "Off"
            com.tom.rv2ide.artificial.models.ReasoningEffort.LOW -> "Low"
            com.tom.rv2ide.artificial.models.ReasoningEffort.MEDIUM -> "Med"
            com.tom.rv2ide.artificial.models.ReasoningEffort.HIGH -> "High"
            com.tom.rv2ide.artificial.models.ReasoningEffort.MAXIMUM -> "Max"
        }
        tvReasoningName.text = effortText
    }

    private fun showEditMessageDialog(item: ChatMessageItem) {
        if (editingTargetMessage == null) {
            savedDraftBeforeEdit = promptInput.text?.toString().orEmpty()
        }
        editingTargetMessage = item
        val previewLabel = if (!item.imageBase64.isNullOrBlank()) {
            "Editing message (image attached)"
        } else {
            "Editing message"
        }
        tvEditingMessagePreview?.text = previewLabel
        editingMessageBanner?.visibility = View.VISIBLE

        isRestoringDraft = true
        promptInput.setText(item.content)
        promptInput.setSelection(promptInput.text?.length ?: 0)
        isRestoringDraft = false
        promptInput.requestFocus()
        applyComposerSendStopState(aiRequestHandler.isGenerating())
        val imm = context?.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        promptInput.post {
            if (isAdded) {
                imm?.showSoftInput(promptInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun exitInlineEditMode(restoreDraft: Boolean) {
        val prevDraft = savedDraftBeforeEdit
        editingTargetMessage = null
        savedDraftBeforeEdit = null
        editingMessageBanner?.visibility = View.GONE
        if (restoreDraft) {
            isRestoringDraft = true
            promptInput.setText(prevDraft.orEmpty())
            promptInput.setSelection(promptInput.text?.length ?: 0)
            isRestoringDraft = false
        }
        applyComposerSendStopState(if (::aiRequestHandler.isInitialized) aiRequestHandler.isGenerating() else false)
    }

    private fun commitInlineEditAndResend(item: ChatMessageItem, edited: String) {
        exitInlineEditMode(restoreDraft = false)
        slashAutocompletePopup?.visibility = View.GONE
        isRestoringDraft = true
        promptInput.text?.clear()
        isRestoringDraft = false
        sessionManager.saveDraftText("", userRootProject)

        if (aiRequestHandler.isGenerating()) {
            com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
            aiRequestHandler.cancel()
        }
        aiRequestHandler.clearSteeringQueue()

        // Reset warm Hermes ACP daemon so truncated turns don't remain in Hermes's internal context
        val sid = currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
        if (sessionManager.getConversationEngine(sid) == com.tom.rv2ide.artificial.chat.AgentEngineType.HERMES) {
            Thread({ runCatching { com.tom.rv2ide.artificial.hermes.AcpAgentClient.shutdownDaemon() } }, "hermes-rebranch").apply {
                isDaemon = true
                start()
            }
        }

        val removedItem = sessionManager.truncateConversationFromMessage(item.id, userRootProject)
        val preservedImg = removedItem?.imageBase64 ?: item.imageBase64
        val preservedMime = removedItem?.imageMimeType ?: item.imageMimeType
        val preservedMentions = removedItem?.attachedMentions ?: item.attachedMentions
        userScrolledUp = false
        maybeRequestNotificationPermissionOnce()

        if (preservedMentions.isEmpty()) {
            aiRequestHandler.execute(
                userRequest = edited,
                explicitWebSearch = explicitWebSearchActive,
                appendUserTurn = true,
                imageBase64 = preservedImg,
                imageMimeType = preservedMime
            )
            scrollToLatest(smooth = true, force = true)
        } else {
            val activeEditorFile = getCurrentFile()
            val activeEditorCursorLine = try {
                getCurrentEditor()?.cursor?.leftLine?.plus(1)
            } catch (_: Throwable) { null }
            val chips = preservedMentions.map { ref ->
                val kind = when (ref.type.uppercase(Locale.ROOT)) {
                    "ACTIVE" -> MentionKind.ACTIVE
                    "ERRORS" -> MentionKind.ERRORS
                    "LOGCAT" -> MentionKind.LOGCAT
                    else -> MentionKind.FILE
                }
                MentionChip(
                    id = "${ref.type}:${ref.relativePath ?: ref.label}",
                    kind = kind,
                    label = ref.label,
                    relativePath = ref.relativePath
                )
            }
            lifecycleScope.launch {
                val contextBlock = withContext(Dispatchers.IO) {
                    val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                    resolveMentionsContextBlock(
                        mentions = chips,
                        rawPrompt = edited,
                        projectRoot = rootDir,
                        activeFile = activeEditorFile,
                        activeCursorLine = activeEditorCursorLine
                    )
                }
                if (!isAdded) return@launch
                aiRequestHandler.execute(
                    userRequest = edited,
                    explicitWebSearch = explicitWebSearchActive,
                    appendUserTurn = true,
                    imageBase64 = preservedImg,
                    imageMimeType = preservedMime,
                    llmContextPrefix = contextBlock.takeIf { it.isNotBlank() },
                    attachedMentions = preservedMentions
                )
                scrollToLatest(smooth = true, force = true)
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun showEditMessageDialogLegacyUnused(item: ChatMessageItem) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Edit & Resend Message",
            "Replaces this turn and regenerates from here"
        ) { dialog?.dismiss() })

        if (!item.imageBase64.isNullOrBlank()) {
            val attBadge = TextView(ctx).apply {
                text = "Attached image preserved on resend"
                textSize = 11f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                setPadding(px(8), px(4), px(8), px(4))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO,
                    6,
                    1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(10) }
            }
            shell.addView(attBadge)
        }

        val input = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Edit your prompt...",
            item.content,
            minLines = 3,
            maxLines = 10
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        shell.addView(input)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Cancel", primary = false
        ) { dialog?.dismiss() }
        cancelBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        val saveBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Save & Resend", primary = true
        ) {
            val edited = input.text?.toString()?.trim().orEmpty()
            if (edited.isBlank()) {
                showSnackbar("Prompt cannot be empty")
                return@createButton
            }
            dialog?.dismiss()

            if (aiRequestHandler.isGenerating()) {
                com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                aiRequestHandler.cancel()
            }
            aiRequestHandler.clearSteeringQueue()

            val removedItem = sessionManager.truncateConversationFromMessage(item.id, userRootProject)
            val preservedImg = removedItem?.imageBase64 ?: item.imageBase64
            val preservedMime = removedItem?.imageMimeType ?: item.imageMimeType
            val preservedMentions = removedItem?.attachedMentions ?: item.attachedMentions
            userScrolledUp = false
            maybeRequestNotificationPermissionOnce()

            if (preservedMentions.isEmpty()) {
                aiRequestHandler.execute(
                    userRequest = edited,
                    explicitWebSearch = explicitWebSearchActive,
                    appendUserTurn = true,
                    imageBase64 = preservedImg,
                    imageMimeType = preservedMime
                )
                scrollToLatest(smooth = true, force = true)
            } else {
                val activeEditorFile = getCurrentFile()
                val activeEditorCursorLine = try {
                    getCurrentEditor()?.cursor?.leftLine?.plus(1)
                } catch (_: Throwable) { null }
                val chips = preservedMentions.map { ref ->
                    val kind = when (ref.type.uppercase(Locale.ROOT)) {
                        "ACTIVE" -> MentionKind.ACTIVE
                        "ERRORS" -> MentionKind.ERRORS
                        "LOGCAT" -> MentionKind.LOGCAT
                        else -> MentionKind.FILE
                    }
                    MentionChip(
                        id = "${ref.type}:${ref.relativePath ?: ref.label}",
                        kind = kind,
                        label = ref.label,
                        relativePath = ref.relativePath
                    )
                }
                lifecycleScope.launch {
                    val contextBlock = withContext(Dispatchers.IO) {
                        val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                        resolveMentionsContextBlock(
                            mentions = chips,
                            rawPrompt = edited,
                            projectRoot = rootDir,
                            activeFile = activeEditorFile,
                            activeCursorLine = activeEditorCursorLine
                        )
                    }
                    if (!isAdded) return@launch
                    aiRequestHandler.execute(
                        userRequest = edited,
                        explicitWebSearch = explicitWebSearchActive,
                        appendUserTurn = true,
                        imageBase64 = preservedImg,
                        imageMimeType = preservedMime,
                        llmContextPrefix = contextBlock.takeIf { it.isNotBlank() },
                        attachedMentions = preservedMentions
                    )
                    scrollToLatest(smooth = true, force = true)
                }
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        shell.addView(btnRow)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(
            ctx, shell, 0.94f, softInputAdjustResize = true
        )
        input.requestFocus()
    }

    private fun showRevertToBeforeMessageDialog(userMsg: ChatMessageItem) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        if (projectRoot == null) {
            showSnackbar("Project root not available")
            return
        }

        val sessions = sessionManager.getRevertSessionsFromUserMessage(userMsg.id, userRootProject)
        if (sessions.isEmpty()) {
            showSnackbar("No active checkpoints to revert for this message")
            return
        }

        val previewFiles = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
            .inspectSessionsSummary(sessions, projectRoot)
        if (previewFiles.isEmpty()) {
            showSnackbar("No file changes found in checkpoint")
            return
        }

        val restoredCount = previewFiles.count { it.operation != com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED }
        val deletedCount = previewFiles.count { it.operation == com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED }
        val summaryParts = buildList {
            if (restoredCount > 0) add("Restore $restoredCount modified file${if (restoredCount == 1) "" else "s"}")
            if (deletedCount > 0) add("delete $deletedCount created file${if (deletedCount == 1) "" else "s"}")
        }.joinToString(", ")

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Revert Project Files?",
            summaryParts
        ) { dialog?.dismiss() })

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(12)
            }
        }
        val fileList = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                ctx,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                8,
                1
            )
            setPadding(px(10), px(8), px(10), px(8))
        }
        scroll.addView(fileList)

        for (pf in previewFiles.take(16)) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(5), 0, px(5))
            }
            val icon = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(15), px(15)).apply { marginEnd = px(8) }
                com.tom.rv2ide.artificial.chat.FileTypeIconHelper.bindIconView(this, pf.relativePath)
            }
            val pathTv = TextView(ctx).apply {
                text = pf.relativePath
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.START
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val isCreate = pf.operation == com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED
            val opBadge = TextView(ctx).apply {
                text = if (isCreate) "DELETE" else "RESTORE"
                textSize = 9.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(
                    if (isCreate) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_WARNING
                )
                setPadding(px(6), px(2), px(6), px(2))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_CHIP,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    6,
                    1
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = px(8)
                }
            }
            row.addView(icon)
            row.addView(pathTv)
            row.addView(opBadge)
            fileList.addView(row)
        }
        if (previewFiles.size > 16) {
            fileList.addView(TextView(ctx).apply {
                text = "... and ${previewFiles.size - 16} more files"
                textSize = 11f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
                setPadding(0, px(4), 0, 0)
            })
        }
        shell.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Cancel", primary = false
        ) { dialog?.dismiss() }
        cancelBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        val revertBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
            ctx, "Revert Files", danger = true
        ) {
            dialog?.dismiss()
            if (aiRequestHandler.isGenerating()) {
                com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                aiRequestHandler.cancel()
            }
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val result = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
                        .rollbackMultipleSessionsInReverse(sessions, projectRoot)
                    withContext(Dispatchers.Main) {
                        if (!isAdded || view == null || context == null) return@withContext
                        try {
                            if (result.revertedCount > 0) {
                                sessionManager.markCheckpointsRevertedFrom(userMsg.id, userRootProject)
                                reloadOpenedEditors(previewFiles.map { it.relativePath })
                            }
                            showSnackbar(
                                if (result.revertedCount > 0) {
                                    "Reverted ${result.revertedCount} file${if (result.revertedCount == 1) "" else "s"} to before this message"
                                } else {
                                    result.message
                                }
                            )
                        } catch (uiErr: Throwable) {
                            android.util.Log.e("ChatFragment", "Post-revert UI update failed", uiErr)
                            showSnackbar("Revert completed with UI warning: ${uiErr.message ?: "Unknown error"}")
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.e("ChatFragment", "Revert files failed", t)
                    withContext(Dispatchers.Main) {
                        if (!isAdded || view == null || context == null) return@withContext
                        showSnackbar("Revert failed: ${t.message ?: "Unknown error"}")
                    }
                }
            }
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(revertBtn)
        shell.addView(btnRow)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
    }

    private fun showReasoningEffortDialog() {
        val currentModel = agentsHelper.getAgent()
        val detected = com.tom.rv2ide.artificial.models.ReasoningEffort.detectFromModelId(currentModel)
        if (detected != null) {
            showSnackbar("Model has requested reasoning effort: ${detected.displayName}")
        }
        val current = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getEffectiveReasoningEffort(requireContext(), currentModel)
        com.tom.rv2ide.artificial.dialogs.ReasoningEffortSliderDialog.show(
            requireContext(),
            current
        ) { chosen ->
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setReasoningEffort(requireContext(), chosen)
            updateReasoningEffortButton()
            showSnackbar("Reasoning effort set to ${chosen.displayName}")
        }
    }

    private fun updateModeSwitcherButton(mode: com.tom.rv2ide.artificial.policy.AgentExecutionMode) {
        val ctx = context ?: return
        val (label, dotColorRes) = when (mode) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                "Turbo" to R.color.ai_accent_indigo
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                "Approve" to R.color.ai_status_warning
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE ->
                "Plan" to R.color.ai_text_secondary
        }
        tvModeName.text = label
        modeStatusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(
            androidx.core.content.ContextCompat.getColor(ctx, dotColorRes)
        )
        promptInput.hint = "Ask anything, edit files, or run builds..."
    }

    fun refreshActivityDisplayStyle() {
        if (!isAdded || view == null) return
        lastKnownActivityStyle = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getActivityDisplayStyle(requireContext())
        val count = chatMessageAdapter.itemCount
        if (count > 0) {
            chatMessageAdapter.notifyItemRangeChanged(0, count)
        }
    }

    private fun showActivityStyleDialog() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val isInline = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Activity Display Style",
            "Choose how tool calls and reasoning appear"
        ) { dialog?.dismiss() })

        val options = listOf(
            Triple(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_INLINE, "Inline Stream (Default)", "Collapsible thinking & timeline steps inline in chat"),
            Triple(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_COMPACT, "Compact Bar", "Minimal single-line expandable progress summary")
        )

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            }
        }
        for ((styleKey, title, desc) in options) {
            val active = (styleKey == com.tom.rv2ide.artificial.preferences.AIAgentPreferences.STYLE_INLINE) == isInline
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    if (active) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    if (active) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(8)
                }
                isClickable = true
                isFocusable = true
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(ctx).apply {
                text = title
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
            })
            textCol.addView(TextView(ctx).apply {
                text = desc
                textSize = 11.5f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            })
            row.addView(textCol)
            if (active) {
                row.addView(TextView(ctx).apply {
                    text = "✓"
                    textSize = 14f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                })
            }
            row.setOnClickListener {
                dialog?.dismiss()
                com.tom.rv2ide.artificial.preferences.AIAgentPreferences.setActivityDisplayStyle(ctx, styleKey)
                refreshActivityDisplayStyle()
                showSnackbar("Activity Style: $title")
            }
            col.addView(row)
        }
        shell.addView(col)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
    }

    private fun toggleAgentExecutionMode() {
        val current = com.tom.rv2ide.artificial.policy.AgentExecutionMode.getSavedMode(requireContext())
        val next = when (current) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE
            else ->
                com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS
        }

        com.tom.rv2ide.artificial.policy.AgentExecutionMode.saveMode(requireContext(), next)

        val approvalMode = when (next) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_TURBO
            else ->
                com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_APPROVE
        }
        com.tom.rv2ide.artificial.policy.ApprovalManager.setApprovalMode(requireContext(), approvalMode)

        updateModeSwitcherButton(next)
        val modeNotice = when (next) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                "⚡ Turbo: Autonomous execution inside workspace with automatic snapshots."
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                "🛡️ Approve: File edits, deletes, builds & commands require your approval."
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE ->
                "📋 Plan Mode: Read-only inspection and architectural planning."
        }
        showSnackbar(modeNotice)
    }

    private fun triggerLastSessionRollback() {
        val messages = sessionManager.getActiveConversation().messages.reversed()
        val candidate = messages.firstOrNull { msg ->
            val rep = msg.completionReport
            rep != null && !rep.rollbackSessionId.isNullOrBlank() && !rep.filesModified.isNullOrEmpty()
        }
        if (candidate == null) {
            showSnackbar("No recent file modifications found to roll back.")
            return
        }
        val rep = candidate.completionReport!!
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("↺ Rollback Last AI Changes")
            .setMessage("Do you want to roll back modifications to ${rep.filesModified.size} file(s)?\n\n${rep.filesModified.joinToString("\n")}")
            .setPositiveButton("Rollback") { _, _ ->
                val projectRoot = com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val result = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.rollbackSession(
                            sessionId = rep.rollbackSessionId!!,
                            projectRootOverride = projectRoot
                        )
                        withContext(Dispatchers.Main) {
                            if (!isAdded || view == null || context == null) return@withContext
                            try {
                                if (result.revertedCount > 0) {
                                    sessionManager.markSessionRolledBack(candidate.id)
                                    reloadOpenedEditors(rep.filesModified)
                                }
                                showSnackbar("Rollback complete: ${result.revertedCount} file(s) reverted.")
                            } catch (uiErr: Throwable) {
                                android.util.Log.e("ChatFragment", "Post-rollback UI update failed", uiErr)
                                showSnackbar("Rollback error: ${uiErr.message ?: "Unknown error"}")
                            }
                        }
                    } catch (t: Throwable) {
                        android.util.Log.e("ChatFragment", "Last session rollback failed", t)
                        withContext(Dispatchers.Main) {
                            if (!isAdded || view == null || context == null) return@withContext
                            showSnackbar("Rollback failed: ${t.message ?: "Unknown error"}")
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showProjectRulesDialog() {
        val projectRoot = com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        if (projectRoot == null) {
            showSnackbar("No active project opened.")
            return
        }
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val rulesFile = java.io.File(projectRoot, "AGENTS.md")
        val initialText = if (rulesFile.exists()) {
            try { rulesFile.readText() } catch (_: Exception) { "" }
        } else ""

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Project Rules (AGENTS.md)",
            "Loaded into system instructions on every prompt"
        ) { dialog?.dismiss() })

        val input = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "# Project Rules\nDefine coding guidelines, architecture constraints, or formatting rules...",
            initialText,
            minLines = 5,
            maxLines = 12
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        shell.addView(input)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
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
        val saveBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save Rules", primary = true) {
            val text = input.text?.toString().orEmpty()
            try {
                rulesFile.writeText(text)
                showSnackbar("Saved AGENTS.md (${text.lines().size} lines)")
            } catch (e: Exception) {
                showSnackbar("Failed to save rules: ${e.message}")
            }
            dialog?.dismiss()
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(saveBtn)
        shell.addView(btnRow)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(
            ctx, shell, 0.94f, softInputAdjustResize = true
        )
    }



    private fun performManualContextCompaction(onFinished: ((com.tom.rv2ide.artificial.chat.CompactionResult) -> Unit)? = null) {
        val activeConv = sessionManager.getActiveConversation(userRootProject)
        if (activeConv.messages.none { it.role != com.tom.rv2ide.artificial.transport.ChatRole.SYSTEM }) {
            showSnackbar("No messages in conversation to compact.")
            return
        }

        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)

        val result = sessionManager.compactActiveConversation(
            projectPath = userRootProject,
            capabilities = caps
        )

        if (result.compacted) {
            renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }
            refreshHeaderBar()
            val savedTokens = (result.estimatedTokensBefore - result.estimatedTokensAfter).coerceAtLeast(0)
            val notice = if (savedTokens > 0) {
                "🧹 ${result.summaryNotice ?: "Context compacted"} (saved ~${savedTokens} tk)"
            } else {
                "Context already optimal (${result.estimatedTokensAfter} tk)"
            }
            showSnackbar(notice)
            onFinished?.invoke(result)
        } else {
            showSnackbar("Context is already compact (${result.estimatedTokensBefore} tk).")
            onFinished?.invoke(result)
        }
    }



    
    private fun handleImagePicked(uri: android.net.Uri) {
        try {
            val ctx = context ?: return
            val cr = ctx.contentResolver
            val inputStream = cr.openInputStream(uri) ?: return
            val originalBmp = android.graphics.BitmapFactory.decodeStream(inputStream)
            inputStream.close()
            if (originalBmp != null) {
                val maxDim = 1280
                val w = originalBmp.width
                val h = originalBmp.height
                val scale = if (w > maxDim || h > maxDim) {
                    minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
                } else 1.0f

                val finalBmp = if (scale < 1.0f) {
                    android.graphics.Bitmap.createScaledBitmap(
                        originalBmp,
                        (w * scale).toInt(),
                        (h * scale).toInt(),
                        true
                    )
                } else originalBmp

                val baos = java.io.ByteArrayOutputStream()
                finalBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, baos)
                val bytes = baos.toByteArray()
                currentPendingImageBase64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                currentPendingImageMime = "image/jpeg"

                val container = view?.findViewById<android.view.View>(R.id.attachedImageContainer)
                val preview = view?.findViewById<android.widget.ImageView>(R.id.attachedImagePreview)
                container?.visibility = android.view.View.VISIBLE
                attachmentStrip?.visibility = android.view.View.VISIBLE
                preview?.setImageBitmap(finalBmp)
                applyComposerSendStopState(aiRequestHandler.isGenerating())
            }
        } catch (e: Exception) {
            showSnackbar("Failed to attach image: ${e.message}")
        }
    }

    private fun clearAttachedImage() {
        currentPendingImageBase64 = null
        currentPendingImageMime = null
        val container = view?.findViewById<android.view.View>(R.id.attachedImageContainer)
        val preview = view?.findViewById<android.widget.ImageView>(R.id.attachedImagePreview)
        container?.visibility = android.view.View.GONE
        preview?.setImageDrawable(null)
        updateAttachmentStripVisibility()
        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }
    }

    private fun handleGenericFilePicked(uri: android.net.Uri) {
        try {
            val ctx = context ?: return
            val cr = ctx.contentResolver
            var fileName = "attached_file"
            var fileSize = 0L
            cr.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (cursor.moveToFirst()) {
                    if (nameIndex != -1) fileName = cursor.getString(nameIndex) ?: fileName
                    if (sizeIndex != -1) fileSize = cursor.getLong(sizeIndex)
                }
            }

            val mimeType = cr.getType(uri) ?: "application/octet-stream"
            val isApkOrBinary = fileName.endsWith(".apk", ignoreCase = true) ||
                    fileName.endsWith(".dex", ignoreCase = true) ||
                    fileName.endsWith(".so", ignoreCase = true) ||
                    fileName.endsWith(".jar", ignoreCase = true) ||
                    mimeType.contains("android.package-archive")

            if (isApkOrBinary) {
                val cacheDest = java.io.File(ctx.cacheDir, "attachments/$fileName")
                cacheDest.parentFile?.mkdirs()
                cr.openInputStream(uri)?.use { input ->
                    cacheDest.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val apkAttachmentText = "\n\n[Attached Target: $fileName (Path: ${cacheDest.absolutePath}, Size: ${fileSize / 1024} KB)]\nPlease analyze, decompile, or reverse engineer this package/binary.\n"
                promptInput.append(apkAttachmentText)
                showSnackbar("Attached binary: $fileName")
            } else {
                val textContent = cr.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val ext = fileName.substringAfterLast('.', "txt")
                val boundedContent = if (textContent.length > 25000) textContent.take(25000) + "\n...[truncated]" else textContent
                val attachmentText = "\n\n[Attached File: $fileName]\n```$ext\n$boundedContent\n```\n"
                promptInput.append(attachmentText)
                showSnackbar("Attached file: $fileName")
            }
        } catch (e: Exception) {
            showSnackbar("Failed to attach file: ${e.message}")
        }
    }

    private fun attachActiveEditorFile() {
        try {
            val editorFile = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
            if (editorFile != null && editorFile.exists() && editorFile.isFile) {
                val content = editorFile.readText()
                val ext = editorFile.extension
                val bounded = if (content.length > 25000) content.take(25000) + "\n...[truncated]" else content
                val attachmentText = "\n\n[Active Editor File: ${editorFile.name} (Path: ${editorFile.path})]\n```$ext\n$bounded\n```\n"
                promptInput.append(attachmentText)
                showSnackbar("Attached current editor file: ${editorFile.name}")
            } else {
                showSnackbar("No active file currently open in editor")
            }
        } catch (e: Exception) {
            showSnackbar("Could not read active editor file: ${e.message}")
        }
    }

    private fun showAttachmentOptionsDialog() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Attach to Prompt",
            "Add images, project files, or active editor context"
        ) { dialog?.dismiss() })

        data class AttachOption(
            val iconRes: Int,
            val title: String,
            val subtitle: String,
            val isDanger: Boolean = false,
            val onClick: () -> Unit
        )

        val items = mutableListOf(
            AttachOption(R.drawable.ic_search, "Attach Image / Screenshot", "Vision input from gallery or screenshots") {
                if (checkCurrentModelSupportsVision()) {
                    pickImageLauncher.launch("image/*")
                } else {
                    showSnackbar("Selected model (${agentsHelper.getAgent()}) does not support vision")
                }
            },
            AttachOption(R.drawable.ic_code, "Browse Project Files (Multi-Select)", "Search and attach multiple files across project") {
                showBrowseAllProjectFilesDialog()
            },
            AttachOption(R.drawable.ic_code, "Attach External File", "Pick any file, APK, or binary") {
                pickAnyFileLauncher.launch("*/*")
            },
            AttachOption(R.drawable.ic_folder, "Attach Project Folder", "Include a project directory listing") {
                attachFolderFromProjectDialog()
            },
            AttachOption(R.drawable.ic_edit, "Insert Active Editor File", "Attach currently open editor tab") {
                attachActiveEditorFile()
            }
        )
        if (currentPendingImageBase64 != null || currentAttachedFile != null) {
            items.add(
                AttachOption(R.drawable.ic_delete, "Clear Attachments", "Remove all currently attached items", isDanger = true) {
                    clearAttachedImage()
                    clearAttachedFile()
                    showSnackbar("Cleared attachments")
                }
            )
        }

        val listCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            }
        }
        for (opt in items) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(7)
                }
                isClickable = true
                isFocusable = true
            }
            val iconBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(30), px(30)).apply { marginEnd = px(10) }
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_CHIP,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    6,
                    1
                )
            }
            iconBox.addView(ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(px(16), px(16), Gravity.CENTER)
                setImageResource(opt.iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (opt.isDanger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO
                )
            })
            row.addView(iconBox)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(ctx).apply {
                text = opt.title
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(
                    if (opt.isDanger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY
                )
            })
            textCol.addView(TextView(ctx).apply {
                text = opt.subtitle
                textSize = 11f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
            })
            row.addView(textCol)

            row.setOnClickListener {
                dialog?.dismiss()
                opt.onClick()
            }
            listCol.addView(row)
        }
        shell.addView(listCol)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.90f)
    }

    private fun checkCurrentModelSupportsVision(): Boolean {
        return try {
            val rawModel = agentsHelper.getAgent()
            val providerId = agentsHelper.getProvider()
            val catalog = com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(requireContext())
            if (catalog.isVisionSupported(rawModel)) {
                return true
            }
            val caps = com.tom.rv2ide.artificial.providers.ProviderRegistryManager.getInstance(requireContext())
                .getEffectiveModelCapabilities(providerId, rawModel)
            if (caps.supportsVision == com.tom.rv2ide.artificial.providers.TriStateCapability.SUPPORTED) {
                return true
            }
            val norm = rawModel.lowercase()
            val visionKeywords = listOf("gemini", "gpt-4o", "gpt-4-turbo", "vision", "-vl", "claude", "omni", "multimodal", "pixtral", "llava", "qwen-vl", "o1", "o3", "grok", "kimi")
            visionKeywords.any { norm.contains(it) }
        } catch (_: Exception) {
            false
        }
    }

    private fun updateVisionButtonState() {
        try {
            btnComposerAttach.isEnabled = true
            btnComposerAttach.alpha = 1.0f
        } catch (_: Exception) {}
    }


    private fun submitPrompt(userRequest: String) {

        codeCompletionManager.clearSuggestion()

        isRestoringDraft = true

        promptInput.text?.clear()

        isRestoringDraft = false

        sessionManager.saveDraftText("", userRootProject)



        userScrolledUp = false

        jumpToLatestBtn.visibility = View.GONE

        val imgBase64 = currentPendingImageBase64
        val imgMime = currentPendingImageMime
        clearAttachedImage()

        val attached = currentAttachedFile
        clearAttachedFile()

        val mentionsSnapshot = attachedMentions.toList()
        clearAllMentions()

        val activeEditorFile = getCurrentFile()
        val activeEditorCursorLine = try {
            getCurrentEditor()?.cursor?.leftLine?.plus(1)
        } catch (_: Throwable) {
            null
        }

        val mentionRefs = buildList {
            for (m in mentionsSnapshot) {
                add(
                    com.tom.rv2ide.artificial.chat.AttachedMentionRef(
                        type = m.kind.name,
                        label = m.label,
                        relativePath = m.relativePath
                    )
                )
            }
            if (attached != null && attached.exists()) {
                val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                val rel = rootDir?.let {
                    try { attached.relativeTo(it).path.replace('\\', '/') } catch (_: Throwable) { attached.name }
                } ?: attached.name
                if (none { it.relativePath == rel }) {
                    add(
                        com.tom.rv2ide.artificial.chat.AttachedMentionRef(
                            type = "FILE",
                            label = attached.name,
                            relativePath = rel
                        )
                    )
                }
            }
            if (Regex("""(?:^|\s)@active\b""", RegexOption.IGNORE_CASE).containsMatchIn(userRequest) && none { it.type == "ACTIVE" }) {
                add(com.tom.rv2ide.artificial.chat.AttachedMentionRef(type = "ACTIVE", label = "@active", relativePath = activeEditorFile?.name))
            }
            if (Regex("""(?:^|\s)@errors\b""", RegexOption.IGNORE_CASE).containsMatchIn(userRequest) && none { it.type == "ERRORS" }) {
                add(com.tom.rv2ide.artificial.chat.AttachedMentionRef(type = "ERRORS", label = "@errors"))
            }
            if (Regex("""(?:^|\s)@logcat\b""", RegexOption.IGNORE_CASE).containsMatchIn(userRequest) && none { it.type == "LOGCAT" }) {
                add(com.tom.rv2ide.artificial.chat.AttachedMentionRef(type = "LOGCAT", label = "@logcat"))
            }
        }

        val needsAsyncContextResolve = attached != null || mentionRefs.isNotEmpty()

        if (!needsAsyncContextResolve) {
            dispatchPromptWithResolvedText(
                visibleUserText = userRequest,
                llmContextPrefix = null,
                attachedMentions = emptyList(),
                imgBase64 = imgBase64,
                imgMime = imgMime
            )
            return
        }

        lifecycleScope.launch {
            val llmContextPrefix = withContext(Dispatchers.IO) {
                val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                val attachedBlock = buildAttachedTargetBlockOnly(attached, rootDir)
                val mentionsBlock = resolveMentionsContextBlock(
                    mentions = mentionsSnapshot,
                    rawPrompt = userRequest,
                    projectRoot = rootDir,
                    activeFile = activeEditorFile,
                    activeCursorLine = activeEditorCursorLine
                )
                buildString {
                    if (attachedBlock.isNotBlank()) {
                        appendLine(attachedBlock)
                        appendLine()
                    }
                    if (mentionsBlock.isNotBlank()) {
                        append(mentionsBlock)
                    }
                }.trim()
            }
            if (!isAdded) return@launch
            dispatchPromptWithResolvedText(
                visibleUserText = userRequest,
                llmContextPrefix = llmContextPrefix.takeIf { it.isNotBlank() },
                attachedMentions = mentionRefs,
                imgBase64 = imgBase64,
                imgMime = imgMime
            )
        }
    }

    private fun buildAttachedTargetBlockOnly(attached: File?, rootDir: File?): String {
        if (attached == null || !attached.exists()) return ""
        val root = rootDir ?: (attached.parentFile ?: attached)
        val relPath = try { attached.relativeTo(root).path.replace('\\', '/') } catch (_: Exception) { attached.absolutePath }
        val detail = if (attached.isDirectory) {
            val list = com.tom.rv2ide.artificial.coding.ProjectDependencyInspector.listDirectory(root, relPath, 35)
            "Directory contents:\n" + list.joinToString("\n")
        } else {
            com.tom.rv2ide.artificial.coding.ProjectDependencyInspector.inspectFileInfo(root, relPath)
        }
        return """
=== USER ATTACHED TARGET IN DIRECT FOCUS ===
Target: ${if (attached.isDirectory) "Directory" else "File"}
Path: $relPath
$detail
===========================================
        """.trimIndent()
    }

    private fun buildAttachedTargetText(attached: File?, userRequest: String): String {
        val rootDir = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        val block = buildAttachedTargetBlockOnly(attached, rootDir)
        return if (block.isNotBlank()) "$block\n\n$userRequest" else userRequest
    }

    private fun dispatchPromptWithResolvedText(
        visibleUserText: String,
        llmContextPrefix: String?,
        attachedMentions: List<com.tom.rv2ide.artificial.chat.AttachedMentionRef>,
        imgBase64: String?,
        imgMime: String?
    ) {

        val activeProv = agentsHelper.getProvider()
        if (aiAgent.getCurrentProviderId() != activeProv) {
            aiAgent.setProvider(activeProv)
            aiAgent.reinitializeWithSelectedModel()
        }
        if (activeProv.equals("antigravity", ignoreCase = true) || activeProv.equals("agy", ignoreCase = true)) {
            val reg = context?.let { com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(it) }
                ?: com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance()
            val acc = reg?.getActiveAccount("antigravity")
            if (acc != null && acc.isQuotaExhausted) {
                reg.unmarkQuotaExhausted(acc.id)
            }
        }

        maybeRequestNotificationPermissionOnce()

        val targetSessionId = currentDisplayedSessionId.ifBlank {
            sessionManager.getActiveConversation(userRootProject).id
        }
        currentDisplayedSessionId = targetSessionId

        aiRequestHandler.execute(

            userRequest = visibleUserText,

            explicitWebSearch = explicitWebSearchActive,

            appendUserTurn = true,

            imageBase64 = imgBase64,

            imageMimeType = imgMime,

            llmContextPrefix = llmContextPrefix,

            attachedMentions = attachedMentions,

            targetSessionId = targetSessionId

        )

        scrollToLatest(smooth = true, force = true)

    }

    private fun resolveMentionsContextBlock(
        mentions: List<MentionChip>,
        rawPrompt: String,
        projectRoot: File?,
        activeFile: File?,
        activeCursorLine: Int?
    ): String {
        val effective = mentions.toMutableList()
        fun ensurePinned(kind: MentionKind, label: String, id: String) {
            if (effective.none { it.kind == kind }) {
                effective.add(MentionChip(id = id, kind = kind, label = label))
            }
        }
        if (Regex("""(?:^|\s)@active\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawPrompt)) {
            ensurePinned(MentionKind.ACTIVE, "@active", "active")
        }
        if (Regex("""(?:^|\s)@errors\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawPrompt)) {
            ensurePinned(MentionKind.ERRORS, "@errors", "errors")
        }
        if (Regex("""(?:^|\s)@logcat\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawPrompt)) {
            ensurePinned(MentionKind.LOGCAT, "@logcat", "logcat")
        }
        if (effective.isEmpty()) return ""

        val totalBudget = 12000
        val perItemBudget = (10500 / effective.size.coerceAtLeast(1)).coerceIn(1000, 3500)
        var usedChars = 0

        return buildString {
            appendLine("=== ATTACHED @ MENTIONS ===")
            for (m in effective) {
                val remaining = (totalBudget - usedChars).coerceAtLeast(0)
                if (remaining < 180) {
                    appendLine("[Mention ${m.label}: omitted due to attachment context budget]")
                    continue
                }
                val itemBudget = minOf(perItemBudget, remaining)
                val entry = when (m.kind) {
                    MentionKind.ACTIVE -> {
                        val f = activeFile ?: com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
                        if (f != null && f.exists() && f.isFile) {
                            val rel = projectRoot?.let {
                                try { f.relativeTo(it).path.replace('\\', '/') } catch (_: Throwable) { f.name }
                            } ?: f.name
                            val ext = f.extension.ifBlank { "txt" }
                            val snippet = readBoundedFileSnippet(f, activeCursorLine, itemBudget)
                            "[Mention @active: $rel${activeCursorLine?.let { "#L$it" } ?: ""}]\n```$ext\n$snippet\n```"
                        } else {
                            "[Mention @active: No active editor file open]"
                        }
                    }
                    MentionKind.ERRORS -> {
                        val diag = try {
                            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().formatDiagnosticsForAgent()
                        } catch (_: Throwable) {
                            "Diagnostics unavailable"
                        }
                        "[Mention @errors]\n${diag.take(itemBudget)}"
                    }
                    MentionKind.LOGCAT -> {
                        val logBlock = captureFilteredLogcatCrashBlock(projectRoot)
                        "[Mention @logcat (filtered runtime crashes & errors)]\n```log\n${logBlock.take(itemBudget)}\n```"
                    }
                    MentionKind.FILE -> {
                        val rel = m.relativePath ?: m.label
                        val target = when {
                            File(rel).isAbsolute && File(rel).exists() -> File(rel)
                            projectRoot != null && File(projectRoot, rel).exists() -> File(projectRoot, rel)
                            else -> null
                        }
                        if (target != null && target.isFile) {
                            val ext = target.extension.ifBlank { "txt" }
                            val text = readBoundedFileSnippet(target, null, itemBudget)
                            "[Mention @$rel]\n```$ext\n$text\n```"
                        } else {
                            "[Mention @$rel: file not found]"
                        }
                    }
                }
                appendLine(entry)
                appendLine()
                usedChars += entry.length
            }
            append("===========================")
        }.trim()
    }

    private fun readBoundedFileSnippet(file: File, focusLine: Int?, maxChars: Int): String {
        return try {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.length <= maxChars) return raw
            if (focusLine != null && focusLine > 0) {
                val lines = raw.lines()
                val startIdx = (focusLine - 35).coerceAtLeast(0)
                val endIdx = (focusLine + 45).coerceAtMost(lines.size)
                val window = lines.subList(startIdx, endIdx)
                    .mapIndexed { idx, line -> "${startIdx + idx + 1}: $line" }
                    .joinToString("\n")
                if (window.length <= maxChars) return window
                return window.take(maxChars) + "\n...[truncated]"
            }
            raw.take(maxChars) + "\n...[truncated: ${raw.length - maxChars} chars omitted]"
        } catch (e: Exception) {
            "[Error reading ${file.name}: ${e.message}]"
        }
    }

    private fun detectProjectPackageId(projectRoot: File?): String? {
        if (projectRoot == null || !projectRoot.exists()) return null
        val gradleCandidates = listOf(
            File(projectRoot, "app/build.gradle"),
            File(projectRoot, "app/build.gradle.kts"),
            File(projectRoot, "build.gradle"),
            File(projectRoot, "build.gradle.kts")
        )
        val appIdRegex = Regex("""applicationId\s*[=(]?\s*["']([a-zA-Z0-9_.]+)["']""")
        for (f in gradleCandidates) {
            if (f.isFile) {
                try {
                    val m = appIdRegex.find(f.readText(Charsets.UTF_8))
                    if (m != null) return m.groupValues[1]
                } catch (_: Throwable) {}
            }
        }
        val manifestCandidates = listOf(
            File(projectRoot, "app/src/main/AndroidManifest.xml"),
            File(projectRoot, "src/main/AndroidManifest.xml"),
            File(projectRoot, "AndroidManifest.xml")
        )
        val pkgRegex = Regex("""package\s*=\s*["']([a-zA-Z0-9_.]+)["']""")
        for (f in manifestCandidates) {
            if (f.isFile) {
                try {
                    val m = pkgRegex.find(f.readText(Charsets.UTF_8))
                    if (m != null) return m.groupValues[1]
                } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun captureFilteredLogcatCrashBlock(projectRoot: File?): String {
        val pkgId = detectProjectPackageId(projectRoot)
        return try {
            val pb = ProcessBuilder("logcat", "-d", "-t", "450", "-v", "threadtime")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val rawLines = proc.inputStream.bufferedReader().use { it.readLines() }
            proc.waitFor(1500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (proc.isAlive) proc.destroyForcibly()

            val crashKeywords = listOf(
                "AndroidRuntime", "FATAL EXCEPTION", "UnsatisfiedLinkError",
                "SIGSEGV", "SIGABRT", "FORTIFY", "DEBUG", "tombstone", "BuildConfig"
            )
            val filtered = rawLines.filter { line ->
                val isErrLevel = line.contains(" E/") || line.contains(" F/") || line.contains(" E ") || line.contains(" F ")
                val matchesCrash = crashKeywords.any { line.contains(it, ignoreCase = true) }
                val matchesPkg = !pkgId.isNullOrBlank() && line.contains(pkgId, ignoreCase = true) && (isErrLevel || matchesCrash || line.contains("Exception", ignoreCase = true))
                matchesPkg || matchesCrash || isErrLevel
            }.takeLast(80)

            if (filtered.isEmpty()) {
                val pkgNote = if (pkgId != null) " (package=$pkgId)" else ""
                "No recent crash or E/ logcat lines matched$pkgNote."
            } else {
                val sb = StringBuilder()
                for (l in filtered) {
                    if (sb.length + l.length + 1 > 6000) break
                    sb.appendLine(l)
                }
                sb.toString().trim()
            }
        } catch (e: Exception) {
            "Logcat capture unavailable on this device/runtime: ${e.message}"
        }
    }

    private fun maybeRequestNotificationPermissionOnce() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val ctx = context ?: return
        try {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (granted) return
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(ctx)
            if (prefs.getBoolean("pref_asked_post_notifications_ai", false)) return
            prefs.edit().putBoolean("pref_asked_post_notifications_ai", true).apply()
            requestNotificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Throwable) {}
    }



    private fun handleRetryOrRegenerate(item: ChatMessageItem) {

        if (aiRequestHandler.isGenerating()) {

            aiRequestHandler.cancel()

        }

        val promptToRun = sessionManager.prepareRetryOrRegenerate(item.id)

        if (promptToRun.isNullOrBlank()) {

            showSnackbar("Could not find prompt to retry")

            return

        }

        userScrolledUp = false

        val isFromUserBubble = item.role == com.tom.rv2ide.artificial.transport.ChatRole.USER

        maybeRequestNotificationPermissionOnce()

        aiRequestHandler.execute(

            userRequest = promptToRun,

            explicitWebSearch = explicitWebSearchActive,

            appendUserTurn = isFromUserBubble

        )

        scrollToLatest(smooth = true, force = true)

    }



    private fun loadEarlierMessages() {
        if (!isAdded || view == null || isLoadingEarlierMessages) return
        val sessionId = currentDisplayedSessionId.takeIf { it.isNotBlank() } ?: return
        val lm = chatRecyclerView.layoutManager as? LinearLayoutManager ?: return
        isLoadingEarlierMessages = true
        val anchorPos = lm.findFirstVisibleItemPosition()
        val anchorView = if (anchorPos >= 0) lm.findViewByPosition(anchorPos) else null
        val anchorOffset = anchorView?.top ?: 0
        val prevDisplayedCount = chatMessageAdapter.displayedMessageCount
        val appCtx = context?.applicationContext ?: return
        val nextLimit = visibleMessageLimit + CHAT_PAGE_SIZE

        viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val conv = sessionManager.getActiveConversation(userRootProject)
                if (conv.id != sessionId) return@withContext null
                val all = conv.messages
                val sliced = if (all.size > nextLimit) all.takeLast(nextLimit) else all
                val remaining = (all.size - sliced.size).coerceAtLeast(0)
                val newlyRevealed = (sliced.size - prevDisplayedCount).coerceAtLeast(0)
                if (newlyRevealed > 0) {
                    withContext(Dispatchers.Default) {
                        chatMessageAdapter.prewarmMarkdownCache(appCtx, sliced.take(newlyRevealed))
                    }
                }
                Triple(sliced, remaining, newlyRevealed)
            }
            isLoadingEarlierMessages = false
            if (!isAdded || view == null || loaded == null) return@launch
            val (sliced, remaining, newlyRevealed) = loaded
            visibleMessageLimit = nextLimit
            chatMessageAdapter.submitMessages(sliced, remaining)
            if (anchorPos >= 0 && newlyRevealed > 0) {
                (chatRecyclerView.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(anchorPos + newlyRevealed, anchorOffset)
            }
        }
    }

    private fun renderConversationState(conversation: ChatConversation) {
        val switchedSession = currentDisplayedSessionId != conversation.id
        currentDisplayedSessionId = conversation.id
        if (switchedSession) {
            exitInlineEditMode(restoreDraft = false)
            visibleMessageLimit = CHAT_PAGE_SIZE
            isLoadingEarlierMessages = false
            userScrolledUp = false
            jumpToLatestBtn.visibility = View.GONE
            pendingConversationUpdate = null
            view?.removeCallbacks(conversationUpdateRunnable)
        }
        if (::aiRequestHandler.isInitialized) {
            aiRequestHandler.setDisplayedSession(conversation.id)
            renderPersistentQueueStrip(aiRequestHandler.getQueuedPrompts(conversation.id))
        }
        conversationTitleText.text = conversation.title.ifBlank { "New Conversation" }

        val allMessages = conversation.messages
        val hasMessages = allMessages.isNotEmpty()
        val displayedSlice = if (allMessages.size > visibleMessageLimit) {
            allMessages.takeLast(visibleMessageLimit)
        } else {
            allMessages
        }
        val remainingEarlier = (allMessages.size - displayedSlice.size).coerceAtLeast(0)
        emptyStateContainer.visibility = if (hasMessages) View.GONE else View.VISIBLE
        chatRecyclerView.visibility = View.VISIBLE
        if (switchedSession && displayedSlice.isNotEmpty()) {
            val appCtx = context?.applicationContext
            if (appCtx != null) {
                viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                    chatMessageAdapter.prewarmMarkdownCache(appCtx, displayedSlice)
                }
            }
        }
        chatMessageAdapter.submitMessages(displayedSlice, remainingEarlier)

        if (::liveTokenBadge.isInitialized) {
            val providerId = agentsHelper.getProvider()
            val modelId = agentsHelper.getAgent()
            val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)
            val estTokens = sessionManager.getEffectiveContextTokens(conversation)
            val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT
            val estStr = if (estTokens >= 1000) String.format(Locale.US, "%.1fk", estTokens / 1000.0) else "$estTokens"
            val limitStr = if (limit >= 1000) String.format(Locale.US, "%dk", limit / 1000) else "$limit"
            liveTokenBadge.text = "$estStr / $limitStr"
        }

        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isSessionGenerating(conversation.id))
        }
        updateAgentSwitcherPillUi(conversation.engineType)

        if (hasMessages && !userScrolledUp) {
            scrollToLatest(smooth = false)
        }
    }



    private fun updateStopButtonState(isRunning: Boolean) {
        if (!isAdded || view == null) return
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyComposerSendStopState(isRunning)
        } else {
            view?.post {
                applyComposerSendStopState(isRunning)
            }
        }
    }

    private fun enqueuePromptFromComposer() {
        val text = promptInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val sid = sessionManager.getActiveConversation()?.id ?: return
        val added = aiRequestHandler.enqueuePrompt(text, sid)
        if (!added) {
            showSnackbar("Queue is full (max ${com.tom.rv2ide.artificial.chat.MessageQueueManager.MAX_QUEUE_PER_SESSION} items)")
            return
        }
        isRestoringDraft = true
        promptInput.text?.clear()
        isRestoringDraft = false
        sessionManager.saveDraftText("", userRootProject)
        applyComposerSendStopState(true)
    }

    private fun renderPersistentQueueStrip(items: List<String>) {
        if (!isAdded || view == null) return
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
        val hasMultiple = items.size > 1
        tvPersistentQueueExpandHint?.visibility = if (hasMultiple) View.VISIBLE else View.GONE
        tvPersistentQueueExpandHint?.text = if (isPersistentQueueExpanded) "▴" else "▾"

        val container = persistentQueueItemsContainer ?: return
        if (!isPersistentQueueExpanded || !hasMultiple) {
            container.visibility = View.GONE
            container.removeAllViews()
            return
        }
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        container.removeAllViews()
        container.visibility = View.VISIBLE
        val sid = sessionManager.getActiveConversation()?.id ?: return
        items.forEachIndexed { idx, itemText ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val removed = aiRequestHandler.removeQueuedPromptAt(idx, sid)
                    if (!removed.isNullOrBlank()) {
                        isRestoringDraft = true
                        promptInput.setText(removed)
                        promptInput.setSelection(removed.length)
                        isRestoringDraft = false
                        applyComposerSendStopState(aiRequestHandler.isGenerating())
                    }
                }
            }
            val label = TextView(ctx).apply {
                text = "${idx + 1}. $itemText"
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_text_secondary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val delBtn = TextView(ctx).apply {
                text = "✕"
                textSize = 11f
                setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_text_muted))
                setPadding((8 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    aiRequestHandler.removeQueuedPromptAt(idx, sid)
                }
            }
            row.addView(label)
            row.addView(delBtn)
            container.addView(row)
        }
    }

    private fun applyComposerSendStopState(isRunning: Boolean) {
        if (!isAdded || view == null) return
        val ctx = context ?: return

        if (isRunning) {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_stop_btn_8dp)
            ivComposerSendIcon.setImageResource(R.drawable.ic_stop)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.white)
            )
            btnComposerSend.contentDescription = "Stop generation"
            val hasSteerInput = !promptInput.text?.toString()?.trim().isNullOrEmpty()
            btnSteerQueue?.visibility = if (hasSteerInput) View.VISIBLE else View.GONE
            return
        }

        btnSteerQueue?.visibility = View.GONE
        val hasInput = !promptInput.text?.toString()?.trim().isNullOrEmpty() ||
            currentPendingImageBase64 != null ||
            currentAttachedFile != null ||
            attachedMentions.isNotEmpty()

        ivComposerSendIcon.setImageResource(R.drawable.ic_arrow_upward)
        btnComposerSend.contentDescription = "Send message"
        if (hasInput) {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_send_btn_8dp)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_send_btn_icon)
            )
        } else {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_send_btn_disabled_8dp)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_send_btn_disabled_icon)
            )
        }
    }



    fun setChatInputBlockedForHold(blocked: Boolean) {

        if (!isAdded || view == null) return

        view?.post {

            if (!isAdded || view == null) return@post

            holdRequestBanner.visibility = if (blocked) View.VISIBLE else View.GONE

            promptInput.isEnabled = !blocked

            promptInput.alpha = if (blocked) 0.5f else 1.0f

            newChatBtn.isEnabled = !blocked

            newChatBtn.alpha = if (blocked) 0.5f else 1.0f

            chatOverflowMenuBtn.isEnabled = !blocked

            chatOverflowMenuBtn.alpha = if (blocked) 0.5f else 1.0f

            modeSwitcherChipBtn.isEnabled = !blocked

            btnReasoningEffort.isEnabled = !blocked

            activeModelChipBtn.isEnabled = !blocked

        }

    }



    private var pendingScrollToLatestRunnable: Runnable? = null

    private fun scrollToLatest(smooth: Boolean, force: Boolean = false) {
        if (force) {
            userScrolledUp = false
            isUserDragging = false
        }
        if (!force && (userScrolledUp || isUserDragging)) return
        val count = chatMessageAdapter.itemCount
        if (count <= 0) return
        val target = count - 1

        pendingScrollToLatestRunnable?.let { chatRecyclerView.removeCallbacks(it) }
        val scrollAction = Runnable {
            pendingScrollToLatestRunnable = null
            if (!isAdded) return@Runnable
            if (!force && (userScrolledUp || isUserDragging)) return@Runnable
            val lm = chatRecyclerView.layoutManager as? LinearLayoutManager ?: return@Runnable
            val rvHeight = chatRecyclerView.height - chatRecyclerView.paddingTop - chatRecyclerView.paddingBottom
            val child = lm.findViewByPosition(target)

            if (child != null && rvHeight > 0) {
                val childHeight = child.height
                val offset = if (childHeight > rvHeight) rvHeight - childHeight else 0
                if (smooth) {
                    val currentBottom = child.bottom
                    val targetBottom = chatRecyclerView.height - chatRecyclerView.paddingBottom
                    val dy = currentBottom - targetBottom
                    if (dy > 0) {
                        chatRecyclerView.smoothScrollBy(0, dy)
                    }
                } else {
                    lm.scrollToPositionWithOffset(target, offset)
                }
            } else if (!smooth) {
                chatRecyclerView.scrollToPosition(target)
                chatRecyclerView.post {
                    if (!isAdded) return@post
                    if (!force && (userScrolledUp || isUserDragging)) return@post
                    val laidOutChild = lm.findViewByPosition(target)
                    if (laidOutChild != null && rvHeight > 0) {
                        val cHeight = laidOutChild.height
                        val targetOffset = if (cHeight > rvHeight) rvHeight - cHeight else 0
                        lm.scrollToPositionWithOffset(target, targetOffset)
                    }
                }
            } else {
                chatRecyclerView.smoothScrollToPosition(target)
            }
        }
        pendingScrollToLatestRunnable = scrollAction
        chatRecyclerView.post(scrollAction)
    }



    private fun restoreDraftText() {

        val savedDraft = sessionManager.getDraftText(userRootProject)

        if (savedDraft.isNotEmpty() && promptInput.text.isNullOrEmpty()) {

            isRestoringDraft = true

            promptInput.setText(savedDraft)

            promptInput.setSelection(savedDraft.length)

            isRestoringDraft = false

        }

    }



    private fun showConversationsPickerDialog() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val conversations = sessionManager.listConversations(userRootProject)
        val activeId = sessionManager.getActiveConversation(userRootProject).id
        val dateFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Conversations (${conversations.size})",
            "Tap to switch, long-press for rename/delete"
        ) { dialog?.dismiss() })

        val searchInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Filter conversations..."
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(10)
            }
        }
        shell.addView(searchInput)

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (300 * d).toInt()).apply {
                topMargin = px(10)
            }
        }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        shell.addView(scroll)

        fun renderList(query: String) {
            list.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) conversations else conversations.filter {
                it.title.lowercase().contains(q) ||
                    it.messages.any { m -> m.content.lowercase().contains(q) }
            }
            if (filtered.isEmpty()) {
                list.addView(TextView(ctx).apply {
                    text = "No matching conversations"
                    textSize = 12.5f
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
                    setPadding(px(4), px(16), px(4), px(16))
                    gravity = Gravity.CENTER
                })
                return
            }
            val runningSessionIds = if (::aiRequestHandler.isInitialized) {
                aiRequestHandler.getActiveRunningSessionIds()
            } else {
                sessionManager.getRunningSessionIds()
            }
            for (conv in filtered) {
                val isActive = conv.id == activeId
                val isRunning = conv.id in runningSessionIds
                val lastModelMsg = conv.messages.findLast { !it.modelId.isNullOrBlank() }
                val turns = conv.messages.count { it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER }
                val timeStr = dateFormat.format(Date(conv.updatedAt))

                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(12), px(10), px(10), px(10))
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                        ctx,
                        if (isActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL
                        else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                        if (isActive) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO
                        else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                        8
                    )
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = px(6)
                    }
                    isClickable = true
                    isFocusable = true
                }
                val logo = ImageView(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(px(18), px(18)).apply { marginEnd = px(10) }
                    com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(
                        this,
                        lastModelMsg?.providerId ?: agentsHelper.getProvider(),
                        lastModelMsg?.modelId
                    )
                }
                row.addView(logo)

                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(ctx).apply {
                    text = conv.title.ifBlank { "Untitled Conversation" }
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                col.addView(TextView(ctx).apply {
                    val runningPrefix = if (isRunning) "● Running · " else ""
                    text = "$runningPrefix$turns turn${if (turns == 1) "" else "s"} • $timeStr"
                    textSize = 11f
                    setTextColor(
                        if (isRunning) Color.parseColor("#3FB950")
                        else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                    )
                })
                row.addView(col)

                val moreBtn = TextView(ctx).apply {
                    text = "⋮"
                    textSize = 15f
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                    gravity = Gravity.CENTER
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                        ctx, com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_CHIP, 0, 6
                    )
                    layoutParams = LinearLayout.LayoutParams(px(28), px(28)).apply { marginStart = px(6) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog?.dismiss()
                        showConversationItemOptionsDialog(conv)
                    }
                }
                row.addView(moreBtn)

                row.setOnClickListener {
                    dialog?.dismiss()
                    val switched = sessionManager.switchConversation(conv.id, userRootProject)
                    if (switched != null) {
                        renderConversationState(switched)
                        refreshHeaderBar()
                    }
                }
                row.setOnLongClickListener {
                    dialog?.dismiss()
                    showConversationItemOptionsDialog(conv)
                    true
                }
                list.addView(row)
            }
        }

        renderList("")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderList(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            }
        }
        val newBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "+ New Chat", primary = true) {
            dialog?.dismiss()
            resetToNewChatCleanly()
        }
        footer.addView(newBtn)
        shell.addView(footer)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
    }

    private fun showConversationItemOptionsDialog(conv: ChatConversation) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx, conv.title.ifBlank { "Conversation" }, "Session Actions"
        ) { dialog?.dismiss() })

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(12)
            }
        }
        fun addActionRow(label: String, danger: Boolean = false, onClick: () -> Unit) {
            col.addView(TextView(ctx).apply {
                text = label
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(
                    if (danger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY
                )
                setPadding(px(12), px(11), px(12), px(11))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(7)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onClick()
                }
            })
        }

        addActionRow("Switch to this conversation") {
            val switched = sessionManager.switchConversation(conv.id, userRootProject)
            if (switched != null) {
                renderConversationState(switched)
                refreshHeaderBar()
                showSnackbar("Switched to: ${switched.title}")
            }
        }
        addActionRow("Rename conversation") {
            var renameDlg: androidx.appcompat.app.AlertDialog? = null
            val rShell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
            rShell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx, "Rename Conversation", null
            ) { renameDlg?.dismiss() })
            val input = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
                ctx, "Conversation Title", conv.title
            ).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = px(12)
                }
            }
            rShell.addView(input)

            val aiBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                ctx, "AI Suggest Title", indigo = true, heightDp = 34
            ) {}
            aiBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(34)).apply {
                topMargin = px(8)
            }
            aiBtn.setOnClickListener {
                aiBtn.isEnabled = false
                aiBtn.text = "Thinking..."
                viewLifecycleOwner.lifecycleScope.launch {
                    val suggested = withContext(Dispatchers.IO) {
                        com.tom.rv2ide.artificial.chat.SmartTitleGenerator.generateAiTitleWithFallback(conv, aiAgent)
                    }
                    if (suggested.isNotBlank()) {
                        input.setText(suggested)
                        input.setSelection(suggested.length)
                    }
                    aiBtn.isEnabled = true
                    aiBtn.text = "AI Suggest Title"
                }
            }
            rShell.addView(aiBtn)

            val rBtns = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = px(14)
                }
            }
            val cBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") { renameDlg?.dismiss() }
            cBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply { marginEnd = px(8) }
            val sBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save", primary = true) {
                val newTitle = input.text?.toString()?.trim().orEmpty()
                if (newTitle.isNotEmpty()) {
                    sessionManager.renameConversation(conv.id, newTitle)
                    renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }
                }
                renameDlg?.dismiss()
            }
            rBtns.addView(cBtn)
            rBtns.addView(sBtn)
            rShell.addView(rBtns)
            renameDlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, rShell, 0.90f, softInputAdjustResize = true)
        }
        addActionRow("Delete conversation", danger = true) {
            sessionManager.deleteConversation(conv.id, userRootProject)
            renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }
            showSnackbar("Deleted conversation")
        }

        shell.addView(col)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.88f)
    }

    private fun confirmClearConversation() {
        val active = sessionManager.getActiveConversation(userRootProject)
        if (active.messages.isEmpty()) {
            showSnackbar("Conversation is already empty")
            return
        }
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Clear Conversation?",
            "Clears messages in '${active.title}'"
        ) { dialog?.dismiss() })

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(16)
            }
        }
        val newBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "New Chat", indigo = true) {
            dialog?.dismiss()
            resetToNewChatCleanly()
        }
        newBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply { marginEnd = px(8) }
        val clearBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Clear", danger = true) {
            dialog?.dismiss()
            clearConversation()
        }
        btnRow.addView(newBtn)
        btnRow.addView(clearBtn)
        shell.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.88f)
    }



    fun refreshHeaderBar() {
        val ctx = context ?: return
        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        val profile = registryManager.getProfile(providerId)

        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)

        val shortModel = formatShortModelLabel(modelId)
        tvActiveModelName.text = shortModel
        ivActiveModelLogo?.let { com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(it, providerId, modelId) }
        updateReasoningEffortButton()

        val mode = com.tom.rv2ide.artificial.policy.AgentExecutionMode.getSavedMode(ctx)
        val syncedApproval = when (mode) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_TURBO
            else ->
                com.tom.rv2ide.artificial.policy.ApprovalManager.MODE_APPROVE
        }
        com.tom.rv2ide.artificial.policy.ApprovalManager.setApprovalMode(ctx, syncedApproval)
        updateModeSwitcherButton(mode)

        val activeConv = sessionManager.getActiveConversation(userRootProject)
        val estTokens = sessionManager.getEffectiveContextTokens(activeConv)
        val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT
        val estStr = if (estTokens >= 1000) String.format(Locale.US, "%.1fk", estTokens / 1000.0) else "$estTokens"
        val limitStr = if (limit >= 1000) String.format(Locale.US, "%dk", limit / 1000) else "$limit"
        liveTokenBadge.text = "$estStr / $limitStr"

        val cfg = webSearchManager.getConfig()
        explicitWebSearchActive = cfg.enabled
        val geminiGrounding = profile?.protocol == ApiProtocol.GEMINI_NATIVE && profile.enableGeminiNativeGrounding
        val searchStatus = webSearchManager.getSearchStatus(cfg, geminiGrounding)

        when (searchStatus) {
            WebSearchStatus.READY -> {
                webSearchToggleBtn.setBackgroundResource(R.drawable.bg_ai_chip_indigo_6dp)
                ivWebSearchIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_accent_indigo)
                )
            }
            WebSearchStatus.NEEDS_CONFIG -> {
                webSearchToggleBtn.setBackgroundResource(R.drawable.bg_ai_hold_banner_8dp)
                ivWebSearchIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_status_warning)
                )
            }
            WebSearchStatus.DISABLED -> {
                webSearchToggleBtn.setBackgroundResource(R.drawable.bg_ai_chip_6dp)
                ivWebSearchIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_text_muted)
                )
            }
        }
        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }
    }

    private fun formatShortModelLabel(modelId: String): String {
        val raw = modelId.substringAfterLast("/").trim()
        if (raw.isBlank()) return "Select Model"
        return when {
            raw.contains("gemini-3.8-flash-tiered", true) -> "Gemini 3.8 Flash"
            raw.contains("gemini-3.8-flash-high", true) -> "Gemini 3.8 High"
            raw.contains("gemini-3.8-flash-medium", true) -> "Gemini 3.8 Med"
            raw.contains("gemini-3.8-flash-low", true) -> "Gemini 3.8 Low"
            raw.contains("claude-sonnet-4-6", true) -> "Sonnet 4.6"
            raw.contains("claude-opus-4-6", true) -> "Opus 4.6"
            raw.contains("claude-3-7-sonnet", true) -> "Sonnet 3.7"
            raw.contains("gemini-2.5-flash", true) -> "Gemini 2.5 Flash"
            raw.contains("gemini-2.5-pro", true) -> "Gemini 2.5 Pro"
            else -> raw
        }
    }



    private fun showContextInspectorDialog() {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(dpVal: Int): Int = (dpVal * d).toInt()

        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        val profile = registryManager.getProfile(providerId)
        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)
        val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(14), px(16), px(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(8).toFloat()
                setColor(Color.parseColor("#0D0F12"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
        }

        // Top Header
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(ctx).apply {
            text = "Context Inspector"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F1F3F5"))
        }
        val subTv = TextView(ctx).apply {
            text = "${profile?.displayName ?: providerId} · ${formatShortModelLabel(modelId)}"
            textSize = 11.5f
            setTextColor(Color.parseColor("#9AA3B2"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)
        titleCol.addView(subTv)
        headerRow.addView(titleCol)

        var dialogRef: androidx.appcompat.app.AlertDialog? = null

        val modelInfoBtn = TextView(ctx).apply {
            text = "Model Info"
            textSize = 11.5f
            setTextColor(Color.parseColor("#6E8BFF"))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(px(10), px(5), px(10), px(5))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor("#1D212A"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialogRef?.dismiss()
                showModelInformationDialog()
            }
        }
        headerRow.addView(modelInfoBtn)
        root.addView(headerRow)

        // Usage Progress Card (8dp rounded square)
        val usageCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(8).toFloat()
                setColor(Color.parseColor("#16191F"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(12)
            }
        }
        val usageText = TextView(ctx).apply {
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#F1F3F5"))
        }
        val progressBar = com.google.android.material.progressindicator.LinearProgressIndicator(ctx).apply {
            max = 100
            trackThickness = px(6)
            trackCornerRadius = px(3)
            trackColor = Color.parseColor("#252B37")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(8)
            }
        }
        val metricsText = TextView(ctx).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#9AA3B2"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(7)
            }
        }
        val sessionTelemetryText = TextView(ctx).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#6B7280"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(4)
            }
        }
        usageCard.addView(usageText)
        usageCard.addView(progressBar)
        usageCard.addView(metricsText)
        usageCard.addView(sessionTelemetryText)
        root.addView(usageCard)

        // Live IDE Scope Chips (6dp rounded square)
        val scopeHeader = TextView(ctx).apply {
            text = "LIVE IDE SCOPE"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#6B7280"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(12)
                bottomMargin = px(6)
            }
        }
        root.addView(scopeHeader)

        val scopeGrid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun addScopeChipRow(vararg pairs: Pair<String, Pair<String, Int>>) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = px(6)
                }
            }
            pairs.forEachIndexed { idx, (label, valAndColor) ->
                val chip = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(10), px(7), px(10), px(7))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = px(6).toFloat()
                        setColor(Color.parseColor("#1D212A"))
                        setStroke(px(1), Color.parseColor("#282E3A"))
                    }
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < pairs.size - 1) marginEnd = px(6)
                    }
                }
                val kTv = TextView(ctx).apply {
                    text = label
                    textSize = 10f
                    setTextColor(Color.parseColor("#6B7280"))
                }
                val vTv = TextView(ctx).apply {
                    text = valAndColor.first
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(valAndColor.second)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                chip.addView(kTv)
                chip.addView(vTv)
                row.addView(chip)
            }
            scopeGrid.addView(row)
        }

        val projName = userRootProject.takeIf { it.isNotBlank() }?.let { File(it).name } ?: "None"
        val buildModeName = try {
            if (com.tom.rv2ide.builder.SharedBuildOrchestrator.getCurrentBuildMode() == com.tom.rv2ide.builder.BuildMode.OFFLINE_NDK) {
                "Offline NDK"
            } else {
                "Gradle"
            }
        } catch (_: Throwable) {
            "Gradle"
        }
        val activeFileName = getCurrentFile()?.name ?: "None"
        val errorCount = try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getAllProblemFileGroups().sumOf { it.errorCount }
        } catch (_: Throwable) {
            0
        }
        val execModeLabel = when (com.tom.rv2ide.artificial.policy.AgentExecutionMode.getSavedMode(ctx)) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS -> "Turbo"
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT -> "Approve"
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE -> "Plan"
        }

        addScopeChipRow(
            "Project" to (projName to Color.parseColor("#E2E8F0")),
            "Build Mode" to (buildModeName to Color.parseColor("#6E8BFF"))
        )
        addScopeChipRow(
            "Open File" to (activeFileName to Color.parseColor("#CBD5E1")),
            "Errors" to ("$errorCount" to Color.parseColor(if (errorCount > 0) "#F85149" else "#3FB950")),
            "Agent Mode" to (execModeLabel to Color.parseColor("#E2E8F0"))
        )
        val projectRootForRules = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        val activeRelForRules = getCurrentFile()?.let { f ->
            projectRootForRules?.let { root ->
                try { f.relativeTo(root).path.replace('\\', '/') } catch (_: Throwable) { f.name }
            } ?: f.name
        }
        val rulesBundle = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx)
            .resolveActiveRules(projectRootForRules, listOfNotNull(activeRelForRules))
        val hasActiveRules = rulesBundle.activeSources.isNotEmpty()
        val rulesChip = TextView(ctx).apply {
            text = if (hasActiveRules) {
                "✓ Rules Active: ${rulesBundle.activeSources.joinToString(" · ")}"
            } else {
                "○ Rules: None active (tap Manage Rules to add)"
            }
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor(if (hasActiveRules) "#3FB950" else "#9AA3B2"))
            setPadding(px(8), px(4), px(8), px(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor(if (hasActiveRules) "#112419" else "#1D212A"))
                setStroke(px(1), Color.parseColor(if (hasActiveRules) "#234E2E" else "#282E3A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        scopeGrid.addView(rulesChip)
        root.addView(scopeGrid)

        // Action Buttons (6dp rounded square)
        val actionsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(8)
            }
        }

        fun updateInspectorStats() {
            val conv = sessionManager.getActiveConversation(userRootProject)
            val estTokens = sessionManager.getEffectiveContextTokens(conv)
            val pctDouble = ((estTokens.toDouble() / limit.toDouble()) * 100.0).coerceIn(0.0, 100.0)
            val pctInt = pctDouble.toInt()
            val estStr = if (estTokens >= 1000) String.format(Locale.US, "%.1fk", estTokens / 1000.0) else "$estTokens"
            val limitStr = if (limit >= 1000) String.format(Locale.US, "%dk", limit / 1000) else "$limit"
            usageText.text = String.format(Locale.US, "%s / %s tokens (%.1f%%)", estStr, limitStr, pctDouble)
            val barColor = when {
                pctInt >= 90 -> Color.parseColor("#F85149")
                pctInt >= 75 -> Color.parseColor("#D29922")
                else -> Color.parseColor("#6E8BFF")
            }
            progressBar.progress = pctInt
            progressBar.setIndicatorColor(barColor)

            val lastUsage = aiAgent.getLastTokenUsage()
            metricsText.text = if (lastUsage != null) {
                val cached = lastUsage.cachedPromptTokens ?: 0
                val reason = lastUsage.thinkingTokens ?: 0
                val parts = mutableListOf("In: ${lastUsage.promptTokens}", "Out: ${lastUsage.completionTokens}")
                if (reason > 0) parts.add("Think: $reason")
                if (cached > 0) parts.add("Cached: $cached")
                "Last Turn · ${parts.joinToString(" · ")} · ${conv.messages.size} msgs"
            } else {
                "${conv.messages.size} message${if (conv.messages.size == 1) "" else "s"} in conversation"
            }

            val telem = com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(ctx).getSessionSummary()
            val avgSpeedStr = if (telem.avgTokensPerSecond > 0.0) String.format(Locale.US, "%.1f tok/s", telem.avgTokensPerSecond) else "-- tok/s"
            val avgTtftStr = if (telem.avgTtftSeconds > 0.0) String.format(Locale.US, "%.1fs", telem.avgTtftSeconds) else "--"
            sessionTelemetryText.text = "Session Telemetry · Avg $avgSpeedStr · TTFT $avgTtftStr · In ${telem.promptTokens} / Out ${telem.completionTokens} · Failed tools: ${telem.failedToolCount}"
        }
        updateInspectorStats()

        val compactBtn = TextView(ctx).apply {
            text = "Compact Context"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#6E8BFF"))
            gravity = Gravity.CENTER
            minHeight = px(38)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor("#1A2238"))
                setStroke(px(1), Color.parseColor("#3A4D8F"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(8)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                performManualContextCompaction {
                    updateInspectorStats()
                }
            }
        }
        val clearBtn = TextView(ctx).apply {
            text = "Clear Chat"
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F85149"))
            gravity = Gravity.CENTER
            minHeight = px(38)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor("#261316"))
                setStroke(px(1), Color.parseColor("#522328"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialogRef?.dismiss()
                confirmClearConversation()
            }
        }
        val rulesBtn = TextView(ctx).apply {
            text = "Manage Rules"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            minHeight = px(38)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor("#1D212A"))
                setStroke(px(1), Color.parseColor("#282E3A"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginEnd = px(8)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                dialogRef?.dismiss()
                openRulesManagerDialog()
            }
        }
        actionsRow.addView(rulesBtn)
        actionsRow.addView(compactBtn)
        actionsRow.addView(clearBtn)
        root.addView(actionsRow)

        dialogRef = MaterialAlertDialogBuilder(ctx)
            .setView(root)
            .create()
            .also { dlg ->
                dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                dlg.show()
            }
    }

    private fun showModelInformationDialog() {

        val providerId = agentsHelper.getProvider()

        val modelId = agentsHelper.getAgent()

        val profile = registryManager.getProfile(providerId)

        val providerName = profile?.displayName ?: providerId

        val hasKey = registryManager.hasProviderApiKey(providerId) || profile?.authStyle?.name == "NONE"

        val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)



        val dialogView = layoutInflater.inflate(R.layout.dialog_model_info, null)

        val modelIconView = dialogView.findViewById<ImageView>(R.id.dialogModelIcon)
        modelIconView?.let {
            com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(it, providerId, modelId)
        }
        val agyDiagHintView = dialogView.findViewById<TextView>(R.id.dialogAgyDiagnosticHint)
        val btnCloseModelInfo = dialogView.findViewById<View>(R.id.dialogBtnCloseModelInfo)

        val titleView = dialogView.findViewById<TextView>(R.id.dialogModelTitle)

        val statusView = dialogView.findViewById<TextView>(R.id.dialogProviderStatus)

        val contextView = dialogView.findViewById<TextView>(R.id.dialogContextLength)

        val maxOutputView = dialogView.findViewById<TextView>(R.id.dialogMaxOutput)

        val reasoningEngineView = dialogView.findViewById<TextView>(R.id.dialogReasoningEngine)

        val knowledgeCutoffView = dialogView.findViewById<TextView>(R.id.dialogKnowledgeCutoff)

        val meterText = dialogView.findViewById<TextView>(R.id.dialogContextMeterText)

        val progressBar = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogContextProgress)

        val standardQuotaContainer = dialogView.findViewById<View>(R.id.dialogStandardQuotaContainer)
        val antigravityQuotaContainer = dialogView.findViewById<View>(R.id.dialogAntigravityQuotaContainer)
        val agyHintText = dialogView.findViewById<TextView>(R.id.dialogAgyActiveQuotaBucketHint)
        val agy5hText = dialogView.findViewById<TextView>(R.id.dialogAntigravity5hText)
        val agy5hProgress = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogAntigravity5hProgress)
        val agyWeeklyText = dialogView.findViewById<TextView>(R.id.dialogAntigravityWeeklyText)
        val agyWeeklyProgress = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogAntigravityWeeklyProgress)
        val agyClaude5hText = dialogView.findViewById<TextView>(R.id.dialogAntigravityClaude5hText)
        val agyClaude5hProgress = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogAntigravityClaude5hProgress)
        val agyClaudeWeeklyText = dialogView.findViewById<TextView>(R.id.dialogAntigravityClaudeWeeklyText)
        val agyClaudeWeeklyProgress = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogAntigravityClaudeWeeklyProgress)
        val btnRefreshAgyQuota = dialogView.findViewById<View>(R.id.dialogBtnRefreshAntigravityQuota)

        val remainingMeterText = dialogView.findViewById<TextView>(R.id.dialogRemainingBudgetText)

        val remainingProgressBar = dialogView.findViewById<com.google.android.material.progressindicator.LinearProgressIndicator>(R.id.dialogRemainingBudgetProgress)

        val standardQuotaRing = dialogView.findViewById<com.tom.rv2ide.artificial.quota.QuotaRingView>(R.id.dialogStandardQuotaRing)

        val btnRefreshQuota = dialogView.findViewById<View>(R.id.dialogBtnRefreshQuota)

        val chipTool = dialogView.findViewById<TextView>(R.id.chipToolCalling)
        val chipVis = dialogView.findViewById<TextView>(R.id.chipVision)
        val chipStream = dialogView.findViewById<TextView>(R.id.chipStreaming)
        val chipReason = dialogView.findViewById<TextView>(R.id.chipReasoning)
        val chipCode = dialogView.findViewById<TextView>(R.id.chipCodeEdit)
        val chipSearch = dialogView.findViewById<TextView>(R.id.chipWebSearch)

        val hasTools = caps.supportsTools != TriStateCapability.UNSUPPORTED
        chipTool?.visibility = if (hasTools) View.VISIBLE else View.GONE

        val hasVision = caps.inputModalities?.any { it.contains("vision", true) || it.contains("image", true) } == true ||
            modelId.contains("vision", true) || modelId.contains("omni", true) || modelId.contains("gpt-4o", true) || modelId.contains("gemini", true)
        chipVis?.visibility = if (hasVision) View.VISIBLE else View.GONE

        val hasStreaming = profile?.streamingEnabled == true
        chipStream?.visibility = if (hasStreaming) View.VISIBLE else View.GONE

        val hasReasoning = modelId.contains("o1", true) || modelId.contains("o3", true) || modelId.contains("r1", true) ||
            modelId.contains("reason", true) || modelId.contains("thinking", true) || modelId.contains("terra", true)
        chipReason?.visibility = if (hasReasoning) View.VISIBLE else View.GONE

        val searchConfig = webSearchManager.getConfig()
        val hasSearch = searchConfig.enabled || explicitWebSearchActive
        chipSearch?.visibility = if (hasSearch) View.VISIBLE else View.GONE
        chipCode?.visibility = View.VISIBLE

        val breakdownText = dialogView.findViewById<TextView>(R.id.dialogTokenBreakdownText)

        val cumulativeText = dialogView.findViewById<TextView>(R.id.dialogCumulativeText)

        val accountQuotaView = dialogView.findViewById<TextView>(R.id.dialogAccountQuotaText)

        val activeKeyRing = dialogView.findViewById<com.tom.rv2ide.artificial.quota.QuotaRingView>(R.id.dialogActiveKeyRing)
        val activeKeyLabel = dialogView.findViewById<TextView>(R.id.dialogActiveKeyLabel)
        val activeKeyPoolSummary = dialogView.findViewById<TextView>(R.id.dialogActiveKeyPoolSummary)
        val btnSwitchCredential = dialogView.findViewById<TextView>(R.id.dialogBtnSwitchCredential)

        val ctxWindowRowText = dialogView.findViewById<TextView>(R.id.dialogContextWindowRowText)
        val reqSentRowText = dialogView.findViewById<TextView>(R.id.dialogRequestsSentRowText)
        val inputTokRowText = dialogView.findViewById<TextView>(R.id.dialogInputTokensRowText)
        val outputTokRowText = dialogView.findViewById<TextView>(R.id.dialogOutputTokensRowText)
        val speedRowText = dialogView.findViewById<TextView>(R.id.dialogSpeedRowText)

        val compactBtn = dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.dialogBtnCompactContext)



        titleView.text = modelId

        val connStatus = when {
            profile == null -> if (hasKey) "● Ready" else "○ Key Required"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.VERIFIED -> "● Ready (Verified)"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.TEST_FAILED -> "✕ Test Failed"
            registryManager.getConnectionState(profile) == ProviderConnectionStatus.CONFIGURED_UNTESTED -> "○ Configured (Untested)"
            else -> "○ Key Required"
        }

        statusView.text = "$providerName • $connStatus"



        val ctx = caps.contextLength

        contextView.text = if (ctx != null && ctx > 0) {

            val chars = ctx * 4

            String.format("%,d tokens (~%.1fM chars)", ctx, chars / 1_000_000.0)

        } else {

            "Standard Context Window (Auto-budgeted)"

        }



        // 1. Max Output Generation Ceiling
        val maxOut = caps.maxOutputTokens ?: when {
            modelId.contains("claude-3-7", true) || modelId.contains("claude-3.7", true) -> 65536
            modelId.contains("claude-3-5", true) || modelId.contains("claude-3.5", true) -> 8192
            modelId.contains("gemini-2.5-pro", true) || modelId.contains("gemini-2.0-pro", true) -> 65536
            modelId.contains("gemini-2.5-flash", true) || modelId.contains("gemini-2.0-flash", true) -> 8192
            modelId.contains("gpt-4o", true) -> 16384
            modelId.contains("o1", true) || modelId.contains("o3", true) -> 65536
            else -> 8192
        }
        val maxChars = (maxOut * 4) / 1000.0
        maxOutputView.text = String.format(Locale.US, "%,d tokens (~%.0fk chars)", maxOut, maxChars)

        // 2. Reasoning & Thinking Architecture
        reasoningEngineView.text = when {
            modelId.contains("o1", true) || modelId.contains("o3", true) || modelId.contains("r1", true) ||
            modelId.contains("thinking", true) || modelId.contains("reason", true) ->
                "⚡ Extended CoT • Deep Reasoning Active"
            providerId.contains("antigravity", true) || providerId.contains("agy", true) ->
                "Autonomous ReAct & Tool Multi-Step Planning"
            modelId.contains("claude", true) ->
                "Adaptive Chain-of-Thought (Extended Thinking)"
            modelId.contains("flash", true) ->
                "Direct Latency-Optimized High-Speed Stream"
            else ->
                "Standard Direct Generation (Zero-Shot)"
        }

        // 3. Knowledge Cutoff & Freshness
        val isWebSearchEnabled = webSearchManager.getConfig().enabled || explicitWebSearchActive
        knowledgeCutoffView.text = when {
            isWebSearchEnabled -> "🌐 Live Grounded (Real-Time Web)"
            providerId.contains("antigravity", true) || providerId.contains("agy", true) -> "🌐 March 2026 (Live CodeAssist)"
            modelId.contains("gemini", true) -> "March 2026 (Continuous Index)"
            modelId.contains("claude", true) -> "October 2024 (Indexed)"
            modelId.contains("gpt-4o", true) || modelId.contains("o1", true) || modelId.contains("o3", true) -> "October 2024 (Indexed)"
            modelId.contains("deepseek", true) -> "December 2024 (Checkpoint)"
            else -> "Up to Date (Dynamic Grounding)"
        }



        fun updateTelemetryUi() {

            val conv = sessionManager.getActiveConversation(userRootProject)

            val estTokens = sessionManager.getEffectiveContextTokens(conv)

            val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT

            val pct = ((estTokens.toDouble() / limit.toDouble()) * 100.0).coerceIn(0.0, 100.0).toInt()



            meterText?.text = String.format(Locale.US, "%,d / %,d tk (%d%%)", estTokens, limit, pct)

            progressBar?.progress = pct

            val ctxCtx = requireContext()
            val oauthReg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctxCtx)
            val keyPoolMgr = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(ctxCtx)
            val oauthAccounts = oauthReg.getAccounts(providerId)
            val activeOAuthAcc = oauthReg.getActiveAccount(providerId)
            val poolKeys = keyPoolMgr.getKeys(providerId)
            val activePoolKey = keyPoolMgr.getActiveEntry(providerId)

            var activeKeyReqsToday = 0
            if (oauthAccounts.isNotEmpty() && activeOAuthAcc != null) {
                val accIndex = oauthAccounts.indexOfFirst { it.id == activeOAuthAcc.id }.let { if (it >= 0) it + 1 else 1 }
                val masked = com.tom.rv2ide.artificial.auth.EmailMasker.formatEmailForDisplay(
                    ctxCtx,
                    activeOAuthAcc.email.ifBlank { activeOAuthAcc.plan.ifBlank { "Signed In" } }
                )
                activeKeyLabel?.text = "Active: Account $accIndex ($masked)"
                val healthyCount = oauthAccounts.count {
                    !it.isQuotaExhausted && it.status == com.tom.rv2ide.artificial.auth.OAuthAccountStatus.HEALTHY
                }
                activeKeyPoolSummary?.text = "$healthyCount of ${oauthAccounts.size} account${if (oauthAccounts.size == 1) "" else "s"} healthy"
                activeKeyRing?.bindFromUsage(
                    usedPercent = activeOAuthAcc.usedPercent,
                    isExhausted = activeOAuthAcc.isQuotaExhausted || activeOAuthAcc.status == com.tom.rv2ide.artificial.auth.OAuthAccountStatus.EXHAUSTED,
                    isRateLimited = activeOAuthAcc.status == com.tom.rv2ide.artificial.auth.OAuthAccountStatus.RATE_LIMITED,
                    isHealthyUnknown = activeOAuthAcc.usedPercent == null
                )
                btnSwitchCredential?.visibility = View.VISIBLE
                btnSwitchCredential?.text = if (oauthAccounts.size > 1) "Switch Account" else "Accounts"
                btnSwitchCredential?.setOnClickListener {
                    val labels = oauthAccounts.mapIndexed { idx, acc ->
                        val mark = if (acc.id == activeOAuthAcc.id) "✓ " else ""
                        val m = com.tom.rv2ide.artificial.auth.EmailMasker.formatEmailForDisplay(ctxCtx, acc.email.ifBlank { acc.plan })
                        val st = if (acc.isQuotaExhausted) "Exhausted" else acc.status.name.lowercase()
                        "${mark}Account ${idx + 1} ($m) · $st"
                    }.toTypedArray()
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(ctxCtx)
                        .setTitle("Switch Active $providerName Account")
                        .setItems(labels) { _, which ->
                            val picked = oauthAccounts[which]
                            oauthReg.setActiveAccount(providerId, picked.id)
                            com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctxCtx, providerId, picked.accessToken)
                            aiAgent.reinitializeWithSelectedModel()
                            updateTelemetryUi()
                            showSnackbar("Switched to Account ${which + 1}")
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else if (poolKeys.isNotEmpty() && activePoolKey != null) {
                val keyIdx = poolKeys.indexOfFirst { it.id == activePoolKey.id }.let { if (it >= 0) it + 1 else 1 }
                activeKeyReqsToday = activePoolKey.requestsUsedToday
                activeKeyLabel?.text = "Active: API Key $keyIdx (${activePoolKey.maskedPreview})"
                val healthyCount = poolKeys.count { it.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.HEALTHY }
                activeKeyPoolSummary?.text = "$healthyCount of ${poolKeys.size} key${if (poolKeys.size == 1) "" else "s"} healthy"
                activeKeyRing?.bindFromUsage(
                    usedPercent = activePoolKey.usedPercent,
                    isExhausted = activePoolKey.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.EXHAUSTED ||
                        activePoolKey.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.INVALID,
                    isRateLimited = activePoolKey.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.RATE_LIMITED,
                    isHealthyUnknown = activePoolKey.status == com.tom.rv2ide.artificial.providers.KeyEntryStatus.HEALTHY && activePoolKey.usedPercent == null
                )
                btnSwitchCredential?.visibility = View.VISIBLE
                btnSwitchCredential?.text = if (poolKeys.size > 1) "Switch Key" else "Keys"
                btnSwitchCredential?.setOnClickListener {
                    val labels = poolKeys.mapIndexed { idx, entry ->
                        val mark = if (entry.id == activePoolKey.id) "✓ " else ""
                        val st = when (entry.status) {
                            com.tom.rv2ide.artificial.providers.KeyEntryStatus.HEALTHY -> entry.quotaSummary ?: "Healthy"
                            else -> entry.status.name.lowercase()
                        }
                        "${mark}API Key ${idx + 1} (${entry.maskedPreview}) · $st"
                    }.toTypedArray()
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(ctxCtx)
                        .setTitle("Switch Active $providerName Key")
                        .setItems(labels) { _, which ->
                            val picked = poolKeys[which]
                            keyPoolMgr.setActiveKey(providerId, picked.id)
                            aiAgent.reinitializeWithSelectedModel()
                            updateTelemetryUi()
                            showSnackbar("Switched to API Key ${which + 1}")
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } else if (profile?.authStyle == com.tom.rv2ide.artificial.providers.AuthStyle.NONE) {
                activeKeyLabel?.text = "Auth: None (Local / LAN)"
                activeKeyPoolSummary?.text = profile.baseUrl
                activeKeyRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.HEALTHY_UNLIMITED, 0f)
                btnSwitchCredential?.visibility = View.GONE
            } else {
                val rawStored = com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(ctxCtx, providerId).orEmpty()
                if (rawStored.isNotBlank()) {
                    val preview = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.buildMaskedPreview(rawStored)
                    activeKeyLabel?.text = "Active: API Key 1 ($preview)"
                    activeKeyPoolSummary?.text = "1 of 1 healthy"
                    activeKeyRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.HEALTHY_UNLIMITED, 0f)
                } else {
                    activeKeyLabel?.text = "No API Key / Account Configured"
                    activeKeyPoolSummary?.text = "Tap Configure below to add credentials"
                    activeKeyRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.EXHAUSTED, 1f)
                }
                btnSwitchCredential?.visibility = View.GONE
            }

            val telemSummary = com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(ctxCtx).getSessionSummary()
            val lastCtxTok = if (conv.lastPromptTokens > 0) conv.lastPromptTokens else estTokens
            ctxWindowRowText?.text = String.format(Locale.US, "Context Window: %,d / %,d (%d%%)", lastCtxTok, limit, pct)
            val sessReqs = conv.sessionRequests
            val reqTodayStr = if (activeKeyReqsToday > 0) " · $activeKeyReqsToday today on key" else ""
            reqSentRowText?.text = "Requests Sent: $sessReqs this chat$reqTodayStr"
            val totalIn = if (conv.sessionPromptTokens > 0L) conv.sessionPromptTokens else telemSummary.promptTokens
            val totalCached = if (conv.sessionPromptTokens > 0L) conv.sessionCachedTokens else telemSummary.cachedTokens
            val totalFresh = (totalIn - totalCached).coerceAtLeast(0L)
            val totalOut = if (conv.sessionCompletionTokens > 0L) conv.sessionCompletionTokens else telemSummary.completionTokens
            inputTokRowText?.text = String.format(Locale.US, "Input Tokens: %,d (Cached: %,d · Fresh: %,d)", totalIn, totalCached, totalFresh)
            outputTokRowText?.text = String.format(Locale.US, "Output Tokens: %,d", totalOut)
            val avgSpeedStr = if (telemSummary.avgTokensPerSecond > 0.0) String.format(Locale.US, "%.1f tok/s", telemSummary.avgTokensPerSecond) else "-- tok/s"
            val avgTtftStr = if (telemSummary.avgTtftSeconds > 0.0) String.format(Locale.US, "%.2fs", telemSummary.avgTtftSeconds) else "--"
            speedRowText?.text = "Speed: $avgSpeedStr · Avg TTFT $avgTtftStr"

            // Dynamic Account Quota Remaining Logic & Live Refresh (Strictly keyed by providerId)
            fun updateQuotaTelemetry(manual: Boolean = false) {
                val oauthRegistry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(requireContext())
                val isAntigravity = providerId.equals("antigravity", ignoreCase = true) ||
                    providerId.equals("agy", ignoreCase = true) ||
                    providerId.equals("google-antigravity", ignoreCase = true) ||
                    providerId.equals("google_antigravity", ignoreCase = true) ||
                    profile?.id?.contains("antigravity", ignoreCase = true) == true

                val activeAccount = if (isAntigravity) {
                    oauthRegistry.getActiveAccount("antigravity")
                        ?: oauthRegistry.getAllAccounts().firstOrNull { it.provider.contains("antigravity", ignoreCase = true) }
                } else {
                    oauthRegistry.getActiveAccount(providerId)
                }

                if (isAntigravity) {
                    standardQuotaContainer?.visibility = View.GONE
                    antigravityQuotaContainer?.visibility = View.VISIBLE

                    val isClaude = modelId.contains("claude", ignoreCase = true)
                    agyHintText?.text = if (isClaude) {
                        "Active model uses Anthropic Claude quota pool"
                    } else {
                        "Active model uses Google Gemini quota pool"
                    }

                    val tokenToUse = activeAccount?.accessToken?.takeIf { it.isNotBlank() }
                        ?: context?.let { com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(it, "antigravity") }
                        ?: context?.let { com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(it, "google") }
                        ?: oauthRegistry.getActiveAccount("google")?.accessToken

                    if (tokenToUse.isNullOrBlank()) {
                        val cannotFetch = "Sign in to Antigravity"
                        agy5hText?.text = cannotFetch
                        agyWeeklyText?.text = cannotFetch
                        agyClaude5hText?.text = cannotFetch
                        agyClaudeWeeklyText?.text = cannotFetch
                        accountQuotaView?.text = "Account Quota: Not signed in to Antigravity"
                        return
                    }

                    val isExhaustedCached = activeAccount?.isQuotaExhausted == true
                    agy5hText?.text = if (isExhaustedCached) "Refreshing token..." else "Fetching..."
                    agyWeeklyText?.text = if (isExhaustedCached) "Refreshing token..." else "Fetching..."
                    agyClaude5hText?.text = if (isExhaustedCached) "Refreshing token..." else "Fetching..."
                    agyClaudeWeeklyText?.text = if (isExhaustedCached) "Refreshing token..." else "Fetching..."

                    viewLifecycleOwner.lifecycleScope.launch {
                        val coordinator = com.tom.rv2ide.artificial.quota.AntigravityQuotaCoordinator.instance
                        val projId = withContext(Dispatchers.IO) {
                            com.tom.rv2ide.artificial.auth.AntigravityManager.getOrResolveProjectIdSync(tokenToUse)
                        }
                        val ok = coordinator.refresh(
                            token = tokenToUse,
                            projectId = projId,
                            force = manual,
                            targetModelId = modelId,
                            accountKey = activeAccount?.id ?: providerId
                        )
                        val snapshot = coordinator.getUiModelSnapshot()

                        fun applyUiModel(
                            uiModel: com.tom.rv2ide.artificial.quota.QuotaBucketUiModel,
                            tv: TextView?,
                            pb: com.google.android.material.progressindicator.LinearProgressIndicator?
                        ) {
                            val resetSuffix = if (!uiModel.resetText.isNullOrBlank()) " • ${uiModel.resetText}" else ""
                            tv?.text = "${uiModel.valueText}$resetSuffix"
                            tv?.setTextColor(uiModel.indicatorColorInt)
                            pb?.progress = uiModel.progress
                            pb?.setIndicatorColor(uiModel.indicatorColorInt)
                        }

                        applyUiModel(snapshot.gemini5h, agy5hText, agy5hProgress)
                        applyUiModel(snapshot.geminiWeekly, agyWeeklyText, agyWeeklyProgress)
                        applyUiModel(snapshot.thirdParty5h, agyClaude5hText, agyClaude5hProgress)
                        applyUiModel(snapshot.thirdPartyWeekly, agyClaudeWeeklyText, agyClaudeWeeklyProgress)

                        val primaryUi = if (isClaude) snapshot.thirdParty5h else snapshot.gemini5h
                        accountQuotaView?.text = if (ok) {
                            "Account Quota: ${snapshot.lastUpdatedSummary}"
                        } else {
                            "Account Quota: ${primaryUi.freshnessText}"
                        }
                        val diagHint = snapshot.diagnosticHint
                        val hasMissingOrErr = !snapshot.gemini5h.isAvailable ||
                            !snapshot.geminiWeekly.isAvailable ||
                            !snapshot.thirdParty5h.isAvailable ||
                            !snapshot.thirdPartyWeekly.isAvailable
                        if (!diagHint.isNullOrBlank() && (!ok || hasMissingOrErr)) {
                            agyDiagHintView?.text = "Endpoint: $diagHint"
                            agyDiagHintView?.visibility = View.VISIBLE
                        } else {
                            agyDiagHintView?.visibility = View.GONE
                        }

                        if ((snapshot.gemini5h.progress > 0 || snapshot.geminiWeekly.progress > 0) && activeAccount?.isQuotaExhausted == true) {
                            oauthRegistry.unmarkQuotaExhausted(activeAccount.id)
                        }

                        if (manual) {
                            val msg = if (ok) "Antigravity quota refreshed (${snapshot.lastUpdatedSummary})" else "Antigravity quota failed: ${primaryUi.freshnessText}"
                            showSnackbar(msg)
                        }
                    }
                } else {
                    standardQuotaContainer?.visibility = View.VISIBLE
                    antigravityQuotaContainer?.visibility = View.GONE

                    val keyPool = context?.let { com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(it) }
                    val activePoolPair = keyPool?.getActiveHealthyKey(providerId)
                        ?: keyPool?.getActiveEntry(providerId)?.let { e -> keyPool.getPlaintextKey(providerId, e.id)?.let { k -> Pair(e, k) } }

                    val tokenToUse = activeAccount?.accessToken?.takeIf { it.isNotBlank() }
                        ?: activePoolPair?.second?.takeIf { it.isNotBlank() }
                        ?: context?.let { com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(it, providerId) }

                    if (tokenToUse.isNullOrBlank() && profile?.authStyle != com.tom.rv2ide.artificial.providers.AuthStyle.NONE) {
                        val msg = "API key / auth not configured"
                        remainingMeterText?.text = msg
                        remainingMeterText?.setTextColor(android.graphics.Color.parseColor("#9E9E9E"))
                        remainingProgressBar?.progress = 0
                        remainingProgressBar?.setIndicatorColor(android.graphics.Color.parseColor("#555555"))
                        standardQuotaRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.UNCHECKED)
                        accountQuotaView?.text = "Account Quota: $msg"
                        return
                    }

                    remainingMeterText?.text = "Fetching quota..."
                    remainingMeterText?.setTextColor(android.graphics.Color.parseColor("#9E9E9E"))
                    standardQuotaRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.UNCHECKED)

                    viewLifecycleOwner.lifecycleScope.launch {
                        val snap = registryManager.fetchProviderQuota(
                            providerId = providerId,
                            apiKeyOrToken = tokenToUse,
                            modelId = modelId,
                            force = manual
                        )
                        if (snap.isSupported) {
                            val pct = snap.remainingPercent
                            val usedPct = snap.usedPercent ?: pct?.let { (100 - it).coerceIn(0, 100) / 100f }
                            remainingMeterText?.text = snap.headline
                            val col = when {
                                snap.isExhausted || (pct != null && pct <= 10) -> "#F85149"
                                pct != null && pct <= 30 -> "#D29922"
                                pct != null -> "#3FB950"
                                else -> "#6E8BFF"
                            }
                            remainingMeterText?.setTextColor(android.graphics.Color.parseColor(col))
                            remainingProgressBar?.progress = pct ?: 0
                            remainingProgressBar?.setIndicatorColor(android.graphics.Color.parseColor(col))
                            standardQuotaRing?.bindFromUsage(
                                usedPercent = usedPct,
                                isExhausted = snap.isExhausted,
                                isRateLimited = false,
                                isHealthyUnknown = usedPct == null
                            )
                            accountQuotaView?.text = snap.detailText
                            if (activePoolPair != null) {
                                keyPool?.updateKeyQuota(
                                    providerId = providerId,
                                    keyId = activePoolPair.first.id,
                                    usedAmount = snap.usedAmount,
                                    limitAmount = snap.limitAmount,
                                    remainingAmount = snap.remainingAmount,
                                    usedPercent = usedPct,
                                    quotaSummary = snap.headline,
                                    isExhausted = snap.isExhausted,
                                    isInvalid = snap.isUnauthorized
                                )
                            }
                            if (activeAccount != null) {
                                oauthRegistry.updateAccountQuota(
                                    accountId = activeAccount.id,
                                    usedPercent = usedPct,
                                    usageSummary = snap.headline,
                                    isExhausted = snap.isExhausted
                                )
                            }
                        } else if (snap.isError) {
                            remainingMeterText?.text = snap.headline
                            remainingMeterText?.setTextColor(android.graphics.Color.parseColor("#F85149"))
                            remainingProgressBar?.progress = 0
                            remainingProgressBar?.setIndicatorColor(android.graphics.Color.parseColor("#F85149"))
                            standardQuotaRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.EXHAUSTED, 1f)
                            accountQuotaView?.text = snap.detailText
                        } else {
                            remainingMeterText?.text = snap.headline
                            remainingMeterText?.setTextColor(android.graphics.Color.parseColor("#9E9E9E"))
                            remainingProgressBar?.progress = 0
                            remainingProgressBar?.setIndicatorColor(android.graphics.Color.parseColor("#555555"))
                            standardQuotaRing?.setQuotaState(com.tom.rv2ide.artificial.quota.QuotaRingView.RingState.UNCHECKED)
                            accountQuotaView?.text = "Account Quota: ${snap.detailText}"
                        }
                        if (manual) {
                            showSnackbar("${profile?.displayName ?: providerId}: ${snap.headline}")
                        }
                    }
                }
            }

            btnRefreshQuota?.setOnClickListener {
                updateQuotaTelemetry(manual = true)
            }
            btnRefreshAgyQuota?.setOnClickListener {
                updateQuotaTelemetry(manual = true)
            }
            updateQuotaTelemetry(manual = false)



            val lastUsage = aiAgent.getLastTokenUsage()

            if (lastUsage != null) {

                val cached = lastUsage.cachedPromptTokens ?: 0

                val cachedInfo = if (cached > 0) " • Cached: $cached" else ""

                val reasoning = lastUsage.thinkingTokens ?: 0

                val reasoningInfo = if (reasoning > 0) " • Reason: $reasoning" else ""

                val latInfo = if (lastUsage.latencyMs > 0) String.format(Locale.US, " • Latency: %.1fs", lastUsage.latencyMs / 1000.0) else ""

                breakdownText?.text = "Last Request: In: ${lastUsage.promptTokens} • Out: ${lastUsage.completionTokens}$reasoningInfo$cachedInfo$latInfo"

            } else {

                breakdownText?.text = "Last Request: No metrics recorded yet in this session."

            }



            val cumUsage = aiAgent.getCumulativeTokenUsage()

            cumulativeText?.text = String.format(Locale.US, "Session Usage: %,d prompt + %,d completion tokens", cumUsage.promptTokens, cumUsage.completionTokens)

        }



        updateTelemetryUi()



        compactBtn?.setOnClickListener {

            performManualContextCompaction {

                updateTelemetryUi()

            }

        }



        val dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(
            requireContext(), dialogView, 0.94f
        )
        btnCloseModelInfo?.setOnClickListener { dialog.dismiss() }



        dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.dialogBtnSearchModels).setOnClickListener {

            dialog.dismiss()

            ProviderProfileDialogs.showSearchableModelPickerDialog(

                context = requireContext(),

                scope = viewLifecycleOwner.lifecycleScope,

                providerId = providerId

            ) { selectedModel ->

                agentsHelper.setAgent(selectedModel)

                aiAgent.reinitializeWithSelectedModel()
                updateVisionButtonState()

                refreshHeaderBar()

                showSnackbar("Model: $selectedModel (conversation preserved)")

            }

        }



        dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.dialogBtnSwitchProvider).setOnClickListener {
            dialog.dismiss()
            showDualTabSwitchProviderDialog()
        }



        dialogView.findViewById<com.google.android.material.button.MaterialButton>(R.id.dialogBtnConfigureKey).setOnClickListener {

            dialog.dismiss()

            if (profile != null) {

                ProviderProfileDialogs.showEditProfileDialog(

                    context = requireContext(),

                    scope = viewLifecycleOwner.lifecycleScope,

                    profile = profile,

                    isNew = false,

                    onProfileSaved = { updated ->

                        aiAgent.refreshRegisteredProfiles()

                        aiAgent.setProvider(updated.id)

                        refreshHeaderBar()

                    }

                )

            }

        }

    }



    private fun showQuickProviderModelMenu() {

        val providerId = agentsHelper.getProvider()

        val profile = registryManager.getProfile(providerId)

        val options = arrayOf(
            "🔑 Connected Accounts (Google Antigravity, OpenAI / ChatGPT)",
            "Select / Search Model (${agentsHelper.getAgent()})",
            "Switch AI Provider (${profile?.displayName ?: providerId})",
            "Configure Current Provider / API Key",
            "+ Add New Custom Provider Profile"
        )

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("AI Model & Provider")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        com.tom.rv2ide.artificial.auth.ProviderOAuthManager.showOAuthAccountsHubDialog(
                            requireContext(),
                            viewLifecycleOwner.lifecycleScope
                        ) { connected ->
                            aiAgent.refreshRegisteredProfiles()
                            if (connected.isNotBlank()) {
                                agentsHelper.setProvider(connected)
                                aiAgent.setProvider(connected)
                                val p = registryManager.getProfile(connected)
                                if (p != null && p.selectedModelId.isNotBlank()) {
                                    agentsHelper.setAgent(p.selectedModelId)
                                }
                                aiAgent.reinitializeWithSelectedModel()
                                updateVisionButtonState()
                                updateReasoningEffortButton()
                                refreshHeaderBar()
                                showSnackbar("Switched to $connected")
                            }
                        }
                    }
                    1 -> {

                        ProviderProfileDialogs.showSearchableModelPickerDialog(

                            context = requireContext(),

                            scope = viewLifecycleOwner.lifecycleScope,

                            providerId = providerId

                        ) { selectedModel ->

                            agentsHelper.setAgent(selectedModel)

                            aiAgent.reinitializeWithSelectedModel()
                updateVisionButtonState()

                            refreshHeaderBar()

                            showSnackbar("Model: $selectedModel (conversation preserved)")

                        }

                    }

                    2 -> {
                        showDualTabSwitchProviderDialog()
                    }

                    3 -> {

                        if (profile != null) {

                            ProviderProfileDialogs.showEditProfileDialog(

                                context = requireContext(),

                                scope = viewLifecycleOwner.lifecycleScope,

                                profile = profile,

                                isNew = false,

                                onProfileSaved = { updated ->

                                    aiAgent.refreshRegisteredProfiles()

                                    aiAgent.setProvider(updated.id)

                                    refreshHeaderBar()

                                }

                            )

                        }

                    }

                    4 -> {

                        ProviderProfileDialogs.showAddFromTemplateDialog(

                            context = requireContext(),

                            scope = viewLifecycleOwner.lifecycleScope

                        ) { created ->

                            aiAgent.refreshRegisteredProfiles()

                            agentsHelper.setProvider(created.id)

                            aiAgent.setProvider(created.id)

                            refreshHeaderBar()

                        }

                    }

                }

            }
            .show()
    }

    private fun resolveThemePrimaryColor(ctx: Context): Int {
        val tv = android.util.TypedValue()
        val attrs = intArrayOf(
            com.tom.rv2ide.R.attr.colorPrimary,
            android.R.attr.colorPrimary
        )
        for (attr in attrs) {
            if (ctx.theme.resolveAttribute(attr, tv, true)) {
                return if (tv.resourceId != 0) {
                    androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId)
                } else {
                    tv.data
                }
            }
        }
        return android.graphics.Color.parseColor("#E11D48")
    }

    private fun resolveAttrColor(ctx: Context, attr: Int, fallback: Int): Int {
        val tv = android.util.TypedValue()
        if (ctx.theme.resolveAttribute(attr, tv, true)) {
            return if (tv.resourceId != 0) {
                androidx.core.content.ContextCompat.getColor(ctx, tv.resourceId)
            } else {
                tv.data
            }
        }
        if (attr == android.R.attr.colorPrimary || attr == com.tom.rv2ide.R.attr.colorPrimary) {
            return resolveThemePrimaryColor(ctx)
        }
        return fallback
    }

    private fun showDualTabSwitchProviderDialog() {
        val context = requireContext()
        val density = context.resources.displayMetrics.density
        val pad = (14 * density).toInt()

        val rootLayout = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(context, 14)
        var dialog: androidx.appcompat.app.AlertDialog? = null
        rootLayout.addView(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            context,
            "Switch AI Provider",
            "Choose API profile or connected OAuth account"
        ) { dialog?.dismiss() })

        val indigo = Color.parseColor("#6E8BFF")
        val mutedSlate = Color.parseColor("#6B7280")
        val tabLayout = com.google.android.material.tabs.TabLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            tabMode = com.google.android.material.tabs.TabLayout.MODE_FIXED
            tabGravity = com.google.android.material.tabs.TabLayout.GRAVITY_FILL
            setSelectedTabIndicatorColor(indigo)
            setTabTextColors(mutedSlate, indigo)
            addTab(newTab().setText("API Providers"))
            addTab(newTab().setText("Account Login"))
        }
        rootLayout.addView(tabLayout)

        val container = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (380 * density).toInt()
            )
        }
        rootLayout.addView(container)

        fun renderApiTab(): View {
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            }
            scroll.addView(list)

            val favIds = registryManager.getFavoriteProviderIds()
            val profiles = registryManager.getSortedProfilesWithFavoritesFirst(onlyEnabled = true)
            val currentProv = agentsHelper.getProvider()
            var addedFavHeader = false
            var addedRestHeader = false

            for (p in profiles) {
                val isFav = p.id.lowercase() in favIds
                if (isFav && !addedFavHeader) {
                    addedFavHeader = true
                    list.addView(TextView(context).apply {
                        text = "★ FAVORITES"
                        textSize = 10.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#FBBF24"))
                        setPadding((4 * density).toInt(), (2 * density).toInt(), 0, (6 * density).toInt())
                    })
                } else if (!isFav && addedFavHeader && !addedRestHeader) {
                    addedRestHeader = true
                    list.addView(TextView(context).apply {
                        text = "ALL PROVIDERS"
                        textSize = 10.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.parseColor("#6B7280"))
                        setPadding((4 * density).toInt(), (8 * density).toInt(), 0, (6 * density).toInt())
                    })
                }
                val hasKey = registryManager.hasValidCredentials(p) || p.authStyle.name == "NONE"
                val connState = registryManager.getConnectionState(p)
                val isActive = p.id.equals(currentProv, ignoreCase = true)

                val card = MaterialCardView(context).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = if (isActive) {
                        Color.parseColor("#3A4D8F")
                    } else {
                        Color.parseColor("#282E3A")
                    }
                    setCardBackgroundColor(Color.parseColor(if (isActive) "#1A2238" else "#16191F"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (8 * density).toInt()
                    }
                    isClickable = true
                    isFocusable = true
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }

                val logoView = ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()).apply {
                        marginEnd = (10 * density).toInt()
                    }
                    com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, p.id, null)
                }
                row.addView(logoView)

                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val title = TextView(context).apply {
                    text = p.displayName
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(resolveAttrColor(context, com.google.android.material.R.attr.colorOnSurface, Color.WHITE))
                }
                info.addView(title)

                val sub = TextView(context).apply {
                    val statusText = when {
                        isActive -> "● Active in Chat"
                        !hasKey -> "⚠️ Setup Required"
                        connState == ProviderConnectionStatus.VERIFIED -> "✓ Verified & Ready"
                        connState == ProviderConnectionStatus.TEST_FAILED -> "✕ Verification Failed"
                        else -> "○ Untested"
                    }
                    text = "$statusText • Model: ${p.selectedModelId}"
                    textSize = 11.5f
                    setTextColor(
                        when {
                            isActive -> Color.parseColor("#6E8BFF")
                            connState == ProviderConnectionStatus.VERIFIED -> Color.parseColor("#3FB950")
                            connState == ProviderConnectionStatus.TEST_FAILED -> Color.parseColor("#F85149")
                            hasKey -> Color.parseColor("#9AA3B2")
                            else -> Color.parseColor("#D29922")
                        }
                    )
                }
                info.addView(sub)
                row.addView(info)

                val actionBtn = MaterialButton(context).apply {
                    text = if (isActive) "Active" else "Switch"
                    isEnabled = !isActive
                    textSize = 11.5f
                    cornerRadius = (8 * density).toInt()
                    setOnClickListener {
                        dialog?.dismiss()
                        agentsHelper.setProvider(p.id)
                        aiAgent.setProvider(p.id)
                        if (p.selectedModelId.isNotBlank()) {
                            agentsHelper.setAgent(p.selectedModelId)
                        }
                        aiAgent.reinitializeWithSelectedModel()
                        updateVisionButtonState()
                        updateReasoningEffortButton()
                        refreshHeaderBar()
                        showSnackbar("Switched to ${p.displayName} (${p.selectedModelId})")
                    }
                }
                row.addView(actionBtn)

                card.addView(row)
                card.setOnClickListener {
                    actionBtn.performClick()
                }
                list.addView(card)
            }
            return scroll
        }

        fun renderAccountTab(): View {
            val scroll = ScrollView(context).apply { isFillViewport = true }
            val list = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            }
            scroll.addView(list)

            val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(context)
            val currentProv = agentsHelper.getProvider()

            data class AccountProviderMeta(
                val providerId: String,
                val displayName: String,
                val emoji: String,
                val defaultModel: String
            )

            val accountProviders = listOf(
                AccountProviderMeta("antigravity", "Google Antigravity", "⚡", "gemini-3.8-flash-tiered"),
                AccountProviderMeta("opencode", "OpenCode Zen", "⌘", "big-pickle"),
                AccountProviderMeta("qwen", "Qwen", "🟣", "qwen3-coder-plus"),
                AccountProviderMeta("openai", "ChatGPT", "✨", "gpt-4o"),
                AccountProviderMeta("grok", "Grok", "⚡", "grok-2-latest"),
                AccountProviderMeta("claude", "Claude", "🧠", "claude-3-7-sonnet-20250219"),
                AccountProviderMeta("kimi", "Kimi Code", "🌙", "kimi-k1.5-preview")
            )

            for (meta in accountProviders) {
                val accs = registry.getAccounts(meta.providerId)
                val active = registry.getActiveAccount(meta.providerId)
                val isProviderActive = meta.providerId.equals(currentProv, ignoreCase = true)

                val card = MaterialCardView(context).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = if (isProviderActive) {
                        Color.parseColor("#3A4D8F")
                    } else {
                        Color.parseColor("#282E3A")
                    }
                    setCardBackgroundColor(Color.parseColor(if (isProviderActive) "#1A2238" else "#16191F"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (8 * density).toInt()
                    }
                    isClickable = true
                    isFocusable = true
                }

                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }

                val logoView = ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams((20 * density).toInt(), (20 * density).toInt()).apply {
                        marginEnd = (10 * density).toInt()
                    }
                    com.tom.rv2ide.artificial.chat.ProviderIconHelper.bindLogo(this, meta.providerId, meta.defaultModel)
                }
                row.addView(logoView)

                val info = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val title = TextView(context).apply {
                    text = meta.displayName
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(resolveAttrColor(context, com.google.android.material.R.attr.colorOnSurface, Color.WHITE))
                }
                info.addView(title)

                val sub = TextView(context).apply {
                    val displayEmail = if (active != null) {
                        com.tom.rv2ide.artificial.auth.EmailMasker.formatEmailForDisplay(context, active.email.ifBlank { active.plan })
                    } else ""
                    text = when {
                        isProviderActive && active != null -> "● Active: $displayEmail (${accs.size} connected)"
                        active != null -> "✓ Logged In: $displayEmail (${accs.size} account${if (accs.size > 1) "s" else ""})"
                        else -> "➕ Tap to login / connect account"
                    }
                    textSize = 11.5f
                    setTextColor(
                        if (isProviderActive) Color.parseColor("#6E8BFF")
                        else if (active != null) Color.parseColor("#3FB950")
                        else Color.parseColor("#9AA3B2")
                    )
                }
                info.addView(sub)
                row.addView(info)

                val actionBtn = MaterialButton(context).apply {
                    text = when {
                        isProviderActive -> "Active"
                        active != null -> "Switch"
                        else -> "Login"
                    }
                    isEnabled = !isProviderActive
                    textSize = 11.5f
                    cornerRadius = (8 * density).toInt()
                    setOnClickListener {
                        if (active != null) {
                            dialog?.dismiss()
                            agentsHelper.setProvider(meta.providerId)
                            aiAgent.setProvider(meta.providerId)
                            val prof = registryManager.getProfile(meta.providerId)
                            val model = prof?.selectedModelId?.takeIf { it.isNotBlank() } ?: meta.defaultModel
                            agentsHelper.setAgent(model)
                            aiAgent.reinitializeWithSelectedModel()
                            updateVisionButtonState()
                            updateReasoningEffortButton()
                            refreshHeaderBar()
                            showSnackbar("Switched to ${meta.displayName} ($model)")
                        } else {
                            dialog?.dismiss()
                            com.tom.rv2ide.artificial.auth.ProviderOAuthManager.showAccountLoginDialog(
                                context,
                                viewLifecycleOwner.lifecycleScope,
                                meta.providerId
                            ) { connectedProv ->
                                aiAgent.refreshRegisteredProfiles()
                                agentsHelper.setProvider(connectedProv)
                                aiAgent.setProvider(connectedProv)
                                val p = registryManager.getProfile(connectedProv)
                                val mod = p?.selectedModelId?.takeIf { it.isNotBlank() } ?: meta.defaultModel
                                agentsHelper.setAgent(mod)
                                aiAgent.reinitializeWithSelectedModel()
                                updateVisionButtonState()
                                updateReasoningEffortButton()
                                refreshHeaderBar()
                                showSnackbar("Logged in & switched to $connectedProv ($mod)")
                            }
                        }
                    }
                }
                row.addView(actionBtn)

                card.addView(row)
                card.setOnClickListener { actionBtn.performClick() }
                list.addView(card)
            }

            val manageBtn = MaterialButton(context).apply {
                text = "⚙️ Manage Accounts & Multi-Account Fallback"
                textSize = 12f
                cornerRadius = (8 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (10 * density).toInt()
                }
                setOnClickListener {
                    dialog?.dismiss()
                    com.tom.rv2ide.artificial.auth.ProviderOAuthManager.showOAuthAccountsHubDialog(
                        context,
                        viewLifecycleOwner.lifecycleScope
                    ) { connected ->
                        if (connected.isNotBlank()) {
                            agentsHelper.setProvider(connected)
                            aiAgent.setProvider(connected)
                            aiAgent.reinitializeWithSelectedModel()
                            updateVisionButtonState()
                            updateReasoningEffortButton()
                            refreshHeaderBar()
                            showSnackbar("Switched to $connected")
                        }
                    }
                }
            }
            list.addView(manageBtn)

            return scroll
        }

        container.removeAllViews()
        container.addView(renderApiTab())

        tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab?) {
                container.removeAllViews()
                if (tab?.position == 0) {
                    container.addView(renderApiTab())
                } else {
                    container.addView(renderAccountTab())
                }
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
        })

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(context, rootLayout, 0.94f)
    }



    private fun renderCitations(citations: List<CitationItem>) {
        // Citations are rendered directly inside each ChatMessageItem via ChatMessageAdapter.
    }



    private fun registerPreferenceListener() {

        val prefs = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        prefs.registerOnSharedPreferenceChangeListener(sharedPrefsListener)

        viewLifecycleOwner.lifecycleScope.launch {
            registryManager.onProviderOrModelChanged.collect {
                refreshHeaderBar()
                updateVisionButtonState()
                updateReasoningEffortButton()
            }
        }

    }



    private fun unregisterPreferenceListener() {

        val prefs = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        prefs.unregisterOnSharedPreferenceChangeListener(sharedPrefsListener)

    }



    private suspend fun handleCompletionStateChange(enabled: Boolean) {

        if (enabled) {

            delay(200)

            val editor = getCurrentEditor()

            val suggestionView = getCurrentSuggestionView()



            if (editor != null && suggestionView != null) {

                setupCodeCompletionForCurrentFile()

            }

        } else {

            codeCompletionManager.cleanup()

        }

    }



    private fun startCompletionStateMonitoring() {

        stopCompletionStateMonitoring()



        completionStateMonitorJob = lifecycleScope.launch {

            var lastKnownState = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

                .getBoolean("code_completion_enabled", true)



            while (true) {

                delay(1500)



                val currentState = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

                    .getBoolean("code_completion_enabled", true)



                if (currentState != lastKnownState) {

                    lastKnownState = currentState

                    handleCompletionStateChange(currentState)

                }

            }

        }

    }



    private fun stopCompletionStateMonitoring() {

        completionStateMonitorJob?.cancel()

        completionStateMonitorJob = null

    }



    private fun loadProject() {

        lifecycleScope.launch {

            try {

                withContext(Dispatchers.IO) {

                    val rootPath = userRootProject

                    if (rootPath.isNotBlank()) {

                        val rootDir = File(rootPath)

                        aiAgent.setProjectRoot(rootPath)

                        com.tom.rv2ide.builder.SharedBuildOrchestrator.setActiveProjectDir(rootDir)

                    }

                }

            } catch (_: Exception) {

            }

        }

    }



    private fun startFileMonitoring() {

        stopFileMonitoring()



        fileMonitorJob = lifecycleScope.launch {

            while (true) {

                delay(500)



                if (isSettingUpCompletion) {

                    continue

                }



                val prefs = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

                val isEnabled = prefs.getBoolean("code_completion_enabled", true)



                if (!isEnabled) {

                    continue

                }



                val currentFile = getCurrentFile()



                if (currentFile != null && currentFile != lastMonitoredFile) {

                    lastMonitoredFile = currentFile

                    setupCodeCompletionForCurrentFile()

                }

            }

        }

    }



    private fun stopFileMonitoring() {

        fileMonitorJob?.cancel()

        fileMonitorJob = null

    }



    private fun setupCodeCompletionForCurrentFile() {

        if (isSettingUpCompletion) return



        val prefs = requireContext().getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

        val isEnabled = prefs.getBoolean("code_completion_enabled", true)

        if (!isEnabled) return



        isSettingUpCompletion = true



        lifecycleScope.launch {

            delay(200)



            val editor = getCurrentEditor()

            val suggestionView = getCurrentSuggestionView()



            if (editor != null && suggestionView != null) {

                codeCompletionManager.setup(

                    editor,

                    suggestionView,

                    onReady = { isSettingUpCompletion = false },

                    onError = { isSettingUpCompletion = false }

                )

            } else {

                isSettingUpCompletion = false

            }

        }

    }



    fun getCodeCompletionManager(): CodeCompletionManager {

        return codeCompletionManager

    }



    private fun openFileInEditor(filePathOrName: String) {
        if (userRootProject.isBlank()) {
            showSnackbar("Project path not set")
            return
        }

        val parsed = FileTypeIconHelper.parseFileReference(filePathOrName)
        val cleanPath = parsed.cleanPath
        val targetLine = parsed.startLine

        lifecycleScope.launch {
            try {
                val projectRoot = File(userRootProject)
                val file = withContext(Dispatchers.IO) {
                    val directFile = File(cleanPath)
                    when {
                        directFile.isAbsolute && directFile.exists() && directFile.isFile -> directFile
                        File(projectRoot, cleanPath).let { it.exists() && it.isFile } -> File(projectRoot, cleanPath)
                        else -> findFileInProject(projectRoot, cleanPath)
                    }
                }

                if (file == null) {
                    showSnackbar("File not found: $cleanPath")
                    return@launch
                }

                val activity = requireActivity()
                if (activity is EditorHandlerActivity) {
                    if (targetLine != null && targetLine > 0) {
                        val line0 = (targetLine - 1).coerceAtLeast(0)
                        val selection = Range(Position(line0, 0), Position(line0, 0))
                        activity.openFileAndSelect(file, selection)
                        showSnackbar("Opened: ${file.name}:$targetLine")
                    } else {
                        activity.openFile(file)
                        showSnackbar("Opened: ${file.name}")
                    }

                    lastMonitoredFile = file
                    delay(500)
                    setupCodeCompletionForCurrentFile()
                }
            } catch (e: Exception) {
                showSnackbar("Error opening file: ${e.message}")
            }
        }
    }

    private fun findFileInProject(projectRoot: File, filePathOrName: String): File? {
        if (!projectRoot.exists() || !projectRoot.isDirectory) {
            return null
        }
        val normalizedSuffix = filePathOrName.replace('\\', '/').trimStart('/')
        val targetName = File(normalizedSuffix).name
        var basenameMatch: File? = null

        val suffixMatch = projectRoot.walkTopDown()
            .onEnter { dir ->
                val n = dir.name
                n != ".git" && n != "build" && n != ".gradle" && n != ".idea"
            }
            .firstOrNull { f ->
                if (!f.isFile) return@firstOrNull false
                val rel = f.absolutePath.replace('\\', '/')
                if (normalizedSuffix.contains('/') && rel.endsWith("/$normalizedSuffix")) {
                    true
                } else {
                    if (basenameMatch == null && f.name == targetName) {
                        basenameMatch = f
                    }
                    false
                }
            }

        return suffixMatch ?: basenameMatch
    }



    private fun showReviewChangesDialog(

        messageId: String,

        sessionId: String,

        files: List<String>

    ) {

        val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) } ?: run {

            showSnackbar("Project path not set")

            return

        }



        val journal = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.getJournal(sessionId, projectRoot)

        if (journal == null || journal.entries.isEmpty()) {

            showSnackbar("No rollback journal found for this session.")

            return

        }



        val conflicts = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.checkConflicts(sessionId, projectRoot)

        val conflictMap = conflicts.associateBy { it.relativePath }



        val dialogView = layoutInflater.inflate(R.layout.dialog_review_changes, null)

        val tvSubtitle = dialogView.findViewById<TextView>(R.id.tvReviewSubtitle)

        val cardConflict = dialogView.findViewById<View>(R.id.cardReviewConflictWarning)

        val tvConflictDetail = dialogView.findViewById<TextView>(R.id.tvReviewConflictDetail)

        val layoutChips = dialogView.findViewById<LinearLayout>(R.id.layoutReviewFileChips)

        val ivFileIcon = dialogView.findViewById<ImageView>(R.id.ivReviewFileIcon)

        val tvFilePath = dialogView.findViewById<TextView>(R.id.tvReviewFilePath)

        val tvOpBadge = dialogView.findViewById<TextView>(R.id.tvReviewOperationBadge)

        val tvLineStats = dialogView.findViewById<TextView>(R.id.tvReviewLineStats)

        val tvConflictStatus = dialogView.findViewById<TextView>(R.id.tvReviewConflictStatus)

        val tvDiff = dialogView.findViewById<TextView>(R.id.tvReviewDiffContent)
        val scrollReviewDiff = dialogView.findViewById<View>(R.id.scrollReviewDiff)
        val dm = resources.displayMetrics
        val maxReviewDiffPx = minOf((220 * dm.density).toInt(), (dm.heightPixels * 0.35).toInt())
        (scrollReviewDiff as? com.tom.rv2ide.ui.MaxHeightNestedScrollView)?.maxHeightPx = maxReviewDiffPx



        tvSubtitle?.text = "Session: ${sessionId.take(12)} • ${journal.entries.size} file(s) recorded"



        if (conflicts.isNotEmpty()) {

            cardConflict?.visibility = View.VISIBLE

            tvConflictDetail?.text = "${conflicts.size} file(s) have external user edits and will be protected from undo if reverted."

        } else {

            cardConflict?.visibility = View.GONE

        }



        val entriesList = journal.entries.values.toList()



        fun renderFile(idx: Int) {

            val entry = entriesList[idx]

            val conflict = conflictMap[entry.relativePath]



            if (ivFileIcon != null) {
                FileTypeIconHelper.bindIconView(ivFileIcon, entry.relativePath)
            }

            tvFilePath?.text = entry.relativePath

            tvOpBadge?.text = entry.operation.name

            when (entry.operation) {

                com.tom.rv2ide.artificial.coding.RollbackOperation.CREATED -> {

                    tvOpBadge?.setBackgroundResource(com.tom.rv2ide.resources.R.drawable.bg_count_pill_accent)

                    tvOpBadge?.setTextColor(Color.BLACK)

                }

                com.tom.rv2ide.artificial.coding.RollbackOperation.MODIFIED -> {

                    tvOpBadge?.setBackgroundResource(com.tom.rv2ide.resources.R.drawable.bg_count_pill_warning)

                    tvOpBadge?.setTextColor(Color.BLACK)

                }

                com.tom.rv2ide.artificial.coding.RollbackOperation.DELETED -> {

                    tvOpBadge?.setBackgroundResource(com.tom.rv2ide.resources.R.drawable.bg_count_pill_error)

                    tvOpBadge?.setTextColor(Color.WHITE)

                }

            }



            if (conflict != null) {

                tvConflictStatus?.text = "⚠️ Conflict: ${conflict.reason.description}"

                tvConflictStatus?.setTextColor(Color.parseColor("#E57373"))

            } else {

                tvConflictStatus?.text = "✓ In sync with AI output (Safe to revert)"

                tvConflictStatus?.setTextColor(Color.parseColor("#81C784"))

            }



            val diff = com.tom.rv2ide.artificial.diff.DiffEngine.computeDiff(

                relativePath = entry.relativePath,

                originalContent = entry.originalContent,

                newContent = entry.latestWrittenContent

            )

            val statsSpannable = android.text.SpannableStringBuilder().apply {
                val addStr = "+${diff.linesAdded}"
                append(addStr)
                setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#3FB950")),
                    0,
                    addStr.length,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                append(" ")
                val remStart = length
                val remStr = "-${diff.linesRemoved}"
                append(remStr)
                setSpan(
                    android.text.style.ForegroundColorSpan(Color.parseColor("#F85149")),
                    remStart,
                    length,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tvLineStats?.text = statsSpannable

            tvDiff?.text = com.tom.rv2ide.artificial.diff.DiffVisualFormatter.formatDiffSpannable(diff, requireContext(), onlyHunks = false)



            if (layoutChips != null) {

                for (i in 0 until layoutChips.childCount) {

                    val chip = layoutChips.getChildAt(i) as? TextView ?: continue

                    val isConflicted = conflictMap.containsKey(entriesList[i].relativePath)

                    if (i == idx) {

                        chip.setTextColor(Color.parseColor("#6E8BFF"))

                        chip.background = android.graphics.drawable.GradientDrawable().apply {

                            shape = android.graphics.drawable.GradientDrawable.RECTANGLE

                            cornerRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics)

                            setColor(Color.parseColor("#1A2238"))

                            setStroke(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, resources.displayMetrics).toInt(), Color.parseColor("#3A4D8F"))

                        }

                    } else if (isConflicted) {

                        chip.setTextColor(Color.parseColor("#F85149"))

                        chip.background = android.graphics.drawable.GradientDrawable().apply {

                            shape = android.graphics.drawable.GradientDrawable.RECTANGLE

                            cornerRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics)

                            setColor(Color.parseColor("#261316"))

                            setStroke(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, resources.displayMetrics).toInt(), Color.parseColor("#522328"))

                        }

                    } else {

                        chip.setTextColor(Color.parseColor("#9AA3B2"))

                        chip.background = android.graphics.drawable.GradientDrawable().apply {

                            shape = android.graphics.drawable.GradientDrawable.RECTANGLE

                            cornerRadius = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics)

                            setColor(Color.parseColor("#1D212A"))

                            setStroke(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, resources.displayMetrics).toInt(), Color.parseColor("#282E3A"))

                        }

                    }

                }

            }

        }



        if (layoutChips != null) {

            layoutChips.removeAllViews()

            entriesList.forEachIndexed { idx, entry ->

                val isConflicted = conflictMap.containsKey(entry.relativePath)

                val chip = TextView(requireContext()).apply {

                    text = (if (isConflicted) "⚠️ " else "") + File(entry.relativePath).name

                    textSize = 11f

                    val px10 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 10f, resources.displayMetrics).toInt()

                    val px4 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics).toInt()

                    setPadding(px10, px4, px10, px4)

                    val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {

                        rightMargin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 6f, resources.displayMetrics).toInt()

                    }

                    layoutParams = params

                    setOnClickListener { renderFile(idx) }

                }

                layoutChips.addView(chip)

            }

        }



        if (entriesList.isNotEmpty()) {

            renderFile(0)

        }



        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())

            .setView(dialogView)

            .setCancelable(true)

            .setPositiveButton("↩ Revert AI Changes") { d, _ ->

                d.dismiss()

                showRollbackConfirmationDialog(messageId, sessionId, files)

            }

            .setNegativeButton("Keep Changes / Close", null)

            .show()

    }



    private fun showRollbackConfirmationDialog(

        messageId: String,

        sessionId: String,

        files: List<String>

    ) {

        val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) } ?: run {

            showSnackbar("Project path not set")

            return

        }



        val messageText = buildString {

            appendLine("This will revert changes made to ${files.size} file(s) by this agent run to their state before the run began:")

            appendLine()

            files.take(8).forEach { appendLine("  • $it") }

            if (files.size > 8) {

                appendLine("  ... and ${files.size - 8} more")

            }

            appendLine()

            append("Subsequent manual edits made after the agent ran will be detected as conflicts and preserved untouched.")

        }



        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())

            .setTitle("Revert AI Agent Changes")

            .setMessage(messageText)

            .setPositiveButton("Revert Changes") { dialog, _ ->

                dialog.dismiss()

                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val result = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.rollbackSession(
                            sessionId = sessionId,
                            projectRootOverride = projectRoot
                        )

                        withContext(Dispatchers.Main) {
                            val ctx = context
                            if (!isAdded || view == null || ctx == null) return@withContext
                            try {
                                if (result.revertedCount > 0) {
                                    sessionManager.markSessionRolledBack(messageId)
                                    reloadOpenedEditors(files)
                                }

                                val outcomeMsg = buildString {
                                    appendLine(result.message)
                                    if (result.conflicts.isNotEmpty()) {
                                        appendLine()
                                        appendLine("Preserved Conflicting Files:")
                                        result.conflicts.forEach { c ->
                                            appendLine("  • ${c.relativePath}: ${c.reason.description}")
                                        }
                                    }
                                }.trim()

                                com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                                    .setTitle(if (result.success) "Rollback Completed" else "Rollback Report")
                                    .setMessage(outcomeMsg)
                                    .setPositiveButton("OK", null)
                                    .show()
                            } catch (uiErr: Throwable) {
                                android.util.Log.e("ChatFragment", "Post-revert dialog/reload failed", uiErr)
                                showSnackbar("Revert failed: ${uiErr.message ?: "Unknown error"}")
                            }
                        }
                    } catch (t: Throwable) {
                        android.util.Log.e("ChatFragment", "Revert session failed", t)
                        withContext(Dispatchers.Main) {
                            if (!isAdded || view == null || context == null) return@withContext
                            showSnackbar("Revert failed: ${t.message ?: "Unknown error"}")
                        }
                    }
                }
            }
            .setNeutralButton("🔍 Review Diff First") { d, _ ->

                d.dismiss()

                showReviewChangesDialog(messageId, sessionId, files)

            }

            .setNegativeButton("Keep Changes", null)

            .show()

    }





    private fun typeText(text: String, delayMs: Long = 10L) {

        typingJob?.cancel()

        typingJob = lifecycleScope.launch {

            try {

                val editor = getCurrentEditor() ?: return@launch

                val lines = text.lines()

                val currentText = StringBuilder()



                for (line in lines) {

                    val words = line.split(" ")

                    for (i in words.indices) {

                        currentText.append(words[i])

                        if (i < words.size - 1) {

                            currentText.append(" ")

                        }

                        editor.setText(currentText.toString())

                        delay(delayMs)

                    }

                    currentText.append("\n")

                    editor.setText(currentText.toString())

                }

            } catch (_: Exception) {

            }

        }

    }



    fun clearConversation() {

        lifecycleScope.launch {

            try {

                typingJob?.cancel()

                aiRequestHandler.cancel()

                codeCompletionManager.clearSuggestion()

                aiAgent.clearConversation()

                sessionManager.clearActiveConversation(userRootProject)



                isRestoringDraft = true

                promptInput.text?.clear()

                isRestoringDraft = false

                sessionManager.saveDraftText("", userRootProject)



                toolStatusBanner.visibility = View.GONE

                renderConversationState(sessionManager.getActiveConversation(userRootProject))

        viewLifecycleOwner.lifecycleScope.launch {
            sessionManager.activeConversationFlow.collect { activeConv ->
                if (!isAdded || view == null) return@collect
                if (activeConv.id != currentDisplayedSessionId) {
                    renderConversationState(activeConv)
                    refreshHeaderBar()
                }
            }
        }
                refreshHeaderBar()

                showSnackbar("Conversation cleared")

            } catch (e: Exception) {

                showSnackbar("Error clearing: ${e.message}")

            }

        }

    }



    private fun getCurrentEditor() = try {

        val activity = requireActivity()

        if (activity is EditorHandlerActivity) {

            activity.getCurrentEditor()?.editor

        } else {

            null

        }

    } catch (_: Exception) {

        null

    }



    private fun getCurrentFile() = try {

        val activity = requireActivity()

        if (activity is EditorHandlerActivity) {

            activity.getCurrentEditor()?.file

        } else null

    } catch (_: Exception) {

        null

    }



    private fun getCurrentSuggestionView() = try {

        val activity = requireActivity()

        if (activity is EditorHandlerActivity) {

            activity.getCurrentEditor()?.suggestionView

        } else {

            null

        }

    } catch (_: Exception) {

        null

    }



    private fun reloadOpenedEditors(targetFiles: List<String>? = null) {
        try {
            val act = (activity as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)
                ?: (com.blankj.utilcode.util.ActivityUtils.getTopActivity() as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)
                ?: return
            if (act.isFinishing || act.isDestroyed) return

            act.runOnUiThread {
                if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                try {
                    val reloadedEditors = HashSet<com.tom.rv2ide.ui.CodeEditorView>()
                    val openedFiles = act.editorViewModel.getOpenedFiles()
                    val normalizedTargets = targetFiles?.map { it.replace('\\', '/').trimStart('/') }
                    for (file in openedFiles) {
                        val normPath = file.absolutePath.replace('\\', '/')
                        val matches = normalizedTargets == null || normalizedTargets.any { target ->
                            val targetName = target.substringAfterLast('/')
                            file.name.equals(targetName, ignoreCase = true) || normPath.endsWith("/$target", ignoreCase = true) || normPath.contains(target, ignoreCase = true)
                        }
                        if (matches) {
                            val editorView = act.getEditorForFile(file)
                            if (editorView != null && reloadedEditors.add(editorView)) {
                                editorView.reloadContentFromDisk(preserveCursor = true)
                            }
                        }
                    }
                    val curEditor = act.getCurrentEditor()
                    if (curEditor != null && reloadedEditors.add(curEditor)) {
                        val curFile = curEditor.file
                        val curMatches = normalizedTargets == null || (curFile != null && normalizedTargets.any { target ->
                            curFile.name.equals(target.substringAfterLast('/'), ignoreCase = true) ||
                                curFile.absolutePath.replace('\\', '/').contains(target, ignoreCase = true)
                        })
                        if (curMatches) {
                            curEditor.reloadContentFromDisk(preserveCursor = true)
                        }
                    }
                } catch (e: Throwable) {
                    android.util.Log.e("ChatFragment", "reloadOpenedEditors failed", e)
                }
            }
        } catch (e: Throwable) {
            android.util.Log.e("ChatFragment", "reloadOpenedEditors dispatch failed", e)
        }
    }

    private fun refreshCurrentEditor() {
        reloadOpenedEditors()
    }



    private fun showSnackbar(message: String) {

        val anchorView = activity?.findViewById<View>(android.R.id.content)

            ?: view

            ?: return



        Snackbar.make(anchorView, message, Snackbar.LENGTH_SHORT).show()

    }



    override fun onDestroyView() {
        if (activeInstance == this) {
            activeInstance = null
        }
        sessionManager.removeListener(sessionListener)
        view?.removeCallbacks(conversationUpdateRunnable)
        pendingConversationUpdate = null

        typingJob?.cancel()

        fileMonitorJob?.cancel()

        completionStateMonitorJob?.cancel()

        unregisterPreferenceListener()

        super.onDestroyView()

    }

}

