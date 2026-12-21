package com.tom.rv2ide.artificial.agents

import android.content.Context
import com.tom.rv2ide.artificial.coding.AcsRepoMap
import com.tom.rv2ide.artificial.file.AIFileWriter
import com.tom.rv2ide.artificial.file.FileWriteResult
import com.tom.rv2ide.artificial.project.awareness.ProjectTreeResult
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.rules.WritingRules
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.tools.SafeUrlFetcher
import com.tom.rv2ide.artificial.tools.ToolOrchestrator
import com.tom.rv2ide.artificial.tools.WebSearchManager
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.CitationItem
import com.tom.rv2ide.artificial.transport.StreamEvent
import com.tom.rv2ide.artificial.transport.TransportCancellationToken
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import com.tom.rv2ide.artificial.transport.UnifiedChatResponse
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicReference

interface StreamingToolCapableAgent : AIAgent {
    suspend fun generateStreamingChat(
        prompt: String,
        context: String? = null,
        language: String = "kotlin",
        projectStructure: String? = null,
        explicitWebSearch: Boolean = false,
        sessionId: String? = null,
        overrideModelId: String? = null,
        onEvent: (StreamEvent) -> Unit = {}
    ): Result<UnifiedChatResponse>

    fun cancelActiveRequest()
    fun enqueueSteeringMessage(message: String) {}
    fun clearSteeringQueue() {}
    fun getLastCitations(): List<CitationItem>
    fun getLastInspectedFiles(): List<String> = emptyList()
    fun getLastRollbackSessionId(): String? = null
    fun getLastModifiedFiles(): List<String> = emptyList()
    fun getLastTokenUsage(): com.tom.rv2ide.artificial.transport.TokenUsage? = null
    fun getCumulativeTokenUsage(): com.tom.rv2ide.artificial.transport.TokenUsage = com.tom.rv2ide.artificial.transport.TokenUsage()
    fun getLastCompletionReport(): com.tom.rv2ide.artificial.chat.AgentCompletionReport? = null
}

