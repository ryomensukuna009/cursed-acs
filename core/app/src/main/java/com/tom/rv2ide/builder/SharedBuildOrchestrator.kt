package com.tom.rv2ide.builder

import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector
import com.tom.rv2ide.builder.offline.OfflineBuildEngine
import com.tom.rv2ide.builder.offline.OfflineBuildProgressListener
import com.tom.rv2ide.builder.offline.OfflineBuildStage
import com.tom.rv2ide.builder.offline.OfflineStageResult
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.projects.builder.BuildService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class BuildMode {
    OFFLINE_NDK,
    GRADLE
}

/**
 * Authoritative build states and associated terminal indicators (Task 3).
 */
enum class BuildState(val icon: String, val isTerminal: Boolean, val displayName: String) {
    IDLE("", true, "Idle"),
    QUEUED("⏳", false, "Queued"),
    RUNNING("⚙️", false, "Running"),
    SUCCESS("✅", true, "Success"),
    FAILED("❌", true, "Failed"),
    CANCELLED("🚫", true, "Cancelled"),
    TIMED_OUT("⏱️", true, "Timed Out")
}

data class BuildExecutionResult(
    val runId: String,
    val projectDir: File,
    val buildMode: BuildMode,
    val isSuccess: Boolean,
    val exitCode: Int,
    val durationMs: Long,
    val rawLog: String,
    val failedStage: String?,
    val errorMessage: String?,
    val apkFile: File?,
    val apkSizeBytes: Long,
    val diagnostics: List<BuildDiagnostic>,
    val state: BuildState = if (isSuccess) BuildState.SUCCESS else (if (failedStage == "CANCELLED" || exitCode == 130) BuildState.CANCELLED else BuildState.FAILED)
) {
    fun formatSummary(): String = buildString {
        appendLine("${state.icon} Build Run ID: $runId")
        appendLine("Project: ${projectDir.name}")
        appendLine("Mode: $buildMode")
        appendLine("State: ${state.name} (${state.displayName})")
        appendLine("Status: ${if (isSuccess) "SUCCESS" else "FAILED"}")
        appendLine("Duration: ${durationMs}ms")
        if (apkFile != null) {
            appendLine("APK Output: ${apkFile.absolutePath} ($apkSizeBytes bytes)")
        }
        if (!isSuccess) {
            appendLine("Failed Stage: ${failedStage ?: "Unknown"}")
            appendLine("Exit Code: $exitCode")
            appendLine("Error: ${errorMessage ?: "None"}")
            if (diagnostics.isNotEmpty()) {
                val report = com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector.groupCascadingDiagnostics(diagnostics)
                appendLine()
                appendLine(report.summaryPromptBlock)
            } else if (!errorMessage.isNullOrBlank()) {
                appendLine("\nError details: $errorMessage")
            }
        }
    }.trim()
}

interface BuildProgressListener {
    fun onStageStarted(stage: String, description: String)
    fun onStageLog(stage: String, line: String)
    fun onStageCompleted(stage: String, success: Boolean, durationMs: Long, message: String?)
}

/**
 * Unified build orchestration interface shared by both:
 * 1. The normal UI Build / Quick Run button (QuickRunWithCancellationAction.kt)
 * 2. The AI Agent's autonomous engineering tools (build_current_project)
 *
 * Guarantees zero simulated builds: both paths execute the exact same underlying
 * backend dispatch (OfflineBuildEngine or GradleBuildService) and record identical
 * structured diagnostics and raw logs.
 */
object SharedBuildOrchestrator {

    private val log = LoggerFactory.getLogger(SharedBuildOrchestrator::class.java)

    const val DEFAULT_TOOLING_SERVER_WARMUP_TIMEOUT_MS = 10_000L
    const val TOOLING_SERVER_POLL_INTERVAL_MS = 500L

    @Volatile
    var toolingServerWarmupTimeoutMs: Long = DEFAULT_TOOLING_SERVER_WARMUP_TIMEOUT_MS

    private val isBuilding = AtomicBoolean(false)
    private val isCancellationRequested = AtomicBoolean(false)
    private val activeJobRef = AtomicReference<Job?>(null)
    private val activeProcessRef = AtomicReference<Process?>(null)
    private val lastResultRef = AtomicReference<BuildExecutionResult?>(null)

    private val historyMap = ConcurrentHashMap<String, BuildExecutionResult>()
    private val rawLogsMap = ConcurrentHashMap<String, String>()

    @Volatile
    private var explicitProjectDir: File? = null

    interface BuildOutputBridge {
        fun onBuildStarted(mode: BuildMode, projectDir: File, runId: String)
        fun onBuildOutput(line: String)
        fun onBuildFinished(result: BuildExecutionResult)
    }

    interface BuildStateListener {
        fun onBuildStateChanged(runId: String, state: BuildState, result: BuildExecutionResult?)
    }

