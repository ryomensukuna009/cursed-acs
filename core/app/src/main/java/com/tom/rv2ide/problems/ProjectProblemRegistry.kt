/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *  Centralized Problem & Diagnostic Aggregator for project-wide compiler, LSP, and build diagnostics.
 */

package com.tom.rv2ide.problems

import android.os.Handler
import android.os.Looper
import com.tom.rv2ide.artificial.coding.BuildDiagnostic
import com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector
import com.tom.rv2ide.fragments.sidebar.BuildState
import com.tom.rv2ide.fragments.sidebar.ProblemFileGroup
import com.tom.rv2ide.fragments.sidebar.ProblemGrouping
import com.tom.rv2ide.fragments.sidebar.ProblemSorting
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.lsp.models.DiagnosticSeverity
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class ProjectProblemRegistry private constructor() {

    private val mainHandler: Handler? by lazy {
        try {
            Handler(Looper.getMainLooper())
        } catch (_: Throwable) {
            null
        }
    }
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val lspDiagnostics = ConcurrentHashMap<File, List<DiagnosticItem>>()
    private val buildDiagnostics = CopyOnWriteArrayList<BuildDiagnostic>()
    private val resolvedFileCache = ConcurrentHashMap<String, File>()

    private val debounceRunnable = Runnable {
        for (listener in listeners) {
            try {
                listener()
            } catch (_: Throwable) {}
        }
    }

    @Volatile
    private var hasBuildRun: Boolean = false

    @Volatile
    private var activeProjectRoot: File? = null

    @Volatile
    private var activeEditorFile: File? = null

    @Volatile
    private var currentBuildState: BuildState = BuildState.IDLE

    @Volatile
    private var lastBuildSummary: String? = null

    companion object {
        const val MAX_LSP_DIAGNOSTICS_PER_FILE = 50
        const val MAX_BUILD_DIAGNOSTICS = 250

        @Volatile
        private var instance: ProjectProblemRegistry? = null

        @JvmStatic
        fun getInstance(): ProjectProblemRegistry {
            return instance ?: synchronized(this) {
                instance ?: ProjectProblemRegistry().also { instance = it }
            }
        }
    }

    fun setProjectRoot(root: File?) {
        if (activeProjectRoot != null && root != null && activeProjectRoot?.absolutePath != root.absolutePath) {
            // Project switched -> clear previous diagnostics
            onProjectSwitched(root)
        } else {
            activeProjectRoot = root
        }
    }

    fun getProjectRoot(): File? = activeProjectRoot

    fun setActiveEditorFile(file: File?) {
        activeEditorFile = file
        notifyListeners()
    }

    fun getActiveEditorFile(): File? = activeEditorFile

    fun getBuildState(): BuildState = currentBuildState

    fun getLastBuildSummary(): String? = lastBuildSummary

    fun hasProjectBeenBuilt(): Boolean = hasBuildRun

    fun onBuildStarted() {
        hasBuildRun = true
        currentBuildState = BuildState.BUILDING
        lastBuildSummary = "Build in progress…"
        buildDiagnostics.clear()
        notifyListeners()
    }

    fun setBuildState(state: BuildState, summary: String? = null) {
        currentBuildState = state
        if (summary != null) {
            lastBuildSummary = summary
        }
        notifyListeners()
    }

    fun updateLspDiagnostics(file: File, items: List<DiagnosticItem>) {
        if (items.isEmpty()) {
            lspDiagnostics.remove(file)
        } else {
            lspDiagnostics[file] = if (items.size > MAX_LSP_DIAGNOSTICS_PER_FILE) {
                items.take(MAX_LSP_DIAGNOSTICS_PER_FILE)
            } else {
                items
            }
        }
        notifyListeners()
    }

    fun clearLspDiagnostics(file: File) {
        lspDiagnostics.remove(file)
        notifyListeners()
    }

    fun clearAllLspDiagnostics() {
        lspDiagnostics.clear()
        notifyListeners()
    }

    fun onFileDeleted(file: File) {
        lspDiagnostics.remove(file)
        resolvedFileCache.clear()
        val toRemove = buildDiagnostics.filter { diag ->
            val resolved = resolveFile(diag.filePath, activeProjectRoot)
            resolved.absolutePath == file.absolutePath
        }
        buildDiagnostics.removeAll(toRemove.toSet())
        notifyListeners()
    }

    fun onFileRenamed(oldFile: File, newFile: File) {
        resolvedFileCache.clear()
        val existing = lspDiagnostics.remove(oldFile)
        if (existing != null) {
            lspDiagnostics[newFile] = existing
        }
        notifyListeners()
    }

    fun onProjectSwitched(newProjectRoot: File) {
        activeProjectRoot = newProjectRoot
        activeEditorFile = null
        hasBuildRun = false
        currentBuildState = BuildState.IDLE
        lastBuildSummary = null
        resolvedFileCache.clear()
        lspDiagnostics.clear()
        buildDiagnostics.clear()
        notifyListeners()
    }

    fun recordBuildDiagnostics(diagnostics: List<BuildDiagnostic>, projectRoot: File? = null) {
        hasBuildRun = true
        if (projectRoot != null) {
            activeProjectRoot = projectRoot
        }
        val cappedDiagnostics = if (diagnostics.size > MAX_BUILD_DIAGNOSTICS) {
            diagnostics.take(MAX_BUILD_DIAGNOSTICS)
        } else {
            diagnostics
        }
        val hasErrors = cappedDiagnostics.any { it.severity == BuildDiagnostic.Severity.ERROR }
        currentBuildState = if (hasErrors) BuildState.BUILD_FAILED else BuildState.BUILD_SUCCEEDED
        lastBuildSummary = if (hasErrors) {
            val grouped = com.tom.rv2ide.artificial.coding.StructuredDiagnosticCollector.groupCascadingDiagnostics(cappedDiagnostics)
            val rootCount = grouped.rootCauseDiagnostics.size
            val primaryFirst = grouped.rootCauseDiagnostics.firstOrNull()
            val primaryDesc = if (primaryFirst != null) {
                val fName = primaryFirst.filePath?.let { File(it).name } ?: "code"
                val lineDesc = if (primaryFirst.line != null && primaryFirst.line > 0) ":${primaryFirst.line}" else ""
                val cleanMsg = primaryFirst.message.lines().firstOrNull()?.trim()?.take(50) ?: ""
                " · Root: $fName$lineDesc ($cleanMsg)"
            } else ""
            if (grouped.secondaryDiagnostics.isNotEmpty()) {
                "Build failed: $rootCount primary error${if (rootCount > 1) "s" else ""} (${grouped.secondaryDiagnostics.size} cascading)$primaryDesc"
            } else {
                val errCount = cappedDiagnostics.count { it.severity == BuildDiagnostic.Severity.ERROR }
                "Build failed ($errCount error${if (errCount > 1) "s" else ""})$primaryDesc"
            }
        } else {
            "Build succeeded"
        }
        buildDiagnostics.clear()
        buildDiagnostics.addAll(cappedDiagnostics)
        notifyListeners()
    }

    fun recordBuildOutput(rawOutput: String, projectRoot: File? = null, stage: String = "BUILD") {
        hasBuildRun = true
        if (projectRoot != null) {
            activeProjectRoot = projectRoot
        }
        val parsed = StructuredDiagnosticCollector.parseBuildOutput(
            rawOutput = rawOutput,
            projectRoot = projectRoot ?: activeProjectRoot,
            defaultStage = stage
        )
        recordBuildDiagnostics(parsed, projectRoot)
    }

    fun clearBuildDiagnostics() {
        buildDiagnostics.clear()
        currentBuildState = BuildState.IDLE
        lastBuildSummary = null
        notifyListeners()
    }

    fun addListener(listener: () -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        val handler = mainHandler
        if (handler != null) {
            handler.removeCallbacks(debounceRunnable)
            handler.postDelayed(debounceRunnable, 150L)
        } else {
            debounceRunnable.run()
        }
    }

    /**
     * Backward-compatible default accessor returning file groups.
     */
    fun getAllProblemFileGroups(): List<ProblemFileGroup> {
        return getProblemGroups(ProblemGrouping.BY_FILE, ProblemSorting.BY_SEVERITY)
    }

    /**
     * Returns grouped problem items based on the selected grouping strategy and sorting preference.
     */
    fun getProblemGroups(
        grouping: ProblemGrouping = ProblemGrouping.BY_FILE,
        sorting: ProblemSorting = ProblemSorting.BY_SEVERITY
    ): List<ProblemFileGroup> {
        val root = activeProjectRoot

        // 1. Collect all diagnostics paired with their target file
        val allItems = mutableListOf<Pair<File, DiagnosticItem>>()
        val seenKeys = HashSet<String>()

        for ((file, items) in lspDiagnostics) {
            for (item in items) {
                allItems.add(file to item)
                seenKeys.add("${file.absolutePath}:${item.range.start.line}:${item.message.take(20).lowercase()}")
            }
        }

        for (diag in buildDiagnostics) {
            val targetFile = resolveFile(diag.filePath, root)
            val diagItem = convertBuildDiagnosticToItem(diag)
            val key = "${targetFile.absolutePath}:${diagItem.range.start.line}:${diagItem.message.take(20).lowercase()}"

            if (seenKeys.add(key)) {
                allItems.add(targetFile to diagItem)
            }
        }

        // 2. Group according to chosen grouping strategy
        val groupList: List<ProblemFileGroup> = when (grouping) {
            ProblemGrouping.BY_FILE -> {
                val byFile = LinkedHashMap<File, MutableList<DiagnosticItem>>()
                for ((file, item) in allItems) {
                    byFile.getOrPut(file) { mutableListOf() }.add(item)
                }

                byFile.map { (file, list) ->
                    sortDiagnosticsList(list, sorting)
                    val relPath = if (root != null && file.absolutePath.startsWith(root.absolutePath)) {
                        file.parentFile?.relativeToOrNull(root)?.path ?: file.parent ?: ""
                    } else {
                        file.parent ?: ""
                    }

                    ProblemFileGroup(
                        file = file,
                        fileName = file.name,
                        filePath = relPath,
                        isExpanded = true,
                        diagnostics = list,
                        groupKey = file.absolutePath
                    )
                }
            }

            ProblemGrouping.BY_SEVERITY -> {
                val errorList = mutableListOf<DiagnosticItem>()
                val warningList = mutableListOf<DiagnosticItem>()
                val infoList = mutableListOf<DiagnosticItem>()

                val dummyFile = File("[Project Scope]")
                for ((_, item) in allItems) {
                    when (item.severity) {
                        DiagnosticSeverity.ERROR -> errorList.add(item)
                        DiagnosticSeverity.WARNING -> warningList.add(item)
                        DiagnosticSeverity.INFO, DiagnosticSeverity.HINT -> infoList.add(item)
                    }
                }

                val result = mutableListOf<ProblemFileGroup>()
                if (errorList.isNotEmpty()) {
                    sortDiagnosticsList(errorList, sorting)
                    result.add(
                        ProblemFileGroup(
                            file = dummyFile,
                            fileName = "Errors (${errorList.size})",
                            filePath = "Project Errors",
                            isExpanded = true,
                            diagnostics = errorList,
                            groupKey = "SEVERITY_ERRORS"
                        )
                    )
                }
                if (warningList.isNotEmpty()) {
                    sortDiagnosticsList(warningList, sorting)
                    result.add(
                        ProblemFileGroup(
                            file = dummyFile,
                            fileName = "Warnings (${warningList.size})",
                            filePath = "Project Warnings",
                            isExpanded = true,
                            diagnostics = warningList,
                            groupKey = "SEVERITY_WARNINGS"
                        )
                    )
                }
                if (infoList.isNotEmpty()) {
                    sortDiagnosticsList(infoList, sorting)
                    result.add(
                        ProblemFileGroup(
                            file = dummyFile,
                            fileName = "Information & Hints (${infoList.size})",
                            filePath = "Informational messages",
                            isExpanded = false,
                            diagnostics = infoList,
                            groupKey = "SEVERITY_INFOS"
                        )
                    )
                }
                result
            }

            ProblemGrouping.BY_SOURCE -> {
                val bySource = LinkedHashMap<String, MutableList<DiagnosticItem>>()
                for ((_, item) in allItems) {
                    val src = item.source.ifBlank { "LSP" }
                    bySource.getOrPut(src) { mutableListOf() }.add(item)
                }

                bySource.map { (sourceName, list) ->
                    sortDiagnosticsList(list, sorting)
                    ProblemFileGroup(
                        file = File("[Source: $sourceName]"),
                        fileName = sourceName,
                        filePath = "Diagnostics from $sourceName",
                        isExpanded = true,
                        diagnostics = list,
                        groupKey = "SOURCE_$sourceName"
                    )
                }
            }
        }

        // 3. Sort outer groups
        return when (sorting) {
            ProblemSorting.BY_SEVERITY -> {
                groupList.sortedWith(
                    compareByDescending<ProblemFileGroup> { it.errorCount }
                        .thenByDescending { it.warningCount }
                        .thenBy { it.fileName }
                )
            }
            ProblemSorting.BY_FILE_NAME -> {
                groupList.sortedBy { it.fileName.lowercase() }
            }
            ProblemSorting.BY_LOCATION -> {
                groupList.sortedBy { it.filePath.lowercase() }
            }
            ProblemSorting.BY_MESSAGE -> {
                groupList.sortedBy { it.diagnostics.firstOrNull()?.message.orEmpty().lowercase() }
            }
        }
    }

    private fun sortDiagnosticsList(list: MutableList<DiagnosticItem>, sorting: ProblemSorting) {
        when (sorting) {
            ProblemSorting.BY_SEVERITY -> {
                list.sortWith(
                    compareBy<DiagnosticItem> { it.severity != DiagnosticSeverity.ERROR }
                        .thenBy { it.severity != DiagnosticSeverity.WARNING }
                        .thenBy { it.range.start.line }
                        .thenBy { it.range.start.column }
                )
            }
            ProblemSorting.BY_LOCATION -> {
                list.sortWith(
                    compareBy<DiagnosticItem> { it.range.start.line }
                        .thenBy { it.range.start.column }
                )
            }
            ProblemSorting.BY_MESSAGE -> {
                list.sortBy { it.message.lowercase() }
            }
            ProblemSorting.BY_FILE_NAME -> {
                list.sortWith(
                    compareBy<DiagnosticItem> { it.severity != DiagnosticSeverity.ERROR }
                        .thenBy { it.range.start.line }
                )
            }
        }
    }

    /**
     * Resolves a diagnostic file (which may be a relative path or partial string from build output)
     * against the active project root so that disk operations and editor jumps succeed.
     */
    fun resolveDiagnosticFile(file: File): File {
        if (file.name == "[Project Build]" || file.name == "[Project Scope]") {
            return file
        }
        val cached = resolvedFileCache[file.path]
        if (cached != null) {
            return cached
        }
        if (file.exists() && file.isFile) {
            resolvedFileCache[file.path] = file
            return file
        }
        val root = activeProjectRoot ?: try {
            com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir
        } catch (_: Throwable) {
            null
        } ?: try {
            com.tom.rv2ide.preferences.internal.GeneralPreferences.lastOpenedProject?.let { File(it) }
        } catch (_: Throwable) {
            null
        }

        if (root != null && root.exists()) {
            val candidate = File(root, file.path)
            if (candidate.exists()) {
                resolvedFileCache[file.path] = candidate
                return candidate
            }

            val cleanPath = file.path.removePrefix(":").removePrefix("/").removePrefix("\\")
            val candidate2 = File(root, cleanPath)
            if (candidate2.exists()) {
                resolvedFileCache[file.path] = candidate2
                return candidate2
            }

            val segments = cleanPath.split('/', '\\').filter { it.isNotBlank() }
            if (segments.isNotEmpty()) {
                val candidate3 = root.resolve(segments.joinToString(File.separator))
                if (candidate3.exists()) {
                    resolvedFileCache[file.path] = candidate3
                    return candidate3
                }

                try {
                    val fileName = file.name
                    val matches = root.walkTopDown()
                        .maxDepth(10)
                        .filter { it.isFile && it.name == fileName }
                        .take(5)
                        .toList()
                    if (matches.size == 1) {
                        val match = matches.first()
                        resolvedFileCache[file.path] = match
                        return match
                    } else if (matches.size > 1) {
                        val normClean = cleanPath.replace('\\', '/')
                        val bestMatch = matches.firstOrNull { it.absolutePath.replace('\\', '/').endsWith(normClean) }
                        val selected = bestMatch ?: matches.first()
                        resolvedFileCache[file.path] = selected
                        return selected
                    }
                } catch (_: Throwable) {}
            }
        }
        resolvedFileCache[file.path] = file
        return file
    }

    private fun resolveFile(filePath: String?, root: File?): File {
        if (filePath.isNullOrBlank()) {
            return root?.let { File(it, "[Project Build]") } ?: File("[Project Build]")
        }
        val f = File(filePath)
        return resolveDiagnosticFile(f)
    }

    private fun convertBuildDiagnosticToItem(diag: BuildDiagnostic): DiagnosticItem {
        val startLine = (diag.line ?: 1) - 1
        val startCol = (diag.column ?: 1) - 1
        val range = Range(
            Position(startLine.coerceAtLeast(0), startCol.coerceAtLeast(0)),
            Position(startLine.coerceAtLeast(0), (startCol + 1).coerceAtLeast(1))
        )

        val severity = when (diag.severity) {
            BuildDiagnostic.Severity.ERROR -> DiagnosticSeverity.ERROR
            BuildDiagnostic.Severity.WARNING -> DiagnosticSeverity.WARNING
            BuildDiagnostic.Severity.INFO -> DiagnosticSeverity.INFO
        }

        val source = diag.stage.ifBlank { "BUILD" }
        return DiagnosticItem(
            message = diag.message,
            code = diag.stage,
            range = range,
            source = source,
            severity = severity
        )
    }

    private fun extractSnippet(resolvedFile: File, line: Int): String {
        if (!resolvedFile.exists() || !resolvedFile.isFile) return ""
        return try {
            val start = maxOf(1, line - 4)
            val end = line + 4
            val extractedLines = mutableListOf<Pair<Int, String>>()
            resolvedFile.bufferedReader().use { reader ->
                var currentLineNum = 1
                while (currentLineNum <= end) {
                    val currentLine = reader.readLine() ?: break
                    if (currentLineNum >= start) {
                        extractedLines.add(currentLineNum to currentLine)
                    }
                    currentLineNum++
                }
            }
            if (extractedLines.isNotEmpty()) {
                buildString {
                    appendLine("```${resolvedFile.extension}")
                    for ((lineNum, content) in extractedLines) {
                        val mark = if (lineNum == line) ">" else " "
                        appendLine("%s %4d | %s".format(mark, lineNum, content))
                    }
                    appendLine("```")
                }
            } else ""
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Builds a structured, focused context prompt for autonomous AI repair.
     */
    fun buildAiFixPrompt(diagnostic: DiagnosticItem, file: File): String {
        val resolvedFile = resolveDiagnosticFile(file)
        val isProjectBuild = resolvedFile.name == "[Project Build]"
        val line = (diagnostic.range.start.line + 1).coerceAtLeast(1)
        val col = (diagnostic.range.start.column + 1).coerceAtLeast(1)
        val sev = diagnostic.severity.name
        val src = diagnostic.source.ifBlank { "COMPILER" }
        val filePath = resolvedFile.path

        val snippet = if (!isProjectBuild) extractSnippet(resolvedFile, line) else ""

        return buildString {
            appendLine("Please fix the following $sev in the project:")
            appendLine("- **File**: `$filePath`")
            if (!isProjectBuild) {
                appendLine("- **Location**: Line $line, Column $col")
            }
            appendLine("- **Severity**: $sev")
            appendLine("- **Source**: $src")
            appendLine("- **Message**: ${diagnostic.message}")
            if (snippet.isNotBlank()) {
                appendLine()
                appendLine("Source Context:")
                appendLine(snippet)
            } else if (isProjectBuild) {
                val recentErrors = buildDiagnostics.filter { it.severity == BuildDiagnostic.Severity.ERROR }
                if (recentErrors.isNotEmpty()) {
                    appendLine()
                    appendLine("Recent Build Diagnostic Details:")
                    recentErrors.take(5).forEach { err ->
                        appendLine("- [${err.stage}] ${err.filePath?.let { "$it:${err.line}: " } ?: ""}${err.message}")
                    }
                }
            }
            val effectiveRoot = resolveEffectiveProjectRoot()
            val logCtx = com.tom.rv2ide.utils.BuildLogErrorExtractor.buildFixWithAiLogContext(effectiveRoot)
            if (logCtx.isNotBlank()) {
                append(logCtx)
            }
            appendLine("Please inspect the code, modify the file safely to resolve this error, and verify that the fix compiles properly.")
        }
    }

    /**
     * Builds a structured context prompt for autonomous AI repair of all errors in a file or build group.
     */
    fun buildAiBatchFixPrompt(diagnostics: List<DiagnosticItem>, file: File): String {
        val resolvedFile = resolveDiagnosticFile(file)
        val isProjectBuild = resolvedFile.name == "[Project Build]"
        val filePath = resolvedFile.path
        val errorCount = diagnostics.count { it.severity == DiagnosticSeverity.ERROR }
        val warningCount = diagnostics.count { it.severity == DiagnosticSeverity.WARNING }

        return buildString {
            if (isProjectBuild) {
                appendLine("Please resolve the following $errorCount build error(s) in the project build:")
            } else {
                appendLine("Please fix all $errorCount error(s) and $warningCount warning(s) in `$filePath` at once:")
                appendLine("- **Target File**: `$filePath`")
            }
            appendLine()
            diagnostics.forEachIndexed { index, diag ->
                val line = (diag.range.start.line + 1).coerceAtLeast(1)
                val col = (diag.range.start.column + 1).coerceAtLeast(1)
                val sev = diag.severity.name
                val src = diag.source.ifBlank { "COMPILER" }
                appendLine("### Error ${index + 1}: [$sev] (Line $line, Col $col)")
                appendLine("- **Source**: $src")
                appendLine("- **Message**: ${diag.message}")
                if (!isProjectBuild) {
                    val snippet = extractSnippet(resolvedFile, line)
                    if (snippet.isNotBlank()) {
                        appendLine("Context:")
                        appendLine(snippet)
                    }
                }
                appendLine()
            }
            val effectiveRoot = resolveEffectiveProjectRoot()
            val logCtx = com.tom.rv2ide.utils.BuildLogErrorExtractor.buildFixWithAiLogContext(effectiveRoot)
            if (logCtx.isNotBlank()) {
                append(logCtx)
            }
            appendLine("CRITICAL INSTRUCTION:")
            if (isProjectBuild) {
                appendLine("Analyze the above project build issues, resolve the root cause across the build configuration or affected source files, and ensure the build succeeds.")
            } else {
                appendLine("Carefully inspect all the reported issues in `$filePath`. Resolve all of them cleanly together in this file (and related files if needed) without introducing new errors. Make sure the code compiles cleanly.")
            }
        }
    }

    private fun resolveEffectiveProjectRoot(): File? {
        return activeProjectRoot ?: try {
            com.tom.rv2ide.projects.IProjectManager.getInstance()?.projectDir
        } catch (_: Throwable) {
            null
        } ?: try {
            com.tom.rv2ide.preferences.internal.GeneralPreferences.lastOpenedProject?.let { File(it) }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Builds a structured explanation prompt so AI can deeply explain the error cause,
     * mechanics, and suggested resolution without modifying code immediately.
     */
    fun buildAiExplainPrompt(diagnostic: DiagnosticItem, file: File): String {
        val resolvedFile = resolveDiagnosticFile(file)
        val line = (diagnostic.range.start.line + 1).coerceAtLeast(1)
        val col = (diagnostic.range.start.column + 1).coerceAtLeast(1)
        val sev = diagnostic.severity.name
        val src = diagnostic.source.ifBlank { "COMPILER" }
        val filePath = resolvedFile.path

        val snippet = extractSnippet(resolvedFile, line)

        return buildString {
            appendLine("Please explain the following diagnostic error in depth:")
            appendLine("- **File**: `$filePath`")
            appendLine("- **Location**: Line $line, Column $col")
            appendLine("- **Severity**: $sev")
            appendLine("- **Source**: $src")
            appendLine("- **Message**: ${diagnostic.message}")
            if (snippet.isNotBlank()) {
                appendLine()
                appendLine("Code Snippet:")
                appendLine(snippet)
            }
            appendLine("CRITICAL INSTRUCTION FOR AI:")
            appendLine("DO NOT execute any tool calls or modify files on disk. ONLY explain what this error means, its root cause, and how to fix it.")
            appendLine()
            appendLine("Please provide a clear and thorough explanation:")
            appendLine("1. Why this error or warning is occurring.")
            appendLine("2. The underlying language/build system concept.")
            appendLine("3. Step-by-step instructions or alternatives to fix it properly without making hasty edits.")
        }
    }

    /**
     * Formats all real-time project problems and build diagnostics into a structured text report
     * so autonomous AI agents have full direct visibility into active project errors and warnings.
     */
    fun formatDiagnosticsForAgent(): String {
        val groups = getAllProblemFileGroups()
        val effectiveRoot = resolveEffectiveProjectRoot()
        val logCtx = com.tom.rv2ide.utils.BuildLogErrorExtractor.buildFixWithAiLogContext(effectiveRoot)
        if (groups.isEmpty()) {
            return buildString {
                append(
                    if (hasBuildRun) {
                        "No errors or warnings currently detected in the active project."
                    } else {
                        "No project diagnostics available yet (build has not been executed and no active LSP diagnostics)."
                    }
                )
                if (logCtx.isNotBlank()) {
                    appendLine()
                    append(logCtx.trim())
                }
            }.trim()
        }

        val totalErrors = groups.sumOf { it.errorCount }
        val totalWarnings = groups.sumOf { it.warningCount }

        return buildString {
            appendLine("Project Problems & Diagnostics Report:")
            appendLine("Found $totalErrors error(s) and $totalWarnings warning(s) across ${groups.size} file(s):")
            appendLine()
            for (group in groups) {
                val relPath = if (group.file.name == "[Project Build]") "[Project Build]" else group.file.path
                appendLine("File: $relPath (${group.errorCount} error(s), ${group.warningCount} warning(s)):")
                for (item in group.diagnostics) {
                    val sevStr = when (item.severity) {
                        DiagnosticSeverity.ERROR -> "ERROR"
                        DiagnosticSeverity.WARNING -> "WARNING"
                        DiagnosticSeverity.INFO -> "INFO"
                        DiagnosticSeverity.HINT -> "HINT"
                    }
                    val loc = if (item.range.start.line > 0 || item.range.start.column > 0) {
                        "[Line ${item.range.start.line + 1}, Col ${item.range.start.column + 1}] "
                    } else ""
                    val source = if (!item.source.isNullOrBlank()) "[${item.source}] " else ""
                    appendLine("  • $loc$source$sevStr: ${item.message}")
                }
                appendLine()
            }
            val nativeHints = buildNativeJniAndAbiHints(activeProjectRoot, groups.flatMap { it.diagnostics }.joinToString("\n") { it.message })
            if (nativeHints.isNotEmpty()) {
                appendLine("Native JNI / ABI Hints:")
                nativeHints.forEach { appendLine("  • $it") }
            }
            if (logCtx.isNotBlank()) {
                appendLine()
                append(logCtx.trim())
            }
        }
    }

    /**
     * Inspects native linker errors (`ld.lld: error: undefined symbol:` / `undefined reference to`)
     * and compares `build.gradle` `abiFilters` vs `Application.mk` `APP_ABI` to emit actionable hints.
     */
    fun buildNativeJniAndAbiHints(projectRoot: File?, rawDiagnosticText: String): List<String> {
        val root = projectRoot?.takeIf { it.exists() && it.isDirectory } ?: return emptyList()
        val hints = LinkedHashSet<String>()

        // 1. Check undefined symbol(s) against jni/ / cpp/ sources & Android.mk LOCAL_SRC_FILES
        val undefinedRegex = Regex(
            """(?:ld\.lld:\s*error:\s*undefined\s+symbol:|undefined\s+reference\s+to\s+['"`]?)([^\n\r'"`]+?)['"`]?(?:\s|$)""",
            RegexOption.IGNORE_CASE
        )
        val undefinedSymbols = undefinedRegex.findAll(rawDiagnosticText)
            .mapNotNull { m ->
                val rawSym = m.groupValues[1].trim()
                // Strip C++ signature parens/const or namespace qualifiers to extract core symbol name
                val beforeParen = rawSym.substringBefore('(').trim()
                val core = beforeParen.substringAfterLast("::").substringAfterLast(' ').trim()
                core.takeIf { it.length >= 2 && it.all { ch -> ch.isLetterOrDigit() || ch == '_' } }
            }
            .distinct()
            .take(5)
            .toList()

        if (undefinedSymbols.isNotEmpty()) {
            val androidMk = listOf(
                File(root, "app/src/main/jni/Android.mk"),
                File(root, "app/src/main/cpp/Android.mk"),
                File(root, "src/main/jni/Android.mk"),
                File(root, "src/main/cpp/Android.mk"),
                File(root, "jni/Android.mk"),
                File(root, "cpp/Android.mk")
            ).firstOrNull { it.isFile }

            val srcDirs = listOfNotNull(
                androidMk?.parentFile,
                File(root, "app/src/main/jni").takeIf { it.isDirectory },
                File(root, "app/src/main/cpp").takeIf { it.isDirectory },
                File(root, "src/main/jni").takeIf { it.isDirectory },
                File(root, "src/main/cpp").takeIf { it.isDirectory },
                File(root, "jni").takeIf { it.isDirectory },
                File(root, "cpp").takeIf { it.isDirectory }
            ).distinctBy { it.absolutePath }

            val localSrcEntries = if (androidMk != null) {
                parseAndroidMkLocalSrcFiles(androidMk)
            } else emptySet()

            if (androidMk != null && srcDirs.isNotEmpty()) {
                val nativeExts = setOf("c", "cpp", "cc", "cxx")
                val sourceFiles = srcDirs.flatMap { dir ->
                    dir.walkTopDown()
                        .maxDepth(5)
                        .onEnter { d -> d.name != "build" && d.name != ".cxx" && d.name != ".git" }
                        .filter { it.isFile && it.extension.lowercase() in nativeExts }
                        .toList()
                }.distinctBy { it.absolutePath }

                for (sym in undefinedSymbols) {
                    val defRegex = Regex("""(?m)\b${Regex.escape(sym)}\s*\(""")
                    val definingFile = sourceFiles.firstOrNull { f ->
                        try {
                            val txt = f.readText(Charsets.UTF_8)
                            defRegex.containsMatchIn(txt)
                        } catch (_: Throwable) {
                            false
                        }
                    }
                    if (definingFile != null) {
                        val relToMk = try {
                            definingFile.relativeTo(androidMk.parentFile ?: root).path.replace('\\', '/')
                        } catch (_: Throwable) {
                            definingFile.name
                        }
                        val relToRoot = try {
                            definingFile.relativeTo(root).path.replace('\\', '/')
                        } catch (_: Throwable) {
                            definingFile.name
                        }
                        val isListed = localSrcEntries.any { listed ->
                            val norm = listed.replace('\\', '/').trimStart('/', '.')
                            norm == relToMk || norm.endsWith("/$relToMk") || File(norm).name == definingFile.name
                        }
                        if (!isListed) {
                            hints.add("[JNI Hint] Symbol '$sym' is defined in $relToRoot, which is NOT listed in Android.mk LOCAL_SRC_FILES.")
                        }
                    }
                }
            }
        }

        // 2. Compare build.gradle(.kts) abiFilters vs Application.mk APP_ABI
        val gradleFile = listOf(
            File(root, "app/build.gradle"),
            File(root, "app/build.gradle.kts"),
            File(root, "build.gradle"),
            File(root, "build.gradle.kts")
        ).firstOrNull { it.isFile }
        val appMkFile = listOf(
            File(root, "app/src/main/jni/Application.mk"),
            File(root, "app/src/main/cpp/Application.mk"),
            File(root, "src/main/jni/Application.mk"),
            File(root, "src/main/cpp/Application.mk"),
            File(root, "jni/Application.mk"),
            File(root, "cpp/Application.mk")
        ).firstOrNull { it.isFile }

        if (gradleFile != null && appMkFile != null) {
            val gradleAbis = parseGradleAbiFilters(gradleFile)
            val mkAbis = parseApplicationMkAppAbi(appMkFile)
            if (gradleAbis.isNotEmpty() && mkAbis.isNotEmpty() && "all" !in mkAbis && gradleAbis != mkAbis) {
                hints.add(
                    "[ABI Mismatch Hint] ${gradleFile.name} abiFilters (${gradleAbis.sorted().joinToString(", ")}) " +
                        "diverges from Application.mk APP_ABI (${mkAbis.sorted().joinToString(", ")})."
                )
            }
        }

        return hints.toList()
    }

    private fun parseAndroidMkLocalSrcFiles(androidMk: File): Set<String> {
        return try {
            val raw = androidMk.readText(Charsets.UTF_8)
            val unfolded = raw.replace(Regex("""\\\r?\n"""), " ")
            val out = LinkedHashSet<String>()
            val regex = Regex("""(?m)^\s*LOCAL_SRC_FILES\s*[:+]?=\s*(.+)$""")
            for (m in regex.findAll(unfolded)) {
                m.groupValues[1].trim().split(Regex("""\s+""")).forEach { tok ->
                    val clean = tok.trim()
                    if (clean.isNotEmpty() && !clean.startsWith("$(")) {
                        out.add(clean)
                    }
                }
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun parseGradleAbiFilters(gradleFile: File): Set<String> {
        return try {
            val text = gradleFile.readText(Charsets.UTF_8)
            val out = LinkedHashSet<String>()
            val knownAbis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            val abiBlockRegex = Regex("""abiFilters(?:\.addAll)?\s*\(([^)]+)\)|abiFilters\s+([^\n\r]+)""")
            for (m in abiBlockRegex.findAll(text)) {
                val segment = (m.groupValues[1].ifBlank { m.groupValues[2] })
                Regex("""["']([a-zA-Z0-9_-]+)["']""").findAll(segment).forEach { q ->
                    val abi = q.groupValues[1]
                    if (abi in knownAbis) out.add(abi)
                }
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    private fun parseApplicationMkAppAbi(appMk: File): Set<String> {
        return try {
            val unfolded = appMk.readText(Charsets.UTF_8).replace(Regex("""\\\r?\n"""), " ")
            val out = LinkedHashSet<String>()
            val regex = Regex("""(?m)^\s*APP_ABI\s*[:+]?=\s*(.+)$""")
            for (m in regex.findAll(unfolded)) {
                m.groupValues[1].substringBefore('#').trim().split(Regex("""\s+""")).forEach { tok ->
                    val clean = tok.trim()
                    if (clean.isNotEmpty()) out.add(clean)
                }
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }
}
