package com.tom.rv2ide.artificial.tools

import com.tom.rv2ide.artificial.coding.AcsRepoMap
import com.tom.rv2ide.artificial.coding.ProjectDependencyInspector
import com.tom.rv2ide.artificial.coding.ReferenceCategory
import com.tom.rv2ide.artificial.coding.SymbolKind
import com.tom.rv2ide.artificial.transport.StreamEvent
import com.tom.rv2ide.artificial.transport.ToolCall
import com.tom.rv2ide.artificial.transport.ToolExecutionStatus
import com.tom.rv2ide.artificial.transport.ToolResultMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Cohesive search, directory listing, outline, symbol-lookup, and Turn-1 Mini RepoMap tools
 * extracted from [ToolOrchestrator] (and shared with [com.tom.rv2ide.artificial.agents.UniversalProviderAgent]).
 */
internal object ProjectSearchAndRepoMapTools {

    private data class CachedMiniRepoMap(
        val rootLastModified: Long,
        val generatedAtMs: Long,
        val content: String
    )

    private val miniRepoMapCache = ConcurrentHashMap<String, CachedMiniRepoMap>()

    private val IGNORED_DIRS = setOf(
        "build", ".gradle", ".git", ".cxx", ".externalNativeBuild",
        "obj", "libs", "intermediates", "node_modules", ".idea", "captures"
    )
    private val SEARCH_IGNORED_DIRS = setOf(
        "build", ".gradle", ".git", ".cxx", ".externalNativeBuild",
        "obj", "intermediates", ".idea", "node_modules", "captures"
    )
    private val BINARY_EXTS = setOf(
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
                .onEnter { dir -> dir == projectDir || dir.name !in IGNORED_DIRS }
                .forEach { file ->
                    if (!file.isFile) return@forEach
                    val ext = file.extension.lowercase()
                    if (ext in BINARY_EXTS) return@forEach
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

    suspend fun fastPrunedSearchProject(
        root: File,
        query: String,
        fileExtension: String? = null,
        maxMatches: Int = 50
    ): List<ProjectDependencyInspector.SearchMatch> = coroutineScope {
        val maxFileSizeBytes = 512L * 1024L
        val extFilter = fileExtension?.trim()?.trimStart('.')?.lowercase()?.takeIf { it.isNotEmpty() }
        val queryLower = query.lowercase()

        val candidates = mutableListOf<File>()
        try {
            root.walkTopDown()
                .onEnter { dir -> dir.name !in SEARCH_IGNORED_DIRS }
                .forEach { file ->
                    if (!file.isFile) return@forEach
                    if (file.length() > maxFileSizeBytes || file.length() == 0L) return@forEach
                    val ext = file.extension.lowercase()
                    if (ext in BINARY_EXTS) return@forEach
                    if (extFilter != null && ext != extFilter) return@forEach
                    candidates.add(file)
                }
        } catch (_: Throwable) {}

        if (candidates.isEmpty()) return@coroutineScope emptyList()

        val matchCount = AtomicInteger(0)
        val collected = Collections.synchronizedList(mutableListOf<ProjectDependencyInspector.SearchMatch>())
        val semaphore = Semaphore(4)

        candidates.chunked(24).map { batch ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    for (file in batch) {
                        if (matchCount.get() >= maxMatches) break
                        val relPath = file.relativeToOrNull(root)?.path?.replace('\\', '/') ?: file.name
                        try {
                            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                                var lineNum = 1
                                for (line in lines) {
                                    if (matchCount.get() >= maxMatches) break
                                    if (line.lowercase().contains(queryLower)) {
                                        if (matchCount.incrementAndGet() <= maxMatches) {
                                            collected.add(
                                                ProjectDependencyInspector.SearchMatch(
                                                    relativePath = relPath,
                                                    lineNumber = lineNum,
                                                    lineContent = line.trim()
                                                )
                                            )
                                        } else {
                                            break
                                        }
                                    }
                                    lineNum++
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }
            }
        }.forEach { it.await() }

        collected.take(maxMatches)
    }

    fun executeListDirectory(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val subDir = args.optString("subDirectory", args.optString("path", "")).takeIf { it.isNotBlank() }
        val limit = if (args.has("limit")) args.optInt("limit", 120) else 120
        onEvent(StreamEvent.StatusUpdate("Listing directory entries in ${subDir ?: root.name}..."))
        val files = ProjectDependencyInspector.listDirectory(root, subDir, limit)
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = if (files.isEmpty()) "No files or subdirectories found in '${subDir ?: "."}'." else "Directory contents (${files.size} items):\n" + files.joinToString("\n"),
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeInspectFileInfo(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val targetPath = args.optString("filePath", args.optString("path", "")).trim()
        if (targetPath.isEmpty()) return invalidArgError(toolCall, "Error: 'filePath' parameter is required.")
        onEvent(StreamEvent.StatusUpdate("Inspecting $targetPath..."))
        val info = ProjectDependencyInspector.inspectFileInfo(root, targetPath)
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = info,
            isError = info.startsWith("Error:"),
            status = if (info.startsWith("Error:")) ToolExecutionStatus.EXECUTION_FAILURE else ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    suspend fun executeSearchProject(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val query = args.optString("query", "").trim()
        val ext = args.optString("fileExtension", "").takeIf { it.isNotBlank() }
        if (query.isEmpty()) return invalidArgError(toolCall, "Error: 'query' parameter is required.")
        onEvent(StreamEvent.StatusUpdate("Searching project for '$query'..."))
        val maxMatches = 50
        val matches = fastPrunedSearchProject(root, query, ext, maxMatches)
        val summaryLines = matches.map {
            val truncatedContent = if (it.lineContent.length > 160) it.lineContent.take(160) + "..." else it.lineContent
            "${it.relativePath}:${it.lineNumber}: $truncatedContent"
        }
        val truncationSuffix = if (matches.size >= maxMatches) {
            "\n... (capped at $maxMatches matches. Refine your query or specify fileExtension)"
        } else ""
        val summary = summaryLines.joinToString("\n") + truncationSuffix
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = if (matches.isEmpty()) "No matches found for '$query'." else "Found ${matches.size} match(es):\n$summary",
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeInspectSymbolUsages(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val symbol = args.optString("symbol", "").trim()
        if (symbol.isEmpty()) return invalidArgError(toolCall, "Error: 'symbol' parameter is required.")
        onEvent(StreamEvent.StatusUpdate("Finding usages of '$symbol'..."))
        val usages = ProjectDependencyInspector.inspectSymbolUsages(root, symbol)
        return ToolResultMessage(
            toolCallId = toolCall.id,
            toolName = toolCall.name,
            content = if (usages.isEmpty()) "No usages found for '$symbol'." else usages.joinToString("\n") { "${it.relativePath}:${it.lineNumber}: ${it.lineContent}" },
            isError = false,
            status = ToolExecutionStatus.SUCCESS,
            executionStarted = true,
            mutationOccurred = false
        )
    }

    fun executeFindSymbolDefinition(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val symbol = args.optString("symbol", "").trim()
        if (symbol.isEmpty()) return invalidArgError(toolCall, "Error: 'symbol' parameter is required.")
        val targetKind = when (args.optString("kind", "").trim().lowercase()) {
            "class" -> SymbolKind.CLASS
            "interface" -> SymbolKind.INTERFACE
            "struct" -> SymbolKind.STRUCT
            "enum" -> SymbolKind.ENUM
            "func", "function", "method" -> SymbolKind.FUNCTION
            "macro", "define" -> SymbolKind.MACRO
            else -> null
        }
        val exactMatch = args.optBoolean("exactMatch", true)
        onEvent(StreamEvent.StatusUpdate("Resolving definition of symbol '$symbol'..."))
        val defs = AcsRepoMap.findSymbolDefinitions(root, symbol, targetKind, exactMatch)
        val content = if (defs.isEmpty()) {
            "No definitions found for symbol '$symbol' in project."
        } else {
            buildString {
                appendLine("Found ${defs.size} definition(s) for symbol '$symbol':")
                for ((relPath, sym) in defs) {
                    val sig = sym.signature ?: sym.name
                    val qInfo = if (sym.qualifiedName != null && sym.qualifiedName != sym.name) " [qualified: ${sym.qualifiedName}]" else ""
                    val scopeInfo = if (sym.enclosingScope != null) " (scope: ${sym.enclosingScope})" else ""
                    val spanInfo = if (sym.endLine > sym.line) " L${sym.line}-L${sym.endLine}" else " L${sym.line}"
                    appendLine("- $relPath:$spanInfo [${sym.kind.label}]$scopeInfo$qInfo $sig")
                }
            }.trim()
        }
        return ToolResultMessage(toolCall.id, toolCall.name, content, false, ToolExecutionStatus.SUCCESS, true, false)
    }

    fun executeFindSymbolReferences(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val symbol = args.optString("symbol", "").trim()
        if (symbol.isEmpty()) return invalidArgError(toolCall, "Error: 'symbol' parameter is required.")
        val fileHint = args.optString("fileHint", "").takeIf { it.isNotBlank() }
        val limit = if (args.has("limit")) args.optInt("limit", 50) else 50
        onEvent(StreamEvent.StatusUpdate("Finding references and usages of '$symbol'..."))
        val refs = AcsRepoMap.findSymbolReferences(root, symbol, fileHint, limit)
        val content = if (refs.isEmpty()) {
            "No references or usages found for symbol '$symbol'."
        } else {
            val defs = refs.filter { it.category == ReferenceCategory.DEFINITION }
            val activeCalls = refs.filter { it.category == ReferenceCategory.ACTIVE_REFERENCE }
            val comments = refs.filter { it.category == ReferenceCategory.COMMENT }
            val stringLiterals = refs.filter { it.category == ReferenceCategory.STRING_LITERAL }
            buildString {
                appendLine("Found ${refs.size} reference(s) for symbol '$symbol' (${defs.size} definitions, ${activeCalls.size} active usages/call-sites, ${comments.size} inactive/commented, ${stringLiterals.size} in strings):")
                if (defs.isNotEmpty()) {
                    appendLine("\n--- Definitions ---")
                    for (d in defs) {
                        val scopeDesc = d.enclosingScope?.let { " (in scope $it)" }.orEmpty()
                        val kindDesc = d.symbolKind?.let { " [${it.label}]" }.orEmpty()
                        appendLine("- [DEF] ${d.relativePath}:${d.line}:${d.column}$scopeDesc$kindDesc ${d.lineContent}")
                    }
                }
                if (activeCalls.isNotEmpty()) {
                    appendLine("\n--- Usages / Call Sites ---")
                    for (c in activeCalls) {
                        val scopeDesc = c.enclosingScope?.let { " (in scope $it)" }.orEmpty()
                        appendLine("- [CALL] ${c.relativePath}:${c.line}:${c.column}$scopeDesc: ${c.lineContent}")
                    }
                }
                if (comments.isNotEmpty()) {
                    appendLine("\n--- Commented Occurrences (Inactive) ---")
                    for (c in comments) {
                        val scopeDesc = c.enclosingScope?.let { " (in scope $it)" }.orEmpty()
                        appendLine("- [COMMENT] ${c.relativePath}:${c.line}:${c.column}$scopeDesc: ${c.lineContent}")
                    }
                }
                if (stringLiterals.isNotEmpty()) {
                    appendLine("\n--- String Literals / Names ---")
                    for (s in stringLiterals) {
                        val scopeDesc = s.enclosingScope?.let { " (in scope $it)" }.orEmpty()
                        appendLine("- [STRING] ${s.relativePath}:${s.line}:${s.column}$scopeDesc: ${s.lineContent}")
                    }
                }
            }.trim()
        }
        return ToolResultMessage(toolCall.id, toolCall.name, content, false, ToolExecutionStatus.SUCCESS, true, false)
    }

    fun executeGetFileOutline(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        filesInspectedTracker: MutableSet<String>?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val rawPath = args.optString("filePath", "").ifBlank {
            args.optString("path", "").ifBlank { args.optString("file", "") }
        }.trim()
        if (rawPath.isEmpty()) return invalidArgError(toolCall, "Error: 'filePath' parameter is required.")
        val candidateFile = File(rawPath).let { if (it.isAbsolute) it else File(root, rawPath) }
        val resolvedFile = if (candidateFile.exists() && candidateFile.isFile) {
            candidateFile
        } else {
            val cleanRel = rawPath.replace('\\', '/').trimStart('/')
            root.walkTopDown().maxDepth(6).firstOrNull {
                it.isFile && (it.name == File(rawPath).name || it.relativeToOrNull(root)?.path?.replace('\\', '/') == cleanRel)
            }
        }
        if (resolvedFile == null || !resolvedFile.exists() || !resolvedFile.isFile) {
            return ToolResultMessage(
                toolCall.id, toolCall.name, "Error: File not found: '$rawPath'",
                true, ToolExecutionStatus.EXECUTION_FAILURE, false, false
            )
        }
        val relPath = resolvedFile.relativeToOrNull(root)?.path?.replace('\\', '/') ?: resolvedFile.name
        filesInspectedTracker?.add(relPath)
        onEvent(StreamEvent.StatusUpdate("Generating symbol outline for '$relPath'..."))
        val outline = AcsRepoMap.getFileOutline(root, resolvedFile)
        val content = if (outline.isEmpty()) {
            "No declarations or symbols found in file: $relPath"
        } else {
            buildString {
                appendLine("=== SYMBOL OUTLINE: $relPath (${outline.size} symbols) ===")
                for (sym in outline) {
                    val sig = sym.signature ?: sym.name
                    val span = if (sym.endLine > sym.line) "L${sym.line}-L${sym.endLine}" else "L${sym.line}"
                    val scopeInfo = sym.enclosingScope?.let { " (in $it)" }.orEmpty()
                    appendLine("$span: [${sym.kind.label}]$scopeInfo $sig")
                }
            }.trim()
        }
        return ToolResultMessage(toolCall.id, toolCall.name, content, false, ToolExecutionStatus.SUCCESS, true, false)
    }

    fun executeGetTypeHierarchy(
        toolCall: ToolCall,
        args: JSONObject,
        root: File?,
        onEvent: (StreamEvent) -> Unit
    ): ToolResultMessage {
        if (root == null || !root.exists()) return noProjectError(toolCall)
        val typeName = args.optString("typeName", "").ifBlank {
            args.optString("type", "").ifBlank {
                args.optString("class", "").ifBlank { args.optString("name", "") }
            }
        }.trim()
        if (typeName.isEmpty()) return invalidArgError(toolCall, "Error: 'typeName' parameter is required.")
        onEvent(StreamEvent.StatusUpdate("Analyzing type hierarchy for '$typeName'..."))
        val hierarchy = AcsRepoMap.getTypeHierarchy(root, typeName)
        val content = if (hierarchy == null) {
            "No type declaration or inheritance hierarchy found for '$typeName' in project."
        } else {
            buildString {
                appendLine("=== TYPE HIERARCHY: ${hierarchy.typeName} [${hierarchy.kind.label}] ===")
                if (hierarchy.relativePath.isNotBlank()) appendLine("Declared at: ${hierarchy.relativePath}")
                if (hierarchy.superTypes.isNotEmpty()) {
                    appendLine("\n--- Supertypes (Base Classes & Interfaces) ---")
                    hierarchy.superTypes.forEach { appendLine("- $it") }
                } else {
                    appendLine("\n--- Supertypes ---")
                    appendLine("(None declared or implicit root object)")
                }
                if (hierarchy.subTypes.isNotEmpty()) {
                    appendLine("\n--- Subtypes & Implementers in Project (${hierarchy.subTypes.size}) ---")
                    hierarchy.subTypes.forEach { appendLine("- $it") }
                } else {
                    appendLine("\n--- Subtypes in Project ---")
                    appendLine("(No direct subclasses or implementers found)")
                }
                if (hierarchy.overrides.isNotEmpty()) {
                    appendLine("\n--- Method Overrides (${hierarchy.overrides.size}) ---")
                    hierarchy.overrides.forEach { ov ->
                        appendLine("- ${ov.relativePath}:${ov.line} (in ${ov.enclosingType}): ${ov.signature ?: ov.methodName}")
                    }
                }
            }.trim()
        }
        return ToolResultMessage(toolCall.id, toolCall.name, content, false, ToolExecutionStatus.SUCCESS, true, false)
    }

    private fun noProjectError(toolCall: ToolCall) = ToolResultMessage(
        toolCallId = toolCall.id,
        toolName = toolCall.name,
        content = "Error: No project open in editor.",
        isError = true,
        status = ToolExecutionStatus.EXECUTION_FAILURE,
        executionStarted = false,
        mutationOccurred = false
    )

    private fun invalidArgError(toolCall: ToolCall, msg: String) = ToolResultMessage(
        toolCallId = toolCall.id,
        toolName = toolCall.name,
        content = msg,
        isError = true,
        status = ToolExecutionStatus.INVALID_ARGUMENTS,
        executionStarted = false,
        mutationOccurred = false
    )
}