    private val outputBridges = java.util.concurrent.CopyOnWriteArrayList<BuildOutputBridge>()
    private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<BuildStateListener>()

    fun addOutputBridge(bridge: BuildOutputBridge) {
        outputBridges.add(bridge)
    }

    fun removeOutputBridge(bridge: BuildOutputBridge) {
        outputBridges.remove(bridge)
    }

    fun addStateListener(listener: BuildStateListener) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: BuildStateListener) {
        stateListeners.remove(listener)
    }

    fun notifyExternalBuildStarted(cmd: String, projectDir: File? = null) {
        val dir = projectDir ?: getActiveProjectDir() ?: File(".")
        outputBridges.forEach {
            try {
                it.onBuildStarted(BuildMode.GRADLE, dir, "cmd-${System.currentTimeMillis()}")
            } catch (_: Throwable) {}
        }
    }

    fun notifyExternalBuildOutput(line: String) {
        val formatted = com.tom.rv2ide.utils.BuildOutputFormatter.formatLine(line)
        outputBridges.forEach {
            try {
                it.onBuildOutput(formatted)
            } catch (_: Throwable) {}
        }
    }

    fun notifyExternalBuildFinished(isSuccess: Boolean, durationMs: Long = 0L) {
        val dir = getActiveProjectDir() ?: File(".")
        val res = BuildExecutionResult(
            runId = "cmd-${System.currentTimeMillis()}",
            projectDir = dir,
            buildMode = BuildMode.GRADLE,
            isSuccess = isSuccess,
            exitCode = if (isSuccess) 0 else 1,
            durationMs = durationMs,
            rawLog = "",
            failedStage = if (isSuccess) null else "COMMAND",
            errorMessage = if (isSuccess) null else "Command execution failed",
            apkFile = null,
            apkSizeBytes = 0L,
            diagnostics = emptyList(),
            state = if (isSuccess) BuildState.SUCCESS else BuildState.FAILED
        )
        outputBridges.forEach {
            try {
                it.onBuildFinished(res)
            } catch (_: Throwable) {}
        }
    }

    @Volatile
    private var currentState: BuildState = BuildState.IDLE

    @Volatile
    private var currentRunId: String? = null

    fun getCurrentBuildState(): BuildState = currentState

    fun getCurrentRunId(): String? = currentRunId

    fun isCancellationRequested(): Boolean = isCancellationRequested.get()

    fun resetCancellation() {
        isCancellationRequested.set(false)
    }

    private fun notifyStateChanged(runId: String, state: BuildState, result: BuildExecutionResult?) {
        stateListeners.forEach {
            try {
                it.onBuildStateChanged(runId, state, result)
            } catch (_: Throwable) {}
        }
    }

    fun resetStateForTesting() {
        isBuilding.set(false)
        isCancellationRequested.set(false)
        activeJobRef.set(null)
        lastResultRef.set(null)
        historyMap.clear()
        rawLogsMap.clear()
        explicitProjectDir = null
        outputBridges.clear()
        stateListeners.clear()
        currentState = BuildState.IDLE
        currentRunId = null
        testBuildExecutor = null
        toolingServerWarmupTimeoutMs = DEFAULT_TOOLING_SERVER_WARMUP_TIMEOUT_MS
    }

    @Volatile
    private var testBuildExecutor: ((File, BuildMode) -> BuildExecutionResult)? = null

    fun setTestBuildExecutor(executor: ((File, BuildMode) -> BuildExecutionResult)?) {
        testBuildExecutor = executor
    }

    fun setActiveProjectDir(dir: File?) {
        explicitProjectDir = dir
        log.info("SharedBuildOrchestrator active project set to: {}", dir?.absolutePath)
        if (dir != null) {
            runCatching {
                val ctx = com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(ctx).onProjectOpened(dir, forceFresh = false)
            }
        }
    }

    fun getActiveProjectDir(): File? {
        if (explicitProjectDir != null && explicitProjectDir!!.exists()) {
            return explicitProjectDir
        }
        val fromManager = try {
            IProjectManager.getInstance().projectDir
        } catch (_: Throwable) {
            null
        }
        if (fromManager != null && fromManager.exists()) {
            return fromManager
        }
        val fromPrefs = try {
            com.tom.rv2ide.preferences.internal.GeneralPreferences.lastOpenedProject?.let { File(it) }
        } catch (_: Throwable) {
            null
        }
        if (fromPrefs != null && fromPrefs.exists()) {
            return fromPrefs
        }
        return lastResultRef.get()?.projectDir?.takeIf { it.exists() }
    }

    fun isBuildRunning(): Boolean = isBuilding.get()

    fun getLastResult(): BuildExecutionResult? = lastResultRef.get()

    fun getResultByRunId(runId: String): BuildExecutionResult? = historyMap[runId]

    fun getRawLog(runId: String? = null, maxLines: Int = 1000): String {
        val targetId = runId ?: lastResultRef.get()?.runId ?: return ""
        val fullLog = rawLogsMap[targetId] ?: historyMap[targetId]?.rawLog ?: ""
        val lines = fullLog.lines()
        return if (lines.size <= maxLines) {
            fullLog
        } else {
            lines.takeLast(maxLines).joinToString("\n")
        }
    }

    fun getDiagnostics(runId: String? = null): List<BuildDiagnostic> {
        val targetId = runId ?: lastResultRef.get()?.runId ?: return emptyList()
        return historyMap[targetId]?.diagnostics ?: lastResultRef.get()?.diagnostics ?: emptyList()
    }

    fun getCurrentBuildMode(): BuildMode {
        return try {
            if (BuildPreferences.isOfflineNdkBuild) {
                BuildMode.OFFLINE_NDK
            } else {
                BuildMode.GRADLE
            }
        } catch (_: Throwable) {
            BuildMode.GRADLE
        }
    }

    fun registerActiveJob(job: Job?) {
        activeJobRef.set(job)
    }

    fun registerActiveProcess(proc: Process?) {
        activeProcessRef.set(proc)
    }

    fun cancelCurrentBuild(): Boolean {
        if (!isBuilding.get()) {
            return false
        }
        return try {
            log.info("Cancelling active build...")
            isCancellationRequested.set(true)
            try {
                activeJobRef.getAndSet(null)?.cancel()
            } catch (_: Throwable) {}

            try {
                com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(
                    activeProcessRef.getAndSet(null),
                    forceImmediate = true
                )
            } catch (_: Throwable) {}

            try {
                val isOffline = try { BuildPreferences.isOfflineNdkBuild } catch (_: Throwable) { false }
                if (!isOffline) {
                    val builder = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
                    if (builder != null && builder.isToolingServerStarted()) {
                        builder.cancelCurrentBuild()
                    }
                }
            } catch (e: Throwable) {
                log.warn("Failed to signal Gradle build service cancellation: {}", e.message)
            }
            isBuilding.set(false)
            currentState = BuildState.CANCELLED
            notifyStateChanged(currentRunId ?: "cancelled", BuildState.CANCELLED, null)
            try {
                com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setBuildState(
                    com.tom.rv2ide.fragments.sidebar.BuildState.CANCELLED,
                    "Build cancelled by user"
                )
            } catch (_: Throwable) {}
            currentState = BuildState.IDLE
            notifyStateChanged(currentRunId ?: "idle", BuildState.IDLE, null)
            true
        } catch (t: Throwable) {
            log.warn("Non-fatal error while cancelling build: {}", t.message)
            isBuilding.set(false)
            currentState = BuildState.IDLE
            false
        }
    }

    /**
     * Executes the actual build against [projectDir] using the active or requested [BuildMode].
     */
    suspend fun executeBuild(
        projectDir: File? = null,
        customTmpDir: File? = null,
        requestedMode: BuildMode? = null,
        gradleTasks: List<String> = listOf("assembleDebug"),
        toolingWarmupTimeoutMs: Long? = null,
        listener: BuildProgressListener? = null
    ): BuildExecutionResult = withContext(Dispatchers.IO) {
        val resolvedProjectDir = projectDir ?: getActiveProjectDir()

        if (resolvedProjectDir == null || !resolvedProjectDir.exists()) {
            val errResult = BuildExecutionResult(
                runId = "err-${System.currentTimeMillis()}",
                projectDir = File("."),
                buildMode = requestedMode ?: getCurrentBuildMode(),
                isSuccess = false,
                exitCode = -1,
                durationMs = 0L,
                rawLog = "Error: Active project directory could not be resolved or does not exist.",
                failedStage = "PROJECT_INITIALIZATION",
                errorMessage = "Active project directory could not be resolved or does not exist.",
                apkFile = null,
                apkSizeBytes = 0L,
                diagnostics = emptyList(),
                state = BuildState.FAILED
            )
            lastResultRef.set(errResult)
            currentState = BuildState.FAILED
            notifyStateChanged(errResult.runId, BuildState.FAILED, errResult)
            return@withContext errResult
        }

        if (!isBuilding.compareAndSet(false, true)) {
            val busyResult = BuildExecutionResult(
                runId = "busy-${System.currentTimeMillis()}",
                projectDir = resolvedProjectDir,
                buildMode = requestedMode ?: getCurrentBuildMode(),
                isSuccess = false,
                exitCode = -2,
                durationMs = 0L,
                rawLog = "Error: Another build operation is already in progress.",
                failedStage = "CONCURRENT_LOCK",
                errorMessage = "Another build is already running. Please wait or cancel the active build.",
                apkFile = null,
                apkSizeBytes = 0L,
                diagnostics = emptyList()
            )
            return@withContext busyResult
        }

        isCancellationRequested.set(false)

        val runId = "build-${UUID.randomUUID().toString().take(8)}"
        val mode = requestedMode ?: getCurrentBuildMode()
        val rawLogBuilder = StringBuilder()
        val startTime = System.currentTimeMillis()

        currentState = BuildState.RUNNING
        currentRunId = runId
        notifyStateChanged(runId, BuildState.RUNNING, null)

        outputBridges.forEach {
            try {
                it.onBuildStarted(mode, resolvedProjectDir, runId)
            } catch (_: Throwable) {}
        }

        try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().setProjectRoot(resolvedProjectDir)
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().onBuildStarted()
        } catch (_: Throwable) {}

        fun logLine(stage: String, line: String) {
            val formattedLine = com.tom.rv2ide.utils.BuildOutputFormatter.formatLine(line)
            val formatted = "[$stage] $formattedLine"
            synchronized(rawLogBuilder) {
                rawLogBuilder.appendLine(formatted)
            }
            listener?.onStageLog(stage, formattedLine)
            val suppressDuplicateUiBridge =
                stage == "GRADLE" &&
                    (runCatching {
                        Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
                            as? com.tom.rv2ide.services.builder.GradleBuildService
                    }.getOrNull()?.hasUiEventListener() == true)
            if (!suppressDuplicateUiBridge) {
                outputBridges.forEach {
                    try {
                        it.onBuildOutput(formatted)
                    } catch (_: Throwable) {}
                }
            }
        }

        val testExec = testBuildExecutor
        if (testExec != null) {
            val res = testExec(resolvedProjectDir, mode)
            lastResultRef.set(res)
            historyMap[runId] = res
            rawLogsMap[runId] = res.rawLog
            isBuilding.set(false)
            currentState = res.state
            notifyStateChanged(runId, res.state, res)
            outputBridges.forEach {
                try {
                    it.onBuildFinished(res)
                } catch (_: Throwable) {}
            }
            return@withContext res
        }

        try {
            when (mode) {
                BuildMode.OFFLINE_NDK -> {
                    if (!com.tom.rv2ide.ndk.NdkResolver.isOfflineNdkInstalled()) {
                        val offlineBase = com.tom.rv2ide.ndk.NdkResolver.getOfflineNdkBaseDir().absolutePath
                        val errMsg = "Offline NDK is not installed in $offlineBase (requires ndk-build, clang++, and ld.lld). Please install Offline NDK first before running OFFLINE_NDK builds."
                        logLine("OFFLINE_NDK_MISSING", errMsg)
                        listener?.onStageStarted("OFFLINE_NDK_CHECK", "Checking Offline NDK installation...")
                        listener?.onStageCompleted("OFFLINE_NDK_CHECK", false, 0L, errMsg)
                        val executionResult = BuildExecutionResult(
                            runId = runId,
                            projectDir = resolvedProjectDir,
                            buildMode = BuildMode.OFFLINE_NDK,
                            isSuccess = false,
                            exitCode = 1,
                            durationMs = System.currentTimeMillis() - startTime,
                            rawLog = rawLogBuilder.toString(),
                            failedStage = "OFFLINE_NDK_MISSING",
                            errorMessage = errMsg,
                            apkFile = null,
                            apkSizeBytes = 0L,
                            diagnostics = listOf(
                                BuildDiagnostic(
                                    filePath = null,
                                    line = null,
                                    column = null,
                                    severity = BuildDiagnostic.Severity.ERROR,
                                    stage = "OFFLINE_NDK",
                                    message = errMsg,
                                    rawLine = errMsg
                                )
                            )
                        )
                        recordExecutionResult(executionResult)
                        return@withContext executionResult
                    }
                    logLine("INIT", "Starting Standalone Offline NDK Build for '${resolvedProjectDir.name}' (Run ID: $runId)")
                    val engine = OfflineBuildEngine()
                    val offlineResult = engine.build(
                        projectDir = resolvedProjectDir,
                        listener = object : OfflineBuildProgressListener {
                            override fun onStageStarted(stage: OfflineBuildStage, description: String) {
                                logLine(stage.name, "=== [Stage: ${stage.title}] $description ===")
                                listener?.onStageStarted(stage.name, description)
                            }

                            override fun onStageLog(stage: OfflineBuildStage, message: String) {
                                logLine(stage.name, message)
                            }

                            override fun onStageCompleted(stage: OfflineBuildStage, result: OfflineStageResult) {
                                val status = if (result.success) "SUCCESS" else "FAILED"
                                if (!result.success && result.message.isNotBlank()) {
                                    logLine(stage.name, "ERROR: ${result.message}")
                                }
                                logLine(stage.name, "=== [Stage Done: ${stage.title}] $status in ${result.durationMs}ms ===")
                                listener?.onStageCompleted(stage.name, result.success, result.durationMs, result.message)
                            }
                        },
                        customTmpDir = customTmpDir
                    )

                    val totalDuration = System.currentTimeMillis() - startTime
                    val finalRawLog = rawLogBuilder.toString()
                    val logToParse = if (!offlineResult.success && !offlineResult.errorMessage.isNullOrBlank()) {
                        buildString {
                            append(finalRawLog)
                            append("\n\n")
                            append(offlineResult.errorMessage)
                        }
                    } else {
                        finalRawLog
                    }
                    val parsedDiagnostics = StructuredDiagnosticCollector.parseBuildOutput(
                        rawOutput = logToParse,
                        projectRoot = resolvedProjectDir,
                        defaultStage = offlineResult.failedStage?.name ?: "BUILD"
                    )

                    val wasCancelled = isCancellationRequested.get() ||
                        (!offlineResult.success && offlineResult.errorMessage?.contains("cancelled", ignoreCase = true) == true)
                    val hasFailureMarker = com.tom.rv2ide.utils.BuildLogErrorExtractor.containsBuildFailureMarker(logToParse)
                    val offlineSucceeded = !wasCancelled && offlineResult.success && !hasFailureMarker &&
                        offlineResult.finalApk != null && offlineResult.finalApk.exists()
                    val executionResult = BuildExecutionResult(
                        runId = runId,
                        projectDir = resolvedProjectDir,
                        buildMode = BuildMode.OFFLINE_NDK,
                        isSuccess = offlineSucceeded,
                        exitCode = when {
                            wasCancelled -> 130
                            offlineSucceeded -> 0
                            else -> 1
                        },
                        durationMs = totalDuration,
                        rawLog = finalRawLog,
                        failedStage = if (wasCancelled) "CANCELLED" else (offlineResult.failedStage?.name ?: if (!offlineSucceeded) "BUILD" else null),
                        errorMessage = if (wasCancelled) "Build cancelled by user." else offlineResult.errorMessage,
                        apkFile = if (offlineSucceeded) offlineResult.finalApk else null,
                        apkSizeBytes = if (offlineSucceeded) offlineResult.apkSizeBytes else 0L,
                        diagnostics = if (wasCancelled) emptyList() else parsedDiagnostics,
                        state = when {
                            wasCancelled -> BuildState.CANCELLED
                            offlineSucceeded -> BuildState.SUCCESS
                            else -> BuildState.FAILED
                        }
                    )

                    recordExecutionResult(executionResult)
                    return@withContext executionResult
                }

                BuildMode.GRADLE -> {
                    logLine("INIT", "Starting Gradle Build for '${resolvedProjectDir.name}' tasks: $gradleTasks (Run ID: $runId)")
                    val toolchainResolution = try {
                        com.tom.rv2ide.toolchain.ProjectToolchainResolver.resolveForProject(resolvedProjectDir)
                    } catch (_: Throwable) {
                        null
                    }
                    toolchainResolution?.formatBuildSummaryLines()?.forEach { summaryLine ->
                        logLine("TOOLCHAIN", "Using $summaryLine")
                    }
                    if (com.tom.rv2ide.ndk.NdkResolver.hasNativeFiles(resolvedProjectDir)) {
                        val gradleNdk = com.tom.rv2ide.ndk.NdkResolver.resolveGradleSdkNdk(resolvedProjectDir)
                        com.tom.rv2ide.ndk.NdkResolver.ensureLocalProperties(resolvedProjectDir, gradleNdk?.dir)
                        if (gradleNdk != null) {
                            logLine("INIT", "Using GRADLE SDK NDK (${gradleNdk.dir.name}: ${gradleNdk.dir.absolutePath})")
                        } else {
                            val onlineBase = com.tom.rv2ide.ndk.NdkResolver.getOnlineSdkNdkBaseDir().absolutePath
                            val errMsg = "Native Gradle build requires an online SDK NDK in $onlineBase, but none is installed. Please download an online SDK NDK in Package Configuration."
                            logLine("GRADLE_NDK_MISSING", errMsg)
                            listener?.onStageStarted("GRADLE_NDK_CHECK", "Checking online SDK NDK...")
                            listener?.onStageCompleted("GRADLE_NDK_CHECK", false, 0L, errMsg)
                            val executionResult = BuildExecutionResult(
                                runId = runId,
                                projectDir = resolvedProjectDir,
                                buildMode = BuildMode.GRADLE,
                                isSuccess = false,
                                exitCode = 1,
                                durationMs = System.currentTimeMillis() - startTime,
                                rawLog = rawLogBuilder.toString(),
                                failedStage = "GRADLE_NDK_MISSING",
                                errorMessage = errMsg,
                                apkFile = null,
                                apkSizeBytes = 0L,
                                diagnostics = listOf(
                                    BuildDiagnostic(
                                        filePath = null,
                                        line = null,
                                        column = null,
                                        severity = BuildDiagnostic.Severity.ERROR,
                                        stage = "GRADLE_NDK",
                                        message = errMsg,
                                        rawLine = errMsg
                                    )
                                )
                            )
                            recordExecutionResult(executionResult)
                            return@withContext executionResult
                        }
                    } else {
                        com.tom.rv2ide.ndk.NdkResolver.ensureLocalProperties(resolvedProjectDir, null)
                    }
                    var buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)

                    val warmupTimeout = toolingWarmupTimeoutMs ?: toolingServerWarmupTimeoutMs
                    if ((buildService == null || !buildService.isToolingServerStarted()) && warmupTimeout > 0L) {
                        val warmupMsg = "Gradle Tooling Server is initializing. Waiting for warm-up (timeout: ${warmupTimeout}ms)..."
                        logLine("TOOLING_WARMUP", warmupMsg)
                        listener?.onStageStarted("TOOLING_WARMUP", warmupMsg)
                        val warmupStartTime = System.currentTimeMillis()
                        var elapsed = 0L

                        while (elapsed < warmupTimeout) {
                            if (isCancellationRequested.get()) {
                                throw CancellationException("Build cancelled by user.")
                            }
                            coroutineContext.ensureActive()
                            val waitChunk = minOf(TOOLING_SERVER_POLL_INTERVAL_MS, warmupTimeout - elapsed)
                            delay(waitChunk)
                            if (isCancellationRequested.get()) {
                                throw CancellationException("Build cancelled by user.")
                            }
                            elapsed = System.currentTimeMillis() - warmupStartTime

                            if (buildService == null) {
                                buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
                            }

                            if (buildService != null && buildService.isToolingServerStarted()) {
                                val readyMsg = "Gradle Tooling Server is ready after ${elapsed}ms."
                                logLine("TOOLING_WARMUP", readyMsg)
                                listener?.onStageCompleted("TOOLING_WARMUP", true, elapsed, readyMsg)
                                break
                            }
                        }
                    }

                    if (buildService == null || !buildService.isToolingServerStarted()) {
                        val errMsg = if (buildService == null) {
                            "Gradle Tooling Server is unavailable (BuildService not registered in Lookup)."
                        } else {
                            "Gradle Tooling Server failed to start within warm-up timeout (${warmupTimeout}ms)."
                        }
                        logLine("GRADLE_ERROR", errMsg)
                        listener?.onStageCompleted("TOOLING_WARMUP", false, System.currentTimeMillis() - startTime, errMsg)
                        val totalDuration = System.currentTimeMillis() - startTime
                        val executionResult = BuildExecutionResult(
                            runId = runId,
                            projectDir = resolvedProjectDir,
                            buildMode = BuildMode.GRADLE,
                            isSuccess = false,
                            exitCode = 2,
                            durationMs = totalDuration,
                            rawLog = rawLogBuilder.toString(),
                            failedStage = "TOOLING_SERVER",
                            errorMessage = errMsg,
                            apkFile = null,
                            apkSizeBytes = 0L,
                            diagnostics = listOf(
                                BuildDiagnostic(
                                    filePath = null,
                                    line = null,
                                    column = null,
                                    severity = BuildDiagnostic.Severity.ERROR,
                                    stage = "GRADLE_TOOLING",
                                    message = errMsg,
                                    rawLine = errMsg
                                )
                            )
                        )
                        recordExecutionResult(executionResult)
                        return@withContext executionResult
                    }

                    listener?.onStageStarted("GRADLE_EXECUTION", "Executing Gradle tasks: ${gradleTasks.joinToString(" ")}")
                    val gradleSvc = buildService as? com.tom.rv2ide.services.builder.GradleBuildService
                    if (gradleSvc != null && gradleSvc.isBuildInProgress) {
                        logLine("GRADLE", "Previous Gradle build lock detected; cancelling and clearing before start...")
                        gradleSvc.cancelAndWaitForIdle(3_500L)
                    }
                    val gradleLogListener: ((String) -> Unit)? = if (gradleSvc != null) {
                        val listenerFn: (String) -> Unit = { ln -> logLine("GRADLE", ln) }
                        gradleSvc.clearRecentLogBuffers()
                        gradleSvc.addSupplementalLogListener(listenerFn)
                        listenerFn
                    } else null
                    var taskFailureStack: String? = null
                    val taskResult = try {
                        suspend fun awaitTaskFuture(future: java.util.concurrent.CompletableFuture<com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult>): com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult? {
                            val deadlineMs = System.currentTimeMillis() + 600_000L
                            while (true) {
                                if (isCancellationRequested.get()) {
                                    throw CancellationException("Build cancelled by user.")
                                }
                                coroutineContext.ensureActive()
                                val rem = deadlineMs - System.currentTimeMillis()
                                if (rem <= 0L) {
                                    gradleSvc?.cancelAndWaitForIdle(5_000L) ?: buildService.cancelCurrentBuild()
                                    throw java.util.concurrent.TimeoutException("Gradle build timed out after 600s")
                                }
                                try {
                                    return future.get(minOf(250L, rem), java.util.concurrent.TimeUnit.MILLISECONDS)
                                } catch (_: java.util.concurrent.TimeoutException) {
                                    // Continue polling until cancellation or deadline
                                }
                            }
                        }

                        var attemptRes = awaitTaskFuture(buildService.executeTasks(*gradleTasks.toTypedArray()))
                        val isNotInit =
                            attemptRes?.failure == com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult.Failure.PROJECT_NOT_INITIALIZED ||
                                (attemptRes?.isSuccessful == false &&
                                    gradleSvc?.getRecentFullOutputAndStderr()?.contains("PROJECT_NOT_INITIALIZED") == true)
                        if (isNotInit && !isCancellationRequested.get()) {
                            logLine("GRADLE", "Tooling server reported PROJECT_NOT_INITIALIZED; initializing project automatically once before retry...")
                            listener?.onStageStarted("GRADLE_INIT", "Initializing project before build...")
                            val initOk = try {
                                val initParams = com.tom.rv2ide.tooling.api.messages.InitializeProjectParams(resolvedProjectDir.absolutePath)
                                val initRes = buildService.initializeProject(initParams).get(180L, java.util.concurrent.TimeUnit.SECONDS)
                                initRes?.isSuccessful == true
                            } catch (initErr: Throwable) {
                                logLine("GRADLE", "Automatic initialize failed (${initErr.message}); retrying auto-init cancelled check.")
                                false
                            }
                            if (initOk && !isCancellationRequested.get()) {
                                if (gradleSvc != null && gradleSvc.isBuildInProgress) {
                                    gradleSvc.cancelAndWaitForIdle(3_500L)
                                }
                                attemptRes = awaitTaskFuture(buildService.executeTasks(*gradleTasks.toTypedArray()))
                            }
                        }
                        attemptRes
                    } catch (e: Exception) {
                        taskFailureStack = e.stackTraceToString()
                        logLine("GRADLE_EXCEPTION", "Exception during Gradle task execution: ${e.message}")
                        runCatching {
                            gradleSvc?.cancelAndWaitForIdle(5_000L) ?: buildService.cancelCurrentBuild()
                        }
                        if (e is CancellationException) throw e
                        null
                    } finally {
                        if (gradleSvc != null && gradleLogListener != null) {
                            gradleSvc.removeSupplementalLogListener(gradleLogListener)
                        }
                        if (gradleSvc?.isBuildInProgress == true) {
                            runCatching { gradleSvc.cancelAndWaitForIdle(5_000L) }
                        }
                    }

                    val serviceFullTail = gradleSvc?.getRecentFullOutputAndStderr().orEmpty()
                    if (serviceFullTail.isNotBlank()) {
                        synchronized(rawLogBuilder) {
                            val current = rawLogBuilder.toString()
                            serviceFullTail.lineSequence().forEach { ln ->
                                if (ln.isNotBlank() && !current.contains(ln)) {
                                    rawLogBuilder.appendLine(ln)
                                }
                            }
                        }
                    }
                    if (!taskFailureStack.isNullOrBlank()) {
                        synchronized(rawLogBuilder) {
                            rawLogBuilder.appendLine()
                            rawLogBuilder.appendLine(taskFailureStack)
                        }
                    }

                    val totalDuration = System.currentTimeMillis() - startTime
                    val finalRawLog = rawLogBuilder.toString()
                    val hasFailureMarker = com.tom.rv2ide.utils.BuildLogErrorExtractor.containsBuildFailureMarker(finalRawLog)
                    val isSuccess = (taskResult?.isSuccessful == true) && !hasFailureMarker
                    val parsedDiagnostics = StructuredDiagnosticCollector.parseBuildOutput(
                        rawOutput = finalRawLog,
                        projectRoot = resolvedProjectDir
                    )
                    val extractedErrors = com.tom.rv2ide.utils.BuildLogErrorExtractor.extractErrors(finalRawLog)

                    listener?.onStageCompleted("GRADLE_EXECUTION", isSuccess, totalDuration, if (isSuccess) "Build completed" else "Build failed")

                    val discoveredApk = if (isSuccess) findGeneratedGradleApk(resolvedProjectDir) else null
                    val realErrorMsg = if (isSuccess) {
                        null
                    } else {
                        extractedErrors.summary.takeIf { it.isNotBlank() }
                            ?: taskResult?.failure?.name?.let { "Gradle task failed ($it)" }
                            ?: "Gradle tasks execution failed."
                    }
                    val executionResult = BuildExecutionResult(
                        runId = runId,
                        projectDir = resolvedProjectDir,
                        buildMode = BuildMode.GRADLE,
                        isSuccess = isSuccess,
                        exitCode = if (isSuccess) 0 else 1,
                        durationMs = totalDuration,
                        rawLog = finalRawLog,
                        failedStage = if (isSuccess) null else "GRADLE_TASKS",
                        errorMessage = realErrorMsg,
                        apkFile = discoveredApk,
                        apkSizeBytes = discoveredApk?.length() ?: 0L,
                        diagnostics = parsedDiagnostics
                    )

                    recordExecutionResult(executionResult)
                    return@withContext executionResult
                }
            }
        } catch (e: CancellationException) {
            logLine("CANCEL", "Build was cancelled by user.")
            val executionResult = BuildExecutionResult(
                runId = runId,
                projectDir = resolvedProjectDir,
                buildMode = mode,
                isSuccess = false,
                exitCode = 130,
                durationMs = System.currentTimeMillis() - startTime,
                rawLog = rawLogBuilder.toString(),
                failedStage = "CANCELLED",
                errorMessage = "Build cancelled by user.",
                apkFile = null,
                apkSizeBytes = 0L,
                diagnostics = emptyList()
            )
            recordExecutionResult(executionResult)
            return@withContext executionResult
        } catch (e: Throwable) {
            log.error("Unexpected error during build orchestration", e)
            logLine("ERROR", "Unexpected error: ${e.message}")
            val executionResult = BuildExecutionResult(
                runId = runId,
                projectDir = resolvedProjectDir,
                buildMode = mode,
                isSuccess = false,
                exitCode = 1,
                durationMs = System.currentTimeMillis() - startTime,
                rawLog = rawLogBuilder.toString(),
                failedStage = "EXECUTION_EXCEPTION",
                errorMessage = e.message ?: "Unknown build exception",
                apkFile = null,
                apkSizeBytes = 0L,
                diagnostics = emptyList()
            )
            recordExecutionResult(executionResult)
            return@withContext executionResult
        } finally {
            runCatching {
                val activeSvc = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE)
                if (activeSvc?.isBuildInProgress == true) {
                    (activeSvc as? com.tom.rv2ide.services.builder.GradleBuildService)?.cancelAndWaitForIdle(5_000L)
                        ?: activeSvc.cancelCurrentBuild()
                }
            }
            isBuilding.set(false)
            isCancellationRequested.set(false)
            activeJobRef.set(null)
            if (!currentState.isTerminal) {
                currentState = BuildState.FAILED
                notifyStateChanged(runId, BuildState.FAILED, lastResultRef.get())
            }
        }
    }

    private fun findGeneratedGradleApk(projectDir: File): File? {
        return try {
            val candidates = listOf(
                File(projectDir, "app/build/outputs/apk"),
                File(projectDir, "build/outputs/apk"),
                File(projectDir, "app/bin")
            ).filter { it.isDirectory }
            candidates.flatMap { dir ->
                dir.walkTopDown().maxDepth(5).filter {
                    it.isFile && it.extension.equals("apk", ignoreCase = true)
                }.toList()
            }.maxByOrNull { it.lastModified() }
        } catch (_: Throwable) {
            null
        }
    }

    fun recordExecutionResult(result: BuildExecutionResult) {
        lastResultRef.set(result)
        currentState = result.state
        notifyStateChanged(result.runId, result.state, result)
        historyMap[result.runId] = result
        rawLogsMap[result.runId] = result.rawLog
        val persistedLogBody = buildString {
            if (result.rawLog.isNotBlank()) appendLine(result.rawLog.trimEnd())
            if (!result.isSuccess && !result.errorMessage.isNullOrBlank()) {
                val err = result.errorMessage
                if (!result.rawLog.contains(err.take(80))) {
                    appendLine()
                    appendLine("ERROR: $err")
                }
            }
        }
        val persistedMeta =
            "RunId: ${result.runId} | Mode: ${result.buildMode} | Status: ${if (result.isSuccess) "SUCCESS" else "FAILED"} | Exit: ${result.exitCode} | Duration: ${result.durationMs}ms" +
                (result.failedStage?.let { " | FailedStage: $it" } ?: "")
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            com.tom.rv2ide.utils.BuildLogErrorExtractor.writeBuildLogAsync(result.projectDir, persistedLogBody, persistedMeta)
        } else {
            com.tom.rv2ide.utils.BuildLogErrorExtractor.writeBuildLogAtomically(result.projectDir, persistedLogBody, persistedMeta)
        }
        try {
            com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().recordBuildDiagnostics(
                result.diagnostics,
                result.projectDir
            )
        } catch (_: Throwable) {}
        if (historyMap.size > 20) {
            val oldestKey = historyMap.keys.firstOrNull()
            if (oldestKey != null) {
                historyMap.remove(oldestKey)
                rawLogsMap.remove(oldestKey)
            }
        }
        outputBridges.forEach {
            try {
                it.onBuildFinished(result)
            } catch (_: Throwable) {}
        }
    }
}
