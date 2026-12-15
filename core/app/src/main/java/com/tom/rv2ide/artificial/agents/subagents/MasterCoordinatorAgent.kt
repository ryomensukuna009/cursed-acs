package com.tom.rv2ide.artificial.agents.subagents

import android.content.Context
import com.tom.rv2ide.artificial.chat.ActivityEventStatus
import com.tom.rv2ide.artificial.chat.ActivityEventType
import com.tom.rv2ide.artificial.chat.AgentActivityEvent
import com.tom.rv2ide.artificial.chat.AgentCompletionReport
import com.tom.rv2ide.artificial.chat.ChatMessageItem
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.chat.VerificationLevel
import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.CascadingDiagnosticReport
import com.tom.rv2ide.artificial.memory.AIMemoryManager
import com.tom.rv2ide.artificial.tools.WebSearchManager
import com.tom.rv2ide.artificial.tools.SafeUrlFetcher
import com.tom.rv2ide.artificial.transport.CitationItem
import com.tom.rv2ide.artificial.transport.StreamEvent
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatResponse
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result produced by MasterCoordinatorAgent after multi-agent orchestration.
 */
data class MasterExecutionResult(
    val responseText: String,
    val researchResult: ResearchResult?,
    val planResult: PlanResult?,
    val implementationResult: ImplementationResult?,
    val completionReport: AgentCompletionReport,
    val citations: List<CitationItem>,
    val durationMs: Long
)

/**
 * Master Coordinator Agent: the supreme conductor of ROXUM-ACS AI system.
 * Orchestrates ResearchAgent, PlannerAgent, and ImplementationAgent, manages
 * multi-turn conversation memory, ensures diagnostic repair loops, and synthesizes
 * complete, high-quality, professional technical solutions for the developer.
 */
