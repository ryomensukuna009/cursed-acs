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

import android.view.WindowManager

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

    private data class PendingAttachment(
        val base64: String,
        val mimeType: String,
        val previewBitmap: android.graphics.Bitmap?,
        val cachedFilePath: String? = null
    )

    private val pendingImageAttachments = mutableListOf<PendingAttachment>()
    private var attachedImagesSection: View? = null
    private var attachedImagesContainer: LinearLayout? = null
    private var tvAttachedImagesCount: TextView? = null
    private var currentAttachedFile: File? = null
    private var attachedFileContainer: View? = null
    private var attachedFileIcon: ImageView? = null
    private var attachedFileName: TextView? = null
    private var btnRemoveAttachedFile: View? = null

    private val pickMultiImageLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia(
            com.tom.rv2ide.artificial.vision.VisionBridgeManager.MAX_MULTI_IMAGES
        )
    ) { uris: List<android.net.Uri> ->
        if (uris.isNotEmpty()) {
            handleImagesPicked(uris)
        }
    }

    private val pickMultiImageFallbackLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@registerForActivityResult
        val dataIntent = result.data ?: return@registerForActivityResult
        val uris = buildList {
            val clip = dataIntent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { add(it) }
                }
            } else {
                dataIntent.data?.let { add(it) }
            }
        }
        if (uris.isNotEmpty()) {
            handleImagesPicked(uris)
        }
    }

    private fun launchMultiImagePicker() {
        val maxImgs = com.tom.rv2ide.artificial.vision.VisionBridgeManager.MAX_MULTI_IMAGES
        if (pendingImageAttachments.size >= maxImgs) {
            showSnackbar("Maximum $maxImgs images can be attached per message")
            return
        }
        try {
            pickMultiImageLauncher.launch(
                androidx.activity.result.PickVisualMediaRequest(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                )
            )
        } catch (_: Throwable) {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                pickMultiImageFallbackLauncher.launch(intent)
            } catch (_: Throwable) {
                showSnackbar("Unable to open image picker")
            }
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
    private var visionWarningBanner: View? = null
    private var tvVisionWarningText: TextView? = null
    private var btnVisionSwitchModel: View? = null
    private var btnChatHistory: View? = null
    private var btnChatSettings: View? = null
    private var starterExplainBtn: View? = null

    private lateinit var promptInput: ChatComposerEditText

    private lateinit var activeModelChipBtn: View
    private var ivActiveModelLogo: ImageView? = null
    private lateinit var tvActiveModelName: TextView
    private var queueAndEditController: com.tom.rv2ide.fragments.chat.ChatQueueAndEditController? = null
    private var modelAndEngineController: com.tom.rv2ide.fragments.chat.ChatModelAndEnginePickerController? = null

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
    private var jumpToPromptBtn: View? = null

    private lateinit var composerContainer: LinearLayout

    private lateinit var btnReasoningEffort: View
    private lateinit var tvReasoningName: TextView

    private lateinit var toolStatusBanner: MaterialTextView

    private lateinit var btnComposerAttach: View
    private lateinit var btnComposerSend: View
    private lateinit var ivComposerSendIcon: ImageView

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

    private enum class MentionKind { ACTIVE, ERRORS, LOGCAT, FILE, EXTERNAL_FILE }

    private data class MentionChip(
        val id: String,
        val kind: MentionKind,
        val label: String,
        val relativePath: String? = null,
        val sizeBytes: Long? = null,
        val isBinary: Boolean = false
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
    private var lastUiStreamApplyMs: Long = 0L
    private var lastTokenBadgeRefreshMs: Long = 0L

    private val conversationUpdateRunnable = Runnable {
        if (!isAdded || view == null) return@Runnable
        val conversation = pendingConversationUpdate ?: return@Runnable
        pendingConversationUpdate = null
        lastUiStreamApplyMs = System.currentTimeMillis()
        if (currentDisplayedSessionId.isNotBlank() && conversation.id != currentDisplayedSessionId) {
            return@Runnable
        }
        val lastMsg = conversation.messages.lastOrNull()
        val expectedVisibleCount = conversation.messages.size.coerceAtMost(visibleMessageLimit)
        conversationTitleText.text = conversation.title.ifBlank { "New Conversation" }
        if (lastMsg != null && lastMsg.isStreaming &&
            chatMessageAdapter.displayedMessageCount == expectedVisibleCount &&
            chatMessageAdapter.isLastDisplayedMessage(lastMsg.id)
        ) {
            // Read follow state before the streamed row changes height; otherwise a
            // layout update may look like a user-requested jump to the newest item.
            val shouldFollowStream = !chatRecyclerView.canScrollVertically(1) &&
                !userScrolledUp && !isUserDragging
            chatMessageAdapter.updateSingleMessage(lastMsg) {
                if (shouldFollowStream && isAdded && view != null) {
                    scrollToLatest(smooth = false)
                }
            }
            val nowBadge = System.currentTimeMillis()
            if (::liveTokenBadge.isInitialized && (nowBadge - lastTokenBadgeRefreshMs) >= 400L) {
                lastTokenBadgeRefreshMs = nowBadge
                val providerId = agentsHelper.getProvider()
                val modelId = agentsHelper.getAgent()
                val caps = registryManager.getEffectiveModelCapabilities(providerId, modelId)
                val estTokens = sessionManager.getEffectiveContextTokens(conversation)
                val limit = caps.contextLength ?: com.tom.rv2ide.artificial.chat.ConversationCompactor.DEFAULT_CONSERVATIVE_CONTEXT_LIMIT
                val estStr = if (estTokens >= 1000) String.format(Locale.US, "%.1fk", estTokens / 1000.0) else "$estTokens"
                val limitStr = if (limit >= 1000) String.format(Locale.US, "%dk", limit / 1000) else "$limit"
                liveTokenBadge.text = "$estStr / $limitStr"
            }
            updateJumpToPromptVisibility(conversation.messages)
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
            val isStreamingTail = conversation.messages.lastOrNull()?.isStreaming == true
            val now = System.currentTimeMillis()
            val elapsed = now - lastUiStreamApplyMs
            view?.let { v ->
                v.removeCallbacks(conversationUpdateRunnable)
                if (isStreamingTail && elapsed in 0 until STREAM_UI_COALESCE_MS) {
                    v.postDelayed(conversationUpdateRunnable, (STREAM_UI_COALESCE_MS - elapsed).coerceAtLeast(16L))
                } else {
                    v.post(conversationUpdateRunnable)
                }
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
        private const val STREAM_UI_COALESCE_MS = 65L
        private const val KEY_AGENT_KEEP_SCREEN_ON = "KEY_AGENT_KEEP_SCREEN_ON"
        private const val ACTION_KEEP_SCREEN_ON = -1001
        private const val ACTION_EXPORT_FULL_MD = -1002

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
        applyKeepScreenOnFlag()
        com.tom.rv2ide.ui.design.CursedDialogHelper.providerKeyLookup = { c, hintOrTitle, maskedOrLabel ->
            resolveSecretForCopy(c, hintOrTitle, maskedOrLabel)
        }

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
        aiRequestHandler.repaintActiveRunToUi()
        applyComposerSendStopState(aiRequestHandler.isGenerating())
        aiRequestHandler.notifyAppResumedWatchdog()

        // Evict stale half-open OkHttp sockets after wake/idle asynchronously on Dispatchers.IO ONLY when idle
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val ctx = context?.applicationContext ?: return@launch
            val isActiveTurn =
                aiRequestHandler.isGenerating() ||
                    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.hasActiveAgentTurn() ||
                    com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(ctx).hasActiveTurns()
            if (!isActiveTurn) {
                runCatching { com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx).evictConnectionPoolAsync() }
                runCatching { com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(ctx).evictConnectionPoolAsync() }
                runCatching { com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy.getInstance(ctx).evictIdlePoolsAsync() }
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
        attachedFileName?.text = if (file.isDirectory) "${file.name}/" else "${file.name} · ${formatFileSize(file.length())}"
        attachedFileIcon?.setImageResource(
            if (file.isDirectory) com.tom.rv2ide.resources.R.drawable.ic_lucide_folder
            else com.tom.rv2ide.resources.R.drawable.ic_lucide_file
        )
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
        val hasImg = pendingImageAttachments.isNotEmpty()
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
            val shell = com.tom.rv2ide.ui.design.CursedDialogHelper.createDialogShell(ctx, 20)
            shell.addView(com.tom.rv2ide.ui.design.CursedDialogHelper.createHeader(
                ctx, "Attach Project Folder", "Include directory layout in prompt"
            ) { folderDlg?.dismiss() })
            val scroll = ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (300 * d).toInt()
                ).apply { topMargin = px(12) }
            }
            val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(list)
            dirs.forEach { dir ->
                val rel = try { dir.relativeTo(root).path.replace('\\', '/') } catch (_: Exception) { dir.name }
                val label = if (rel.isBlank()) "[Project Root] ${root.name}" else "$rel/"
                val row = TextView(ctx).apply {
                    text = label
                    textSize = 13f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    setPadding(px(12), px(10), px(12), px(10))
                    background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surface(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        cornerDp = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_ROW_DP,
                        strokeDp = 1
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
            folderDlg = com.tom.rv2ide.ui.design.CursedDialogHelper.showCustomDialog(ctx, shell, 0.90f)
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
        runCatching { sessionManager.flushNow() }

        stopFileMonitoring()

        stopCompletionStateMonitoring()

    }



    private fun initializeViews(view: View) {
        attachedImagesSection = view.findViewById(R.id.attachedImagesSection)
        attachedImagesContainer = view.findViewById(R.id.attachedImagesContainer)
        tvAttachedImagesCount = view.findViewById(R.id.tvAttachedImagesCount)
        composerCard = view.findViewById(R.id.composerCard)
        attachmentStrip = view.findViewById(R.id.attachmentStrip)
        visionWarningBanner = view.findViewById(R.id.visionWarningBanner)
        tvVisionWarningText = view.findViewById(R.id.tvVisionWarningText)
        btnVisionSwitchModel = view.findViewById(R.id.btnVisionSwitchModel)
        btnVisionSwitchModel?.setOnClickListener { openObsidianModelPicker() }
        btnChatHistory = view.findViewById(R.id.btnChatHistory)
        btnChatSettings = view.findViewById(R.id.btnChatSettings)
        starterExplainBtn = view.findViewById(R.id.starterExplainBtn)

        promptInput = view.findViewById(R.id.anyText)
        com.tom.rv2ide.ui.MarkdownAutoListController.attach(promptInput)

        activeModelChipBtn = view.findViewById(R.id.activeModelChipBtn)
        ivActiveModelLogo = view.findViewById(R.id.ivActiveModelLogo)
        tvActiveModelName = view.findViewById(R.id.tvActiveModelName)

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
        jumpToPromptBtn = view.findViewById(R.id.jumpToPromptBtn)

        composerContainer = view.findViewById(R.id.composerContainer)

        btnReasoningEffort = view.findViewById(R.id.btnReasoningEffort)
        tvReasoningName = view.findViewById(R.id.tvReasoningName)

        btnComposerAttach = view.findViewById(R.id.btnComposerAttach)
        btnComposerSend = view.findViewById(R.id.btnComposerSend)
        ivComposerSendIcon = view.findViewById(R.id.ivComposerSendIcon)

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

            setItemViewCacheSize(6)

            recycledViewPool.setMaxRecycledViews(0, 14)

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

                    if (dy < -4 && !isLoadingEarlierMessages && chatMessageAdapter.hasMoreEarlierMessages()) {
                        val firstVis = chatLayoutManager.findFirstVisibleItemPosition()
                        if (firstVis in 0..2) {
                            loadEarlierMessages()
                        }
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



        aiRequestHandler.onMessageDiffCardUpdated = { sid, _ ->
            if (isAdded && view != null) {
                val activeConv = sessionManager.getActiveConversation(userRootProject)
                if (activeConv.id == sid) {
                    renderConversationState(activeConv)
                }
            }
        }

        aiRequestHandler.onGenerationStateChanged = { isRunning ->

            updateStopButtonState(isRunning)
            context?.let { c ->
                val activeId = currentDisplayedSessionId.ifBlank {
                    sessionManager.getActiveConversation(userRootProject).id
                }
                val eng = sessionManager.getConversationEngine(activeId)
                if (isRunning) {
                    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentTurnStarted(eng)
                } else {
                    com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.onAgentTurnFinished(c, eng)
                }
            }

        }

        queueAndEditController = com.tom.rv2ide.fragments.chat.ChatQueueAndEditController(
            aiRequestHandler = aiRequestHandler,
            sessionManager = sessionManager,
            activeSessionIdProvider = {
                currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
            },
            userRootProjectProvider = { userRootProject },
            explicitWebSearchProvider = { explicitWebSearchActive },
            onSetRestoringDraft = { restoring -> isRestoringDraft = restoring },
            onHideSlashPopup = { slashAutocompletePopup?.visibility = View.GONE },
            onApplyComposerState = { isRunning -> applyComposerSendStopState(isRunning) },
            onShowSnackbar = { msg -> showSnackbar(msg) },
            onScrollToLatest = { scrollToLatest(smooth = true, force = true) },
            onResetUserScrolledUp = { userScrolledUp = false },
            onMaybeRequestNotifPermission = { maybeRequestNotificationPermissionOnce() },
            onExecuteWithMentions = { _, edited, preservedImg, preservedMime, preservedMentions ->
                val activeEditorFile = getCurrentFile()
                val activeEditorCursorLine = try {
                    getCurrentEditor()?.cursor?.leftLine?.plus(1)
                } catch (_: Throwable) { null }
                val chips = preservedMentions.map { ref ->
                    val kind = when (ref.type.uppercase(Locale.ROOT)) {
                        "ACTIVE" -> MentionKind.ACTIVE
                        "ERRORS" -> MentionKind.ERRORS
                        "LOGCAT" -> MentionKind.LOGCAT
                        "EXTERNAL_FILE" -> MentionKind.EXTERNAL_FILE
                        else -> MentionKind.FILE
                    }
                    val targetFile = ref.relativePath?.let { File(it) }
                    MentionChip(
                        id = "${ref.type}:${ref.relativePath ?: ref.label}",
                        kind = kind,
                        label = ref.label,
                        relativePath = ref.relativePath,
                        sizeBytes = targetFile?.takeIf { it.isFile }?.length(),
                        isBinary = kind == MentionKind.EXTERNAL_FILE && isBinaryAttachmentName(ref.label)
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
        ).also { it.bindViews(requireView(), promptInput) }

        modelAndEngineController = com.tom.rv2ide.fragments.chat.ChatModelAndEnginePickerController(
            agentsHelper = agentsHelper,
            aiAgent = aiAgent,
            registryManager = registryManager,
            sessionManager = sessionManager,
            webSearchManager = webSearchManager,
            activeSessionIdProvider = {
                currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
            },
            userRootProjectProvider = { userRootProject },
            explicitWebSearchProvider = { explicitWebSearchActive },
            onModelOrProviderChanged = {
                updateVisionButtonState()
                updateReasoningEffortButton()
                refreshHeaderBar()
                val activeId = currentDisplayedSessionId.ifBlank {
                    sessionManager.getActiveConversation(userRootProject).id
                }
                updateAgentSwitcherPillUi(sessionManager.getConversationEngine(activeId))
            },
            onPerformManualCompaction = { onDone ->
                performManualContextCompaction { onDone() }
            },
            onShowSnackbar = { msg -> showSnackbar(msg) },
            onOpenAiSettings = { tabIndex ->
                (parentFragment as? com.tom.rv2ide.fragments.sidebar.ArtificialFragment)
                    ?.openAIPreferences(tabIndex)
            }
        )
        injectAgentSwitcherPill()

        aiRequestHandler.onSteeringQueueChanged = { queued ->
            if (isAdded && view != null) {
                queueAndEditController?.updateSteeringBanner(queued)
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
                    openWebSearchSettingsDialog { newCfg ->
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
            openWebSearchSettingsDialog { newCfg ->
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

        jumpToPromptBtn?.setOnClickListener {
            showJumpToPromptSheet()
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

        btnComposerSend.setOnClickListener {
            if (aiRequestHandler.isGenerating()) {
                com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                aiRequestHandler.cancel()
                showSnackbar("Stopped generation")
            } else {
                val rawRequest = com.tom.rv2ide.ui.MarkdownAutoListController.normalizeForAi(
                    promptInput.text?.toString()?.trim() ?: ""
                )
                val pendingEdit = queueAndEditController?.editingTargetMessage
                if (pendingEdit != null) {
                    if (rawRequest.isBlank()) {
                        showSnackbar("Prompt cannot be empty")
                        return@setOnClickListener
                    }
                    commitInlineEditAndResend(pendingEdit, rawRequest)
                    return@setOnClickListener
                }
                val armed = armedSkillRecord
                if (rawRequest.isBlank() && armed == null && attachedMentions.isEmpty() && currentAttachedFile == null && pendingImageAttachments.isEmpty()) {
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

        updateReasoningEffortButton()
        updateVisionButtonState()
        renderPendingImagesStrip()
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
                    MentionKind.EXTERNAL_FILE -> "ext:${item.relativePath ?: item.label}"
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
                setPadding(px(10), px(4), px(6), px(4))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    ctx,
                    fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                    strokeDp = 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    px(28)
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
                            setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_code_2)
                            imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                        }
                    }
                    MentionKind.ERRORS -> {
                        setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_circle)
                        imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                    }
                    MentionKind.LOGCAT -> {
                        setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_terminal)
                        imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.warning(ctx))
                    }
                    MentionKind.FILE, MentionKind.EXTERNAL_FILE -> {
                        FileTypeIconHelper.bindIconView(this, chip.relativePath ?: chip.label)
                    }
                }
            }
            chipLayout.addView(iconIv)

            val labelTv = TextView(ctx).apply {
                text = chip.label
                textSize = 11.5f
                typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                maxWidth = px(140)
            }
            chipLayout.addView(labelTv)

            val sizeText = chip.sizeBytes?.let { formatFileSize(it) }
            if (!sizeText.isNullOrBlank()) {
                val sizeTv = TextView(ctx).apply {
                    text = sizeText
                    textSize = 10.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = px(5) }
                }
                chipLayout.addView(sizeTv)
            }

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
                layoutParams = FrameLayout.LayoutParams(px(12), px(12), Gravity.CENTER)
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_x)
                imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
            })
            chipLayout.addView(removeBtn)
            container.addView(chipLayout)
        }
    }

    private fun armSkill(skill: com.tom.rv2ide.artificial.skills.SkillRecord) {
        armedSkillRecord = skill
        tvArmedSkillName?.text = "/${skill.id}"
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
                    buttonTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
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
                    textSize = 13.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }
                val pathTv = TextView(ctx).apply {
                    textSize = 11f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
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
                    holder.badgeTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                    holder.badgeTv.background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.accent(ctx),
                        cornerDp = 8,
                        strokeDp = 1
                    )
                    holder.scopeTv.visibility = View.VISIBLE
                    val isProject = item.skill.scope == com.tom.rv2ide.artificial.skills.SkillScope.WORKSPACE
                    holder.scopeTv.text = if (isProject) "Project" else "Global"
                    holder.scopeTv.setTextColor(
                        if (isProject) com.tom.rv2ide.ui.design.DesignTokens.success(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                    )
                    holder.scopeTv.background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                        ctx,
                        fillColor = if (isProject) com.tom.rv2ide.ui.design.DesignTokens.successTint(ctx) else com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = Color.TRANSPARENT,
                        cornerDp = 8,
                        strokeDp = 0
                    )
                }
                is SlashSuggestion.BuiltInItem -> {
                    holder.iconIv.visibility = View.GONE
                    holder.scopeTv.visibility = View.GONE
                    holder.badgeTv.text = item.badge
                    holder.badgeTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                    holder.badgeTv.background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                        ctx,
                        fillColor = com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        cornerDp = 8,
                        strokeDp = 1
                    )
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
                                holder.iconIv.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_code_2)
                                holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                            }
                        }
                        MentionKind.ERRORS -> {
                            holder.iconIv.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_circle)
                            holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.error(ctx))
                        }
                        MentionKind.LOGCAT -> {
                            holder.iconIv.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_terminal)
                            holder.iconIv.imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.warning(ctx))
                        }
                        MentionKind.FILE, MentionKind.EXTERNAL_FILE -> {
                            FileTypeIconHelper.bindIconView(holder.iconIv, item.relativePath ?: item.label)
                        }
                    }
                    val isPinned = item.kind != MentionKind.FILE
                    holder.badgeTv.text = item.badge
                    holder.badgeTv.setTextColor(
                        if (isPinned) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx)
                    )
                    holder.badgeTv.background = com.tom.rv2ide.ui.design.DesignTokens.roundedSurface(
                        ctx,
                        fillColor = if (isPinned) com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx) else com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = if (isPinned) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx) else com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        cornerDp = 8,
                        strokeDp = 1
                    )
                }
            }

            holder.root.setOnClickListener { onClick(item) }
        }
    }

    private fun injectAgentSwitcherPill() {
        modelAndEngineController?.injectAgentSwitcherPill(activeModelChipBtn)
    }

    private fun updateAgentSwitcherPillUi(engineType: com.tom.rv2ide.artificial.chat.AgentEngineType) {
        modelAndEngineController?.updateAgentSwitcherPillUi(engineType)
    }

    private fun showHermesSetupPromptDialog() {
        val ctx = context ?: return
        modelAndEngineController?.showHermesSetupPromptDialog(ctx)
    }

    private fun openObsidianModelPicker() {
        modelAndEngineController?.openObsidianModelPicker(requireContext(), viewLifecycleOwner.lifecycleScope, layoutInflater)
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

    private fun isKeepScreenOnEnabled(): Boolean {
        val ctx = context ?: return false
        return ctx.applicationContext
            .getSharedPreferences(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AGENT_KEEP_SCREEN_ON, false)
    }

    private fun setKeepScreenOnEnabled(enabled: Boolean) {
        val ctx = context ?: return
        ctx.applicationContext
            .getSharedPreferences(com.tom.rv2ide.artificial.preferences.AIAgentPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AGENT_KEEP_SCREEN_ON, enabled)
            .apply()
        applyKeepScreenOnFlag(forceClear = !enabled)
    }

    private fun applyKeepScreenOnFlag(forceClear: Boolean = false) {
        val win = activity?.window ?: return
        val shouldKeepOn = !forceClear && isAdded && isKeepScreenOnEnabled()
        if (shouldKeepOn) {
            win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun resolveSecretForCopy(ctx: Context, hintOrTitle: String, maskedOrLabel: String?): String? {
        val poolMgr = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(ctx)
        if (!maskedOrLabel.isNullOrBlank()) {
            for (prof in registryManager.getAllProfiles()) {
                for (entry in poolMgr.getKeys(prof.id)) {
                    if (maskedOrLabel.contains(entry.maskedPreview) &&
                        (hintOrTitle.isBlank() || hintOrTitle.contains(prof.displayName, ignoreCase = true) || hintOrTitle.contains(prof.baseUrl, ignoreCase = true))
                    ) {
                        return poolMgr.getPlaintextKey(prof.id, entry.id)
                    }
                }
            }
        }
        val matchedProfile = registryManager.getAllProfiles().firstOrNull { p ->
            (hintOrTitle.contains(p.displayName, ignoreCase = true) && p.displayName.isNotBlank()) ||
                (p.baseUrl.isNotBlank() && hintOrTitle.contains(p.baseUrl, ignoreCase = true))
        }
        val pid = matchedProfile?.id ?: agentsHelper.getProvider()
        return poolMgr.getActiveHealthyKey(pid)?.second
            ?: poolMgr.getKeys(pid).firstOrNull()?.let { poolMgr.getPlaintextKey(pid, it.id) }
            ?: com.tom.rv2ide.artificial.secrets.SecureKeyStore.getProviderApiKey(ctx, pid)
    }

    private fun openWebSearchSettingsDialog(onSaved: (com.tom.rv2ide.artificial.tools.WebSearchConfig) -> Unit) {
        val ctx = context ?: return
        if (!com.tom.rv2ide.ui.design.CursedDialogHelper.isCopyApiKeyButtonEnabled(ctx)) {
            ProviderProfileDialogs.showWebSearchConfigDialog(
                context = ctx,
                scope = viewLifecycleOwner.lifecycleScope,
                onConfigSaved = onSaved
            )
            return
        }
        val currentCfg = webSearchManager.getConfig()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dlg: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.ui.design.CursedDialogHelper.createDialogShell(ctx, 18)
        shell.addView(com.tom.rv2ide.ui.design.CursedDialogHelper.createHeader(ctx, "Web Search & Grounding Tools") { dlg?.dismiss() })

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(10)
                bottomMargin = px(10)
            }
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val enabledCheck = android.widget.CheckBox(ctx).apply {
            text = "Enable Live Web Search & URL Fetching Tools"
            isChecked = currentCfg.enabled
        }
        body.addView(enabledCheck)

        val types = com.tom.rv2ide.artificial.tools.SearchProviderType.entries
        val typeSpinner = android.widget.Spinner(ctx).apply {
            adapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, types.map { it.displayName })
            setSelection(types.indexOf(currentCfg.providerType).coerceAtLeast(0))
        }
        body.addView(TextView(ctx).apply { text = "Web Search Provider"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        body.addView(typeSpinner)

        val existingSearchKey = webSearchManager.getSearchApiKey(currentCfg.providerType).orEmpty()
        val keyHint = if (existingSearchKey.isNotBlank()) "Saved API Key (leave blank to keep)" else "Enter Search API Key"
        body.addView(TextView(ctx).apply { text = "Search API Key"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })

        val keyRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchKeyInput = com.tom.rv2ide.ui.design.CursedDialogHelper.createInput(ctx, keyHint).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val copySearchKeyBtn = com.tom.rv2ide.ui.design.CursedDialogHelper.createCompactCopyIconButton(ctx, "Copy Search API Key") {
            val selectedType = types[typeSpinner.selectedItemPosition]
            val secret = searchKeyInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: webSearchManager.getSearchApiKey(selectedType)
            com.tom.rv2ide.ui.design.CursedDialogHelper.copySecretToClipboard(ctx, "Search API Key", secret)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginStart = px(6)
        }
        keyRow.addView(searchKeyInput)
        keyRow.addView(copySearchKeyBtn)
        body.addView(keyRow)

        body.addView(TextView(ctx).apply { text = "Custom Search Endpoint URL (optional)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val customUrlInput = com.tom.rv2ide.ui.design.CursedDialogHelper.createInput(ctx, "https://search.example.com/search", currentCfg.customEndpointUrl).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        body.addView(customUrlInput)

        val cleartextCheck = android.widget.CheckBox(ctx).apply {
            text = "Allow Cleartext HTTP for Custom Search Endpoint (LAN only)"
            isChecked = currentCfg.allowCleartextCustomEndpoint
        }
        body.addView(cleartextCheck)

        body.addView(TextView(ctx).apply { text = "Max Search Results (1 - 10)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val limitInput = com.tom.rv2ide.ui.design.CursedDialogHelper.createInput(ctx, "5", currentCfg.resultLimit.toString()).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        body.addView(limitInput)

        body.addView(TextView(ctx).apply { text = "Timeout (seconds, 5 - 60)"; textSize = 12f; setPadding(0, px(8), 0, px(4)) })
        val timeoutInput = com.tom.rv2ide.ui.design.CursedDialogHelper.createInput(ctx, "15", currentCfg.timeoutSec.toString()).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        body.addView(timeoutInput)

        scroll.addView(body)
        shell.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(ctx, "Cancel", com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 38) {
            dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = px(8) })
        btnRow.addView(com.tom.rv2ide.ui.design.CursedDialogHelper.createPillButton(ctx, "Save", com.tom.rv2ide.ui.design.CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 38) {
            val selectedType = types[typeSpinner.selectedItemPosition]
            val enteredKey = searchKeyInput.text?.toString()?.trim().orEmpty()
            if (enteredKey.isNotEmpty()) {
                webSearchManager.setSearchApiKey(selectedType, enteredKey)
            }
            val newCfg = com.tom.rv2ide.artificial.tools.WebSearchConfig(
                enabled = enabledCheck.isChecked,
                providerType = selectedType,
                customEndpointUrl = customUrlInput.text?.toString()?.trim().orEmpty(),
                allowCleartextCustomEndpoint = cleartextCheck.isChecked,
                resultLimit = limitInput.text?.toString()?.toIntOrNull()?.coerceIn(1, 10) ?: 5,
                timeoutSec = timeoutInput.text?.toString()?.toIntOrNull()?.coerceIn(5, 60) ?: 15
            )
            webSearchManager.saveConfig(newCfg)
            dlg?.dismiss()
            onSaved(newCfg)
        })
        shell.addView(btnRow)
        dlg = com.tom.rv2ide.ui.design.CursedDialogHelper.showCustomDialog(ctx, shell, 0.92f, softInputAdjustResize = true)
    }

    private fun showChatOverflowMenu(anchorView: View) {
        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val isInline = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isInlineActivityStyle(ctx)
        val isKeepScreenOn = isKeepScreenOnEnabled()

        data class OverflowRow(
            val id: Int,
            val iconRes: Int,
            val title: String,
            val isDanger: Boolean = false,
            val isToggle: Boolean = false,
            val isChecked: Boolean = false
        )

        val rows = listOf(
            OverflowRow(ACTION_KEEP_SCREEN_ON, com.tom.rv2ide.resources.R.drawable.ic_lucide_sun, "Keep Screen On", isToggle = true, isChecked = isKeepScreenOn),
            OverflowRow(R.id.action_activity_style, R.drawable.ic_ai_agent, if (isInline) "Activity: Inline Stream" else "Activity: Compact Bar"),
            OverflowRow(R.id.action_rollback_edits, R.drawable.ic_undo_checkpoint, "Rollback Last Run"),
            OverflowRow(R.id.action_checkpoints_timetravel, R.drawable.ic_undo_checkpoint, "Checkpoints / Time-Travel"),
            OverflowRow(R.id.action_project_rules, R.drawable.ic_edit, "Project Rules (agent.md)"),
            OverflowRow(R.id.action_import_rules_file, R.drawable.ic_file, "Import Rules from File"),
            OverflowRow(R.id.action_compact_context, R.drawable.ic_clear, "Compact Context"),
            OverflowRow(ACTION_EXPORT_FULL_MD, R.drawable.ic_copy, "Export Full Chat (.md)"),
            OverflowRow(R.id.action_export_transcript, R.drawable.ic_copy, "Export Transcript"),
            OverflowRow(R.id.action_export_debug_bundle, R.drawable.ic_copy, "Export Debug Bundle"),
            OverflowRow(R.id.action_developer_stats, R.drawable.ic_ai_agent, "Agent Diagnostics"),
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
            px(244),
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
                    when {
                        r.isDanger -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                        r.isToggle && r.isChecked -> com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                        else -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY
                    }
                )
            }
            val tv = TextView(ctx).apply {
                text = r.title
                textSize = 12.5f
                setTextColor(
                    if (r.isDanger) com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            rowView.addView(iv)
            rowView.addView(tv)
            if (r.isToggle) {
                val badgeTv = TextView(ctx).apply {
                    text = if (r.isChecked) "✓ ON" else "OFF"
                    textSize = 11f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                    setPadding(px(7), px(2), px(7), px(2))
                    setTextColor(
                        if (r.isChecked) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                    )
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        ctx,
                        fillColor = if (r.isChecked) com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                        strokeColor = if (r.isChecked) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                        strokeDp = 1
                    )
                }
                rowView.addView(badgeTv)
            }
            rowView.setOnClickListener {
                popup.dismiss()
                when (r.id) {
                    ACTION_KEEP_SCREEN_ON -> {
                        val next = !isKeepScreenOnEnabled()
                        setKeepScreenOnEnabled(next)
                        showSnackbar(if (next) "Keep Screen On enabled" else "Keep Screen On disabled")
                    }
                    ACTION_EXPORT_FULL_MD -> exportFullConversationMarkdown()
                    R.id.action_activity_style -> showActivityStyleDialog()
                    R.id.action_rollback_edits -> triggerLastSessionRollback()
                    R.id.action_checkpoints_timetravel -> showCheckpointsTimeTravelDialog()
                    R.id.action_project_rules -> showProjectRulesDialog()
                    R.id.action_import_rules_file -> launchImportRulesFromFileToAgentMd()
                    R.id.action_compact_context -> performManualContextCompaction()
                    R.id.action_export_transcript -> exportCurrentTranscript()
                    R.id.action_export_debug_bundle -> exportRedactedDebugBundle()
                    R.id.action_developer_stats -> com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(ctx).showTelemetryDialog(ctx)
                    R.id.action_clear_chat -> confirmClearConversation()
                }
            }
            container.addView(rowView)
        }

        popup.showAsDropDown(anchorView, -px(180), px(4))
    }

    private fun exportFullConversationMarkdown() {
        val ctx = context ?: return
        val convId = currentDisplayedSessionId.ifBlank { sessionManager.getActiveConversation(userRootProject).id }
        val conv = sessionManager.getConversation(convId) ?: sessionManager.getActiveConversation(userRootProject)
        val projectRootFile = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val outFile = sessionManager.exportConversationToFullMarkdown(conv, projectRootFile)
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                val safeCtx = context ?: return@withContext
                if (outFile != null && outFile.exists()) {
                    com.tom.rv2ide.ui.design.CursedToast.show(
                        context = safeCtx,
                        message = "Exported ${outFile.name}",
                        type = com.tom.rv2ide.ui.design.CursedToast.Type.SUCCESS,
                        durationMs = 5000L,
                        actionLabel = "Share"
                    ) {
                        shareExportedMarkdownFile(safeCtx, outFile)
                    }
                } else {
                    com.tom.rv2ide.ui.design.CursedToast.error(safeCtx, "Failed to export Markdown chat")
                }
            }
        }
    }

    private fun shareExportedMarkdownFile(ctx: Context, outFile: File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.providers.fileprovider",
                outFile
            )
            val sendIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/markdown"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, outFile.nameWithoutExtension)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val viewIntent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/markdown")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = android.content.Intent.createChooser(sendIntent, "Open or Share Chat Markdown").apply {
                putExtra(android.content.Intent.EXTRA_INITIAL_INTENTS, arrayOf(viewIntent))
            }
            startActivity(chooser)
        } catch (e: Throwable) {
            showSnackbar("Saved to ${outFile.absolutePath}")
        }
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
        queueAndEditController?.enterInlineEdit(item)
    }

    private fun exitInlineEditMode(restoreDraft: Boolean) {
        queueAndEditController?.exitInlineEditMode(restoreDraft)
    }

    private fun commitInlineEditAndResend(item: ChatMessageItem, edited: String) {
        queueAndEditController?.commitInlineEditAndResend(item, edited)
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
                        .rollbackMultipleSessionsWithShadowFallback(sessions, projectRoot)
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
        val (label, dotColor) = when (mode) {
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                "Turbo" to com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                "Approve" to com.tom.rv2ide.ui.design.DesignTokens.warning(ctx)
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE ->
                "Plan" to com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
        }
        tvModeName.text = label
        modeStatusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(dotColor)
        promptInput.hint = "Ask anything, edit files, or run builds..."
    }

    fun refreshActivityDisplayStyle() {
        if (!isAdded || view == null) return
        lastKnownActivityStyle = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getActivityDisplayStyle(requireContext())
        chatMessageAdapter.refreshDisplayStyle()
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
                "Turbo: Autonomous execution inside workspace with automatic snapshots."
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                "Approve: File edits, deletes, builds & commands require your approval."
            com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE ->
                "Plan Mode: Read-only inspection and architectural planning."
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
                        val result = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.rollbackSessionWithShadowFallback(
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

    private fun showCheckpointsTimeTravelDialog() {
        val ctx = context ?: return
        val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        if (projectRoot == null || !projectRoot.exists()) {
            showSnackbar("Open a project first to view workspace checkpoints.")
            return
        }
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val gitAvailable = com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.isGitAvailable()
        val checkpoints = com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.listCheckpoints(projectRoot)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Checkpoints / Time-Travel",
                if (gitAvailable) "Shadow Git snapshots (${checkpoints.size}/30) · real .git untouched"
                else "git binary not installed · using per-file rollback fallback"
            ) { dialog?.dismiss() }
        )

        if (checkpoints.isEmpty()) {
            shell.addView(TextView(ctx).apply {
                text = if (gitAvailable) {
                    "No turn snapshots captured yet. Shadow Git will automatically snapshot your workspace before every AI turn."
                } else {
                    "Install Git in Packages Configurations → Toolchains to enable invisible Shadow Git Time-Travel snapshots. Per-file Revert remains active on edited messages."
                }
                textSize = 12.5f
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                setPadding(0, px(12), 0, px(8))
            })
            val btn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Close", primary = false) {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    gravity = Gravity.END
                    topMargin = px(8)
                }
            }
            shell.addView(btn)
            dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
            return
        }

        val scroll = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(360)).apply {
                topMargin = px(12)
            }
        }
        val listCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val fmt = java.text.SimpleDateFormat("MMM d · HH:mm:ss", java.util.Locale.getDefault())

        for (cp in checkpoints) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(12), px(10), px(12), px(10))
                background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                    ctx,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                    8,
                    1
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = px(8)
                }
            }
            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = px(8)
                }
            }
            infoCol.addView(TextView(ctx).apply {
                text = "${cp.engine} · ${cp.commitSha.take(7)} · ${fmt.format(java.util.Date(cp.timestamp))}"
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
            })
            infoCol.addView(TextView(ctx).apply {
                text = cp.promptPreview.ifBlank { "Workspace snapshot" }
                textSize = 12.5f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                setPadding(0, px(3), 0, 0)
            })
            row.addView(infoCol)

            val restoreBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                ctx, "Restore", danger = false, primary = false
            ) {
                dialog?.dismiss()
                if (aiRequestHandler.isGenerating()) {
                    com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                    aiRequestHandler.cancel()
                }
                lifecycleScope.launch(Dispatchers.IO) {
                    val res = com.tom.rv2ide.artificial.rollback.ShadowGitCheckpointManager.restoreCheckpoint(
                        projectRoot, cp.commitSha
                    )
                    withContext(Dispatchers.Main) {
                        if (!isAdded || view == null || context == null) return@withContext
                        if (res.success) {
                            reloadOpenedEditors(res.restoredFiles.ifEmpty { null })
                            com.tom.rv2ide.crash.CrashBreadcrumbs.add("Restored checkpoint ${cp.commitSha.take(7)}")
                        }
                        showSnackbar(res.message)
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(34))
            }
            row.addView(restoreBtn)
            listCol.addView(row)
        }
        scroll.addView(listCol)
        shell.addView(scroll)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.92f)
    }

    private fun launchImportRulesFromFileToAgentMd() {
        val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        if (projectRoot == null || !projectRoot.exists() || !projectRoot.isDirectory) {
            showSnackbar("Open a project first to import rules into agent.md.")
            return
        }
        pendingRuleImportCallback = { importedText, sourceFileName ->
            applyImportedRulesToProjectAgentMd(projectRoot, importedText, sourceFileName)
        }
        try {
            openRuleDocumentLauncher.launch(arrayOf("text/markdown", "text/plain", "text/*", "*/*"))
        } catch (_: Throwable) {
            pendingRuleImportCallback = null
            showSnackbar("Unable to open file picker on this device")
        }
    }

    private fun applyImportedRulesToProjectAgentMd(
        projectRoot: File,
        importedRaw: String,
        sourceFileName: String
    ) {
        val ctx = context ?: return
        val cleanImported = importedRaw.removePrefix("\uFEFF").replace("\r\n", "\n")
        if (cleanImported.isBlank()) {
            showSnackbar("Selected file '$sourceFileName' is empty.")
            return
        }
        val rulesMgr = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx)
        val targetFile = rulesMgr.resolveProjectAgentMdFile(projectRoot)
        val existingText = if (targetFile.exists() && targetFile.isFile) {
            runCatching { targetFile.readText(Charsets.UTF_8) }.getOrDefault("")
        } else ""

        fun commitWrite(finalContent: String, modeLabel: String) {
            viewLifecycleOwner.lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeText(finalContent, Charsets.UTF_8)
                        rulesMgr.invalidateCache(targetFile)
                        rulesMgr.resolveActiveRules(projectRoot, emptyList())
                        val hermesMgr = com.tom.rv2ide.artificial.hermes.HermesEngineManager.getInstance(ctx)
                        if (hermesMgr.isReady()) {
                            runCatching { hermesMgr.syncContextToHermesHome(projectRoot) }
                        }
                        val ocMgr = com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx)
                        if (ocMgr.isReady()) {
                            runCatching { ocMgr.writeProxyConfig(agentsHelper.getAgent(), projectRoot) }
                        }
                        true
                    }.getOrDefault(false)
                }
                if (!isAdded) return@launch
                if (ok) {
                    com.tom.rv2ide.editor.sync.EditorSyncManager.notifyFileModified(targetFile)
                    refreshHeaderBar()
                    showSnackbar("$modeLabel '$sourceFileName' → ${targetFile.name} & reloaded AI rules")
                } else {
                    showSnackbar("Failed to write ${targetFile.name}")
                }
            }
        }

        if (existingText.isBlank()) {
            commitWrite(cleanImported, "Imported")
            return
        }

        var choiceDlg: androidx.appcompat.app.AlertDialog? = null
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Import '$sourceFileName'",
                "${targetFile.name} already has rules. Append or Replace?"
            ) { choiceDlg?.dismiss() }
        )
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        val cancelBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
            choiceDlg?.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(6) }
        }
        val appendBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Append", indigo = true, heightDp = 36) {
            choiceDlg?.dismiss()
            commitWrite("${existingText.trimEnd()}\n\n$cleanImported", "Appended")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(6) }
        }
        val replaceBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Replace", primary = true, heightDp = 36) {
            choiceDlg?.dismiss()
            commitWrite(cleanImported, "Replaced")
        }
        btnRow.addView(cancelBtn)
        btnRow.addView(appendBtn)
        btnRow.addView(replaceBtn)
        shell.addView(btnRow)
        choiceDlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.88f)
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
        val rulesMgr = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(ctx)
        val rulesFile = rulesMgr.resolveProjectAgentMdFile(projectRoot)
        val initialText = if (rulesFile.exists()) {
            try { rulesFile.readText(Charsets.UTF_8) } catch (_: Exception) { "" }
        } else ""

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        val header = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
            ctx,
            "Project Rules (${rulesFile.name})",
            "Loaded at highest priority on every prompt across CURSED, Hermes & OpenCode"
        ) { dialog?.dismiss() }
        val lineCountBadge = TextView(ctx).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                ctx,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_INDIGO_FILL,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_INDIGO,
                6,
                1
            )
            setPadding(px(8), px(3), px(8), px(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = px(8) }
        }
        val insertIdx = (header.childCount - 1).coerceAtLeast(0)
        header.addView(lineCountBadge, insertIdx)
        shell.addView(header)

        val editorView = com.tom.rv2ide.ui.LineNumberedEditorView(
            context = ctx,
            hintText = "# Project Rules\nDefine coding guidelines, architecture constraints, or formatting rules...",
            initialText = initialText,
            minLines = 8,
            maxLines = 14
        ) { lineCount ->
            lineCountBadge.text = "$lineCount ${if (lineCount == 1) "line" else "lines"}"
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        val input = editorView.editText
        shell.addView(editorView)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        val importBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Import File", indigo = true, heightDp = 38) {
            dialog?.dismiss()
            launchImportRulesFromFileToAgentMd()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply { marginEnd = px(8) }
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
                rulesFile.writeText(text, Charsets.UTF_8)
                rulesMgr.invalidateCache(rulesFile)
                com.tom.rv2ide.editor.sync.EditorSyncManager.notifyFileModified(rulesFile)
                refreshHeaderBar()
                showSnackbar("Saved ${rulesFile.name} (${text.lines().size} lines) & reloaded AI rules")
            } catch (e: Exception) {
                showSnackbar("Failed to save rules: ${e.message}")
            }
            dialog?.dismiss()
        }
        btnRow.addView(importBtn)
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



    
    private fun handleImagesPicked(uris: List<android.net.Uri>) {
        val ctx = context ?: return
        val maxImgs = com.tom.rv2ide.artificial.vision.VisionBridgeManager.MAX_MULTI_IMAGES
        val slotsLeft = (maxImgs - pendingImageAttachments.size).coerceAtLeast(0)
        if (slotsLeft <= 0) {
            showSnackbar("Maximum $maxImgs images can be attached per message")
            return
        }
        val toDecode = uris.take(slotsLeft)
        val skippedOverflow = (uris.size - toDecode.size).coerceAtLeast(0)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (allowed, blockReason, decodedList) = withContext(Dispatchers.IO) {
                    val (ok, reason) = evaluateImageAttachmentAvailability()
                    if (!ok) {
                        Triple(false, reason, emptyList())
                    } else {
                        val list = toDecode.mapNotNull { u ->
                            val s = com.tom.rv2ide.artificial.chat.ImageShrinker.shrinkUri(ctx, u)
                            s?.cachedFilePath?.let { p ->
                                com.tom.rv2ide.artificial.policy.ActionPolicyGate.registerUserAttachmentPath(File(p))
                            }
                            s
                        }
                        Triple(true, null, list)
                    }
                }
                if (!isAdded || view == null) return@launch
                if (!allowed) {
                    showSnackbar(blockReason ?: "Selected model (${agentsHelper.getAgent()}) does not support images")
                    return@launch
                }
                if (decodedList.isNotEmpty()) {
                    var added = 0
                    for (s in decodedList) {
                        if (pendingImageAttachments.size >= maxImgs) break
                        if (pendingImageAttachments.none { it.base64 == s.base64 }) {
                            pendingImageAttachments.add(
                                PendingAttachment(
                                    base64 = s.base64,
                                    mimeType = s.mimeType,
                                    previewBitmap = s.previewBitmap,
                                    cachedFilePath = s.cachedFilePath
                                )
                            )
                            added++
                        }
                    }
                    renderPendingImagesStrip()
                    applyComposerSendStopState(aiRequestHandler.isGenerating())
                    updateVisionAttachmentWarning()
                    val count = pendingImageAttachments.size
                    val msg = if (skippedOverflow > 0) {
                        "Attached $count images (max $maxImgs reached)"
                    } else if (added == 1 && count == 1) {
                        decodedList.first().feedbackMessage
                    } else {
                        "$count images attached"
                    }
                    showSnackbar(msg)
                } else {
                    showSnackbar("Unable to decode selected image(s)")
                }
            } catch (e: Exception) {
                if (isAdded) showSnackbar("Failed to attach image(s): ${e.message}")
            }
        }
    }

    private fun renderPendingImagesStrip() {
        val rootView = view ?: return
        val section = attachedImagesSection ?: rootView.findViewById<View>(R.id.attachedImagesSection).also { attachedImagesSection = it }
        val container = attachedImagesContainer ?: rootView.findViewById<LinearLayout>(R.id.attachedImagesContainer).also { attachedImagesContainer = it }
        val countTv = tvAttachedImagesCount ?: rootView.findViewById<TextView>(R.id.tvAttachedImagesCount).also { tvAttachedImagesCount = it }
        if (section == null || container == null) return

        container.removeAllViews()
        if (pendingImageAttachments.isEmpty()) {
            section.visibility = View.GONE
            countTv?.visibility = View.GONE
            updateAttachmentStripVisibility()
            return
        }

        val ctx = requireContext()
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        countTv?.visibility = View.VISIBLE
        val cnt = pendingImageAttachments.size
        countTv?.text = if (cnt == 1) "1 image attached" else "$cnt images attached"

        pendingImageAttachments.forEachIndexed { idx, att ->
            val card = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(px(54), px(54)).apply {
                    marginEnd = px(8)
                }
            }
            val iv = com.google.android.material.imageview.ShapeableImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.CENTER_CROP
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(px(6).toFloat())
                    .build()
                setImageBitmap(att.previewBitmap)
            }
            val rmBtn = FrameLayout(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(px(18), px(18), Gravity.TOP or Gravity.END)
                setBackgroundResource(R.drawable.bg_ai_chip_6dp)
                isClickable = true
                isFocusable = true
                contentDescription = "Remove image ${idx + 1}"
                setOnClickListener {
                    if (idx in pendingImageAttachments.indices) {
                        pendingImageAttachments.removeAt(idx)
                        renderPendingImagesStrip()
                        updateVisionAttachmentWarning()
                        if (::aiRequestHandler.isInitialized) {
                            applyComposerSendStopState(aiRequestHandler.isGenerating())
                        }
                    }
                }
                addView(ImageView(ctx).apply {
                    layoutParams = FrameLayout.LayoutParams(px(11), px(11), Gravity.CENTER)
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_x)
                    imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                })
            }
            card.addView(iv)
            card.addView(rmBtn)
            container.addView(card)
        }

        section.visibility = View.VISIBLE
        attachmentStrip?.visibility = View.VISIBLE
    }

    private fun clearAttachedImage() {
        pendingImageAttachments.clear()
        attachedImagesContainer?.removeAllViews()
        attachedImagesSection?.visibility = View.GONE
        tvAttachedImagesCount?.visibility = View.GONE
        updateAttachmentStripVisibility()
        updateVisionAttachmentWarning()
        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }
    }

    private fun isCurrentModelVisionSupported(): Boolean {
        val ctx = context ?: return false
        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        if (modelId.isBlank()) return false
        return com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx)
            .isVisionCapable(providerId, modelId)
    }

    private fun updateVisionAttachmentWarning() {
        val hasImage = pendingImageAttachments.isNotEmpty()
        if (!hasImage) {
            visionWarningBanner?.visibility = View.GONE
            return
        }
        val ctx = context ?: return
        val providerId = agentsHelper.getProvider()
        val rawModelId = agentsHelper.getAgent()
        val modelName = formatShortModelLabel(rawModelId).ifBlank { "Selected model" }
        if (!com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(ctx)) {
            visionWarningBanner?.visibility = View.GONE
            return
        }
        val lifecycleOwner = viewLifecycleOwnerOrNull() ?: return
        lifecycleOwner.lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                val visionSupported = if (rawModelId.isBlank()) false
                else com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx)
                    .isVisionCapable(providerId, rawModelId)
                val autoBridge = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isAutoVisionBridgeEnabled(ctx)
                val forceBridgeOnVision = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isForceVisionBridgeOnVisionModels(ctx)
                val needsBridge = (visionSupported && forceBridgeOnVision) || (!visionSupported && autoBridge)
                val candidate = if (!visionSupported || forceBridgeOnVision) {
                    com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx).findBestCandidate()
                } else null
                listOf(visionSupported, autoBridge, forceBridgeOnVision, needsBridge, candidate)
            }
            if (!isAdded || view == null || pendingImageAttachments.isEmpty()) return@launch
            val visionSupported = state[0] as Boolean
            val autoBridge = state[1] as Boolean
            val forceBridgeOnVision = state[2] as Boolean
            val bridgeCandidate = state[4] as? com.tom.rv2ide.artificial.vision.VisionBridgeCandidate

            if (visionSupported && !forceBridgeOnVision) {
                visionWarningBanner?.visibility = View.GONE
            } else if (!visionSupported && !autoBridge) {
                tvVisionWarningText?.text = "$modelName is text-only and Auto Vision Bridge is OFF — enable in AI Settings or switch model"
                visionWarningBanner?.visibility = View.VISIBLE
            } else if (bridgeCandidate != null) {
                tvVisionWarningText?.text = if (visionSupported && forceBridgeOnVision) {
                    "Via Vision Bridge: ${bridgeCandidate.modelId} (Forced in AI Settings)"
                } else {
                    "Via Vision Bridge: ${bridgeCandidate.modelId} ($modelName is text-only)"
                }
                visionWarningBanner?.visibility = View.VISIBLE
            } else {
                tvVisionWarningText?.text = "$modelName does not support images — add a vision account/key or switch model"
                visionWarningBanner?.visibility = View.VISIBLE
            }
        }
    }

    private fun viewLifecycleOwnerOrNull(): androidx.lifecycle.LifecycleOwner? {
        return if (view != null) viewLifecycleOwner else null
    }

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f MB", mb)
    }

    private fun isBinaryAttachmentName(fileName: String, mimeType: String? = null): Boolean {
        val lower = fileName.lowercase(Locale.ROOT)
        val binaryExts = listOf(
            ".apk", ".aab", ".dex", ".so", ".jar", ".zip", ".tar", ".gz", ".xz", ".7z",
            ".bin", ".exe", ".dll", ".dylib", ".o", ".a", ".class", ".pdf",
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".mp3", ".mp4", ".wav", ".ogg", ".db"
        )
        if (binaryExts.any { lower.endsWith(it) }) return true
        val m = mimeType?.lowercase(Locale.ROOT).orEmpty()
        return m.contains("android.package-archive") || m.startsWith("image/") || m.startsWith("video/") || m.startsWith("audio/") || m == "application/zip" || m == "application/pdf"
    }

    private fun handleGenericFilePicked(uri: android.net.Uri) {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val chip = withContext(Dispatchers.IO) {
                    val cr = ctx.contentResolver
                    val pickedMime = runCatching { cr.getType(uri)?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
                    if (pickedMime.startsWith("image/")) {
                        return@withContext null
                    }
                    var fileName = "attached_file"
                    var fileSize = 0L
                    cr.query(uri, null, null, null, null)?.use { cursor ->
                        val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                        if (cursor.moveToFirst()) {
                            if (nameIndex != -1) fileName = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: fileName
                            if (sizeIndex != -1 && !cursor.isNull(sizeIndex)) fileSize = cursor.getLong(sizeIndex)
                        }
                    }
                    val safeName = fileName.replace(Regex("""[\\/:*?"<>|]"""), "_")
                    val mimeType = cr.getType(uri) ?: "application/octet-stream"
                    val lowerName = safeName.lowercase(Locale.ROOT)
                    if (mimeType.startsWith("image/", ignoreCase = true) ||
                        lowerName.endsWith(".png") || lowerName.endsWith(".jpg") ||
                        lowerName.endsWith(".jpeg") || lowerName.endsWith(".webp")
                    ) {
                        return@withContext null
                    }
                    val attachDir = File(ctx.cacheDir, "attachments/${System.currentTimeMillis()}")
                    attachDir.mkdirs()
                    val cacheDest = File(attachDir, safeName)
                    cr.openInputStream(uri)?.use { input ->
                        cacheDest.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    com.tom.rv2ide.artificial.policy.ActionPolicyGate.registerUserAttachmentPath(cacheDest)
                    val actualSize = if (cacheDest.exists() && cacheDest.length() > 0L) cacheDest.length() else fileSize
                    var isBinary = isBinaryAttachmentName(safeName, mimeType)
                    if (!isBinary && cacheDest.exists() && cacheDest.length() > 0L) {
                        val probe = ByteArray(1024)
                        val n = cacheDest.inputStream().use { it.read(probe) }
                        for (i in 0 until n) {
                            if (probe[i].toInt() == 0) {
                                isBinary = true
                                break
                            }
                        }
                    }
                    MentionChip(
                        id = "ext:${cacheDest.absolutePath}",
                        kind = MentionKind.EXTERNAL_FILE,
                        label = safeName,
                        relativePath = cacheDest.absolutePath,
                        sizeBytes = actualSize,
                        isBinary = isBinary
                    )
                }
                if (!isAdded || view == null) return@launch
                if (chip == null) {
                    handleImagesPicked(listOf(uri))
                    return@launch
                }
                addMentionChip(chip)
                promptInput.requestFocus()
                applyComposerSendStopState(aiRequestHandler.isGenerating())
                val sizeTag = chip.sizeBytes?.let { " (${formatFileSize(it)})" }.orEmpty()
                showSnackbar("Attached ${chip.label}$sizeTag")
            } catch (e: Exception) {
                if (isAdded) showSnackbar("Failed to attach file: ${e.message}")
            }
        }
    }

    private fun attachActiveEditorFile() {
        try {
            val editorFile = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
            if (editorFile != null && editorFile.exists() && editorFile.isFile) {
                val root = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                val rel = root?.let {
                    try { editorFile.relativeTo(it).path.replace('\\', '/') } catch (_: Throwable) { editorFile.name }
                } ?: editorFile.name
                addMentionChip(
                    MentionChip(
                        id = "active",
                        kind = MentionKind.ACTIVE,
                        label = editorFile.name,
                        relativePath = rel,
                        sizeBytes = editorFile.length()
                    )
                )
                applyComposerSendStopState(aiRequestHandler.isGenerating())
                showSnackbar("Attached active editor file: ${editorFile.name}")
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

        val imgSlotsRemaining = com.tom.rv2ide.artificial.vision.VisionBridgeManager.MAX_MULTI_IMAGES - pendingImageAttachments.size
        val imgOptionSub = if (pendingImageAttachments.isEmpty()) {
            "Select up to 6 images (Vision or Vision Bridge)"
        } else {
            "${pendingImageAttachments.size}/6 attached · tap to add up to $imgSlotsRemaining more"
        }
        val items = mutableListOf(
            AttachOption(R.drawable.ic_search, "Attach Images / Screenshots", imgOptionSub) {
                val lifecycleOwner = viewLifecycleOwnerOrNull()
                if (lifecycleOwner == null) {
                    launchMultiImagePicker()
                } else {
                    lifecycleOwner.lifecycleScope.launch {
                        val (allowed, reason) = withContext(Dispatchers.IO) {
                            evaluateImageAttachmentAvailability()
                        }
                        if (!isAdded) return@launch
                        if (allowed) {
                            launchMultiImagePicker()
                        } else {
                            showSnackbar(reason ?: "Selected model (${agentsHelper.getAgent()}) does not support images")
                        }
                    }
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
        if (pendingImageAttachments.isNotEmpty() || currentAttachedFile != null || attachedMentions.isNotEmpty()) {
            items.add(
                AttachOption(R.drawable.ic_delete, "Clear Attachments", "Remove all currently attached items", isDanger = true) {
                    clearAttachedImage()
                    clearAttachedFile()
                    clearAllMentions()
                    applyComposerSendStopState(aiRequestHandler.isGenerating())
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

    private fun evaluateImageAttachmentAvailability(): Pair<Boolean, String?> {
        val ctx = context ?: return false to "Context unavailable"
        if (!com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(ctx)) {
            return true to null
        }
        val providerId = agentsHelper.getProvider()
        val modelId = agentsHelper.getAgent()
        if (modelId.isNotBlank() &&
            com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx).isVisionCapable(providerId, modelId)
        ) {
            return true to null
        }
        val modelName = formatShortModelLabel(modelId).ifBlank { "Selected model" }
        val autoBridge = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isAutoVisionBridgeEnabled(ctx)
        if (!autoBridge) {
            return false to "$modelName is text-only and Auto Vision Bridge is OFF. Enable Auto Vision Bridge in AI Settings or switch to a vision model."
        }
        val hasBridge = com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx).findBestCandidate() != null
        return if (hasBridge) {
            true to null
        } else {
            false to "Selected model ($modelName) does not support vision and no Vision Bridge model/account is available"
        }
    }

    private fun canAttachImageViaNativeOrBridge(): Boolean {
        return evaluateImageAttachmentAvailability().first
    }

    private fun checkCurrentModelSupportsVision(): Boolean = canAttachImageViaNativeOrBridge()

    private fun updateVisionButtonState() {
        try {
            btnComposerAttach.isEnabled = true
            btnComposerAttach.alpha = 1.0f
            val ctx = context
            val lifecycleOwner = viewLifecycleOwnerOrNull()
            if (ctx != null && lifecycleOwner != null) {
                val provId = agentsHelper.getProvider()
                lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                    runCatching {
                        com.tom.rv2ide.artificial.providers.ProviderRegistryManager.getInstance(ctx).getCachedModels(provId)
                        com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(ctx).refreshCandidatesCache()
                    }
                }
            }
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

        val (imgBase64, imgMime) = com.tom.rv2ide.artificial.vision.VisionBridgeManager.encodeMultiImagePayload(
            pendingImageAttachments.map {
                com.tom.rv2ide.artificial.vision.VisionBridgeManager.EncodedImagePart(it.base64, it.mimeType)
            }
        )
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
                        relativePath = m.relativePath,
                        summaryBadge = m.sizeBytes?.let { formatFileSize(it) }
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
        if (com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.isSensitiveSecretFile(rootDir, attached, context)) {
            return com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.blockedMessage(relPath)
        }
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
        com.tom.rv2ide.crash.CrashBreadcrumbs.add("Sent AI prompt ($activeProv)")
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
        val activeModelNow = agentsHelper.getAgent()
        if (com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isOpenCodeProviderOrModel(activeProv, activeModelNow)) {
            sessionManager.setConversationEngine(
                targetSessionId,
                com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE
            )
            updateAgentSwitcherPillUi(com.tom.rv2ide.artificial.chat.AgentEngineType.OPENCODE)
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

        val totalBudget = 24000
        val perItemBudget = (22000 / effective.size.coerceAtLeast(1)).coerceIn(2000, 16000)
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
                            if (com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.isSensitiveSecretFile(projectRoot, f, context)) {
                                "[Mention @active: ${com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.blockedMessage(rel)}]"
                            } else {
                                val ext = f.extension.ifBlank { "txt" }
                                val snippet = readBoundedFileSnippet(f, activeCursorLine, itemBudget)
                                "[Mention @active: $rel${activeCursorLine?.let { "#L$it" } ?: ""}]\n```$ext\n$snippet\n```"
                            }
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
                            if (com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.isSensitiveSecretFile(projectRoot, target, context)) {
                                "[Mention @$rel: ${com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.blockedMessage(rel)}]"
                            } else {
                                val ext = target.extension.ifBlank { "txt" }
                                val text = readBoundedFileSnippet(target, null, itemBudget)
                                "[Mention @$rel]\n```$ext\n$text\n```"
                            }
                        } else {
                            "[Mention @$rel: file not found]"
                        }
                    }
                    MentionKind.EXTERNAL_FILE -> {
                        val path = m.relativePath ?: m.label
                        val target = File(path)
                        if (target.exists() && target.isFile) {
                            val sizeLabel = formatFileSize(m.sizeBytes ?: target.length())
                            if (m.isBinary || isBinaryAttachmentName(m.label)) {
                                "[Attached External Binary: ${m.label} (Path: ${target.absolutePath}, Size: $sizeLabel)]\nPlease analyze, inspect, or decompile this binary/archive using available tools if needed."
                            } else {
                                val ext = target.extension.ifBlank { "txt" }
                                val text = readBoundedFileSnippet(target, null, itemBudget)
                                "[Attached External File: ${m.label} (Path: ${target.absolutePath}, Size: $sizeLabel)]\n```$ext\n$text\n```"
                            }
                        } else {
                            "[Attached External File ${m.label}: file not found]"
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
        val hadHeaderBefore = chatMessageAdapter.hasMoreEarlierMessages()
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
            val headerDelta = if (hadHeaderBefore && remaining == 0) 1 else 0
            if (anchorPos >= 0 && newlyRevealed > 0) {
                (chatRecyclerView.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset((anchorPos + newlyRevealed - headerDelta).coerceAtLeast(0), anchorOffset)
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
        val shouldAutoFollow = hasMessages && !userScrolledUp && !isUserDragging
        chatMessageAdapter.submitMessages(displayedSlice, remainingEarlier) {
            if (shouldAutoFollow && isAdded && view != null) {
                scrollToLatest(smooth = false)
            }
        }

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

        updateJumpToPromptVisibility(allMessages)
    }

    private fun updateJumpToPromptVisibility(allMessages: List<ChatMessageItem>) {
        val btn = jumpToPromptBtn ?: return
        val hasUserPrompts = allMessages.size >= 2 && allMessages.any { it.role == com.tom.rv2ide.artificial.transport.ChatRole.USER }
        btn.visibility = if (hasUserPrompts) View.VISIBLE else View.GONE
    }

    private fun showJumpToPromptSheet() {
        val ctx = context ?: return
        val conv = sessionManager.getActiveConversation(userRootProject)
        val allMessages = conv.messages
        data class PromptEntry(
            val promptNumber: Int,
            val message: ChatMessageItem,
            val preview: String
        )
        val entries = mutableListOf<PromptEntry>()
        var num = 0
        for (msg in allMessages) {
            if (msg.role == com.tom.rv2ide.artificial.transport.ChatRole.USER) {
                num++
                val text = msg.content.trim().replace(Regex("""\s+"""), " ")
                val preview = when {
                    text.isNotEmpty() -> text
                    msg.attachedMentions.isNotEmpty() -> "📎 ${msg.attachedMentions.joinToString(", ") { it.label }}"
                    !msg.imageBase64.isNullOrBlank() -> "🖼 Image prompt"
                    else -> "(Empty prompt)"
                }
                entries.add(PromptEntry(num, msg, preview))
            }
        }
        if (entries.isEmpty()) {
            showSnackbar("No previous prompts in this chat")
            return
        }

        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(ctx)
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(14), px(14), px(16))
            background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                ctx,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_CANVAS,
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                12,
                1
            )
        }
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx = ctx,
                title = "Jump to Prompt (${entries.size})",
                subtitle = "Tap any user prompt to scroll directly to it",
                onClose = { sheet.dismiss() }
            )
        )

        val dateFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dayFmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        val todayCal = java.util.Calendar.getInstance()

        val rv = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (340 * d).toInt()
            ).apply {
                topMargin = px(10)
            }
        }
        rv.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = entries.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(9), px(10), px(9))
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.rippleSurface(
                        ctx,
                        com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.BG_SURFACE,
                        com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STROKE_HAIRLINE,
                        8
                    )
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = px(6)
                    }
                    isClickable = true
                    isFocusable = true
                }
                val numBadge = TextView(ctx).apply {
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                    gravity = Gravity.CENTER
                    setPadding(px(6), px(3), px(6), px(3))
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
                    ).apply { marginEnd = px(9) }
                }
                val previewTv = TextView(ctx).apply {
                    textSize = 12.5f
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = px(8)
                    }
                }
                val timeTv = TextView(ctx).apply {
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
                    maxLines = 1
                }
                row.addView(numBadge)
                row.addView(previewTv)
                row.addView(timeTv)
                return object : RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = entries[position]
                val row = holder.itemView as LinearLayout
                val numBadge = row.getChildAt(0) as TextView
                val previewTv = row.getChildAt(1) as TextView
                val timeTv = row.getChildAt(2) as TextView
                numBadge.text = "#${item.promptNumber}"
                previewTv.text = item.preview
                val msgCal = java.util.Calendar.getInstance().apply { timeInMillis = item.message.timestamp }
                val sameDay = todayCal.get(java.util.Calendar.YEAR) == msgCal.get(java.util.Calendar.YEAR) &&
                    todayCal.get(java.util.Calendar.DAY_OF_YEAR) == msgCal.get(java.util.Calendar.DAY_OF_YEAR)
                timeTv.text = if (sameDay) dateFmt.format(Date(item.message.timestamp)) else dayFmt.format(Date(item.message.timestamp))
                row.setOnClickListener {
                    sheet.dismiss()
                    jumpToUserMessage(item.message, allMessages)
                }
            }
        }
        rv.scrollToPosition(entries.lastIndex)
        root.addView(rv)
        sheet.setContentView(root)
        sheet.show()
    }

    private fun jumpToUserMessage(targetMsg: ChatMessageItem, allMessages: List<ChatMessageItem>) {
        val lm = chatRecyclerView.layoutManager as? LinearLayoutManager ?: return
        val existingPos = chatMessageAdapter.findAdapterPositionByMessageId(targetMsg.id)
        if (existingPos >= 0) {
            val isLast = existingPos >= chatMessageAdapter.itemCount - 1
            userScrolledUp = !isLast
            jumpToLatestBtn.visibility = if (userScrolledUp && chatMessageAdapter.itemCount > 1) View.VISIBLE else View.GONE
            lm.scrollToPositionWithOffset(existingPos, (10 * resources.displayMetrics.density).toInt())
            return
        }

        val fullIdx = allMessages.indexOfFirst { it.id == targetMsg.id }
        if (fullIdx < 0) return
        val neededLimit = (allMessages.size - fullIdx + 4).coerceAtLeast(visibleMessageLimit)
        visibleMessageLimit = neededLimit
        val sliced = if (allMessages.size > visibleMessageLimit) allMessages.takeLast(visibleMessageLimit) else allMessages
        val remaining = (allMessages.size - sliced.size).coerceAtLeast(0)
        val appCtx = context?.applicationContext
        if (appCtx != null) {
            viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Default) {
                chatMessageAdapter.prewarmMarkdownCache(appCtx, sliced)
            }
        }
        chatMessageAdapter.submitMessages(sliced, remaining) {
            if (!isAdded) return@submitMessages
            val pos = chatMessageAdapter.findAdapterPositionByMessageId(targetMsg.id)
            if (pos >= 0) {
                val isLast = pos >= chatMessageAdapter.itemCount - 1
                userScrolledUp = !isLast
                jumpToLatestBtn.visibility = if (userScrolledUp && chatMessageAdapter.itemCount > 1) View.VISIBLE else View.GONE
                lm.scrollToPositionWithOffset(pos, (10 * resources.displayMetrics.density).toInt())
            }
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
        queueAndEditController?.enqueuePromptFromComposer()
    }

    private fun renderPersistentQueueStrip(items: List<String>) {
        if (!isAdded || view == null) return
        queueAndEditController?.renderPersistentQueueStrip(items)
    }

    private fun applyComposerSendStopState(isRunning: Boolean) {
        if (!isAdded || view == null) return
        val ctx = context ?: return
        val hasText = !promptInput.text?.toString()?.trim().isNullOrEmpty()

        if (isRunning) {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_stop_btn_8dp)
            ivComposerSendIcon.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_square)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.white)
            )
            btnComposerSend.contentDescription = "Stop generation"
            queueAndEditController?.updateComposerQueueButtons(isRunning = true, hasTextInput = hasText)
            return
        }

        queueAndEditController?.updateComposerQueueButtons(isRunning = false, hasTextInput = false)
        val hasInput = hasText ||
            pendingImageAttachments.isNotEmpty() ||
            currentAttachedFile != null ||
            attachedMentions.isNotEmpty()

        ivComposerSendIcon.setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_arrow_up)
        btnComposerSend.contentDescription = "Send message"
        if (hasInput) {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_send_btn_8dp)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                com.tom.rv2ide.ui.design.DesignTokens.onAccent(ctx)
            )
        } else {
            btnComposerSend.setBackgroundResource(R.drawable.bg_ai_send_btn_disabled_8dp)
            ivComposerSendIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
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
        updateAgentSwitcherPillUi(activeConv.engineType)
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
                    com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                )
            }
            WebSearchStatus.NEEDS_CONFIG -> {
                webSearchToggleBtn.setBackgroundResource(R.drawable.bg_ai_hold_banner_8dp)
                ivWebSearchIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    com.tom.rv2ide.ui.design.DesignTokens.warning(ctx)
                )
            }
            WebSearchStatus.DISABLED -> {
                webSearchToggleBtn.setBackgroundResource(R.drawable.bg_ai_chip_6dp)
                ivWebSearchIcon.imageTintList = android.content.res.ColorStateList.valueOf(
                    com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                )
            }
        }
        if (::aiRequestHandler.isInitialized) {
            applyComposerSendStopState(aiRequestHandler.isGenerating())
        }
        updateVisionAttachmentWarning()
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
        modelAndEngineController?.showModelInformationDialog(requireContext(), viewLifecycleOwner.lifecycleScope, layoutInflater)
    }

    private fun showQuickProviderModelMenu() {

        val providerId = agentsHelper.getProvider()

        val profile = registryManager.getProfile(providerId)

        val options = arrayOf(
            "Connected Accounts (Google Antigravity, OpenAI / ChatGPT)",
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
        modelAndEngineController?.showDualTabSwitchProviderDialog(requireContext(), viewLifecycleOwner.lifecycleScope)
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
        val parsed = FileTypeIconHelper.parseFileReference(filePathOrName)
        val cleanPath = parsed.cleanPath
        val targetLine = parsed.startLine
        val directCandidate = File(cleanPath)
        if (userRootProject.isBlank() && !(directCandidate.isAbsolute && directCandidate.exists() && directCandidate.isFile)) {
            showSnackbar("Project path not set")
            return
        }

        lifecycleScope.launch {
            try {
                val projectRoot = userRootProject.takeIf { it.isNotBlank() }?.let { File(it) }
                val file = withContext(Dispatchers.IO) {
                    val directFile = File(cleanPath)
                    when {
                        directFile.isAbsolute && directFile.exists() && directFile.isFile -> directFile
                        projectRoot != null && File(projectRoot, cleanPath).let { it.exists() && it.isFile } -> File(projectRoot, cleanPath)
                        projectRoot != null -> findFileInProject(projectRoot, cleanPath)
                        else -> null
                    }
                }

                if (file == null) {
                    showSnackbar("File not found: $cleanPath")
                    return@launch
                }

                if (isBinaryAttachmentName(file.name)) {
                    showBinaryAttachmentInfoDialog(file)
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

    private fun showBinaryAttachmentInfoDialog(file: File) {
        val ctx = context ?: return
        var dlg: androidx.appcompat.app.AlertDialog? = null
        val shell = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx, 16)
        shell.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx = ctx,
                title = file.name,
                subtitle = "Binary attachment · ${formatFileSize(file.length())}",
                onClose = { dlg?.dismiss() }
            )
        )
        shell.addView(TextView(ctx).apply {
            text = file.absolutePath
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            setPadding(0, com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.dp(ctx, 10), 0, com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.dp(ctx, 12))
            setTextIsSelectable(true)
        })
        val copyBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Copy Path", primary = true) {
            val cb = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cb?.setPrimaryClip(android.content.ClipData.newPlainText("File path", file.absolutePath))
            showSnackbar("Path copied")
            dlg?.dismiss()
        }
        shell.addView(copyBtn)
        dlg = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, shell, 0.88f)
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
                        val result = com.tom.rv2ide.artificial.coding.AutonomousRollbackManager.rollbackSessionWithShadowFallback(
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



    override fun onStop() {
        if (this::aiRequestHandler.isInitialized && aiRequestHandler.isGenerating()) {
            if (activity?.isFinishing == true || isRemoving) {
                com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
                aiRequestHandler.interruptAllActiveRunsAndFlushSync()
            } else {
                aiRequestHandler.flushActiveRunsToDiskSync()
            }
        }
        super.onStop()
    }

    override fun onDestroyView() {
        if (this::aiRequestHandler.isInitialized && aiRequestHandler.isGenerating() && activity?.isChangingConfigurations != true) {
            com.tom.rv2ide.artificial.policy.ActionPolicyGate.cancelHold()
            aiRequestHandler.interruptAllActiveRunsAndFlushSync()
        }
        if (activeInstance == this) {
            activeInstance = null
        }
        queueAndEditController?.release()
        queueAndEditController = null
        modelAndEngineController?.release()
        modelAndEngineController = null
        sessionManager.removeListener(sessionListener)
        view?.removeCallbacks(conversationUpdateRunnable)
        pendingConversationUpdate = null

        typingJob?.cancel()

        fileMonitorJob?.cancel()

        completionStateMonitorJob?.cancel()

        unregisterPreferenceListener()
        applyKeepScreenOnFlag(forceClear = true)

        super.onDestroyView()

    }

    override fun onDestroy() {
        applyKeepScreenOnFlag(forceClear = true)
        super.onDestroy()
    }

}

