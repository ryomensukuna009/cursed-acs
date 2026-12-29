package com.tom.rv2ide.artificial.tools

import com.tom.rv2ide.app.IDEApplication
import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector
import com.tom.rv2ide.artificial.plugins.PluginHookEvent
import com.tom.rv2ide.artificial.plugins.PluginManager
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.transport.StreamEvent
import com.tom.rv2ide.artificial.transport.ToolCall
import com.tom.rv2ide.artificial.transport.ToolExecutionStatus
import com.tom.rv2ide.artificial.transport.ToolResultMessage
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.problems.ProjectProblemRegistry
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File

/**
 * Cohesive build execution bridge, [SharedBuildOrchestrator] wiring, diagnostics, and log
 * formatting helpers extracted from [ToolOrchestrator].
 */
internal object ProjectBuildAndDiagnosticsTools {

    fun formatBuildModeDisplay(rawMode: String?): String = when (rawMode.orEmpty().trim().uppercase()) {
        "OFFLINE_NDK", "OFFLINE NDK" -> "Offline NDK"
        "GRADLE" -> "Gradle"
        "" -> if (SharedBuildOrchestrator.getCurrentBuildMode() == BuildMode.OFFLINE_NDK) "Offline NDK" else "Gradle"
        else -> rawMode!!.trim()
    }

    fun formatBuildDiagnosticsConcise(
        diagnostics: List<BuildDiagnostic>,
        maxItems: Int = 25
    ): String {
        val sorted = diagnostics.sortedWith(
            compareBy<BuildDiagnostic> { it.severity != BuildDiagnostic.Severity.ERROR }
                .thenBy { !it.isRootCauseCandidate }
        )
        val shown = sorted.take(maxItems)
        val errorCount = diagnostics.count { it.severity == BuildDiagnostic.Severity.ERROR }
        val warningCount = diagnostics.count { it.severity == BuildDiagnostic.Severity.WARNING }
        return buildString {
            appendLine("Structured Diagnostics ($errorCount error(s), $warningCount warning(s)):")
            for (d in shown) {
                val loc = buildString {
                    append(d.filePath?.takeIf { it.isNotBlank() } ?: "<project>")
                    if (d.line != null && d.line > 0) append(":${d.line}")
                }
                val sev = d.severity.name.lowercase()
                val msg = d.message.lines().firstOrNull()?.trim().orEmpty().take(240)
                appendLine("$loc: [$sev/${d.stage}] $msg")
            }
            if (diagnostics.size > maxItems) {
                appendLine("... (${diagnostics.size - maxItems} additional diagnostic(s) omitted)")
            }
        }.trim()
    }

    fun computeNormalizedBuildErrorSignature(
        diagnostics: List<BuildDiagnostic>,
        rawContent: String
    ): Pair<String, Int> {
        val errorDiags = diagnostics.filter { it.severity == BuildDiagnostic.Severity.ERROR }
        if (errorDiags.isNotEmpty()) {
            val normalized = errorDiags.map { d ->
                val filePart = d.filePath
                    ?.replace('\\', '/')
                    ?.substringAfterLast('/')
                    ?.lowercase()
                    .orEmpty()
                val msgPart = d.message.lines().firstOrNull().orEmpty()
                    .lowercase()
                    .replace(Regex("""0x[0-9a-f]+"""), "#hex")
                    .replace(Regex("""\(\d+,\s*\d+\)"""), "(#,#)")
                    .replace(Regex("""line\s+\d+"""), "line #")
                    .replace(Regex(""":\d+(?::\d+)?"""), ":#")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .take(180)
                "${d.stage.lowercase()}|$filePart|$msgPart"
            }.distinct().sorted()
            return Pair(normalized.joinToString(" || "), errorDiags.size)
        }

        val fallbackLines = rawContent.lines()
            .map { it.trim() }
            .filter { line ->
                val l = line.lowercase()
                line.isNotBlank() &&
                    !l.startsWith("status: failed") &&
                    !l.startsWith("exit code:") &&
                    (l.contains("error") || l.contains("exception") || l.contains("failed") || l.contains("unresolved") || l.contains("cannot find") || l.contains("undefined reference"))
            }
            .map { line ->
                line.lowercase()
                    .replace(Regex("""0x[0-9a-f]+"""), "#hex")
                    .replace(Regex("""run[_\s=-]*[a-z0-9-]+"""), "run_#")
                    .replace(Regex("""\d+"""), "#")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .take(160)
            }
            .distinct()
            .sorted()
            .take(8)

        if (fallbackLines.isNotEmpty()) {
            return Pair(fallbackLines.joinToString(" || "), fallbackLines.size)
        }
        val rawSig = "raw:" + rawContent.lowercase()
            .replace(Regex("""\d+"""), "#")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(240)
        return Pair(rawSig, 1)
    }