class UniversalProviderAgent(
    override val providerId: String,
    private val appContext: Context,
    private val registryManager: ProviderRegistryManager = ProviderRegistryManager.getInstance(appContext),
    private val transportClient: UnifiedTransportClient = UnifiedTransportClient(),
    private val webSearchManager: WebSearchManager = WebSearchManager(appContext),
    private val safeUrlFetcher: SafeUrlFetcher = SafeUrlFetcher()
) : StreamingToolCapableAgent {

    private var apiKey: String? = null
    private val writingRules = WritingRules.Instructions()
    private var projectTreeResult: ProjectTreeResult? = null
    private var fileWriter: AIFileWriter? = AIFileWriter(appContext)
    private val conversationHistory = mutableListOf<UnifiedChatMessage>()
    private val modificationHistory = mutableListOf<ModificationAttempt>()
    private var currentAttemptCount = 0
    private val maxRetryAttempts = 3
    @Volatile
    private var externalBlockerHalted = false
    private val activeCancellationToken = AtomicReference<TransportCancellationToken?>(null)

    @Volatile
    private var lastCitations: List<CitationItem> = emptyList()

    @Volatile
    private var lastInspectedFiles: List<String> = emptyList()

    @Volatile
    private var lastRollbackSessionId: String? = null

    @Volatile
    private var lastModifiedFiles: List<String> = emptyList()

    @Volatile
    private var lastTokenUsage: com.tom.rv2ide.artificial.transport.TokenUsage? = null

    @Volatile
    private var cumulativeTokenUsage: com.tom.rv2ide.artificial.transport.TokenUsage = com.tom.rv2ide.artificial.transport.TokenUsage()

    @Volatile
    private var lastCompletionReport: com.tom.rv2ide.artificial.chat.AgentCompletionReport? = null

    private val toolOrchestrator by lazy {
        ToolOrchestrator(
            transportClient = transportClient,
            webSearchManager = webSearchManager,
            safeUrlFetcher = safeUrlFetcher
        )
    }

    val masterCoordinatorAgent by lazy {
        com.tom.rv2ide.artificial.agents.subagents.MasterCoordinatorAgent(
            context = appContext,
            webSearchManager = webSearchManager,
            safeUrlFetcher = safeUrlFetcher
        )
    }

    override val providerName: String
        get() = registryManager.getProfile(providerId)?.displayName ?: providerId

    override fun initialize(apiKey: String, context: Context) {
        this.apiKey = apiKey
        this.fileWriter = AIFileWriter(context)
        val agents = Agents(context)
        val currentModel = agents.getAgent()
        val profile = registryManager.getProfile(providerId)
        if (profile != null && currentModel.isNotBlank()) {
            // Preserve user's selected or manual model
            if (profile.selectedModelId.isBlank()) {
                registryManager.selectModelForProvider(providerId, currentModel)
            }
        }
    }

    override fun reinitializeWithNewModel(apiKey: String, context: Context) {
        initialize(apiKey, context)
    }

    override fun setContext(context: Context) {
        fileWriter = AIFileWriter(context)
    }

    override fun setProjectData(projectTreeResult: ProjectTreeResult) {
        this.projectTreeResult = projectTreeResult
    }

    override fun clearConversation() {
        conversationHistory.clear()
        modificationHistory.clear()
        lastCitations = emptyList()
        currentAttemptCount = 0
        externalBlockerHalted = false
    }

    override fun recordModification(
        filePath: String,
        oldContent: String?,
        newContent: String,
        success: Boolean
    ) {
        modificationHistory.add(
            ModificationAttempt(
                timestamp = System.currentTimeMillis(),
                filePath = filePath,
                previousContent = oldContent,
                newContent = newContent,
                attemptNumber = currentAttemptCount,
                success = success
            )
        )
    }

    override fun undoLastModification(): Boolean {
        if (modificationHistory.isEmpty()) return false
        val lastMod = modificationHistory.lastOrNull { it.success } ?: return false

        if (lastMod.previousContent != null) {
            val result = writeFile(lastMod.filePath, lastMod.previousContent)
            if (result is FileWriteResult.Success) {
                modificationHistory.removeAt(modificationHistory.lastIndexOf(lastMod))
                return true
            }
        } else {
            try {
                File(lastMod.filePath).delete()
                modificationHistory.removeAt(modificationHistory.lastIndexOf(lastMod))
                return true
            } catch (_: Exception) {
                return false
            }
        }
        return false
    }

    override fun getModificationHistory(): List<ModificationAttempt> {
        return modificationHistory.toList()
    }

    override fun resetAttemptCount() {
        currentAttemptCount = 0
        externalBlockerHalted = false
    }

    override fun incrementAttemptCount() {
        currentAttemptCount++
    }

    override fun getCurrentAttemptCount(): Int = currentAttemptCount

    override fun canRetry(): Boolean = !externalBlockerHalted && currentAttemptCount < maxRetryAttempts

    override fun writeFile(filePath: String, content: String): FileWriteResult {
        val writer = fileWriter ?: return FileWriteResult.Error("File writer not initialized")
        return writer.writeFile(filePath, content, createBackup = true)
    }

    private fun resolveEffectiveCredentialKey(): String? {
        val oauthAcc = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appContext)
            .getActiveAccount(providerId)
        val oauthToken = oauthAcc?.accessToken?.takeIf { it.isNotBlank() }
        val keyPool = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appContext)
        val poolKey = keyPool.getActiveHealthyKey(providerId)?.second
            ?: keyPool.getActiveEntry(providerId)?.let { e -> keyPool.getPlaintextKey(providerId, e.id) }
        return if (providerId.equals("antigravity", ignoreCase = true) || providerId.equals("agy", ignoreCase = true) || providerId.equals("google", ignoreCase = true)) {
            oauthToken ?: poolKey ?: SecureKeyStore.getProviderApiKey(appContext, providerId) ?: apiKey?.takeIf { it.isNotBlank() }
        } else {
            oauthToken ?: poolKey ?: apiKey?.takeIf { it.isNotBlank() } ?: SecureKeyStore.getProviderApiKey(appContext, providerId)
        }
    }

    override fun isInitialized(): Boolean {
        val profile = registryManager.getProfile(providerId) ?: return !apiKey.isNullOrBlank()
        if (profile.authStyle == AuthStyle.NONE) {
            return profile.baseUrl.isNotBlank()
        }
        val effectiveKey = resolveEffectiveCredentialKey()
        return !effectiveKey.isNullOrBlank()
    }

    override fun cancelActiveRequest() {
        toolOrchestrator.clearSteeringQueue()
        activeCancellationToken.getAndSet(null)?.cancel()
    }

    override fun enqueueSteeringMessage(message: String) {
        toolOrchestrator.enqueueSteeringMessage(message)
    }

    override fun clearSteeringQueue() {
        toolOrchestrator.clearSteeringQueue()
    }

    override fun getLastCitations(): List<CitationItem> = lastCitations

    override fun getLastInspectedFiles(): List<String> = lastInspectedFiles
    override fun getLastRollbackSessionId(): String? = lastRollbackSessionId
    override fun getLastModifiedFiles(): List<String> = lastModifiedFiles
    override fun getLastTokenUsage(): com.tom.rv2ide.artificial.transport.TokenUsage? = lastTokenUsage
    override fun getCumulativeTokenUsage(): com.tom.rv2ide.artificial.transport.TokenUsage = cumulativeTokenUsage
    override fun getLastCompletionReport(): com.tom.rv2ide.artificial.chat.AgentCompletionReport? = lastCompletionReport

    override suspend fun generateCode(
        prompt: String,
        context: String?,
        language: String,
        projectStructure: String?
    ): Result<String> {
        // Fast path for inline code completion requests
        if (isInlineCompletionPrompt(prompt)) {
            return executeInlineCompletion(prompt)
        }

        val chatResult = generateStreamingChat(
            prompt = prompt,
            context = context,
            language = language,
            projectStructure = projectStructure,
            explicitWebSearch = false,
            onEvent = {}
        )
        return chatResult.map { it.text }
    }

    override suspend fun generateStreamingChat(
        prompt: String,
        context: String?,
        language: String,
        projectStructure: String?,
        explicitWebSearch: Boolean,
        sessionId: String?,
        overrideModelId: String?,
        onEvent: (StreamEvent) -> Unit
    ): Result<UnifiedChatResponse> = withContext(Dispatchers.IO) {
        val token = TransportCancellationToken()
        activeCancellationToken.set(token)
        lastCitations = emptyList()

        try {
            val profile = registryManager.getProfile(providerId)
                ?: return@withContext Result.failure(
                    IllegalStateException("Provider profile '$providerId' not found")
                )

            val effectiveKey = resolveEffectiveCredentialKey()

            if (profile.authStyle != AuthStyle.NONE && effectiveKey.isNullOrBlank()) {
                return@withContext Result.failure(
                    com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException(
                        "API key is not configured for ${profile.displayName}."
                    )
                )
            }

            val agents = Agents(appContext)
            val modelId = overrideModelId?.takeIf { it.isNotBlank() } ?: resolveModelId(profile, agents)
            val capabilities = registryManager.getEffectiveModelCapabilities(providerId, modelId)

            val currentProjectDir = resolveLiveProjectRoot()
            val currentProjectKey = currentProjectDir?.absolutePath.orEmpty()
            val skillManager = com.tom.rv2ide.artificial.skills.SkillManager.getInstance(appContext)
            val slashSkillResolution = skillManager.resolveSlashSkillInvocation(prompt, currentProjectDir)
            val effectiveUserPrompt = slashSkillResolution?.cleanedUserPrompt ?: prompt

            val sessionMgr = try {
                com.tom.rv2ide.artificial.chat.ConversationSessionManager.getInstance(appContext)
            } catch (_: Exception) {
                null
            }
            val isFastConversational = slashSkillResolution == null &&
                context.isNullOrBlank() &&
                !explicitWebSearch &&
                isSimpleGreeting(effectiveUserPrompt)

            val handoffBlock = if (isFastConversational) {
                ""
            } else if (isContinuationFollowUp(effectiveUserPrompt)) {
                sessionMgr?.getTaskHandoffState(conversationId = sessionId)?.formatCompactBlock().orEmpty()
            } else {
                sessionMgr?.updateTaskHandoffState(conversationId = sessionId, originalGoal = effectiveUserPrompt.take(400))
                ""
            }
            val fullUserPrompt = if (isFastConversational) {
                effectiveUserPrompt.trim()
            } else {
                val baseFullUserPrompt = buildFullProjectAwarePrompt(effectiveUserPrompt, context)
                if (handoffBlock.isNotBlank()) {
                    "$handoffBlock\n\n$baseFullUserPrompt"
                } else {
                    baseFullUserPrompt
                }
            }

            // Use persistent multi-turn conversation history from ConversationSessionManager
            val sessionMessages = try {
                sessionMgr?.buildModelRequestMessages(
                    conversationId = sessionId,
                    latestUserPromptWithProjectContext = fullUserPrompt,
                    latestRawUserText = prompt,
                    maxContextTokens = capabilities.contextLength
                ) ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }

            val requestMessages = if (sessionMessages.size > 1) {
                sessionMessages
            } else {
                buildList {
                    addAll(conversationHistory)
                    add(UnifiedChatMessage(role = ChatRole.USER, content = fullUserPrompt))
                }
            }

            val shouldUseWebSearch = explicitWebSearch
            val currentMode = com.tom.rv2ide.artificial.policy.AgentExecutionMode.getSavedMode(appContext)

            val activeAndReferenced = if (isFastConversational) {
                emptyList()
            } else {
                buildList {
                    val activeEditorFile = try {
                        com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
                    } catch (_: Throwable) { null }
                    if (activeEditorFile != null && currentProjectDir != null) {
                        activeEditorFile.relativeToOrNull(currentProjectDir)?.path?.replace('\\', '/')?.let { add(it) }
                    }
                    val combinedText = "$effectiveUserPrompt\n${context.orEmpty()}"
                    Regex("""[A-Za-z0-9_./-]+\.[A-Za-z0-9]{1,8}""").findAll(combinedText).forEach { m ->
                        add(m.value)
                    }
                    lastInspectedFiles.forEach { add(it) }
                }.distinct()
            }

            val rulesBundle = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(appContext)
                .resolveActiveRules(currentProjectDir, activeAndReferenced)
            val projectRulesBlock = rulesBundle.promptBlock

            val maxStepsForMode = if (isFastConversational) {
                1
            } else {
                when (currentMode) {
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS -> ToolOrchestrator.MAX_TURBO_STEPS
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT -> ToolOrchestrator.MAX_APPROVE_STEPS
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE -> ToolOrchestrator.MAX_PLAN_STEPS
                }
            }

            val compositeSystemPrompt = if (isFastConversational) {
                buildString {
                    append(writingRules.useFastConversational())
                    if (projectRulesBlock.isNotBlank()) {
                        append("\n\n").append(projectRulesBlock)
                    }
                }.trim()
            } else {
                val memoryBlock = capPromptText(
                    com.tom.rv2ide.artificial.memory.AIMemoryManager.getInstance(appContext)
                        .buildMemoryPromptBlock(currentProjectKey),
                    1200,
                    "memory"
                )
                val worldBookBlock = capPromptText(
                    com.tom.rv2ide.artificial.worldbook.WorldBookManager.getInstance(appContext)
                        .buildWorldBookInjection(effectiveUserPrompt, conversationHistory.map { it.content }),
                    1000,
                    "world_book"
                )
                val activeSkillDirective = slashSkillResolution?.systemDirective.orEmpty()
                val skillsBlock = if (activeSkillDirective.isNotBlank()) {
                    ""
                } else {
                    capPromptText(
                        skillManager.buildAvailableSkillsPromptBlock(currentProjectDir),
                        600,
                        "skills"
                    )
                }
                val modeInstructionPrompt = when (currentMode) {
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE ->
                        "[PLAN MODE]: Read-only inspection; provide a step-by-step plan. Do NOT edit files, run builds, or run commands."
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.SIDE_AGENT ->
                        "[APPROVE MODE]: File edits, deletes, builds, and terminal commands require user confirmation."
                    com.tom.rv2ide.artificial.policy.AgentExecutionMode.AUTONOMOUS ->
                        "[TURBO MODE]: Act end-to-end with automatic rollback snapshots. Always keep verified edits on disk unless user asks to undo; builds still use the Build Confirmation Gate."
                }
                val isFirstTurn = sessionMessages.size <= 1 && conversationHistory.isEmpty()
                val speedRulesBlock = "SPEED RULES: Use `search_project` first to find all occurrences; batch independent `read_project_file` and `apply_file_changes` calls in parallel in a single turn; when renaming Android app/display names check `res/values/strings.xml`, `AndroidManifest.xml`, and relevant C++/Java labels together."
                val turn1MiniMapBlock = if (isFirstTurn && currentProjectDir != null && currentProjectDir.exists()) {
                    buildMiniRepoMap(currentProjectDir)
                } else {
                    ""
                }
                buildString {
                    append(writingRules.useThis()).append("\n\n")
                    append(speedRulesBlock).append("\n\n")
                    append(modeInstructionPrompt).append("\n\n")
                    if (turn1MiniMapBlock.isNotBlank()) append(turn1MiniMapBlock).append("\n\n")
                    if (memoryBlock.isNotBlank()) append(memoryBlock).append("\n\n")
                    if (worldBookBlock.isNotBlank()) append(worldBookBlock).append("\n\n")
                    if (activeSkillDirective.isNotBlank()) append(activeSkillDirective).append("\n\n")
                    if (skillsBlock.isNotBlank()) append(skillsBlock).append("\n\n")
                    if (projectRulesBlock.isNotBlank()) append(projectRulesBlock)
                }.trim()
            }

            var stepsRecordedCount = 0
            val response = toolOrchestrator.executeOrchestratedChat(
                profile = profile,
                modelId = modelId,
                modelCapabilities = capabilities,
                apiKey = effectiveKey,
                messages = requestMessages,
                systemPrompt = compositeSystemPrompt,
                webSearchRequested = shouldUseWebSearch,
                forceSearchPrefetch = false,
                enableProjectTools = !isFastConversational,
                stream = profile.streamingEnabled,
                maxToolIterations = maxStepsForMode,
                temperature = 0.7,
                maxTokens = 4096,
                executionMode = currentMode,
                cancellationToken = token,
                onEvent = onEvent,
                onStepUsageRecorded = { stepUsage ->
                    stepsRecordedCount++
                    cumulativeTokenUsage += stepUsage
                    lastTokenUsage = stepUsage
                    if (!sessionId.isNullOrBlank()) {
                        try {
                            sessionMgr?.recordSessionTurnTokenUsage(
                                conversationId = sessionId,
                                promptTokens = stepUsage.promptTokens,
                                cachedTokens = stepUsage.cachedPromptTokens ?: 0,
                                completionTokens = stepUsage.completionTokens,
                                lastTurnPromptTokens = stepUsage.promptTokens
                            )
                        } catch (_: Throwable) {}
                    }
                    try {
                        com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                            .recordTurnUsage(
                                promptTokens = stepUsage.promptTokens,
                                completionTokens = stepUsage.completionTokens,
                                cachedTokens = stepUsage.cachedPromptTokens ?: 0,
                                latencyMs = stepUsage.latencyMs
                            )
                    } catch (_: Throwable) {}
                },
                onApiFailureAttempt = {
                    if (!sessionId.isNullOrBlank()) {
                        try {
                            sessionMgr?.recordSessionTurnTokenUsage(
                                conversationId = sessionId,
                                promptTokens = 0,
                                cachedTokens = 0,
                                completionTokens = 0,
                                lastTurnPromptTokens = 0
                            )
                        } catch (_: Throwable) {}
                    }
                }
            )

            if (response.text.isBlank() && response.toolCalls.isEmpty()) {
                val diagMsg = if (!response.reasoningText.isNullOrBlank()) {
                    "Model returned reasoning only without executing a tool call or final answer (finishReason=${response.finishReason ?: "unknown"}, provider=${profile.displayName}, model=$modelId)"
                } else {
                    "Empty response from ${profile.displayName} (finishReason=${response.finishReason ?: "unknown"}, model=$modelId)"
                }
                return@withContext Result.failure(Exception(diagMsg))
            }

            lastCitations = response.citations
            lastRollbackSessionId = response.rollbackSessionId
            lastModifiedFiles = response.modifiedFiles
            lastTokenUsage = response.usage
            lastCompletionReport = response.completionReport
            try {
                sessionMgr?.updateTaskHandoffState(
                    conversationId = sessionId,
                    modifiedFiles = response.modifiedFiles,
                    inspectedFiles = lastInspectedFiles,
                    latestDiagnostics = response.completionReport?.remainingErrors?.take(4)?.joinToString(" | ")
                )
            } catch (_: Throwable) {}
            if (stepsRecordedCount == 0) {
                response.usage?.let { usage ->
                    cumulativeTokenUsage += usage
                    val ctxTokens = if (response.lastContextPromptTokens > 0) response.lastContextPromptTokens else usage.promptTokens
                    if (!sessionId.isNullOrBlank()) {
                        try {
                            sessionMgr?.recordSessionTurnTokenUsage(
                                conversationId = sessionId,
                                promptTokens = usage.promptTokens,
                                cachedTokens = usage.cachedPromptTokens ?: 0,
                                completionTokens = usage.completionTokens,
                                lastTurnPromptTokens = ctxTokens
                            )
                        } catch (_: Throwable) {}
                    }
                    com.tom.rv2ide.artificial.stats.TokenTelemetryTracker.getInstance(appContext)
                        .recordTurnUsage(
                            promptTokens = usage.promptTokens,
                            completionTokens = usage.completionTokens,
                            cachedTokens = usage.cachedPromptTokens ?: 0,
                            latencyMs = 0
                        )
                }
            }

            conversationHistory.add(UnifiedChatMessage(role = ChatRole.USER, content = prompt))
            conversationHistory.add(UnifiedChatMessage(role = ChatRole.ASSISTANT, content = response.text))
            while (conversationHistory.size > 20) {
                conversationHistory.removeAt(0)
            }

            Result.success(response)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException || ToolOrchestrator.isExternalBlockerException(e)) {
                externalBlockerHalted = true
            }
            Result.failure(e)
        } finally {
            activeCancellationToken.compareAndSet(token, null)
        }
    }

    private suspend fun executeInlineCompletion(prompt: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val profile = registryManager.getProfile(providerId)
                ?: return@withContext Result.failure(IllegalStateException("Provider profile not found"))
            val effectiveKey = resolveEffectiveCredentialKey()
            val agents = Agents(appContext)
            val modelId = resolveModelId(profile, agents)

            val req = UnifiedChatRequest(
                profile = profile,
                modelId = modelId,
                messages = listOf(UnifiedChatMessage(role = ChatRole.USER, content = prompt)),
                systemPrompt = "You are an inline code completion engine. Output only the code completion text with no markdown or explanations.",
                tools = emptyList(),
                enableGeminiNativeGrounding = false,
                stream = false,
                temperature = 0.2,
                maxTokens = 200
            )
            val resp = transportClient.executeChat(request = req, apiKey = effectiveKey)
            Result.success(resp.text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Lightweight, non-polluting title request that bypasses project context dumps,
     * tools, and conversationHistory mutations.
     */
    suspend fun generateQuickTitle(prompt: String): String? = withContext(Dispatchers.IO) {
        try {
            val profile = registryManager.getProfile(providerId) ?: return@withContext null
            val effectiveKey = resolveEffectiveCredentialKey()
            if (profile.authStyle != AuthStyle.NONE && effectiveKey.isNullOrBlank()) {
                return@withContext null
            }
            val modelId = resolveModelId(profile, Agents(appContext))
            val req = UnifiedChatRequest(
                profile = profile,
                modelId = modelId,
                messages = listOf(UnifiedChatMessage(role = ChatRole.USER, content = prompt)),
                systemPrompt = "You generate ultra-concise 3 to 5 word chat session titles. Output ONLY the title text without quotes, markdown, or trailing punctuation.",
                tools = emptyList(),
                enableGeminiNativeGrounding = false,
                stream = false,
                temperature = 0.2,
                maxTokens = 32
            )
            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                transportClient.executeChat(request = req, apiKey = effectiveKey).text
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun isContinuationFollowUp(prompt: String): Boolean {
        val clean = prompt.trim().lowercase().removeSuffix(".").removeSuffix("!").removeSuffix("?")
        if (clean.length > 60) return false
        return clean in setOf(
            "continue", "resume", "go on", "keep going", "proceed",
            "what happened", "why did it stop", "finish", "finish it",
            "aage karo", "continue karo", "kya hua"
        ) || clean.startsWith("continue ") || clean.startsWith("resume ")
    }

    private fun isInlineCompletionPrompt(prompt: String): Boolean {
        return prompt.startsWith("You are an intelligent code completion AI for ")
    }

    private fun resolveModelId(profile: ProviderProfile, agents: Agents): String {
        val manual = profile.manualModelIdOverride.trim()
        if (manual.isNotEmpty()) return manual

        val fromProfile = profile.selectedModelId.trim()
        val fromAgents = agents.getAgentForProvider(profile.id).trim()

        return when {
            fromAgents.isNotEmpty() -> fromAgents
            fromProfile.isNotEmpty() -> fromProfile
            else -> "gpt-4o"
        }
    }

    private fun isSimpleGreeting(prompt: String): Boolean {
        val raw = prompt.trim()
        if (raw.isEmpty() || raw.length > 60) return false
        if (raw.contains("```") || raw.contains("@") || raw.startsWith("/") || raw.contains("http")) return false
        if (raw.contains("/") || raw.contains("\\")) return false
        if (Regex("""\b[A-Za-z0-9_-]+\.[A-Za-z0-9]{1,8}\b""").containsMatchIn(raw)) return false

        val clean = raw.lowercase().trimEnd('.', '!', '?', ',', ' ')
        val exactConversational = setOf(
            "hi", "hii", "hiii", "hello", "helo", "hey", "heyy", "hola", "namaste",
            "yo", "sup", "ok", "okay", "k", "kk", "thanks", "thank you", "thx", "ty",
            "test", "testing", "ping", "gm", "gn", "bye", "goodbye", "cya",
            "good morning", "good evening", "good afternoon", "good night",
            "how are you", "who are you", "what are you", "what can you do", "help"
        )
        if (clean in exactConversational) return true

        val codeOrTaskKeywords = setOf(
            "file", "folder", "project", "code", "build", "compile", "error", "fix", "bug",
            "issue", "crash", "app", "apk", "xml", "kt", "kotlin", "java", "cpp", "c++",
            "jni", "ndk", "imgui", "gradle", "manifest", "smali", "dex", "run", "edit",
            "create", "delete", "update", "modify", "write", "add", "remove", "find",
            "search", "show", "inspect", "explain", "check", "debug", "refactor", "read",
            "logcat", "git", "sql", "sqlite", "mcp", "skill", "plugin", "hermes", "proot"
        )
        val tokens = clean.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (tokens.any { it in codeOrTaskKeywords }) return false

        val casualPrefixes = listOf("hi ", "hello ", "hey ", "good morning", "good afternoon", "good evening", "thanks", "thank you", "how are you", "who are you")
        return casualPrefixes.any { clean.startsWith(it) } || tokens.size <= 3 && !clean.contains("?")
    }

    private fun resolveLiveProjectRoot(): File? {
        val fromProjectManager = try {
            com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir
        } catch (_: Throwable) {
            null
        }?.takeIf { it.exists() }
        if (fromProjectManager != null) return fromProjectManager

        val fromRegistry = try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getProjectRoot()
        } catch (_: Throwable) {
            null
        }?.takeIf { it.exists() }
        if (fromRegistry != null) return fromRegistry

        val fromShared = try {
            com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()
        } catch (_: Throwable) {
            null
        }?.takeIf { it.exists() }
        if (fromShared != null) return fromShared

        return try {
            com.tom.rv2ide.utils.ProjectHelper.getProjectRoot()
        } catch (_: Throwable) {
            null
        }?.takeIf { it.exists() }
    }

    private fun capPromptText(text: String, maxChars: Int, label: String): String {
        val trimmed = text.trim()
        if (trimmed.length <= maxChars) return trimmed
        val kept = trimmed.take((maxChars - 64).coerceAtLeast(120))
        return "$kept\n...[$label truncated: ${trimmed.length - kept.length} chars omitted]"
    }

    private fun buildLiveIdeSnapshot(projectDir: File?): String {
        val buildMode = try {
            com.tom.rv2ide.builder.SharedBuildOrchestrator.getCurrentBuildMode()
        } catch (_: Throwable) {
            com.tom.rv2ide.builder.BuildMode.GRADLE
        }
        val problemRegistry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
        val activeEditorFile = try {
            problemRegistry.getActiveEditorFile()
        } catch (_: Throwable) {
            null
        }
        val activeEditorDisplay = when {
            activeEditorFile == null -> "none"
            projectDir != null -> activeEditorFile.relativeToOrNull(projectDir)?.path?.replace('\\', '/')
                ?: activeEditorFile.absolutePath
            else -> activeEditorFile.absolutePath
        }
        val problemGroups = try {
            problemRegistry.getAllProblemFileGroups()
        } catch (_: Throwable) {
            emptyList()
        }
        val errorCount = problemGroups.sumOf { it.errorCount }
        val warningCount = problemGroups.sumOf { it.warningCount }
        val lastBuildSummary = try {
            problemRegistry.getLastBuildSummary()?.takeIf { it.isNotBlank() }?.take(120)
        } catch (_: Throwable) {
            null
        }

        val now = java.util.Date()
        val deviceTimeZone = java.util.TimeZone.getDefault()
        val liveDateFormatted = java.text.SimpleDateFormat("yyyy-MM-dd (EEEE)", java.util.Locale.US).apply {
            timeZone = deviceTimeZone
        }.format(now)
        val liveTimeFormatted = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).apply {
            timeZone = deviceTimeZone
        }.format(now)

        return buildString {
            appendLine("=== LIVE IDE SNAPSHOT ===")
            appendLine("current_date: $liveDateFormatted, current_time: $liveTimeFormatted, timezone: ${deviceTimeZone.id}")
            appendLine("project_root: ${projectDir?.absolutePath ?: "none"}")
            appendLine("build_mode: ${buildMode.name}")
            if (buildMode == com.tom.rv2ide.builder.BuildMode.OFFLINE_NDK) {
                appendLine("build_mode_note: OFFLINE_NDK supports Java and C/C++ (NDK) only (no Kotlin or Compose).")
            }
            appendLine("active_editor_file: $activeEditorDisplay")
            append("error_count: $errorCount")
            if (warningCount > 0) append(" (warnings: $warningCount)")
            appendLine()
            if (lastBuildSummary != null) {
                appendLine("last_build: $lastBuildSummary")
            }
            val rulesSources = com.tom.rv2ide.artificial.rules.RulesManager.getInstance(appContext)
                .buildCompositeRulesPrompt(projectDir, listOfNotNull(activeEditorDisplay.takeIf { it != "none" }))
                .activeSources
            if (rulesSources.isNotEmpty()) {
                appendLine("active_rules_layers: ${rulesSources.joinToString(", ")}")
            }
        }.trim()
    }

    private fun buildFullProjectAwarePrompt(prompt: String, extraContext: String?): String {
        val projectDir = resolveLiveProjectRoot()
        val snapshot = buildLiveIdeSnapshot(projectDir)

        if (isSimpleGreeting(prompt) && extraContext.isNullOrBlank()) {
            return "$snapshot\n\n=== USER REQUEST ===\n$prompt"
        }
        val fileContents = readRelevantFiles(prompt, projectDir)
        val needsCorrection = isUserRequestingCorrection(prompt)

        return buildString {
            append(snapshot)
            append("\n\n")

            val compactTree = formatCompactProjectTree()
            if (compactTree.isNotBlank()) {
                append("=== PROJECT STRUCTURE ===\n")
                append(capPromptText(compactTree, 1000, "project_tree"))
                append("\n\n")
            }

            if (projectDir != null && projectDir.exists()) {
                val symbolMap = try {
                    AcsRepoMap.rankAndFormatMap(
                        projectRoot = projectDir,
                        userQuery = prompt,
                        maxTokens = 200
                    )
                } catch (_: Exception) {
                    ""
                }
                if (symbolMap.isNotBlank()) {
                    append(capPromptText(symbolMap, 800, "repo_map"))
                    append("\n\n")
                }
            }

            // Recent Build Diagnostics & Compiler Errors (Auto-fetched into context)
            val problemRegistry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
            val hasRecentBuildOrErrors = problemRegistry.hasProjectBeenBuilt() ||
                problemRegistry.getAllProblemFileGroups().isNotEmpty() ||
                prompt.contains("error", ignoreCase = true) ||
                prompt.contains("build", ignoreCase = true) ||
                prompt.contains("fail", ignoreCase = true) ||
                prompt.contains("aapt", ignoreCase = true) ||
                prompt.contains("gradle", ignoreCase = true) ||
                prompt.contains("fix", ignoreCase = true) ||
                prompt.contains("kya dikkat", ignoreCase = true)

            if (hasRecentBuildOrErrors) {
                val diagReport = problemRegistry.formatDiagnosticsForAgent()
                if (diagReport.isNotBlank() && !diagReport.startsWith("No project diagnostics available yet")) {
                    append("=== RECENT BUILD & COMPILER DIAGNOSTICS ===\n")
                    append(capPromptText(diagReport, 1800, "diagnostics"))
                    append("\n\n")
                }
                val lastBuildSummary = problemRegistry.getLastBuildSummary()
                if (!lastBuildSummary.isNullOrBlank()) {
                    append("=== RECENT BUILD OUTCOME SUMMARY ===\n")
                    append(capPromptText(lastBuildSummary, 300, "build_summary"))
                    append("\n\n")
                }
            }

            if (fileContents.isNotEmpty()) {
                append("=== MENTIONED FILE SNIPPETS ===\n")
                fileContents.forEach { (path, content) ->
                    append("FILE: $path\n")
                    append(content)
                    append("\n\n")
                }
            }

            if (!extraContext.isNullOrBlank()) {
                append("=== ATTACHED CONTEXT ===\n")
                append(capPromptText(extraContext, 12000, "additional_context"))
                append("\n\n")
            }

            if (needsCorrection && modificationHistory.isNotEmpty()) {
                append("=== CORRECTION REQUIRED ===\n")
                append("The user indicated the previous modification was WRONG.\n")
                append("Previous failed attempts:\n")
                modificationHistory.takeLast(3).forEach { attempt ->
                    append("Attempt ${attempt.attemptNumber}: ${attempt.filePath}\n")
                    append("Result: ${if (attempt.success) "Applied but user rejected" else "Failed"}\n\n")
                }
                append("You MUST try a DIFFERENT approach. Do NOT repeat the same solution.\n\n")
            }

            if (currentAttemptCount > 0) {
                append("=== RETRY ATTEMPT $currentAttemptCount/$maxRetryAttempts ===\n")
                append("Previous attempts did not satisfy the user. Provide a better solution.\n\n")
            }

            append("=== USER REQUEST ===\n")
            append(prompt)
        }
    }

    private fun formatCompactProjectTree(): String {
        val tree = projectTreeResult?.tree ?: return ""
        val lines = tree.lines().filter {
            it.isNotBlank() &&
            !it.contains("/build/") &&
            !it.contains("/.gradle/") &&
            !it.contains("/.git/") &&
            !it.contains("/intermediates/")
        }
        if (lines.size <= 25) {
            return lines.joinToString("\n")
        }
        val top = lines.take(25).joinToString("\n")
        return "$top\n[... ${lines.size - 25} files omitted. Use list_directory or search_project.]"
    }

    private fun isUserRequestingCorrection(message: String): Boolean {
        val correctionKeywords = listOf(
            "wrong", "not what", "mistake", "error", "incorrect",
            "that's not", "not right", "fix", "undo", "revert",
            "different", "try again", "not working"
        )
        return correctionKeywords.any { message.lowercase().contains(it) }
    }

    private fun readRelevantFiles(prompt: String, root: File?): Map<String, String> {
        val filesContent = mutableMapOf<String, String>()
        if (root == null || !root.exists()) {
            lastInspectedFiles = emptyList()
            return filesContent
        }

        val supportedExts = setOf("kt", "java", "xml", "c", "cpp", "h", "gradle", "kts")
        val tokens = prompt.split(Regex("[\\s,;:'\"()]+"))
            .map { it.trim() }
            .filter { token ->
                val ext = token.substringAfterLast('.', "").lowercase()
                token.contains('.') && ext in supportedExts
            }
            .distinct()

        if (tokens.isEmpty()) {
            lastInspectedFiles = emptyList()
            return filesContent
        }

        val canonicalRoot = try { root.canonicalPath } catch (_: Exception) { root.absolutePath }
        val activeEditorFile = try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getActiveEditorFile()
        } catch (_: Throwable) {
            null
        }

        var totalChars = 0
        val maxTotalChars = 2000
        val maxFiles = 2

        for (token in tokens) {
            if (filesContent.size >= maxFiles || totalChars >= maxTotalChars) break

            // Direct O(1) resolution without walkTopDown traversal
            val candidate = when {
                token.contains('/') || token.contains('\\') -> {
                    val f = File(root, token.trimStart('/', '\\'))
                    if (f.isFile && f.canonicalPath.startsWith(canonicalRoot)) f else null
                }
                activeEditorFile != null && activeEditorFile.isFile && activeEditorFile.name == token -> {
                    activeEditorFile
                }
                else -> {
                    val topLevel = File(root, token)
                    if (topLevel.isFile && topLevel.canonicalPath.startsWith(canonicalRoot)) topLevel else null
                }
            } ?: continue

            val relPath = candidate.relativeToOrNull(root)?.path?.replace('\\', '/') ?: candidate.name
            if (filesContent.containsKey(relPath)) continue

            try {
                val text = candidate.readText()
                val perFileCap = (maxTotalChars - totalChars).coerceAtMost(1000)
                val capped = capPromptText(text, perFileCap, "file_snippet")
                filesContent[relPath] = capped
                totalChars += capped.length
            } catch (_: Exception) {
            }
        }
        lastInspectedFiles = filesContent.keys.map { File(it).name }
        return filesContent
    }

    companion object {
        data class LoadedProjectRulesInfo(
            val fileName: String,
            val filePath: String,
            val lastModified: Long,
            val content: String
        )

        private data class CachedMiniRepoMap(
            val rootLastModified: Long,
            val generatedAtMs: Long,
            val content: String
        )

        private val miniRepoMapCache = java.util.concurrent.ConcurrentHashMap<String, CachedMiniRepoMap>()
        private val MINI_MAP_SKIP_DIRS = setOf(
            "build", ".gradle", ".git", ".cxx", ".externalNativeBuild",
            "obj", "libs", "intermediates", "node_modules", ".idea", "captures"
        )
        private val MINI_MAP_BINARY_EXTS = setOf(
            "so", "apk", "dex", "jar", "png", "jpg", "jpeg", "webp", "gif",
            "o", "a", "ttf", "otf", "zip", "class", "bin", "pak", "ico", "mp3", "mp4"
        )

        /**
         * Fast Turn-1 Mini RepoMap (<= 400 tokens / ~1,400 chars, maxDepth=4, ~80 key files),
         * prioritizing Android & NDK landmarks so the agent skips blind list_files turns.
         */
        fun buildMiniRepoMap(projectDir: File?): String {
            if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory) return ""
            val cacheKey = try { projectDir.canonicalPath } catch (_: Throwable) { projectDir.absolutePath }
            val now = System.currentTimeMillis()
            val rootMtime = projectDir.lastModified()
            val cached = miniRepoMapCache[cacheKey]
            if (cached != null && cached.rootLastModified == rootMtime && (now - cached.generatedAtMs) < 30_000L) {
                return cached.content
            }

            return try {
                val maxDepth = 4
                val maxFiles = 80
                val maxChars = 1400
                val landmarks = mutableListOf<String>()
                val nativeAndBuild = mutableListOf<String>()
                val sources = mutableListOf<String>()
                val others = mutableListOf<String>()

                projectDir.walkTopDown()
                    .maxDepth(maxDepth)
                    .onEnter { dir -> dir == projectDir || dir.name !in MINI_MAP_SKIP_DIRS }
                    .forEach { file ->
                        if (!file.isFile) return@forEach
                        val ext = file.extension.lowercase()
                        if (ext in MINI_MAP_BINARY_EXTS) return@forEach
                        val rel = file.relativeToOrNull(projectDir)?.path?.replace('\\', '/') ?: return@forEach
                        val name = file.name
                        when {
                            name == "AndroidManifest.xml" || rel.endsWith("res/values/strings.xml") ||
                                name == "settings.gradle" || name == "settings.gradle.kts" ||
                                name == "build.gradle" || name == "build.gradle.kts" -> landmarks.add(rel)
                            name == "Android.mk" || name == "Application.mk" || name == "CMakeLists.txt" ||
                                (rel.contains("/jni/") && ext in setOf("h", "hpp", "c", "cpp", "cc")) ||
                                ext in setOf("h", "hpp", "cpp", "c") -> nativeAndBuild.add(rel)
                            ext in setOf("kt", "java") -> sources.add(rel)
                            ext in setOf("xml", "properties", "pro", "json") -> others.add(rel)
                        }
                    }

                val prioritized = (landmarks.sorted() + nativeAndBuild.sorted() + sources.sorted() + others.sorted())
                    .distinct()
                    .take(maxFiles)

                if (prioritized.isEmpty()) return ""

                val sb = StringBuilder()
                sb.appendLine("=== MINI REPO MAP (Turn-1 Skeleton) ===")
                sb.appendLine("root: ${projectDir.name}")
                for (path in prioritized) {
                    val line = "  $path\n"
                    if (sb.length + line.length > maxChars - 40) {
                        sb.appendLine("  ... (more files; use search_project)")
                        break
                    }
                    sb.append(line)
                }
                val result = sb.toString().trim()
                miniRepoMapCache[cacheKey] = CachedMiniRepoMap(rootMtime, now, result)
                result
            } catch (_: Throwable) {
                ""
            }
        }

        private const val MAX_PROJECT_RULES_CHARS = 3500
        private val projectRulesCache = java.util.concurrent.ConcurrentHashMap<String, LoadedProjectRulesInfo>()

        fun loadCachedProjectRules(projectDir: File?): LoadedProjectRulesInfo? {
            if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory) return null
            val candidates = listOf(
                File(projectDir, ".acsrules"),
                File(projectDir, "AGENT.md"),
                File(projectDir, ".acs/rules.md"),
                File(projectDir, "AGENTS.md"),
                File(projectDir, "PROJECT_RULES.md"),
                File(projectDir, ".agentrules"),
                File(projectDir, ".cursorrules")
            )
            val target = candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L } ?: return null
            val pathKey = target.absolutePath
            val mtime = target.lastModified()
            val cached = projectRulesCache[pathKey]
            if (cached != null && cached.lastModified == mtime) {
                return cached
            }
            return try {
                val raw = target.readText(Charsets.UTF_8).trim()
                if (raw.isEmpty()) return null
                val capped = if (raw.length <= MAX_PROJECT_RULES_CHARS) {
                    raw
                } else {
                    val kept = raw.take((MAX_PROJECT_RULES_CHARS - 64).coerceAtLeast(120))
                    "$kept\n...[project_rules truncated: ${raw.length - kept.length} chars omitted]"
                }
                val info = LoadedProjectRulesInfo(
                    fileName = if (target.parentFile?.name == ".acs") ".acs/${target.name}" else target.name,
                    filePath = pathKey,
                    lastModified = mtime,
                    content = capped
                )
                projectRulesCache[pathKey] = info
                info
            } catch (_: Throwable) {
                null
            }
        }

        fun registerForProfile(context: Context, profileId: String) {
            val appCtx = context.applicationContext ?: context
            val factory = object : AIAgentRegistry.AgentFactory {
                override fun create(context: Context): AIAgent {
                    return UniversalProviderAgent(profileId, context.applicationContext ?: context)
                }

                override fun hasValidApiKey(): Boolean {
                    val reg = ProviderRegistryManager.getInstance(appCtx)
                    val profile = reg.getProfile(profileId) ?: return false
                    if (!profile.enabled) return false
                    if (profile.authStyle == AuthStyle.NONE) {
                        return profile.baseUrl.isNotBlank()
                    }
                    val hasOAuth = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appCtx).getAccounts(profileId).isNotEmpty()
                    val hasPoolKey = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appCtx).getKeys(profileId).isNotEmpty()
                    return hasOAuth || hasPoolKey || SecureKeyStore.hasProviderApiKey(appCtx, profileId)
                }

                override fun getApiKey(): String? {
                    val reg = ProviderRegistryManager.getInstance(appCtx)
                    val profile = reg.getProfile(profileId)
                    if (profile?.authStyle == AuthStyle.NONE) {
                        return ""
                    }
                    val oauthKey = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appCtx).getActiveAccount(profileId)?.accessToken?.takeIf { it.isNotBlank() }
                    if (oauthKey != null) return oauthKey
                    val poolKey = com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager.getInstance(appCtx).getActiveHealthyKey(profileId)?.second
                    if (!poolKey.isNullOrBlank()) return poolKey
                    return SecureKeyStore.getProviderApiKey(appCtx, profileId)
                }
            }
            AIAgentRegistry.register(profileId, factory)
            if (profileId.equals("xkiro", ignoreCase = true)) {
                AIAgentRegistry.register("xkrio", factory)
            }
            return
        }

        fun registerAllProfiles(context: Context) {
            val appCtx = context.applicationContext ?: context
            val reg = ProviderRegistryManager.getInstance(appCtx)
            for (profile in reg.getAllProfiles()) {
                registerForProfile(appCtx, profile.id)
            }
        }
    }
}
