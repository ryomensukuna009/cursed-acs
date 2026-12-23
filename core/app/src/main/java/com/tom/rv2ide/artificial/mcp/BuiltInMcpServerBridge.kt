package com.tom.rv2ide.artificial.mcp

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.tom.rv2ide.artificial.policy.ActionPolicyGate
import com.tom.rv2ide.artificial.policy.BuildApprovalDecision
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.NdkSmokeTester
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * In-process Built-in Local MCP Bridge for the 4 focused built-in MCP servers:
 * Git & Diff, Web Fetch & Docs, Persistent Memory, and SQLite Inspector.
 *
 * Prevents Android `error=2, No such file or directory` failures by executing standard
 * MCP tool schemas (`initialize` -> `tools/list` -> `tools/call`) directly in-process
 * without needing external desktop binaries or npm packages.
 */
object BuiltInMcpServerBridge {

    enum class BuiltInKind(
        val idPrefix: String,
        val serverName: String,
        val serverVersion: String
    ) {
        FILESYSTEM("builtin://filesystem", "built-in/filesystem-mcp", "1.0.0"),
        ANDROID_TOOLS("builtin://android-tools", "built-in/android-tools-mcp", "1.0.0"),
        WEB_FETCH("builtin://web-fetch", "built-in/web-fetch-mcp", "1.0.0"),
        SQLITE("builtin://sqlite", "built-in/sqlite-room-mcp", "1.0.0"),
        MEMORY("builtin://memory", "built-in/memory-kb-mcp", "1.0.0"),
        GIT_DIFF("builtin://git-diff", "built-in/git-diff-mcp", "1.0.0"),
        APK_INSPECTOR("builtin://apk-inspector", "built-in/apk-dex-inspector-mcp", "1.0.0"),
        ELF_INSPECTOR("builtin://elf-inspector", "built-in/elf-so-inspector-mcp", "1.0.0"),
        IL2CPP_HELPER("builtin://il2cpp-helper", "built-in/il2cpp-offset-helper-mcp", "1.0.0")
    }

    private val webHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun resolveBuiltInKind(server: McpServerConfig): BuiltInKind? {
        val id = server.id.trim().lowercase(Locale.ROOT)
        val cmd = server.command.trim().lowercase(Locale.ROOT)
        val url = server.endpointUrl.trim().lowercase(Locale.ROOT)
        val name = server.name.trim().lowercase(Locale.ROOT)

        return when {
            cmd.startsWith("builtin://filesystem") || url.startsWith("builtin://filesystem") ||
                id == "rec-filesystem" || cmd == "mcp-server-filesystem" -> BuiltInKind.FILESYSTEM

            cmd.startsWith("builtin://android") || url.startsWith("builtin://android") ||
                id == "rec-android-tools" || cmd == "android-tools-mcp" -> BuiltInKind.ANDROID_TOOLS

            cmd.startsWith("builtin://web") || url.startsWith("builtin://web") ||
                id == "rec-web-fetch" ||
                (name.contains("web fetch") && (url == "http://127.0.0.1:3000/sse" || url.startsWith("builtin://"))) -> BuiltInKind.WEB_FETCH

            cmd.startsWith("builtin://sqlite") || url.startsWith("builtin://sqlite") ||
                id == "rec-sqlite" || cmd == "sqlite-mcp" -> BuiltInKind.SQLITE

            cmd.startsWith("builtin://memory") || url.startsWith("builtin://memory") ||
                id == "rec-memory" || cmd == "memory-mcp" -> BuiltInKind.MEMORY

            cmd.startsWith("builtin://git") || url.startsWith("builtin://git") ||
                id == "rec-git-diff" || cmd == "git-mcp-server" -> BuiltInKind.GIT_DIFF

            cmd.startsWith("builtin://apk") || url.startsWith("builtin://apk") ||
                id == "rec-apk-inspector" -> BuiltInKind.APK_INSPECTOR

            cmd.startsWith("builtin://elf") || url.startsWith("builtin://elf") ||
                id == "rec-elf-inspector" -> BuiltInKind.ELF_INSPECTOR

            cmd.startsWith("builtin://il2cpp") || url.startsWith("builtin://il2cpp") ||
                id == "rec-il2cpp-helper" -> BuiltInKind.IL2CPP_HELPER

            else -> null
        }
    }

    fun isBuiltInServer(server: McpServerConfig): Boolean = resolveBuiltInKind(server) != null

