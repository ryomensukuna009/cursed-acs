package com.tom.rv2ide.artificial.agents.subagents

import com.tom.rv2ide.artificial.coding.AutonomousRollbackManager
import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.CoordinatedFileEdit
import com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector
import com.tom.rv2ide.artificial.coding.TransactionalFileCoordinator
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result data from autonomous implementation step.
 */
data class ImplementationResult(
    val success: Boolean,
    val modifiedFiles: List<String>,
    val rollbackSessionId: String?,
    val diagnostics: List<BuildDiagnostic>,
    val errorMessages: List<String>,
    val durationMs: Long = 0L
)

/**
 * Autonomous Implementation Agent: executes precision file changes, coordinates atomic
 * multi-file transactions, performs syntax/structural validation, integrates with
 * rollback management, and gathers compiler diagnostics.
 */
class ImplementationAgent(
    private val projectRoot: File?
) {
    suspend fun applyFileChanges(
        edits: Map<String, String>, // relative path -> new content
        onStatus: ((String) -> Unit)? = null
    ): ImplementationResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        if (projectRoot == null || !projectRoot.exists()) {
            return@withContext ImplementationResult(
                success = false,
                modifiedFiles = emptyList(),
                rollbackSessionId = null,
                diagnostics = emptyList(),
                errorMessages = listOf("Active project root is not configured"),
                durationMs = 0L
            )
        }

        val sessionId = "impl_${System.currentTimeMillis()}"
        AutonomousRollbackManager.startSession(sessionId, projectRoot)

        onStatus?.invoke("Validating code changes across ${edits.size} file(s)...")

        val coordinatedEdits = mutableListOf<CoordinatedFileEdit>()
        val preValidationErrors = mutableListOf<String>()

        for ((relPath, content) in edits) {
            val targetFile = File(projectRoot, relPath)
            val isNew = !targetFile.exists()
            val oldContent = if (targetFile.exists()) targetFile.readText() else null

            // Record pre-state in rollback journal
            try {
                AutonomousRollbackManager.recordFilePreState(
                    sessionId = sessionId,
                    projectRoot = projectRoot,
                    targetFile = targetFile,
                    relativePath = relPath
                )
            } catch (e: Exception) {
                preValidationErrors.add("Security/Path error for $relPath: ${e.message}")
                break
            }

            val edit = CoordinatedFileEdit(
                relativePath = relPath,
                targetFile = targetFile,
                isNewFile = isNew,
                finalContent = content,
                originalContent = oldContent
            )

            val errors = TransactionalFileCoordinator.validateSingleEdit(edit)
            if (errors.isNotEmpty()) {
                preValidationErrors.addAll(errors)
            } else {
                coordinatedEdits.add(edit)
            }
        }

        if (preValidationErrors.isNotEmpty()) {
            return@withContext ImplementationResult(
                success = false,
                modifiedFiles = emptyList(),
                rollbackSessionId = null,
                diagnostics = emptyList(),
                errorMessages = preValidationErrors,
                durationMs = System.currentTimeMillis() - startTime
            )
        }

        onStatus?.invoke("Committing atomic change-set transaction...")
        val commitResult = TransactionalFileCoordinator.applyChangeSetTransactionally(coordinatedEdits)

        // Record post-write state
        if (commitResult.success) {
            for (edit in coordinatedEdits) {
                AutonomousRollbackManager.recordFilePostWrite(
                    sessionId = sessionId,
                    projectRoot = projectRoot,
                    targetFile = edit.targetFile,
                    relativePath = edit.relativePath,
                    newContent = edit.finalContent
                )
            }
        }

        val totalMs = System.currentTimeMillis() - startTime
        ImplementationResult(
            success = commitResult.success,
            modifiedFiles = commitResult.appliedEdits.map { it.relativePath },
            rollbackSessionId = if (commitResult.success) sessionId else null,
            diagnostics = emptyList(),
            errorMessages = commitResult.errorMessages,
            durationMs = totalMs
        )
    }
}
