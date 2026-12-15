package com.tom.rv2ide.artificial.agents.subagents

import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.CascadingDiagnosticReport

/**
 * Formulated engineering plan result.
 */
data class PlanResult(
    val goal: String,
    val rootCauseAnalysis: String?,
    val planSteps: List<String>,
    val targetFiles: List<String>,
    val riskAssessment: String,
    val requiresBuildVerification: Boolean,
    val durationMs: Long = 0L
)

/**
 * Autonomous Planner Agent: formulates architectural design, evaluates error root causes,
 * devises step-by-step repair/implementation strategy, and outlines verification checks.
 */
class PlannerAgent {

    fun formulatePlan(
        goal: String,
        research: ResearchResult,
        diagnosticReport: CascadingDiagnosticReport? = null,
        diagnostics: List<BuildDiagnostic> = emptyList()
    ): PlanResult {
        val startTime = System.currentTimeMillis()
        val steps = mutableListOf<String>()
        val targetFiles = mutableListOf<String>()
        val hasErrors = diagnosticReport != null || diagnostics.isNotEmpty()

        // 1. Root cause deduction
        val rootCause = if (hasErrors) {
            val rootCauses = diagnosticReport?.rootCauseDiagnostics?.ifEmpty { null }
                ?: diagnostics.filter { it.isRootCauseCandidate }.ifEmpty { diagnostics }
            buildString {
                append("Observed ${rootCauses.size} primary diagnostic error(s):\n")
                rootCauses.take(5).forEach { d ->
                    append("- ").append(d.formatCompact()).append("\n")
                }
            }.trim()
        } else null

        // 2. Identify target files
        if (hasErrors) {
            diagnosticReport?.affectedFiles?.forEach { f ->
                if (!targetFiles.contains(f)) targetFiles.add(f)
            }
            diagnostics.mapNotNull { it.filePath }.forEach { f ->
                if (!targetFiles.contains(f)) targetFiles.add(f)
            }
        }
        research.relevantFiles.forEach { f ->
            if (!targetFiles.contains(f)) targetFiles.add(f)
        }

        // 3. Formulate step-by-step engineering steps
        if (hasErrors) {
            steps.add("Isolate root cause compiler/runtime diagnostics in target files: ${targetFiles.take(3).joinToString(", ")}.")
            steps.add("Apply targeted syntax and symbol corrections while maintaining package declarations and imports.")
            steps.add("Verify build and compiler diagnostics to ensure no cascading errors remain.")
        } else {
            if (targetFiles.isNotEmpty()) {
                steps.add("Inspect existing implementation in: ${targetFiles.take(3).joinToString(", ")}.")
                steps.add("Implement required functional modifications and additions cleanly.")
                steps.add("Verify project integrity, syntax correctness, and symbol references.")
            } else {
                steps.add("Analyze user architectural question or instruction thoroughly.")
                steps.add("Synthesize direct, authoritative explanation with practical code snippets.")
            }
        }

        // 4. Risk assessment
        val risk = if (targetFiles.size > 3) {
            "Multiple files affected (${targetFiles.size}); require atomic change-set coordination and rollback tracking."
        } else if (hasErrors) {
            "Compiler error repair; changes must strictly resolve root errors without mutating unrelated logic."
        } else {
            "Low risk; focused scoped modification."
        }

        val totalMs = System.currentTimeMillis() - startTime
        return PlanResult(
            goal = goal,
            rootCauseAnalysis = rootCause,
            planSteps = steps,
            targetFiles = targetFiles.take(10),
            riskAssessment = risk,
            requiresBuildVerification = hasErrors || targetFiles.isNotEmpty(),
            durationMs = totalMs
        )
    }
}