    fun executeGetBuildConfiguration(toolCall: ToolCall): ToolResultMessage {
        val mode = SharedBuildOrchestrator.getCurrentBuildMode()
        val ndkVer = try { IBuildSystemUtils.getNdkVersion() } catch (_: Throwable) { null }
        val ndkPath = try {
            if (ndkVer != null) File(Environment.HOME, "android-sdk/ndk/$ndkVer").absolutePath
            else File(Environment.HOME, "android-sdk/ndk").absolutePath
        } catch (_: Throwable) { "Not configured" }
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = "Active Build Mode: $mode\nNDK Directory: $ndkPath\nIs Offline NDK Mode: ${mode == BuildMode.OFFLINE_NDK}",
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeGetCurrentBuildMode(toolCall: ToolCall): ToolResultMessage {
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = SharedBuildOrchestrator.getCurrentBuildMode().name,
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeGetLastBuildResult(toolCall: ToolCall): ToolResultMessage {
        val lastRes = SharedBuildOrchestrator.getLastResult()
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = lastRes?.formatSummary() ?: "No builds executed yet in this session.",
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    suspend fun executeGetBuildDiagnostics(
        toolCall: ToolCall,
        args: JSONObject,
        projectRoot: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        onEvent(StreamEvent.StatusUpdate("Fetching build diagnostics..."))
        val runId = args.optString("runId", "").takeIf { it.isNotBlank() }
        val lastResult = SharedBuildOrchestrator.getLastResult()
        val rawSharedDiags = SharedBuildOrchestrator.getDiagnostics(runId)
        val sharedDiags = if (rawSharedDiags.isNotEmpty()) {
            rawSharedDiags
        } else if (lastResult != null && !lastResult.isSuccess && (runId == null || lastResult.runId == runId)) {
            StructuredDiagnosticCollector.parseBuildOutput(
                rawOutput = lastResult.rawLog.ifBlank { lastResult.errorMessage.orEmpty() },
                projectRoot = projectRoot,
                defaultStage = lastResult.failedStage ?: "BUILD"
            )
        } else {
            emptyList()
        }
        val problemRegistryReport = withTimeoutOrNull(2500L) {
            withContext(Dispatchers.IO) {
                ProjectProblemRegistry.getInstance().formatDiagnosticsForAgent()
            }
        } ?: if (sharedDiags.isEmpty()) {
            if (lastResult != null && !lastResult.isSuccess) {
                lastResult.errorMessage?.takeIf { it.isNotBlank() } ?: "Build failed with no parsed problem entries."
            } else {
                "0 errors detected (live problem registry timed out; build status: ${lastResult?.state?.displayName ?: "Idle"})."
            }
        } else {
            ""
        }

        val errCount = sharedDiags.count { it.severity == BuildDiagnostic.Severity.ERROR }
        val firstErr = sharedDiags.firstOrNull { it.severity == BuildDiagnostic.Severity.ERROR }?.let { d ->
            val loc = d.filePath?.let { File(it).name } ?: "project"
            " — $loc: ${d.message.lines().firstOrNull()?.take(60).orEmpty()}"
        }.orEmpty()
        val isRunning = SharedBuildOrchestrator.isBuildRunning()
        onEvent(
            StreamEvent.StatusUpdate(
                when {
                    isRunning -> "Build in progress; fetched $errCount error(s)$firstErr"
                    errCount > 0 -> "Diagnostics: $errCount error(s)$firstErr"
                    else -> "Diagnostics: 0 errors"
                }
            )
        )

        val nativeDiagRaw = buildString {
            sharedDiags.forEach { appendLine(it.message) }
            lastResult?.rawLog?.takeLast(3000)?.let { appendLine(it) }
            lastResult?.errorMessage?.let { appendLine(it) }
            if (problemRegistryReport.isNotBlank()) appendLine(problemRegistryReport)
        }
        val jniAbiHints = try {
            ProjectProblemRegistry.getInstance().buildNativeJniAndAbiHints(projectRoot, nativeDiagRaw)
        } catch (_: Throwable) {
            emptyList()
        }

        val content = buildString {
            val buildLogFile = projectRoot?.let { com.tom.rv2ide.utils.BuildLogErrorExtractor.buildLogFile(it) }
            val initLogFile = projectRoot?.let { com.tom.rv2ide.utils.BuildLogErrorExtractor.initLogFile(it) }
            val lastBuildErrorSummary = com.tom.rv2ide.utils.BuildLogErrorExtractor.readLastBuildErrorSummary(projectRoot)
            val lastInitErrorSummary = com.tom.rv2ide.utils.BuildLogErrorExtractor.readLastInitErrorSummary(projectRoot)
            if (isRunning) appendLine("Note: A build is currently running; showing latest recorded diagnostics.")
            if (sharedDiags.isNotEmpty()) {
                appendLine(formatBuildDiagnosticsConcise(sharedDiags))
                if (problemRegistryReport.isNotBlank()) { appendLine(); append(problemRegistryReport) }
            } else if (lastResult != null && !lastResult.isSuccess && (runId == null || lastResult.runId == runId)) {
                appendLine("Latest Build (${lastResult.runId}) FAILED (${lastResult.failedStage ?: "BUILD"}): ${lastResult.errorMessage ?: "See build log."}")
                if (problemRegistryReport.isNotBlank()) { appendLine(); append(problemRegistryReport) }
            } else {
                appendLine("0 errors detected (Build status: ${lastResult?.state?.displayName ?: "Idle"}).")
                if (problemRegistryReport.isNotBlank()) append(problemRegistryReport)
            }
            if (buildLogFile != null) {
                appendLine()
                appendLine("buildOutputFile: ${buildLogFile.absolutePath} (exists=${buildLogFile.isFile})")
            }
            if (initLogFile != null) {
                appendLine("initOutputFile: ${initLogFile.absolutePath} (exists=${initLogFile.isFile})")
            }
            if (!lastBuildErrorSummary.isNullOrBlank()) {
                appendLine()
                appendLine("lastBuildErrorSummary:")
                appendLine(lastBuildErrorSummary)
            }
            if (!lastInitErrorSummary.isNullOrBlank()) {
                appendLine()
                appendLine("lastInitErrorSummary:")
                appendLine(lastInitErrorSummary)
            }
            if (jniAbiHints.isNotEmpty()) {
                appendLine()
                appendLine("Smart JNI / ABI Hints:")
                jniAbiHints.forEach { appendLine("  • $it") }
            }
        }.trim()

        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = content,
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeReadBuildLog(
        toolCall: ToolCall,
        args: JSONObject,
        projectRoot: File?
    ): ToolResultMessage {
        val runId = args.optString("runId", "").takeIf { it.isNotBlank() }
        val boundedLines = (if (args.has("maxLines")) args.optInt("maxLines", 60) else 60).coerceIn(10, 100)
        val inMemoryLog = SharedBuildOrchestrator.getRawLog(runId, boundedLines)
        val diskBuildFile = projectRoot?.let { com.tom.rv2ide.utils.BuildLogErrorExtractor.buildLogFile(it) }
        val diskInitFile = projectRoot?.let { com.tom.rv2ide.utils.BuildLogErrorExtractor.initLogFile(it) }
        val diskFallback = if (inMemoryLog.isBlank() && runId == null) {
            com.tom.rv2ide.utils.BuildLogErrorExtractor.readTailFromFile(diskBuildFile, boundedLines)
                .ifBlank { com.tom.rv2ide.utils.BuildLogErrorExtractor.readTailFromFile(diskInitFile, boundedLines) }
        } else {
            ""
        }
        val rawLog = inMemoryLog.ifBlank { diskFallback }
        val content = if (rawLog.isBlank()) {
            buildString {
                append("No build log available.")
                if (diskBuildFile != null) append(" Expected path: ${diskBuildFile.absolutePath}")
            }
        } else {
            val extracted = com.tom.rv2ide.utils.BuildLogErrorExtractor.extractErrors(rawLog, maxErrorLines = 30, maxTailLines = boundedLines)
            val parsed = StructuredDiagnosticCollector.parseBuildOutput(rawLog, projectRoot)
            buildString {
                if (diskBuildFile != null) appendLine("buildOutputFile: ${diskBuildFile.absolutePath}")
                if (parsed.isNotEmpty()) {
                    appendLine(formatBuildDiagnosticsConcise(parsed))
                    appendLine()
                } else if (extracted.extractedErrors.isNotEmpty()) {
                    appendLine("Extracted Errors:")
                    extracted.extractedErrors.forEach { appendLine("  - $it") }
                    appendLine()
                }
                appendLine("[Log Tail]:")
                append(rawLog)
            }.trim()
        }
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = content,
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    suspend fun executeBuildCurrentProject(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        isBuildDeclined: () -> Boolean,
        isBuildApproved: () -> Boolean,
        onBuildDeclined: () -> Unit,
        onBuildApproved: () -> Unit,
        modifiedFilesCount: Int,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) {
            return ToolResultMessage(
                toolCall.id, toolCall.name, "Error: No project open in editor.",
                true, ToolExecutionStatus.EXECUTION_FAILURE, false, false
            )
        }
        val modeOverride = when (args.optString("buildMode", "").trim().uppercase()) {
            "OFFLINE_NDK" -> BuildMode.OFFLINE_NDK
            "GRADLE" -> BuildMode.GRADLE
            else -> null
        }
        val effectiveMode = modeOverride ?: SharedBuildOrchestrator.getCurrentBuildMode()
        val modeDisplay = formatBuildModeDisplay(effectiveMode.name)

        if (isBuildDeclined()) {
            return ToolResultMessage(
                toolCall.id, toolCall.name,
                "User declined to run the build. Do NOT call build_current_project again in this turn; summarize your changes and finish.",
                false, ToolExecutionStatus.AUTHORIZATION_DENIED, false, false, isRecoverable = false
            )
        }

        if (!isBuildApproved() && !ActionPolicyGate.isTurboModeActive()) {
            onEvent(StreamEvent.StatusUpdate("Waiting for build confirmation..."))
            val decision = ActionPolicyGate.requestPreBuildConfirmation(
                projectName = root.name,
                buildModeLabel = modeDisplay,
                modifiedFilesCount = modifiedFilesCount
            )
            if (decision == BuildApprovalDecision.SKIP_BUILD) {
                onBuildDeclined()
                onEvent(StreamEvent.StatusUpdate("Build skipped by user"))
                return ToolResultMessage(
                    toolCall.id, toolCall.name,
                    "User declined to run the build. Do NOT call build_current_project again in this turn; summarize your changes and finish.",
                    false, ToolExecutionStatus.AUTHORIZATION_DENIED, false, false, isRecoverable = false
                )
            }
            onBuildApproved()
        }
        runCatching {
            val appCtx = IDEApplication.instance.applicationContext
            val preWarnings = PluginManager.getInstance(appCtx)
                .runHooksForEvent(PluginHookEvent.ON_PRE_BUILD, root, null)
            if (preWarnings.isNotEmpty()) {
                onEvent(StreamEvent.StatusUpdate("Plugin pre-build check: ${preWarnings.first()}"))
            }
        }

        onEvent(StreamEvent.StatusUpdate("Building project ($modeDisplay)..."))
        val res = SharedBuildOrchestrator.executeBuild(projectDir = root, requestedMode = modeOverride)
        val buildLogFile = com.tom.rv2ide.utils.BuildLogErrorExtractor.buildLogFile(root)
        val honestSuccess = com.tom.rv2ide.utils.BuildLogErrorExtractor.isHonestBuildSuccess(res.isSuccess, res.rawLog)
        val diagErrors = res.diagnostics
            .filter { it.severity == BuildDiagnostic.Severity.ERROR }
            .map { d ->
                val loc = d.filePath?.let { File(it).name } ?: (res.failedStage ?: "BUILD")
                "[$loc${d.line?.let { ":$it" } ?: ""}] ${d.message.trim().take(260)}"
            }
        val extractedLines = if (!honestSuccess) {
            com.tom.rv2ide.utils.BuildLogErrorExtractor.extractStructuredBuildErrors(
                rawOutput = res.rawLog,
                diagnosticErrors = diagErrors,
                fallbackError = res.errorMessage,
                maxErrors = 50
            )
        } else {
            emptyList()
        }
        val errorCount = if (honestSuccess) 0 else maxOf(diagErrors.size, extractedLines.size, 1)

        if (honestSuccess) {
            onEvent(StreamEvent.StatusUpdate("Build succeeded · $modeDisplay"))
        } else {
            val firstErr = diagErrors.firstOrNull()?.take(80)
                ?: extractedLines.firstOrNull()?.take(80)
                ?: res.errorMessage?.lines()?.firstOrNull()?.take(70)
                ?: "See diagnostics"
            onEvent(StreamEvent.StatusUpdate("Build failed ($errorCount error(s)): $firstErr"))
        }
        val summary = if (!honestSuccess) {
            val tailText = com.tom.rv2ide.utils.BuildLogErrorExtractor.extractErrors(res.rawLog, maxErrorLines = 50, maxTailLines = 50)
                .tailLines.joinToString("\n")
                .ifBlank { com.tom.rv2ide.utils.BuildLogErrorExtractor.readTailFromFile(buildLogFile, 50) }
            val jsonHead = org.json.JSONObject().apply {
                put("success", false)
                put("status", "BUILD_FAILED")
                put("errorCount", errorCount)
                put("build_mode", modeDisplay)
                put("exit_code", res.exitCode)
                put("logFile", com.tom.rv2ide.utils.BuildLogErrorExtractor.BUILD_LOG_REL_PATH)
                put("buildOutputFile", buildLogFile.absolutePath)
                put("extractedErrors", org.json.JSONArray(extractedLines))
            }.toString(2)
            buildString {
                appendLine(jsonHead)
                if (res.diagnostics.isNotEmpty()) {
                    appendLine()
                    appendLine(formatBuildDiagnosticsConcise(res.diagnostics))
                }
                if (tailText.isNotBlank()) {
                    appendLine()
                    appendLine("=== tail (last 50 lines) ===")
                    append(tailText)
                }
            }.trim()
        } else {
            org.json.JSONObject().apply {
                put("success", true)
                put("status", "BUILD_SUCCESSFUL")
                put("errorCount", 0)
                put("build_mode", modeDisplay)
                put("duration_ms", res.durationMs)
                put("logFile", com.tom.rv2ide.utils.BuildLogErrorExtractor.BUILD_LOG_REL_PATH)
                put("buildOutputFile", buildLogFile.absolutePath)
                res.apkFile?.let { put("apk_path", it.absolutePath) }
                if (res.apkSizeBytes > 0L) put("apk_size_bytes", res.apkSizeBytes)
            }.toString(2)
        }
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = summary,
            isError = !honestSuccess,
            status = if (honestSuccess) ToolExecutionStatus.SUCCESS else ToolExecutionStatus.EXECUTION_FAILURE,
            executionStarted = true,
            mutationOccurred = false,
            exitCode = if (honestSuccess) 0 else res.exitCode.takeIf { it != 0 } ?: 1
        )
    }
}