    fun listTools(server: McpServerConfig): List<McpDiscoveredTool> {
        val kind = resolveBuiltInKind(server) ?: return emptyList()
        return when (kind) {
            BuiltInKind.FILESYSTEM -> listOf(
                tool(
                    server = server,
                    name = "fs_list_directory",
                    description = "List files and subdirectories inside a workspace directory.",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Relative path inside workspace (default '.')"},"max_depth":{"type":"integer","description":"Maximum recursion depth (1..4, default 2)"}},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "fs_read_file",
                    description = "Read UTF-8 text lines from a file inside the workspace.",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Relative or workspace file path"},"start_line":{"type":"integer","description":"1-based start line"},"end_line":{"type":"integer","description":"1-based end line"}},"required":["path"]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "fs_search_files",
                    description = "Search filenames and file text inside the workspace.",
                    schema = """{"type":"object","properties":{"query":{"type":"string","description":"Substring or symbol name to search for"},"path":{"type":"string","description":"Optional subdirectory"}},"required":["query"]}""",
                    readOnly = true
                )
            )

            BuiltInKind.ANDROID_TOOLS -> listOf(
                androidHostBuildToolDef(server),
                getIdeDiagnosticsToolDef(server),
                tool(
                    server = server,
                    name = "android_project_summary",
                    description = "Inspect AndroidManifest.xml, Gradle SDK versions, dependencies, and native ABIs in the active workspace.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "android_adb_devices",
                    description = "Check locally reachable ADB devices when adb is installed in Termux/environment.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "android_logcat_tail",
                    description = "Read recent Android logcat lines for debugging crashes and runtime logs.",
                    schema = """{"type":"object","properties":{"lines":{"type":"integer","description":"Number of trailing logcat lines (default 40)"},"filter":{"type":"string","description":"Optional case-insensitive tag/text filter"}},"required":[]}""",
                    readOnly = true
                )
            )

            BuiltInKind.WEB_FETCH -> listOf(
                tool(
                    server = server,
                    name = "web_fetch_status",
                    description = "Verify built-in HTTP/TLS web fetch client readiness.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "web_fetch_url",
                    description = "Fetch a public HTTP/HTTPS web page or documentation URL and extract readable text.",
                    schema = """{"type":"object","properties":{"url":{"type":"string","description":"Full http:// or https:// URL"},"max_chars":{"type":"integer","description":"Max returned characters (default 12000)"}},"required":["url"]}""",
                    readOnly = true
                )
            )

            BuiltInKind.SQLITE -> listOf(
                tool(
                    server = server,
                    name = "sqlite_find_databases",
                    description = "Discover SQLite databases (.db, .sqlite, .sqlite3) and Room schema JSON files in the workspace.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "sqlite_inspect_schema",
                    description = "Inspect tables and CREATE TABLE SQL statements from a workspace SQLite database (read-only).",
                    schema = """{"type":"object","properties":{"db_path":{"type":"string","description":"Path to SQLite database file"}},"required":["db_path"]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "sqlite_query_readonly",
                    description = "Execute a read-only SELECT or PRAGMA query on a SQLite database.",
                    schema = """{"type":"object","properties":{"db_path":{"type":"string","description":"Path to SQLite database file"},"sql":{"type":"string","description":"Read-only SELECT or PRAGMA query"}},"required":["db_path","sql"]}""",
                    readOnly = true
                )
            )

            BuiltInKind.MEMORY -> listOf(
                tool(
                    server = server,
                    name = "memory_list_entries",
                    description = "List all persistent knowledge base notes stored locally for AI context.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "memory_store_note",
                    description = "Save or update a persistent note/decision in the local MCP knowledge base.",
                    schema = """{"type":"object","properties":{"key":{"type":"string","description":"Unique key or topic"},"value":{"type":"string","description":"Fact, decision, or pattern to remember"},"tags":{"type":"string","description":"Optional comma-separated tags"}},"required":["key","value"]}""",
                    readOnly = false
                ),
                tool(
                    server = server,
                    name = "memory_search",
                    description = "Search stored knowledge base notes by keyword.",
                    schema = """{"type":"object","properties":{"query":{"type":"string","description":"Search query"}},"required":["query"]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "memory_delete_note",
                    description = "Delete a note from the local MCP knowledge base by key.",
                    schema = """{"type":"object","properties":{"key":{"type":"string","description":"Key to remove"}},"required":["key"]}""",
                    readOnly = false
                )
            )

            BuiltInKind.GIT_DIFF -> listOf(
                tool(
                    server = server,
                    name = "git_status",
                    description = "Inspect current workspace git status and branch state.",
                    schema = """{"type":"object","properties":{},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "git_diff",
                    description = "Show concise git diff for unstaged or staged changes.",
                    schema = """{"type":"object","properties":{"staged":{"type":"boolean","description":"Inspect staged diff instead of working tree"},"path":{"type":"string","description":"Optional relative file path"}},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "git_log",
                    description = "Show recent git commit history (one-line summary).",
                    schema = """{"type":"object","properties":{"count":{"type":"integer","description":"Number of commits (default 10)"}},"required":[]}""",
                    readOnly = true
                )
            )

            BuiltInKind.APK_INSPECTOR -> listOf(
                tool(
                    server = server,
                    name = "apk_inspect",
                    description = "Inspect an .apk archive (size, native lib/<abi>/*.so list, classes*.dex count, signing META-INF, assets).",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .apk file (optional; auto-discovers workspace APK if omitted)"}},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "apk_manifest",
                    description = "Decode binary AndroidManifest.xml (AXML) from an .apk or read plain AndroidManifest.xml (package, version, permissions, exported components).",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .apk or AndroidManifest.xml"}},"required":["path"]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "dex_search",
                    description = "Search classes*.dex string tables in an .apk or .dex file in pure Kotlin to locate classes, methods, or string constants.",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .apk or .dex file"},"query":{"type":"string","description":"Class descriptor, method, or string substring"}},"required":["path","query"]}""",
                    readOnly = true
                )
            )

            BuiltInKind.ELF_INSPECTOR -> listOf(
                tool(
                    server = server,
                    name = "elf_header",
                    description = "Parse ELF32/ELF64 header & section summary of a native .so binary (ABI, endianness, sections, stripped status).",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .so file (optional; auto-discovers workspace .so if omitted)"}},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "elf_symbols",
                    description = "List DT_NEEDED dependencies and exported/dynamic symbols (.dynsym, JNI_OnLoad, Java_*) from an ELF .so binary.",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .so file"},"filter":{"type":"string","description":"Optional case-insensitive symbol filter"}},"required":["path"]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "elf_strings",
                    description = "Extract bounded ASCII/UTF-8 strings from a native .so binary matching an optional query.",
                    schema = """{"type":"object","properties":{"path":{"type":"string","description":"Path to .so file"},"query":{"type":"string","description":"Optional substring filter"},"minLen":{"type":"integer","description":"Minimum string length (default 6)"}},"required":["path"]}""",
                    readOnly = true
                )
            )

            BuiltInKind.IL2CPP_HELPER -> listOf(
                tool(
                    server = server,
                    name = "il2cpp_search",
                    description = "Stream-search large dump.cs / il2cpp.h / script.json files line-by-line for classes, methods, RVA/Offset/VA, and field offsets.",
                    schema = """{"type":"object","properties":{"query":{"type":"string","description":"Class, method, or field name to search (optional for status check)"},"filePath":{"type":"string","description":"Path to dump.cs / il2cpp.h / script.json (optional; auto-discovers if omitted)"}},"required":[]}""",
                    readOnly = true
                ),
                tool(
                    server = server,
                    name = "arm_patch_calc",
                    description = "Deterministic ARM64/ARMv7/Thumb-2 patch hex encoder (ret, nop, mov w0/r0 #val; ret) and hex/decimal offset math.",
                    schema = """{"type":"object","properties":{"arch":{"type":"string","description":"arm64 (default), armv7, or thumb"},"instruction":{"type":"string","description":"Instruction or alias (e.g. 'ret', 'nop', 'mov w0, #1; ret', 'return true', or '0x1234 + 0x50')"}},"required":["arch","instruction"]}""",
                    readOnly = true
                )
            )
        }
    }

    fun callTool(
        context: Context,
        server: McpServerConfig,
        toolName: String,
        arguments: JSONObject,
        projectRoot: File?
    ): String {
        val kind = resolveBuiltInKind(server)
            ?: return "[MCP Tool Error] Not a built-in server: ${server.name}"
        val rootDir = resolveRootDir(context, projectRoot)

        return when (kind) {
            BuiltInKind.FILESYSTEM -> handleFilesystemTool(toolName, arguments, rootDir)
            BuiltInKind.ANDROID_TOOLS -> handleAndroidTool(toolName, arguments, rootDir)
            BuiltInKind.WEB_FETCH -> handleWebFetchTool(toolName, arguments)
            BuiltInKind.SQLITE -> handleSqliteTool(toolName, arguments, rootDir)
            BuiltInKind.MEMORY -> handleMemoryTool(context, toolName, arguments)
            BuiltInKind.GIT_DIFF -> handleGitDiffTool(toolName, arguments, rootDir)
            BuiltInKind.APK_INSPECTOR -> handleApkInspectorTool(toolName, arguments, rootDir)
            BuiltInKind.ELF_INSPECTOR -> handleElfInspectorTool(toolName, arguments, rootDir)
            BuiltInKind.IL2CPP_HELPER -> handleIl2CppHelperTool(toolName, arguments, rootDir)
        }
    }

    /**
     * Executes the primary read-only probe tool for diagnostics in Test MCP.
     */
    fun runSmokeProbe(
        context: Context,
        server: McpServerConfig,
        projectRoot: File?
    ): Pair<String, String>? {
        val tools = listTools(server)
        val probe = tools.firstOrNull { it.readOnlyHint } ?: tools.firstOrNull() ?: return null
        val output = callTool(context, server, probe.name, JSONObject(), projectRoot)
        val preview = output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(2)
            .joinToString(" | ")
            .take(140)
        return probe.name to preview
    }

    private fun handleFilesystemTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            "fs_list_directory" -> {
                val rel = args.optString("path", ".").trim().ifBlank { "." }
                val target = resolveSafeChild(rootDir, rel, "List Directory")
                    ?: return "[MCP Tool Error] Access denied or invalid path outside workspace: $rel"
                if (!target.exists()) return "Directory does not exist: $rel"
                val maxDepth = args.optInt("max_depth", 2).coerceIn(1, 4)
                val out = StringBuilder()
                out.appendLine("Workspace root: ${rootDir.absolutePath}")
                var count = 0
                fun walk(dir: File, depth: Int, indent: String) {
                    if (depth > maxDepth || count >= 120) return
                    val children = dir.listFiles()
                        ?.filter { it.name != ".git" && it.name != "build" && it.name != ".gradle" }
                        ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
                        ?: return
                    for (c in children) {
                        if (count >= 120) {
                            out.appendLine("${indent}... (truncated at 120 entries)")
                            return
                        }
                        out.appendLine("$indent${if (c.isDirectory) "${c.name}/" else "${c.name} (${c.length()} B)"}")
                        count++
                        if (c.isDirectory) walk(c, depth + 1, "$indent  ")
                    }
                }
                if (target.isDirectory) walk(target, 1, "") else out.appendLine("${target.name} (${target.length()} B)")
                out.toString().trim()
            }

            "fs_read_file" -> {
                val rel = args.optString("path", "").trim()
                if (rel.isBlank()) return "[MCP Tool Error] Missing 'path'"
                val target = resolveSafeChild(rootDir, rel, "Read File")
                    ?: return "[MCP Tool Error] Access denied or invalid path outside workspace: $rel"
                if (!target.exists() || !target.isFile) return "[MCP Tool Error] File not found: $rel"
                val lines = target.readLines(Charsets.UTF_8)
                val start = args.optInt("start_line", 1).coerceAtLeast(1)
                val end = args.optInt("end_line", minOf(lines.size, start + 199)).coerceIn(start, lines.size.coerceAtLeast(1))
                val sb = StringBuilder()
                sb.appendLine("File: $rel (lines $start-$end of ${lines.size})")
                for (ln in start..end) {
                    if (ln - 1 < lines.size) {
                        sb.appendLine("$ln: ${lines[ln - 1]}")
                    }
                }
                sb.toString().trim()
            }

            "fs_search_files" -> {
                val query = args.optString("query", "").trim()
                if (query.isBlank()) return "[MCP Tool Error] Missing 'query'"
                val rel = args.optString("path", ".").trim().ifBlank { "." }
                val base = resolveSafeChild(rootDir, rel, "Search Directory")
                    ?: return "[MCP Tool Error] Access denied or invalid path outside workspace: $rel"
                val matches = mutableListOf<String>()
                fun scan(f: File, depth: Int) {
                    if (depth > 6 || matches.size >= 60) return
                    val list = f.listFiles() ?: return
                    for (c in list) {
                        if (matches.size >= 60) return
                        if (c.name in setOf(".git", ".gradle", "build", "node_modules")) continue
                        val relPath = c.relativeToOrSelf(rootDir).path
                        if (c.name.contains(query, ignoreCase = true)) {
                            matches.add("FILE: $relPath")
                        }
                        if (c.isDirectory) {
                            scan(c, depth + 1)
                        } else if (c.isFile && c.length() <= 512_000L && !c.extension.lowercase(Locale.ROOT).let {
                                it in setOf("png", "jpg", "webp", "so", "jar", "apk", "dex", "zip", "pdf")
                            }) {
                            try {
                                c.useLines { seq ->
                                    var ln = 0
                                    for (line in seq) {
                                        ln++
                                        if (line.contains(query, ignoreCase = true)) {
                                            matches.add("$relPath:$ln: ${line.trim().take(120)}")
                                            if (matches.size >= 60) break
                                        }
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
                scan(base, 0)
                if (matches.isEmpty()) "No matches found for '$query'." else matches.joinToString("\n")
            }

            else -> "[MCP Tool Error] Unknown filesystem tool: $toolName"
        }
    }

    private fun handleAndroidTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            TOOL_ANDROID_HOST_BUILD -> executeAndroidHostBuild(
                context = com.tom.rv2ide.app.IDEApplication.instance.applicationContext,
                arguments = args,
                projectRoot = rootDir
            )

            TOOL_GET_IDE_DIAGNOSTICS -> executeGetIdeDiagnostics(
                context = com.tom.rv2ide.app.IDEApplication.instance.applicationContext,
                arguments = args,
                projectRoot = rootDir
            )

            "android_project_summary" -> {
                val manifests = mutableListOf<File>()
                val gradles = mutableListOf<File>()
                rootDir.walkTopDown().maxDepth(4).forEach { f ->
                    if (f.name == "AndroidManifest.xml") manifests.add(f)
                    if (f.name == "build.gradle" || f.name == "build.gradle.kts") gradles.add(f)
                }
                buildString {
                    appendLine("Workspace: ${rootDir.absolutePath}")
                    appendLine("Gradle build files (${gradles.size}): ${gradles.take(8).joinToString { it.relativeToOrSelf(rootDir).path }}")
                    appendLine("AndroidManifest files (${manifests.size}): ${manifests.take(5).joinToString { it.relativeToOrSelf(rootDir).path }}")
                    manifests.firstOrNull()?.let { mf ->
                        val text = runCatching { mf.readText() }.getOrDefault("")
                        Regex("""package="([^"]+)"""").find(text)?.groupValues?.getOrNull(1)?.let {
                            appendLine("Manifest package: $it")
                        }
                    }
                    gradles.firstOrNull()?.let { gf ->
                        val text = runCatching { gf.readText() }.getOrDefault("")
                        Regex("""minSdk\s*=?\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.let {
                            appendLine("minSdk: $it")
                        }
                        Regex("""targetSdk\s*=?\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.let {
                            appendLine("targetSdk: $it")
                        }
                    }
                }.trim()
            }

            "android_adb_devices" -> {
                val adb = findExecutable("adb")
                if (adb == null) {
                    "ADB binary not installed in Termux/PATH (on-device project inspection and logcat remain available)."
                } else {
                    runShortCommand(listOf(adb, "devices", "-l"), rootDir)
                }
            }

            "android_logcat_tail" -> {
                val lines = args.optInt("lines", 40).coerceIn(5, 250)
                val filter = args.optString("filter", "").trim()
                val raw = runShortCommand(listOf("logcat", "-d", "-t", lines.toString()), rootDir)
                if (filter.isBlank()) raw else raw.lineSequence()
                    .filter { it.contains(filter, ignoreCase = true) }
                    .joinToString("\n")
                    .ifBlank { "No logcat lines matching '$filter'." }
            }

            else -> "[MCP Tool Error] Unknown android tool: $toolName"
        }
    }

    private fun handleWebFetchTool(toolName: String, args: JSONObject): String {
        return when (toolName) {
            "web_fetch_status" -> {
                "Built-in HTTP/TLS web fetch client ready (OkHttp ${okhttp3.OkHttp.VERSION}, timeout 15s, redirects enabled)."
            }

            "web_fetch_url" -> {
                val url = args.optString("url", "").trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    return "[MCP Tool Error] URL must start with http:// or https://"
                }
                val maxChars = args.optInt("max_chars", 12000).coerceIn(500, 32000)
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "CURSED-ACS-MCP/1.0")
                        .header("Accept", "text/html,application/json,text/plain,*/*")
                        .get()
                        .build()
                    webHttpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        val ctype = resp.header("Content-Type").orEmpty()
                        val cleaned = if (ctype.contains("html", ignoreCase = true)) {
                            body.replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
                                .replace(Regex("<[^>]+>"), " ")
                                .replace(Regex("\\s+"), " ")
                                .trim()
                        } else {
                            body.trim()
                        }
                        "HTTP ${resp.code} ($url)\n" + cleaned.take(maxChars)
                    }
                } catch (e: Exception) {
                    "[MCP Tool Error] Failed fetching $url: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            else -> "[MCP Tool Error] Unknown web tool: $toolName"
        }
    }

    private fun handleSqliteTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            "sqlite_find_databases" -> {
                val dbs = mutableListOf<String>()
                rootDir.walkTopDown().maxDepth(5).forEach { f ->
                    if (f.isFile) {
                        val ext = f.extension.lowercase(Locale.ROOT)
                        if (ext in setOf("db", "sqlite", "sqlite3") ||
                            (ext == "json" && f.parentFile?.name?.contains("schemas", ignoreCase = true) == true)
                        ) {
                            dbs.add("${f.relativeToOrSelf(rootDir).path} (${f.length()} B)")
                        }
                    }
                }
                if (dbs.isEmpty()) {
                    "No .db/.sqlite files or Room schema JSONs found under ${rootDir.name}."
                } else {
                    dbs.take(40).joinToString("\n")
                }
            }

            "sqlite_inspect_schema" -> {
                val rel = args.optString("db_path", "").trim()
                val file = resolveSafeChild(rootDir, rel)
                    ?: return "[MCP Tool Error] Invalid database path: $rel"
                if (!file.exists() || !file.isFile) return "[MCP Tool Error] Database not found: $rel"
                runReadOnlySqlite(file) { db ->
                    val rows = mutableListOf<String>()
                    db.rawQuery(
                        "SELECT type, name, sql FROM sqlite_master WHERE type IN ('table','view','index') ORDER BY type, name",
                        null
                    ).use { c ->
                        while (c.moveToNext()) {
                            rows.add("[${c.getString(0)}] ${c.getString(1)}\n${c.getString(2).orEmpty()}")
                        }
                    }
                    if (rows.isEmpty()) "Database is empty (0 tables)." else rows.joinToString("\n\n")
                }
            }

            "sqlite_query_readonly" -> {
                val rel = args.optString("db_path", "").trim()
                val sql = args.optString("sql", "").trim()
                val upper = sql.uppercase(Locale.ROOT)
                if (!upper.startsWith("SELECT") && !upper.startsWith("PRAGMA") && !upper.startsWith("EXPLAIN")) {
                    return "[MCP Tool Error] Only read-only SELECT, PRAGMA, or EXPLAIN queries are permitted."
                }
                val file = resolveSafeChild(rootDir, rel)
                    ?: return "[MCP Tool Error] Invalid database path: $rel"
                if (!file.exists() || !file.isFile) return "[MCP Tool Error] Database not found: $rel"
                runReadOnlySqlite(file) { db ->
                    val out = StringBuilder()
                    db.rawQuery(sql, null).use { c ->
                        val cols = c.columnNames
                        out.appendLine(cols.joinToString(" | "))
                        var rowCount = 0
                        while (c.moveToNext() && rowCount < 50) {
                            val vals = (0 until cols.size).map { idx -> c.getString(idx) ?: "NULL" }
                            out.appendLine(vals.joinToString(" | "))
                            rowCount++
                        }
                        if (c.count > 50) out.appendLine("... (${c.count - 50} more rows omitted)")
                    }
                    out.toString().trim()
                }
            }

            else -> "[MCP Tool Error] Unknown sqlite tool: $toolName"
        }
    }

    private fun handleMemoryTool(context: Context, toolName: String, args: JSONObject): String {
        val memFile = resolveMemoryFile(context)
        val root = try {
            if (memFile.exists()) JSONObject(memFile.readText(Charsets.UTF_8)) else JSONObject()
        } catch (_: Exception) {
            JSONObject()
        }
        val entries = root.optJSONObject("entries") ?: JSONObject()

        return when (toolName) {
            "memory_list_entries" -> {
                val keys = entries.keys().asSequence().toList().sorted()
                if (keys.isEmpty()) {
                    "Knowledge base ready (0 notes stored at ${memFile.name})."
                } else {
                    keys.take(50).joinToString("\n") { k ->
                        val obj = entries.optJSONObject(k)
                        val v = obj?.optString("value", "").orEmpty().take(100)
                        val tags = obj?.optString("tags", "").orEmpty()
                        if (tags.isNotBlank()) "- $k [$tags]: $v" else "- $k: $v"
                    }
                }
            }

            "memory_store_note" -> {
                val key = args.optString("key", "").trim()
                val value = args.optString("value", "").trim()
                val tags = args.optString("tags", "").trim()
                if (key.isBlank() || value.isBlank()) return "[MCP Tool Error] 'key' and 'value' are required."
                entries.put(key, JSONObject().apply {
                    put("value", value)
                    put("tags", tags)
                    put("updatedAt", System.currentTimeMillis())
                })
                root.put("entries", entries)
                memFile.parentFile?.mkdirs()
                memFile.writeText(root.toString(2), Charsets.UTF_8)
                "Stored note '$key' (${entries.length()} total notes)."
            }

            "memory_search" -> {
                val q = args.optString("query", "").trim()
                if (q.isBlank()) return "[MCP Tool Error] 'query' is required."
                val matches = mutableListOf<String>()
                entries.keys().forEach { k ->
                    val obj = entries.optJSONObject(k)
                    val v = obj?.optString("value", "").orEmpty()
                    val tags = obj?.optString("tags", "").orEmpty()
                    if (k.contains(q, true) || v.contains(q, true) || tags.contains(q, true)) {
                        matches.add("- $k: $v")
                    }
                }
                if (matches.isEmpty()) "No notes matching '$q'." else matches.joinToString("\n")
            }

            "memory_delete_note" -> {
                val key = args.optString("key", "").trim()
                if (key.isBlank()) return "[MCP Tool Error] 'key' is required."
                val removed = entries.remove(key) != null
                root.put("entries", entries)
                memFile.parentFile?.mkdirs()
                memFile.writeText(root.toString(2), Charsets.UTF_8)
                if (removed) "Deleted note '$key'." else "Note '$key' not found."
            }

            else -> "[MCP Tool Error] Unknown memory tool: $toolName"
        }
    }

    private fun handleGitDiffTool(toolName: String, args: JSONObject, rootDir: File): String {
        val gitBin = findExecutable("git") ?: "git"
        val isGitRepo = File(rootDir, ".git").exists()
        if (!isGitRepo) {
            return "Workspace '${rootDir.name}' is not a git repository (no .git directory)."
        }
        return when (toolName) {
            "git_status" -> runShortCommand(listOf(gitBin, "status", "-sb"), rootDir)
            "git_diff" -> {
                val cmd = mutableListOf(gitBin, "diff")
                if (args.optBoolean("staged", false)) cmd.add("--staged")
                val rel = args.optString("path", "").trim()
                if (rel.isNotBlank()) {
                    val safe = resolveSafeChild(rootDir, rel) ?: return "[MCP Tool Error] Invalid path: $rel"
                    cmd.add("--")
                    cmd.add(safe.relativeToOrSelf(rootDir).path)
                }
                runShortCommand(cmd, rootDir)
            }
            "git_log" -> {
                val n = args.optInt("count", 10).coerceIn(1, 50)
                runShortCommand(listOf(gitBin, "log", "-n", n.toString(), "--oneline"), rootDir)
            }
            else -> "[MCP Tool Error] Unknown git tool: $toolName"
        }
    }

    // =========================================================================
    // Android Reverse-Engineering Built-in MCP Handlers
    // =========================================================================

    private fun resolveInspectableFile(
        rootDir: File,
        rawPath: String,
        actionLabel: String = "Inspect File"
    ): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isBlank()) return null
        val candidate = File(trimmed)
        val resolved = if (candidate.isAbsolute) candidate else File(rootDir, trimmed)
        val canon = runCatching { resolved.canonicalFile }.getOrNull() ?: return null
        val allowedRoots = listOfNotNull(
            runCatching { rootDir.canonicalPath }.getOrNull(),
            runCatching { Environment.HOME?.canonicalPath }.getOrNull(),
            "/storage/emulated/0"
        )
        if (!allowedRoots.any { base -> canon.path == base || canon.path.startsWith("$base${File.separator}") }) {
            return null
        }
        if (ActionPolicyGate.isPathOutsideProject(canon, rootDir)) {
            val approved = runBlocking {
                ActionPolicyGate.requestOutOfWorkspaceAccess(
                    actionLabel = actionLabel,
                    targetPath = canon.path,
                    projectRoot = rootDir,
                    engineLabel = "MCP"
                )
            }
            if (!approved) return null
        }
        return canon
    }

    private fun handleApkInspectorTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            "apk_inspect" -> {
                val rawPath = args.optString("path", "").trim()
                val apkFile = if (rawPath.isNotBlank()) {
                    resolveInspectableFile(rootDir, rawPath) ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                } else {
                    rootDir.walkTopDown().maxDepth(5).firstOrNull { it.isFile && it.extension.equals("apk", ignoreCase = true) }
                        ?: return "APK & DEX Inspector ready (0 .apk files found under ${rootDir.name}; pass 'path' to inspect any .apk)."
                }
                if (!apkFile.isFile) return "[MCP Tool Error] APK file not found: ${apkFile.path}"
                try {
                    ZipFile(apkFile).use { zip ->
                        val dexEntries = mutableListOf<Pair<String, Long>>()
                        val nativeLibs = linkedMapOf<String, MutableList<String>>()
                        val signingFiles = mutableListOf<String>()
                        var totalEntries = 0
                        var resCount = 0
                        var assetCount = 0
                        val entries = zip.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            totalEntries++
                            val n = e.name
                            when {
                                n.startsWith("classes") && n.endsWith(".dex") && !n.contains('/') -> dexEntries.add(n to e.size)
                                n.startsWith("lib/") && n.endsWith(".so") -> {
                                    val parts = n.split('/')
                                    if (parts.size >= 3) {
                                        nativeLibs.getOrPut(parts[1]) { mutableListOf() }.add(parts.last())
                                    }
                                }
                                n.startsWith("META-INF/") && (n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC") || n.endsWith(".SF") || n == "META-INF/MANIFEST.MF") ->
                                    signingFiles.add(n)
                                n.startsWith("res/") -> resCount++
                                n.startsWith("assets/") -> assetCount++
                            }
                        }
                        val sizeMb = apkFile.length() / (1024.0 * 1024.0)
                        buildString {
                            appendLine("APK: ${apkFile.name} (${String.format(Locale.US, "%.2f", sizeMb)} MB, $totalEntries zip entries)")
                            appendLine("DEX (${dexEntries.size}): ${dexEntries.joinToString { "${it.first} (${it.second / 1024} KB)" }.ifBlank { "none" }}")
                            if (nativeLibs.isEmpty()) {
                                appendLine("Native Libs: none")
                            } else {
                                nativeLibs.forEach { (abi, libs) ->
                                    appendLine("Native [$abi] (${libs.size}): ${libs.sorted().take(25).joinToString(", ")}${if (libs.size > 25) " ..." else ""}")
                                }
                            }
                            appendLine("Signing META-INF: ${signingFiles.joinToString(", ").ifBlank { "none (unsigned)" }}")
                            append("Resources: $resCount entries | Assets: $assetCount entries")
                        }
                    }
                } catch (e: Exception) {
                    "[MCP Tool Error] Failed inspecting APK: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            "apk_manifest" -> {
                val rawPath = args.optString("path", "").trim()
                if (rawPath.isBlank()) return "[MCP Tool Error] Missing 'path'"
                val target = resolveInspectableFile(rootDir, rawPath)
                    ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                if (!target.isFile) return "[MCP Tool Error] File not found: ${target.path}"
                if (target.extension.equals("xml", ignoreCase = true)) {
                    val txt = runCatching { target.readText(Charsets.UTF_8) }.getOrDefault("")
                    return if (txt.contains("<manifest")) txt.take(12_000) else decodeBinaryManifestXml(target.readBytes())
                }
                try {
                    ZipFile(target).use { zip ->
                        val entry = zip.getEntry("AndroidManifest.xml")
                            ?: return "[MCP Tool Error] AndroidManifest.xml not found inside ${target.name}"
                        val bytes = zip.getInputStream(entry).use { it.readBytes() }
                        if (bytes.size >= 5 && bytes[0] == '<'.code.toByte()) {
                            String(bytes, Charsets.UTF_8).take(12_000)
                        } else {
                            decodeBinaryManifestXml(bytes)
                        }
                    }
                } catch (e: Exception) {
                    "[MCP Tool Error] Manifest parse error: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            "dex_search" -> {
                val rawPath = args.optString("path", "").trim()
                val query = args.optString("query", "").trim()
                if (rawPath.isBlank() || query.isBlank()) return "[MCP Tool Error] 'path' and 'query' are required."
                val target = resolveInspectableFile(rootDir, rawPath)
                    ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                if (!target.isFile) return "[MCP Tool Error] File not found: ${target.path}"
                val matches = mutableListOf<String>()
                try {
                    if (target.extension.equals("dex", ignoreCase = true)) {
                        searchDexBytes(target.name, target.readBytes(), query, matches, 50)
                    } else {
                        ZipFile(target).use { zip ->
                            val dexNames = zip.entries().asSequence()
                                .map { it.name }
                                .filter { it.startsWith("classes") && it.endsWith(".dex") && !it.contains('/') }
                                .sorted()
                                .toList()
                            if (dexNames.isEmpty()) return "No classes*.dex entries found in ${target.name}."
                            for (dexName in dexNames) {
                                if (matches.size >= 50) break
                                val entry = zip.getEntry(dexName) ?: continue
                                if (entry.size > 32_000_000L) continue
                                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                                searchDexBytes(dexName, bytes, query, matches, 50)
                            }
                        }
                    }
                    if (matches.isEmpty()) "No DEX string matches for '$query' in ${target.name}."
                    else matches.joinToString("\n")
                } catch (e: Exception) {
                    "[MCP Tool Error] DEX search failed: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            else -> "[MCP Tool Error] Unknown APK inspector tool: $toolName"
        }
    }

    private fun decodeBinaryManifestXml(bytes: ByteArray): String {
        if (bytes.size < 16) return "[MCP Tool Error] Binary XML too small (${bytes.size} bytes)"
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val rootType = buf.getShort(0).toInt() and 0xFFFF
        if (rootType != 0x0003) return "[MCP Tool Error] Not a binary Android AXML file (magic=0x${rootType.toString(16)})"
        val rootHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        var pos = rootHeaderSize
        var strings: List<String> = emptyList()
        var pkg = ""
        var verCode = ""
        var verName = ""
        var minSdk = ""
        var targetSdk = ""
        val permissions = mutableListOf<String>()
        val components = mutableListOf<String>()

        while (pos + 8 <= bytes.size) {
            val chunkType = buf.getShort(pos).toInt() and 0xFFFF
            val chunkHeaderSize = buf.getShort(pos + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(pos + 4)
            if (chunkSize < 8 || pos + chunkSize > bytes.size) break

            when (chunkType) {
                0x0001 -> strings = parseAxmlStringPool(bytes, buf, pos, chunkHeaderSize)
                0x0102 -> {
                    val ext = pos + chunkHeaderSize
                    if (ext + 20 <= pos + chunkSize) {
                        val elemName = strings.getOrNull(buf.getInt(ext + 4)).orEmpty()
                        val attrStart = buf.getShort(ext + 8).toInt() and 0xFFFF
                        val attrSize = (buf.getShort(ext + 10).toInt() and 0xFFFF).coerceAtLeast(20)
                        val attrCount = buf.getShort(ext + 12).toInt() and 0xFFFF
                        val attrs = linkedMapOf<String, String>()
                        for (i in 0 until attrCount) {
                            val aOff = ext + attrStart + i * attrSize
                            if (aOff + 20 > pos + chunkSize) break
                            val aName = strings.getOrNull(buf.getInt(aOff + 4)).orEmpty()
                            val rawIdx = buf.getInt(aOff + 8)
                            val dataType = bytes[aOff + 15].toInt() and 0xFF
                            val data = buf.getInt(aOff + 16)
                            val valStr = when {
                                rawIdx in strings.indices -> strings[rawIdx]
                                dataType == 0x03 && data in strings.indices -> strings[data]
                                dataType == 0x12 -> (data != 0).toString()
                                dataType == 0x10 -> data.toString()
                                dataType == 0x11 -> "0x${data.toUInt().toString(16)}"
                                else -> data.toString()
                            }
                            if (aName.isNotBlank()) attrs[aName] = valStr
                        }
                        when (elemName) {
                            "manifest" -> {
                                pkg = attrs["package"].orEmpty()
                                verCode = attrs["versionCode"].orEmpty()
                                verName = attrs["versionName"].orEmpty()
                            }
                            "uses-sdk" -> {
                                minSdk = attrs["minSdkVersion"].orEmpty()
                                targetSdk = attrs["targetSdkVersion"].orEmpty()
                            }
                            "uses-permission", "uses-permission-sdk-23" -> {
                                attrs["name"]?.let { permissions.add(it) }
                            }
                            "activity", "activity-alias", "service", "receiver", "provider" -> {
                                val cname = attrs["name"] ?: ""
                                val exp = attrs["exported"]
                                val tag = if (exp != null) "exported=$exp" else "exported=unspecified"
                                if (cname.isNotBlank() && components.size < 60) {
                                    components.add("[$elemName] $cname ($tag)")
                                }
                            }
                        }
                    }
                }
            }
            pos += chunkSize
        }

        return buildString {
            appendLine("Package: ${pkg.ifBlank { "(unknown)" }} | versionName=$verName | versionCode=$verCode")
            if (minSdk.isNotBlank() || targetSdk.isNotBlank()) {
                appendLine("SDK: minSdk=$minSdk, targetSdk=$targetSdk")
            }
            appendLine("Permissions (${permissions.size}): ${permissions.take(25).joinToString(", ").ifBlank { "none" }}")
            appendLine("Components (${components.size}):")
            components.forEach { appendLine("  $it") }
        }.trim()
    }

    private fun parseAxmlStringPool(bytes: ByteArray, buf: ByteBuffer, chunkStart: Int, headerSize: Int): List<String> {
        if (chunkStart + 28 > bytes.size) return emptyList()
        val stringCount = buf.getInt(chunkStart + 8).coerceIn(0, 100_000)
        val flags = buf.getInt(chunkStart + 16)
        val stringsStart = buf.getInt(chunkStart + 20)
        val isUtf8 = (flags and 0x100) != 0
        val offsetsBase = chunkStart + headerSize
        val dataBase = chunkStart + stringsStart
        val out = ArrayList<String>(stringCount)
        for (i in 0 until stringCount) {
            val offPos = offsetsBase + i * 4
            if (offPos + 4 > bytes.size) break
            var p = dataBase + buf.getInt(offPos)
            if (p < 0 || p >= bytes.size) {
                out.add("")
                continue
            }
            if (isUtf8) {
                if (p < bytes.size && (bytes[p].toInt() and 0x80) != 0) p += 2 else p += 1
                if (p >= bytes.size) { out.add(""); continue }
                val byteLen = if ((bytes[p].toInt() and 0x80) != 0 && p + 1 < bytes.size) {
                    val v = ((bytes[p].toInt() and 0x7F) shl 8) or (bytes[p + 1].toInt() and 0xFF)
                    p += 2
                    v
                } else {
                    val v = bytes[p].toInt() and 0x7F
                    p += 1
                    v
                }
                val safeLen = byteLen.coerceIn(0, (bytes.size - p).coerceAtLeast(0))
                out.add(String(bytes, p, safeLen, Charsets.UTF_8))
            } else {
                if (p + 2 > bytes.size) { out.add(""); continue }
                val first = buf.getShort(p).toInt() and 0xFFFF
                val charLen = if ((first and 0x8000) != 0 && p + 4 <= bytes.size) {
                    val second = buf.getShort(p + 2).toInt() and 0xFFFF
                    p += 4
                    ((first and 0x7FFF) shl 16) or second
                } else {
                    p += 2
                    first
                }
                val byteLen = (charLen * 2).coerceIn(0, (bytes.size - p).coerceAtLeast(0))
                out.add(String(bytes, p, byteLen, Charsets.UTF_16LE))
            }
        }
        return out
    }

    private fun searchDexBytes(dexName: String, bytes: ByteArray, query: String, out: MutableList<String>, limit: Int) {
        if (bytes.size < 112) return
        if (bytes[0] != 'd'.code.toByte() || bytes[1] != 'e'.code.toByte() || bytes[2] != 'x'.code.toByte()) return
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val stringCount = buf.getInt(56).coerceIn(0, 500_000)
        val stringIdsOff = buf.getInt(60)
        if (stringIdsOff <= 0 || stringIdsOff + stringCount * 4 > bytes.size) return

        for (i in 0 until stringCount) {
            if (out.size >= limit) return
            var p = buf.getInt(stringIdsOff + i * 4)
            if (p <= 0 || p >= bytes.size) continue
            // Skip ULEB128 utf16_size
            var shift = 0
            while (p < bytes.size && shift < 35) {
                val b = bytes[p++].toInt() and 0xFF
                if ((b and 0x80) == 0) break
                shift += 7
            }
            val start = p
            while (p < bytes.size && bytes[p].toInt() != 0 && (p - start) < 4096) p++
            val len = p - start
            if (len > 0) {
                val s = String(bytes, start, len, Charsets.UTF_8)
                if (s.contains(query, ignoreCase = true)) {
                    out.add("[$dexName] ${s.take(180)}")
                }
            }
        }
    }

    private data class ElfSection(val name: String, val type: Int, val offset: Long, val size: Long, val entSize: Long, val link: Int)
    private data class ElfMeta(val is64: Boolean, val isLittleEndian: Boolean, val machineName: String, val typeName: String, val phNum: Int, val shNum: Int, val sections: List<ElfSection>)

    private fun parseElfMeta(file: File): ElfMeta {
        RandomAccessFile(file, "r").use { raf ->
            val eh = ByteArray(64)
            val n = raf.read(eh)
            if (n < 52 || eh[0] != 0x7F.toByte() || eh[1] != 'E'.code.toByte() || eh[2] != 'L'.code.toByte() || eh[3] != 'F'.code.toByte()) {
                throw IllegalArgumentException("Not a valid ELF binary")
            }
            val is64 = eh[4].toInt() == 2
            val isLe = eh[5].toInt() == 1
            val order = if (isLe) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
            val eb = ByteBuffer.wrap(eh).order(order)
            val eType = eb.getShort(16).toInt() and 0xFFFF
            val eMachine = eb.getShort(18).toInt() and 0xFFFF
            val shOff = if (is64) eb.getLong(40) else (eb.getInt(32).toLong() and 0xFFFFFFFFL)
            val phNum = (if (is64) eb.getShort(56) else eb.getShort(44)).toInt() and 0xFFFF
            val shEntSize = ((if (is64) eb.getShort(58) else eb.getShort(46)).toInt() and 0xFFFF).coerceAtLeast(if (is64) 64 else 40)
            val shNum = ((if (is64) eb.getShort(60) else eb.getShort(48)).toInt() and 0xFFFF).coerceIn(0, 512)
            val shStrIdx = (if (is64) eb.getShort(62) else eb.getShort(50)).toInt() and 0xFFFF

            val sectionsRaw = mutableListOf<Tuple6>()
            if (shOff > 0L && shNum > 0 && shOff + shNum.toLong() * shEntSize <= raf.length()) {
                val shBytes = ByteArray(shNum * shEntSize)
                raf.seek(shOff)
                raf.readFully(shBytes)
                val sb = ByteBuffer.wrap(shBytes).order(order)
                for (i in 0 until shNum) {
                    val base = i * shEntSize
                    val nameOff = sb.getInt(base)
                    val sType = sb.getInt(base + 4)
                    val offset = if (is64) sb.getLong(base + 24) else (sb.getInt(base + 16).toLong() and 0xFFFFFFFFL)
                    val size = if (is64) sb.getLong(base + 32) else (sb.getInt(base + 20).toLong() and 0xFFFFFFFFL)
                    val link = if (is64) sb.getInt(base + 40) else sb.getInt(base + 24)
                    val entSize = if (is64) sb.getLong(base + 56) else (sb.getInt(base + 36).toLong() and 0xFFFFFFFFL)
                    sectionsRaw.add(Tuple6(nameOff, sType, offset, size, entSize, link))
                }
            }
            val shStrBytes = if (shStrIdx in sectionsRaw.indices) {
                val s = sectionsRaw[shStrIdx]
                if (s.size in 1..2_000_000L && s.offset + s.size <= raf.length()) {
                    ByteArray(s.size.toInt()).also { raf.seek(s.offset); raf.readFully(it) }
                } else ByteArray(0)
            } else ByteArray(0)

            val sections = sectionsRaw.map { r ->
                val nm = readCString(shStrBytes, r.nameOff)
                ElfSection(nm, r.type, r.offset, r.size, r.entSize, r.link)
            }
            val typeName = when (eType) {
                1 -> "ET_REL (Relocatable)"
                2 -> "ET_EXEC (Executable)"
                3 -> "ET_DYN (Shared Object / .so)"
                else -> "0x${eType.toString(16)}"
            }
            val machineName = when (eMachine) {
                183 -> "aarch64 (arm64-v8a)"
                40 -> "ARM (armeabi-v7a)"
                62 -> "x86_64"
                3 -> "x86"
                else -> "machine=$eMachine"
            }
            return ElfMeta(is64, isLe, machineName, typeName, phNum, shNum, sections)
        }
    }

    private data class Tuple6(val nameOff: Int, val type: Int, val offset: Long, val size: Long, val entSize: Long, val link: Int)

    private fun readCString(table: ByteArray, offset: Int): String {
        if (offset < 0 || offset >= table.size) return ""
        var end = offset
        while (end < table.size && table[end].toInt() != 0 && (end - offset) < 512) end++
        return String(table, offset, end - offset, Charsets.UTF_8)
    }

    private fun handleElfInspectorTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            "elf_header" -> {
                val rawPath = args.optString("path", "").trim()
                val soFile = if (rawPath.isNotBlank()) {
                    resolveInspectableFile(rootDir, rawPath) ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                } else {
                    rootDir.walkTopDown().maxDepth(6).firstOrNull { it.isFile && it.extension.equals("so", ignoreCase = true) }
                        ?: return "ELF & Native .so Inspector ready (0 .so files in workspace; pass 'path' to inspect any .so)."
                }
                if (!soFile.isFile) return "[MCP Tool Error] File not found: ${soFile.path}"
                try {
                    val meta = parseElfMeta(soFile)
                    val hasSymtab = meta.sections.any { it.name == ".symtab" }
                    val secNames = meta.sections.map { it.name }.filter { it.isNotBlank() }.take(24)
                    buildString {
                        appendLine("ELF: ${soFile.name} (${String.format(Locale.US, "%.2f", soFile.length() / (1024.0 * 1024.0))} MB)")
                        appendLine("Class: ${if (meta.is64) "ELF64" else "ELF32"} | Endian: ${if (meta.isLittleEndian) "Little" else "Big"} | Arch: ${meta.machineName}")
                        appendLine("Type: ${meta.typeName} | Symbols: ${if (hasSymtab) "Unstripped (.symtab present)" else "Stripped (.dynsym only)"}")
                        appendLine("Headers: ${meta.phNum} program, ${meta.shNum} section")
                        append("Sections: ${secNames.joinToString(", ")}")
                    }
                } catch (e: Exception) {
                    "[MCP Tool Error] ELF parse error: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            "elf_symbols" -> {
                val rawPath = args.optString("path", "").trim()
                if (rawPath.isBlank()) return "[MCP Tool Error] Missing 'path'"
                val filter = args.optString("filter", "").trim()
                val soFile = resolveInspectableFile(rootDir, rawPath)
                    ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                if (!soFile.isFile) return "[MCP Tool Error] File not found: ${soFile.path}"
                try {
                    val meta = parseElfMeta(soFile)
                    val order = if (meta.isLittleEndian) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                    val needed = mutableListOf<String>()
                    val syms = mutableListOf<String>()
                    RandomAccessFile(soFile, "r").use { raf ->
                        val dynStrSec = meta.sections.firstOrNull { it.name == ".dynstr" }
                        val dynStrBytes = if (dynStrSec != null && dynStrSec.size in 1..16_000_000L) {
                            ByteArray(dynStrSec.size.toInt()).also { raf.seek(dynStrSec.offset); raf.readFully(it) }
                        } else ByteArray(0)

                        val dynSec = meta.sections.firstOrNull { it.name == ".dynamic" }
                        if (dynSec != null && dynSec.size in 1..1_000_000L && dynStrBytes.isNotEmpty()) {
                            val dBytes = ByteArray(dynSec.size.toInt()).also { raf.seek(dynSec.offset); raf.readFully(it) }
                            val db = ByteBuffer.wrap(dBytes).order(order)
                            val step = if (meta.is64) 16 else 8
                            var off = 0
                            while (off + step <= dBytes.size) {
                                val tag = if (meta.is64) db.getLong(off) else db.getInt(off).toLong()
                                val v = if (meta.is64) db.getLong(off + 8) else (db.getInt(off + 4).toLong() and 0xFFFFFFFFL)
                                if (tag == 0L) break
                                if (tag == 1L) needed.add(readCString(dynStrBytes, v.toInt()))
                                off += step
                            }
                        }

                        val symSec = meta.sections.firstOrNull { it.name == ".dynsym" }
                            ?: meta.sections.firstOrNull { it.name == ".symtab" }
                        if (symSec != null && symSec.size in 1..24_000_000L) {
                            val strSec = meta.sections.getOrNull(symSec.link) ?: dynStrSec
                            val strBytes = if (strSec != null && strSec.name == ".dynstr" && dynStrBytes.isNotEmpty()) {
                                dynStrBytes
                            } else if (strSec != null && strSec.size in 1..16_000_000L) {
                                ByteArray(strSec.size.toInt()).also { raf.seek(strSec.offset); raf.readFully(it) }
                            } else ByteArray(0)

                            val sBytes = ByteArray(symSec.size.toInt()).also { raf.seek(symSec.offset); raf.readFully(it) }
                            val sb = ByteBuffer.wrap(sBytes).order(order)
                            val ent = symSec.entSize.toInt().coerceAtLeast(if (meta.is64) 24 else 16)
                            val count = sBytes.size / ent
                            for (i in 0 until count) {
                                if (syms.size >= 100) break
                                val b = i * ent
                                val nameIdx = sb.getInt(b)
                                val symName = readCString(strBytes, nameIdx)
                                if (symName.isBlank()) continue
                                val shndx = (if (meta.is64) sb.getShort(b + 6) else sb.getShort(b + 14)).toInt() and 0xFFFF
                                val addr = if (meta.is64) sb.getLong(b + 8) else (sb.getInt(b + 4).toLong() and 0xFFFFFFFFL)
                                if (filter.isBlank() || symName.contains(filter, ignoreCase = true)) {
                                    val kindTag = if (shndx == 0) "IMP" else "EXP"
                                    syms.add("[$kindTag 0x${addr.toString(16)}] $symName")
                                }
                            }
                        }
                    }
                    if (syms.isEmpty() && findExecutable("readelf") != null) {
                        val reBin = findExecutable("readelf")!!
                        return runShortCommand(listOf(reBin, "-Ws", soFile.absolutePath), rootDir)
                    }
                    buildString {
                        appendLine("DT_NEEDED (${needed.size}): ${needed.joinToString(", ").ifBlank { "none" }}")
                        appendLine("Symbols (${syms.size} shown):")
                        syms.forEach { appendLine("  $it") }
                    }.trim()
                } catch (e: Exception) {
                    "[MCP Tool Error] ELF symbols error: ${e.message ?: e.javaClass.simpleName}"
                }
            }

            "elf_strings" -> {
                val rawPath = args.optString("path", "").trim()
                if (rawPath.isBlank()) return "[MCP Tool Error] Missing 'path'"
                val query = args.optString("query", "").trim()
                val minLen = args.optInt("minLen", 6).coerceIn(3, 64)
                val soFile = resolveInspectableFile(rootDir, rawPath)
                    ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                if (!soFile.isFile) return "[MCP Tool Error] File not found: ${soFile.path}"
                val hits = mutableListOf<String>()
                val cur = StringBuilder()
                BufferedInputStream(soFile.inputStream(), 16 * 1024).use { bis ->
                    var b: Int
                    while (bis.read().also { b = it } != -1) {
                        if (b in 0x20..0x7E) {
                            if (cur.length < 240) cur.append(b.toChar())
                        } else {
                            if (cur.length >= minLen) {
                                val s = cur.toString()
                                if (query.isBlank() || s.contains(query, ignoreCase = true)) {
                                    hits.add(s)
                                    if (hits.size >= 80) break
                                }
                            }
                            cur.setLength(0)
                        }
                    }
                }
                if (hits.isEmpty()) "No strings >= $minLen chars found${if (query.isNotBlank()) " matching '$query'" else ""}."
                else hits.joinToString("\n")
            }

            else -> "[MCP Tool Error] Unknown ELF inspector tool: $toolName"
        }
    }

    private fun handleIl2CppHelperTool(toolName: String, args: JSONObject, rootDir: File): String {
        return when (toolName) {
            "il2cpp_search" -> {
                val query = args.optString("query", "").trim()
                val rawPath = args.optString("filePath", "").trim()
                val targetFile = if (rawPath.isNotBlank()) {
                    resolveInspectableFile(rootDir, rawPath) ?: return "[MCP Tool Error] Invalid or disallowed path: $rawPath"
                } else {
                    rootDir.walkTopDown().maxDepth(5).firstOrNull { f ->
                        f.isFile && f.name.lowercase(Locale.ROOT) in setOf("dump.cs", "il2cpp.h", "script.json")
                    } ?: return "IL2CPP & Offset Helper ready (no dump.cs / il2cpp.h / script.json in workspace; pass 'filePath' and 'query' to stream-search)."
                }
                if (!targetFile.isFile) return "[MCP Tool Error] File not found: ${targetFile.path}"
                if (query.isBlank()) {
                    return "IL2CPP file ready: ${targetFile.name} (${String.format(Locale.US, "%.2f", targetFile.length() / (1024.0 * 1024.0))} MB). Pass 'query' to search classes/methods/offsets."
                }
                val results = mutableListOf<String>()
                var currentClass = ""
                var prevLine = ""
                var lineNo = 0
                targetFile.bufferedReader(Charsets.UTF_8).use { br ->
                    while (results.size < 50) {
                        val line = br.readLine() ?: break
                        lineNo++
                        val trimmed = line.trim()
                        if (trimmed.contains(" class ") || trimmed.contains(" struct ") || trimmed.startsWith("class ") || trimmed.startsWith("public class ")) {
                            currentClass = trimmed.substringBefore(" : ").take(120)
                        }
                        if (trimmed.contains(query, ignoreCase = true)) {
                            val ctxPrefix = if (currentClass.isNotBlank() && !trimmed.contains(currentClass)) "[$currentClass] " else ""
                            val rvaHint = if (prevLine.contains("RVA:", ignoreCase = true) || prevLine.contains("Offset:", ignoreCase = true)) {
                                "${prevLine.trim()} | "
                            } else ""
                            results.add("L$lineNo $ctxPrefix$rvaHint${trimmed.take(200)}")
                        }
                        prevLine = line
                    }
                }
                if (results.isEmpty()) "No IL2CPP matches for '$query' in ${targetFile.name}."
                else results.joinToString("\n")
            }

            "arm_patch_calc" -> {
                val arch = args.optString("arch", "arm64").trim().lowercase(Locale.ROOT)
                val instr = args.optString("instruction", "").trim()
                if (instr.isBlank()) return "[MCP Tool Error] Missing 'instruction'"

                // Deterministic hex/decimal arithmetic helper (e.g., "0x1234 + 0x50")
                val mathMatch = Regex("""^\s*(0x[0-9a-fA-F]+|\d+)\s*([+\-])\s*(0x[0-9a-fA-F]+|\d+)\s*$""").find(instr)
                if (mathMatch != null) {
                    fun parseNum(s: String): Long = if (s.startsWith("0x", true)) s.substring(2).toLong(16) else s.toLong()
                    val a = parseNum(mathMatch.groupValues[1])
                    val op = mathMatch.groupValues[2]
                    val b = parseNum(mathMatch.groupValues[3])
                    val res = if (op == "+") a + b else a - b
                    return "Offset Math: 0x${a.toString(16).uppercase(Locale.ROOT)} $op 0x${b.toString(16).uppercase(Locale.ROOT)} = 0x${res.toString(16).uppercase(Locale.ROOT)} (dec: $res)"
                }

                val norm = instr.lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ").trim()
                val immMatch = Regex("""mov\s+(w0|x0|r0)\s*,\s*#?(-?0x[0-9a-f]+|-?\d+)(?:\s*;\s*(?:ret|bx lr))?""").find(norm)
                if (immMatch != null) {
                    val reg = immMatch.groupValues[1]
                    val rawVal = immMatch.groupValues[2]
                    val imm = if (rawVal.startsWith("-0x")) -rawVal.substring(3).toLong(16)
                    else if (rawVal.startsWith("0x")) rawVal.substring(2).toLong(16)
                    else rawVal.toLong()
                    val hasRet = norm.contains("ret") || norm.contains("bx lr")
                    if (arch.contains("arm64") || arch.contains("aarch64") || reg == "w0" || reg == "x0") {
                        val is64 = reg == "x0"
                        if (imm in 0..65535) {
                            val insn = (if (is64) 0xD2800000L else 0x52800000L) or ((imm and 0xFFFFL) shl 5)
                            val hexMov = toLittleEndianHex32(insn.toInt())
                            return if (hasRet) "ARM64 ($reg=#$imm; ret): $hexMov C0 03 5F D6" else "ARM64 ($reg=#$imm): $hexMov"
                        } else if (imm == -1L) {
                            val insn = if (is64) 0x92800000L else 0x12800000L // MOVN x0/w0, #0 -> -1
                            val hexMov = toLittleEndianHex32(insn.toInt())
                            return if (hasRet) "ARM64 ($reg=#-1; ret): $hexMov C0 03 5F D6" else "ARM64 ($reg=#-1): $hexMov"
                        }
                    } else if (imm in 0..255) {
                        val insn = 0xE3A00000.toInt() or imm.toInt()
                        val hexMov = toLittleEndianHex32(insn)
                        return if (hasRet) "ARMv7 (r0=#$imm; bx lr): $hexMov 1E FF 2F E1" else "ARMv7 (r0=#$imm): $hexMov"
                    }
                }

                when {
                    arch.contains("thumb") -> when (norm) {
                        "ret", "bx lr" -> "Thumb-2 bx lr: 70 47"
                        "nop" -> "Thumb-2 nop: 00 BF"
                        "return true", "true", "1" -> "Thumb-2 return true (movs r0, #1; bx lr): 01 20 70 47"
                        "return false", "false", "0" -> "Thumb-2 return false (movs r0, #0; bx lr): 00 20 70 47"
                        else -> "Unsupported Thumb-2 shorthand '$instr'. Supported: ret, nop, return true/false, mov r0, #N; bx lr"
                    }
                    arch.contains("armv7") || arch == "arm" -> when (norm) {
                        "ret", "bx lr" -> "ARMv7 bx lr: 1E FF 2F E1"
                        "nop" -> "ARMv7 nop: 00 F0 20 E3"
                        "return true", "true", "1" -> "ARMv7 return true (mov r0, #1; bx lr): 01 00 A0 E3 1E FF 2F E1"
                        "return false", "false", "0" -> "ARMv7 return false (mov r0, #0; bx lr): 00 00 A0 E3 1E FF 2F E1"
                        else -> "Unsupported ARMv7 shorthand '$instr'. Supported: ret, bx lr, nop, return true/false, mov r0, #0..255; bx lr"
                    }
                    else -> when (norm) {
                        "ret" -> "ARM64 ret: C0 03 5F D6"
                        "nop" -> "ARM64 nop: 1F 20 03 D5"
                        "return true", "true", "1" -> "ARM64 return true (mov w0, #1; ret): 20 00 80 52 C0 03 5F D6"
                        "return false", "false", "0" -> "ARM64 return false (mov w0, #0; ret): 00 00 80 52 C0 03 5F D6"
                        else -> "Unsupported ARM64 shorthand '$instr'. Supported: ret, nop, return true/false, mov w0/x0, #0..65535; ret, or hex offset math"
                    }
                }
            }

            else -> "[MCP Tool Error] Unknown IL2CPP helper tool: $toolName"
        }
    }

    private fun toLittleEndianHex32(value: Int): String {
        val b0 = value and 0xFF
        val b1 = (value ushr 8) and 0xFF
        val b2 = (value ushr 16) and 0xFF
        val b3 = (value ushr 24) and 0xFF
        return String.format(Locale.US, "%02X %02X %02X %02X", b0, b1, b2, b3)
    }

    private inline fun runReadOnlySqlite(file: File, block: (SQLiteDatabase) -> String): String {
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            block(db)
        } catch (e: Exception) {
            "[MCP Tool Error] SQLite error: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            try { db?.close() } catch (_: Exception) {}
        }
    }

    private fun resolveMemoryFile(context: Context): File {
        val home = try { Environment.HOME } catch (_: Throwable) { null }
        val base = if (home != null && (home.exists() || home.mkdirs())) home else context.filesDir
        return File(base, ".acs/mcp_memory.json")
    }

    private fun resolveRootDir(context: Context, projectRoot: File?): File {
        if (projectRoot != null && projectRoot.isDirectory) return projectRoot
        val home = try { Environment.HOME } catch (_: Throwable) { null }
        return if (home != null && home.isDirectory) home else context.filesDir
    }

    private fun resolveSafeChild(
        rootDir: File,
        rawPath: String,
        actionLabel: String = "Access Path"
    ): File? {
        val candidate = File(rawPath)
        val resolved = if (candidate.isAbsolute) candidate else File(rootDir, rawPath)
        return try {
            val rootCanon = rootDir.canonicalPath
            val targetCanon = resolved.canonicalPath
            if (targetCanon == rootCanon || targetCanon.startsWith(rootCanon + File.separator)) {
                File(targetCanon)
            } else {
                val approved = runBlocking {
                    ActionPolicyGate.requestOutOfWorkspaceAccess(
                        actionLabel = actionLabel,
                        targetPath = targetCanon,
                        projectRoot = rootDir,
                        engineLabel = "MCP"
                    )
                }
                if (approved) File(targetCanon) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findExecutable(name: String): String? {
        val binDir = try { Environment.BIN_DIR } catch (_: Throwable) { null }
        val prefix = try { Environment.PREFIX } catch (_: Throwable) { null }
        val home = try { Environment.HOME } catch (_: Throwable) { null }
        val candidates = listOfNotNull(
            binDir?.let { File(it, name) },
            prefix?.let { File(it, "bin/$name") },
            home?.let { File(it, ".acs/mcp/bin/$name") }
        )
        candidates.firstOrNull { it.exists() && it.isFile }?.let { return it.absolutePath }
        return System.getenv("PATH")?.split(':')
            ?.map { File(it, name) }
            ?.firstOrNull { it.exists() && it.canExecute() }
            ?.absolutePath
    }

    private fun runShortCommand(cmd: List<String>, workDir: File): String {
        return try {
            val proc = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            proc.waitFor(4, TimeUnit.SECONDS)
            if (proc.isAlive) proc.destroyForcibly()
            out.trim().take(8000).ifBlank { "(empty command output)" }
        } catch (e: Exception) {
            "Command unavailable (${cmd.firstOrNull()}): ${e.message}"
        }
    }

    const val TOOL_ANDROID_HOST_BUILD = "android_host_build"
    const val TOOL_GET_IDE_DIAGNOSTICS = "get_ide_diagnostics"

    private const val ANDROID_HOST_BUILD_SCHEMA =
        """{"type":"object","properties":{"mode":{"type":"string","enum":["auto","offline_apk","offline_ndk","gradle","ndk_only"],"description":"Build mode: auto (default; runs the active IDE Build button pipeline for full APK + NDK), offline_apk/offline_ndk (full Offline NDK .so + APK packaging), gradle (full Gradle APK build), or ndk_only (.so compile only, no APK)."},"project_path":{"type":"string","description":"Optional project root directory path."},"ndk_project_path":{"type":"string","description":"Optional NDK_PROJECT_PATH (only used for mode=ndk_only)."},"abi":{"type":"string","description":"Optional APP_ABI filter (only used for mode=ndk_only)."},"clean":{"type":"boolean","description":"Run clean before building."},"dry_run":{"type":"boolean","description":"Dry-run without compiling."},"tasks":{"type":"array","items":{"type":"string"},"description":"Optional Gradle tasks (default assembleDebug)."}},"required":[]}"""

    private const val GET_IDE_DIAGNOSTICS_SCHEMA =
        """{"type":"object","properties":{"max_items":{"type":"integer","description":"Max diagnostics to return (default 40)."},"severity_filter":{"type":"string","enum":["all","error","warning"],"description":"Filter by severity: all, error, or warning."},"file_filter":{"type":"string","description":"Optional filename or path substring filter."}},"required":[]}"""

    fun androidHostBuildToolDef(server: McpServerConfig? = null): McpDiscoveredTool {
        return McpDiscoveredTool(
            name = TOOL_ANDROID_HOST_BUILD,
            description = "Run the exact IDE Build button pipeline (full APK + NDK in auto/offline_apk/offline_ndk/gradle; or .so-only with ndk_only). Always asks user approval.",
            inputSchemaJson = ANDROID_HOST_BUILD_SCHEMA,
            serverId = server?.id ?: "cursed-acs-host-build",
            serverName = server?.name ?: "CURSED ACS Host Build",
            readOnlyHint = false
        )
    }

    fun getIdeDiagnosticsToolDef(server: McpServerConfig? = null): McpDiscoveredTool {
        return McpDiscoveredTool(
            name = TOOL_GET_IDE_DIAGNOSTICS,
            description = "Read IDE Error Tab, LSP diagnostics, and latest build errors.",
            inputSchemaJson = GET_IDE_DIAGNOSTICS_SCHEMA,
            serverId = server?.id ?: "cursed-acs-diagnostics",
            serverName = server?.name ?: "CURSED ACS Diagnostics",
            readOnlyHint = true
        )
    }

    /**
     * Reads CURSED ACS's live Error Tab / Diagnostics / Build Output registry
     * (Clangd/LSP diagnostics + latest Gradle/NDK build errors with file path, line, severity, and message).
     */
    fun executeGetIdeDiagnostics(
        context: Context,
        arguments: JSONObject,
        projectRoot: File?
    ): String {
        return try {
            val registry = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
            val effectiveRoot = projectRoot ?: registry.getProjectRoot()
                ?: SharedBuildOrchestrator.getActiveProjectDir()
            if (effectiveRoot != null && registry.getProjectRoot() == null) {
                registry.setProjectRoot(effectiveRoot)
            }
            val maxItems = arguments.optInt("max_items", 40).coerceIn(1, 150)
            val sevFilter = arguments.optString("severity_filter", "all").trim().lowercase(Locale.ROOT)
            val fileFilter = arguments.optString("file_filter", "").trim().lowercase(Locale.ROOT)

            val groups = registry.getAllProblemFileGroups()
            val lastSummary = registry.getLastBuildSummary().orEmpty()
            val buildState = registry.getBuildState().name

            if (groups.isEmpty()) {
                return buildString {
                    appendLine("IDE Diagnostics Status: $buildState")
                    if (lastSummary.isNotBlank()) appendLine("Last Build: $lastSummary")
                    append(
                        if (registry.hasProjectBeenBuilt()) {
                            "No errors or warnings currently reported in the Error Tab."
                        } else {
                            "No active LSP diagnostics or build errors yet. Run android_host_build to compile and collect errors."
                        }
                    )
                }.trim()
            }

            val items = mutableListOf<String>()
            var totalErrors = 0
            var totalWarnings = 0
            var totalInfos = 0

            for (group in groups) {
                val rawPath = if (group.file.name == "[Project Build]") {
                    "[Project Build]"
                } else if (effectiveRoot != null) {
                    runCatching { group.file.relativeTo(effectiveRoot).path.replace('\\', '/') }
                        .getOrDefault(group.file.absolutePath)
                } else {
                    group.file.absolutePath
                }
                if (fileFilter.isNotBlank() && !rawPath.lowercase(Locale.ROOT).contains(fileFilter)) {
                    continue
                }
                for (diag in group.diagnostics) {
                    val sev = diag.severity.name
                    when (sev) {
                        "ERROR" -> totalErrors++
                        "WARNING" -> totalWarnings++
                        else -> totalInfos++
                    }
                    if (sevFilter == "error" && sev != "ERROR") continue
                    if (sevFilter == "warning" && sev != "WARNING") continue
                    if (items.size >= maxItems) continue
                    val lineNum = (diag.range.start.line + 1).coerceAtLeast(1)
                    val colNum = (diag.range.start.column + 1).coerceAtLeast(1)
                    val source = diag.source.ifBlank { "IDE" }
                    val loc = if (rawPath == "[Project Build]") rawPath else "$rawPath:$lineNum:$colNum"
                    items.add("[$sev] [$source] $loc - ${diag.message.trim().replace('\n', ' ').take(300)}")
                }
            }

            buildString {
                appendLine("IDE Diagnostics (buildState=$buildState): $totalErrors error(s), $totalWarnings warning(s), $totalInfos info")
                if (lastSummary.isNotBlank()) appendLine("Last Build: $lastSummary")
                if (items.isEmpty()) {
                    appendLine("No diagnostics matched filter (severity=$sevFilter, file='${fileFilter.ifBlank { "*" }}').")
                } else {
                    appendLine()
                    items.forEach { appendLine(it) }
                    val shown = items.size
                    val matchingTotal = when (sevFilter) {
                        "error" -> totalErrors
                        "warning" -> totalWarnings
                        else -> totalErrors + totalWarnings + totalInfos
                    }
                    if (matchingTotal > shown) {
                        appendLine("... (${matchingTotal - shown} more omitted; increase max_items)")
                    }
                }
            }.trim()
        } catch (t: Throwable) {
            "[MCP Tool Error] Failed reading IDE diagnostics: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Executes Android NDK (`ndk-build`) or Gradle builds natively in CURSED ACS's Android host
     * environment (outside Ubuntu glibc PRoot so Bionic `/system/bin/sh` & `/system/bin/linker64`
     * work reliably), enforcing strict Offline NDK vs Online Gradle isolation and mandatory
     * Ask-Before-Build confirmation across ALL modes including Auto/Turbo.
     */
    fun executeAndroidHostBuild(
        context: Context,
        arguments: JSONObject,
        projectRoot: File?
    ): String {
        val baseRoot = resolveRootDir(context, projectRoot)
        val rawProjPath = arguments.optString("project_path", "").trim()
        val resolvedProjectDir = if (rawProjPath.isNotBlank()) {
            val f = resolveInspectableFile(baseRoot, rawProjPath)
            if (f == null || !f.isDirectory) {
                return "[MCP Tool Error] Invalid or missing project_path: $rawProjPath"
            }
            f
        } else {
            projectRoot?.takeIf { it.isDirectory }
                ?: SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory }
                ?: baseRoot
        }

        if (!resolvedProjectDir.exists() || !resolvedProjectDir.isDirectory) {
            return "[MCP Tool Error] Project directory does not exist: ${resolvedProjectDir.absolutePath}"
        }

        val modeArg = arguments.optString("mode", "auto").trim().lowercase(Locale.ROOT)
        val isNdkOnly = modeArg in setOf("ndk_only", "ndk-only", "ndk_so", "so_only", "ndk-build")
        val effectiveMode = when (modeArg) {
            "offline_apk", "offline_ndk", "ndk", "offline", "ndk_only", "ndk-only", "ndk_so", "so_only", "ndk-build" -> BuildMode.OFFLINE_NDK
            "gradle", "online", "gradlew" -> BuildMode.GRADLE
            else -> SharedBuildOrchestrator.getCurrentBuildMode()
        }

        val clean = arguments.optBoolean("clean", false)
        val dryRun = arguments.optBoolean("dry_run", false)
        val requestedAbi = arguments.optString("abi", "").trim()
        val rawNdkProjectPath = arguments.optString("ndk_project_path", "").trim()

        val gradleTasks = mutableListOf<String>()
        arguments.optJSONArray("tasks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optString(i, "").trim()
                if (t.isNotBlank()) gradleTasks.add(t)
            }
        }
        if (gradleTasks.isEmpty()) gradleTasks.add("assembleDebug")
        if (clean && effectiveMode == BuildMode.GRADLE && gradleTasks.none { it == "clean" }) {
            gradleTasks.add(0, "clean")
        }

        val modeLabel = when {
            isNdkOnly -> buildString {
                append("Host Offline NDK (.so only: ndk-build")
                if (clean) append(" + clean")
                if (dryRun) append(" --dry-run")
                if (requestedAbi.isNotBlank()) append(", ABI=$requestedAbi")
                append(")")
            }
            effectiveMode == BuildMode.OFFLINE_NDK -> buildString {
                append("IDE Build — Offline NDK (Full .so + APK")
                if (clean) append(" + clean")
                if (dryRun) append(" --dry-run")
                append(")")
            }
            else -> buildString {
                append("IDE Build — Gradle (${gradleTasks.joinToString(" ")}")
                if (dryRun) append(" --dry-run")
                append(")")
            }
        }

        val decision = runBlocking {
            ActionPolicyGate.requestPreBuildConfirmation(
                projectName = resolvedProjectDir.name,
                buildModeLabel = modeLabel,
                modifiedFilesCount = 0
            )
        }
        if (decision != BuildApprovalDecision.BUILD_AND_FIX_ERRORS) {
            return "Build cancelled by user."
        }

        return when {
            isNdkOnly -> runHostOfflineNdkOnlyBuild(
                projectDir = resolvedProjectDir,
                rawNdkProjectPath = rawNdkProjectPath,
                requestedAbi = requestedAbi,
                clean = clean,
                dryRun = dryRun
            )
            effectiveMode == BuildMode.OFFLINE_NDK -> runHostUnifiedIdeBuild(
                context = context,
                projectDir = resolvedProjectDir,
                requestedMode = BuildMode.OFFLINE_NDK,
                gradleTasks = gradleTasks,
                clean = clean,
                dryRun = dryRun,
                rawNdkProjectPath = rawNdkProjectPath,
                requestedAbi = requestedAbi
            )
            else -> runHostGradleBuild(
                projectDir = resolvedProjectDir,
                tasks = gradleTasks,
                dryRun = dryRun
            )
        }
    }

    private fun runHostUnifiedIdeBuild(
        context: Context,
        projectDir: File,
        requestedMode: BuildMode,
        gradleTasks: List<String>,
        clean: Boolean,
        dryRun: Boolean,
        rawNdkProjectPath: String,
        requestedAbi: String
    ): String {
        if (dryRun) {
            return runHostOfflineNdkOnlyBuild(
                projectDir = projectDir,
                rawNdkProjectPath = rawNdkProjectPath,
                requestedAbi = requestedAbi,
                clean = clean,
                dryRun = true
            )
        }
        if (clean) {
            runCatching {
                File(projectDir, "app/bin").deleteRecursively()
                File(projectDir, "bin").deleteRecursively()
                File(projectDir, "obj").deleteRecursively()
            }
        }
        val customTmp = runCatching { File(context.cacheDir, "offline_build_tmp") }.getOrNull()
        val res = runBlocking {
            SharedBuildOrchestrator.executeBuild(
                projectDir = projectDir,
                customTmpDir = customTmp,
                requestedMode = requestedMode,
                gradleTasks = gradleTasks
            )
        }
        val tail = res.rawLog.takeLast(4500).trim()
        val relApk = res.apkFile?.let { apk ->
            runCatching { apk.relativeTo(projectDir).path.replace('\\', '/') }.getOrDefault(apk.absolutePath)
        }
        return buildString {
            appendLine(res.formatSummary())
            if (relApk != null && res.apkFile != null) {
                appendLine("APK Relative Path: $relApk")
            }
            if (!res.isSuccess && tail.isNotBlank()) {
                appendLine()
                appendLine("=== Build Output Tail ===")
                append(tail)
            }
        }.trim()
    }

    private fun runHostOfflineNdkOnlyBuild(
        projectDir: File,
        rawNdkProjectPath: String,
        requestedAbi: String,
        clean: Boolean,
        dryRun: Boolean
    ): String {
        val activeNdk = NdkResolver.resolveOfflineNdk(projectDir)?.dir
            ?: return "[MCP Tool Error] Offline NDK not installed in ${NdkResolver.getOfflineNdkBaseDir().absolutePath}."

        val ndkBuildScript = File(activeNdk, "ndk-build").takeIf { it.exists() }
            ?: File(activeNdk, "build/ndk-build").takeIf { it.exists() }
            ?: return "[MCP Tool Error] ndk-build script not found in ${activeNdk.absolutePath}."
        if (!ndkBuildScript.canExecute()) {
            runCatching { ndkBuildScript.setExecutable(true, false) }
        }

        val explicitNdkProjDir = if (rawNdkProjectPath.isNotBlank()) {
            resolveInspectableFile(projectDir, rawNdkProjectPath)?.takeIf { it.isDirectory }
                ?: return "[MCP Tool Error] Invalid ndk_project_path: $rawNdkProjectPath"
        } else null

        val androidMkCandidates = listOfNotNull(
            explicitNdkProjDir?.let { File(it, "jni/Android.mk") },
            explicitNdkProjDir?.let { File(it, "Android.mk") },
            File(projectDir, "jni/Android.mk"),
            File(projectDir, "app/src/main/jni/Android.mk"),
            File(projectDir, "src/main/jni/Android.mk"),
            File(projectDir, "Android.mk")
        )
        val androidMk = androidMkCandidates.firstOrNull { it.exists() && it.isFile }

        if (androidMk == null && explicitNdkProjDir == null) {
            val res = runBlocking {
                SharedBuildOrchestrator.executeBuild(
                    projectDir = projectDir,
                    requestedMode = BuildMode.OFFLINE_NDK
                )
            }
            return res.formatSummary()
        }

        val jniParent = if (androidMk != null && androidMk.parentFile?.name == "jni") {
            androidMk.parentFile?.parentFile
        } else {
            androidMk?.parentFile
        }
        val ndkProjectDir = explicitNdkProjDir ?: jniParent ?: projectDir
        val appMk = androidMk?.parentFile?.let { File(it, "Application.mk") }?.takeIf { it.exists() && it.isFile }
        val shBinary = NdkSmokeTester().resolveShellBinary(activeNdk)
        val jobCount = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        val baseArgs = mutableListOf(
            shBinary,
            ndkBuildScript.absolutePath,
            "-j$jobCount",
            "NDK_PROJECT_PATH=${ndkProjectDir.absolutePath}"
        )
        if (androidMk != null) {
            baseArgs.add("APP_BUILD_SCRIPT=${androidMk.absolutePath}")
        }
        if (appMk != null) {
            baseArgs.add("NDK_APPLICATION_MK=${appMk.absolutePath}")
        }
        if (requestedAbi.isNotBlank()) {
            baseArgs.add("APP_ABI=$requestedAbi")
        }

        val startMs = System.currentTimeMillis()
        val combinedLog = StringBuilder()

        if (clean && !dryRun) {
            val cleanCmd = baseArgs + "clean"
            val (cleanExit, cleanOut) = executeHostProcess(cleanCmd, ndkProjectDir, activeNdk, shBinary, 60L)
            combinedLog.appendLine("=== ndk-build clean (exit=$cleanExit) ===")
            combinedLog.appendLine(cleanOut)
            if (cleanExit != 0) {
                return buildString {
                    appendLine("Status: FAILED (clean exit=$cleanExit, mode=OFFLINE_NDK)")
                    appendLine("NDK: ${activeNdk.absolutePath}")
                    appendLine("NDK_PROJECT_PATH: ${ndkProjectDir.absolutePath}")
                    appendLine()
                    append(combinedLog.toString().takeLast(6000).trim())
                }.trim()
            }
        }

        val buildCmd = baseArgs.toMutableList()
        if (dryRun) buildCmd.add("-n")
        val (exitCode, buildOut) = executeHostProcess(buildCmd, ndkProjectDir, activeNdk, shBinary, 180L)
        val durationMs = System.currentTimeMillis() - startMs
        combinedLog.appendLine("=== ndk-build${if (dryRun) " -n" else ""} (exit=$exitCode, ${durationMs}ms) ===")
        combinedLog.appendLine(buildOut)

        return buildString {
            appendLine("Status: ${if (exitCode == 0) "SUCCESS" else "FAILED"} (exit=$exitCode, mode=NDK_ONLY (.so only, no APK packaged), duration=${durationMs}ms)")
            appendLine("Note: Use android_host_build with mode=\"auto\" (default) to build & package the full APK.")
            appendLine("NDK: ${activeNdk.absolutePath}")
            appendLine("NDK_PROJECT_PATH: ${ndkProjectDir.absolutePath}")
            if (requestedAbi.isNotBlank()) appendLine("APP_ABI: $requestedAbi")
            appendLine()
            append(combinedLog.toString().takeLast(6500).trim())
        }.trim()
    }

    private fun runHostGradleBuild(
        projectDir: File,
        tasks: List<String>,
        dryRun: Boolean
    ): String {
        if (dryRun) {
            val gradlew = File(projectDir, "gradlew")
            if (gradlew.exists() && gradlew.isFile) {
                runCatching { gradlew.setExecutable(true, false) }
                val gradleNdk = NdkResolver.resolveGradleSdkNdk(projectDir)?.dir
                NdkResolver.ensureLocalProperties(projectDir, gradleNdk)
                val cmd = listOf("/system/bin/sh", gradlew.absolutePath) + tasks + "--dry-run" + "--console=plain"
                val (exitCode, out) = executeHostProcess(cmd, projectDir, gradleNdk, "/system/bin/sh", 120L)
                return buildString {
                    appendLine("Status: ${if (exitCode == 0) "SUCCESS" else "FAILED"} (exit=$exitCode, mode=GRADLE --dry-run)")
                    appendLine("Project: ${projectDir.absolutePath}")
                    appendLine()
                    append(out.takeLast(6000).trim())
                }.trim()
            }
        }
        val res = runBlocking {
            SharedBuildOrchestrator.executeBuild(
                projectDir = projectDir,
                requestedMode = BuildMode.GRADLE,
                gradleTasks = tasks
            )
        }
        val tail = res.rawLog.takeLast(4500).trim()
        val relApk = res.apkFile?.let { apk ->
            runCatching { apk.relativeTo(projectDir).path.replace('\\', '/') }.getOrDefault(apk.absolutePath)
        }
        return buildString {
            appendLine(res.formatSummary())
            if (relApk != null && res.apkFile != null) {
                appendLine("APK Relative Path: $relApk")
            }
            if (!res.isSuccess && tail.isNotBlank()) {
                appendLine()
                appendLine("=== Build Output Tail ===")
                append(tail)
            }
        }.trim()
    }

    private fun executeHostProcess(
        cmd: List<String>,
        workDir: File,
        activeNdk: File?,
        shBinary: String,
        timeoutSec: Long
    ): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(cmd)
                .directory(workDir)
                .redirectErrorStream(true)
            val env = pb.environment()
            runCatching { Environment.putEnvironment(env, false) }
            // Ensure zero PRoot/glibc env leakage into Android Bionic host binaries
            env.keys.filter { it.startsWith("PROOT_") }.forEach { env.remove(it) }
            env.remove("LD_PRELOAD")
            env.remove("LD_LIBRARY_PATH")

            val pathEntries = mutableListOf<String>()
            if (activeNdk != null && activeNdk.exists()) {
                val binDir = File(activeNdk, "bin")
                if (binDir.isDirectory) pathEntries.add(binDir.absolutePath)
                listOf("linux-arm64", "linux-aarch64", "android-aarch64", "android-arm", "linux-x86_64").forEach { host ->
                    val pBin = File(activeNdk, "prebuilt/$host/bin")
                    if (pBin.isDirectory) pathEntries.add(pBin.absolutePath)
                }
                env["ANDROID_NDK_ROOT"] = activeNdk.absolutePath
                env["ANDROID_NDK_HOME"] = activeNdk.absolutePath
                env["NDK_ROOT"] = activeNdk.absolutePath
            }
            runCatching { Environment.HOME?.let { File(it, ".acs/bin").also { d -> d.mkdirs() }.absolutePath } }
                .getOrNull()?.let { pathEntries.add(it) }
            runCatching { Environment.BIN_DIR?.takeIf { it.isDirectory }?.absolutePath }
                .getOrNull()?.let { pathEntries.add(it) }
            val existingPath = env["PATH"] ?: "/system/bin"
            env["PATH"] = (pathEntries + existingPath + "/system/bin").distinct().joinToString(":")
            env["SHELL"] = shBinary
            runCatching { Environment.HOME?.absolutePath }.getOrNull()?.let { env["HOME"] = it }
            runCatching { Environment.TMP_DIR?.takeIf { it.exists() || it.mkdirs() }?.absolutePath }
                .getOrNull()?.let { env["TMPDIR"] = it }

            val proc = ProcessTreeKiller.startIsolated(pb)
            val out = StringBuilder()
            val readerThread = Thread({
                try {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        for (line in lines) {
                            out.appendLine(line)
                            if (out.length > 24_000) {
                                out.delete(0, out.length - 18_000)
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }, "host-build-out").apply {
                isDaemon = true
                start()
            }

            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                ProcessTreeKiller.killProcessTree(proc, forceImmediate = true)
                runCatching { readerThread.join(1000L) }
                return -1 to (out.toString().trim() + "\n[Timed out after ${timeoutSec}s]").trim()
            }
            runCatching { readerThread.join(1500L) }
            proc.exitValue() to out.toString().trim()
        } catch (t: Throwable) {
            -1 to "Host build process error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun tool(
        server: McpServerConfig,
        name: String,
        description: String,
        schema: String,
        readOnly: Boolean
    ): McpDiscoveredTool {
        return McpDiscoveredTool(
            name = name,
            description = description,
            inputSchemaJson = schema,
            serverId = server.id,
            serverName = server.name,
            readOnlyHint = readOnly
        )
    }
}