class MasterCoordinatorAgent(
    private val context: Context,
    private val webSearchManager: WebSearchManager? = null,
    private val safeUrlFetcher: SafeUrlFetcher? = null
) {
    val researchAgent = ResearchAgent(context, webSearchManager, safeUrlFetcher)
    val plannerAgent = PlannerAgent()

    suspend fun coordinate(
        userPrompt: String,
        projectRoot: File?,
        explicitWebSearch: Boolean = false,
        diagnostics: List<BuildDiagnostic> = emptyList(),
        diagnosticReport: CascadingDiagnosticReport? = null,
        onEvent: (StreamEvent) -> Unit,
        codeGenerator: suspend (prompt: String) -> String?
    ): MasterExecutionResult = withContext(Dispatchers.IO) {
        val totalStartTime = System.currentTimeMillis()
        val allCitations = mutableListOf<CitationItem>()
        val projectKey = projectRoot?.absolutePath.orEmpty()

        // 1. Memory retrieval
        val memoryManager = AIMemoryManager.getInstance(context)
        val memoryBlock = memoryManager.buildMemoryPromptBlock(projectKey)

        // 2. Stage 1: Autonomous Research
        onEvent(StreamEvent.StatusUpdate("Master Agent: Initiating codebase & technical research..."))
        val researchEventId = "master_res_${System.currentTimeMillis()}"
        onEvent(StreamEvent.ActivityEventEmitted(
            AgentActivityEvent(
                id = researchEventId,
                eventType = ActivityEventType.SEARCH,
                title = "Researching codebase & context",
                status = ActivityEventStatus.RUNNING,
                timestamp = System.currentTimeMillis()
            )
        ))

        val researchResult = researchAgent.conductResearch(
            query = userPrompt,
            projectRoot = projectRoot,
            explicitWebSearch = explicitWebSearch
        ) { status ->
            onEvent(StreamEvent.StatusUpdate(status))
        }

        researchResult.citations.forEach { c ->
            allCitations.add(c)
            onEvent(StreamEvent.CitationAdded(c))
        }

        onEvent(StreamEvent.ActivityEventUpdated(
            AgentActivityEvent(
                id = researchEventId,
                eventType = ActivityEventType.SEARCH,
                title = "Research complete: ${researchResult.relevantFiles.size} file(s), ${researchResult.symbolsFound.size} symbol(s)",
                content = researchResult.summary,
                status = ActivityEventStatus.COMPLETED,
                durationMs = researchResult.durationMs,
                timestamp = System.currentTimeMillis()
            )
        ))

        // 3. Stage 2: Planning & Deep Reasoning
        onEvent(StreamEvent.StatusUpdate("Master Agent: Formulating technical architecture & plan..."))
        val planEventId = "master_plan_${System.currentTimeMillis()}"
        onEvent(StreamEvent.ActivityEventEmitted(
            AgentActivityEvent(
                id = planEventId,
                eventType = ActivityEventType.THINKING,
                title = "Planning architecture & implementation",
                status = ActivityEventStatus.RUNNING,
                timestamp = System.currentTimeMillis()
            )
        ))

        val planResult = plannerAgent.formulatePlan(
            goal = userPrompt,
            research = researchResult,
            diagnosticReport = diagnosticReport,
            diagnostics = diagnostics
        )

        val planContent = buildString {
            if (!planResult.rootCauseAnalysis.isNullOrBlank()) {
                append("Root Cause Analysis:\n").append(planResult.rootCauseAnalysis).append("\n\n")
            }
            append("Actionable Steps:\n")
            planResult.planSteps.forEachIndexed { i, s ->
                append("${i + 1}. $s\n")
            }
            append("\nRisk Assessment: ").append(planResult.riskAssessment)
        }.trim()

        onEvent(StreamEvent.ActivityEventUpdated(
            AgentActivityEvent(
                id = planEventId,
                eventType = ActivityEventType.THINKING,
                title = "Formulated ${planResult.planSteps.size}-step engineering plan",
                content = planContent,
                status = ActivityEventStatus.COMPLETED,
                durationMs = planResult.durationMs,
                timestamp = System.currentTimeMillis()
            )
        ))

        // 4. Stage 3: Implementation (if code changes are needed)
        val implAgent = ImplementationAgent(projectRoot)
        var implementationResult: ImplementationResult? = null

        val isInformationalOnly = planResult.targetFiles.isEmpty() &&
            (userPrompt.startsWith("how", ignoreCase = true) ||
             userPrompt.startsWith("what", ignoreCase = true) ||
             userPrompt.startsWith("explain", ignoreCase = true) ||
             userPrompt.startsWith("why", ignoreCase = true) ||
             userPrompt.contains("review", ignoreCase = true) ||
             userPrompt.contains("kya dikkat", ignoreCase = true))

        if (!isInformationalOnly && projectRoot != null && projectRoot.exists() && planResult.targetFiles.isNotEmpty()) {
            onEvent(StreamEvent.StatusUpdate("Master Agent: Generating precision implementation..."))
            val implEventId = "master_impl_${System.currentTimeMillis()}"
            onEvent(StreamEvent.ActivityEventEmitted(
                AgentActivityEvent(
                    id = implEventId,
                    eventType = ActivityEventType.TASK_PROGRESS,
                    title = "Generating code changes",
                    status = ActivityEventStatus.RUNNING,
                    timestamp = System.currentTimeMillis()
                )
            ))

            // Build synthesis prompt for code generator
            val generationPrompt = buildString {
                append("User Goal: ").append(userPrompt).append("\n\n")
                if (memoryBlock.isNotBlank()) append(memoryBlock).append("\n\n")
                append("Research Summary:\n").append(researchResult.summary).append("\n\n")
                if (researchResult.documentationSnippets.isNotEmpty()) {
                    append("Technical Context:\n").append(researchResult.documentationSnippets.joinToString("\n")).append("\n\n")
                }
                append("Engineering Plan:\n").append(planContent).append("\n\n")
                append("Provide complete, production-ready code blocks for the target files: ")
                append(planResult.targetFiles.joinToString(", ")).append(".\n")
                append("Output format: FILE_TO_MODIFY: <relative_path>\n```<language>\n<full_content>\n```")
            }

            val candidateCode = codeGenerator(generationPrompt)
            if (!candidateCode.isNullOrBlank()) {
                val proposedEdits = com.tom.rv2ide.artificial.coding.TransactionalFileCoordinator
                    .parseProposedChangeSet(candidateCode, projectRoot)

                if (proposedEdits.isValid && proposedEdits.edits.isNotEmpty()) {
                    val editMap = proposedEdits.edits.associate { it.relativePath to it.finalContent }
                    val implRes = implAgent.applyFileChanges(editMap) { s -> onEvent(StreamEvent.StatusUpdate(s)) }
                    implementationResult = implRes

                    onEvent(StreamEvent.ActivityEventUpdated(
                        AgentActivityEvent(
                            id = implEventId,
                            eventType = ActivityEventType.FILE_WRITE,
                            title = if (implRes.success) "Applied ${implRes.modifiedFiles.size} file modification(s)" else "File modification halted",
                            content = if (implRes.success) "Modified: ${implRes.modifiedFiles.joinToString(", ")}" else implRes.errorMessages.joinToString("\n"),
                            status = if (implRes.success) ActivityEventStatus.COMPLETED else ActivityEventStatus.FAILED,
                            durationMs = implRes.durationMs,
                            timestamp = System.currentTimeMillis()
                        )
                    ))
                } else {
                    onEvent(StreamEvent.ActivityEventUpdated(
                        AgentActivityEvent(
                            id = implEventId,
                            eventType = ActivityEventType.TASK_PROGRESS,
                            title = "No structural file modifications required",
                            status = ActivityEventStatus.COMPLETED,
                            timestamp = System.currentTimeMillis()
                        )
                    ))
                }
            }
        }

        // 5. Stage 4: Master Response Synthesis
        onEvent(StreamEvent.StatusUpdate("Master Agent: Synthesizing comprehensive response..."))
        val synthesisPrompt = buildString {
            append("You are the Master Coordinator AI in CURSED ACS.\n")
            append("User Goal: ").append(userPrompt).append("\n\n")
            if (researchResult.summary.isNotBlank()) {
                append("Codebase Analysis: ").append(researchResult.summary).append("\n")
            }
            if (planResult.rootCauseAnalysis != null) {
                append("Diagnosed Root Cause: ").append(planResult.rootCauseAnalysis).append("\n")
            }
            if (implementationResult != null && implementationResult.success) {
                append("Changes Applied: ").append(implementationResult.modifiedFiles.joinToString(", ")).append("\n")
            }
            append("\nProvide a clear, professional, well-structured engineering response explaining the solution, architecture, and practical details in clean Markdown.")
        }

        val synthesizedResponse = codeGenerator(synthesisPrompt)
            ?: if (implementationResult != null && implementationResult.success) {
                "Successfully analyzed your request and updated ${implementationResult.modifiedFiles.size} file(s):\n" +
                implementationResult.modifiedFiles.joinToString("\n") { "• `$it`" }
            } else {
                "I analyzed your request across the project codebase.\n\n" + planContent
            }

        // Stream final prose
        onEvent(StreamEvent.TextDelta(synthesizedResponse))

        val totalMs = System.currentTimeMillis() - totalStartTime
        val completionReport = AgentCompletionReport(
            goalOrRootCause = (planResult.rootCauseAnalysis ?: userPrompt).take(140),
            filesModified = implementationResult?.modifiedFiles ?: emptyList(),
            mainChangesSummary = if (implementationResult != null && implementationResult.success) {
                "Modified ${implementationResult.modifiedFiles.size} file(s) via MasterCoordinatorAgent"
            } else {
                "Provided architectural analysis and guidance"
            },
            validationChecksRun = planResult.planSteps,
            validationPassed = implementationResult?.success ?: true,
            verificationLevel = if (implementationResult?.success == true) VerificationLevel.IMPLEMENTED_UNVERIFIED else VerificationLevel.NOT_VERIFIED,
            repairAttemptsUsed = 1,
            remainingErrors = implementationResult?.errorMessages ?: emptyList(),
            nextActionableStep = null,
            rollbackSessionId = implementationResult?.rollbackSessionId
        )

        MasterExecutionResult(
            responseText = synthesizedResponse,
            researchResult = researchResult,
            planResult = planResult,
            implementationResult = implementationResult,
            completionReport = completionReport,
            citations = allCitations,
            durationMs = totalMs
        )
    }
}
