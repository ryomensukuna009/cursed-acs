package com.tom.rv2ide.artificial.tools

import com.tom.rv2ide.artificial.mcp.McpDiscoveredTool
import com.tom.rv2ide.artificial.transport.ToolDefinition
import com.tom.rv2ide.artificial.transport.ToolParameterProperty
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object AgentToolRegistry {

    const val TOOL_WEB_SEARCH = "web_search"
    const val TOOL_OPEN_URL = "open_url"
    const val TOOL_INSPECT_PROJECT = "inspect_project"
    const val TOOL_PROJECT_INFO = "project_info"
    const val TOOL_LIST_DIRECTORY = "list_directory"
    const val TOOL_LIST_DIR = "list_dir"
    const val TOOL_LIST_PROJECT_FILES = "list_project_files"
    const val TOOL_LIST_FILES = "list_files"
    const val TOOL_INSPECT_FILE_INFO = "inspect_file_info"
    const val TOOL_FILE_INFO = "file_info"
    const val TOOL_CREATE_FILE = "create_file"
    const val TOOL_WRITE_FILE = "write_file"
    const val TOOL_DELETE_FILE = "delete_file"
    const val TOOL_REMOVE_FILE = "remove_file"
    const val TOOL_SEARCH_PROJECT = "search_project"
    const val TOOL_FIND_IN_PROJECT = "find_in_project"
    const val TOOL_READ_PROJECT_FILE = "read_project_file"
    const val TOOL_READ_FILE = "read_file"
    const val TOOL_READ_FILE_RANGE = "read_file_range"
    const val TOOL_INSPECT_SYMBOL_USAGES = "inspect_symbol_usages"
    const val TOOL_FIND_SYMBOL_DEFINITION = "find_symbol_definition"
    const val TOOL_LOOKUP_SYMBOL = "lookup_symbol"
    const val TOOL_FIND_SYMBOL_REFERENCES = "find_symbol_references"
    const val TOOL_FIND_REFERENCES = "find_references"
    const val TOOL_GET_FILE_OUTLINE = "get_file_outline"
    const val TOOL_FILE_OUTLINE = "file_outline"
    const val TOOL_GET_TYPE_HIERARCHY = "get_type_hierarchy"
    const val TOOL_TYPE_HIERARCHY = "type_hierarchy"
    const val TOOL_RESOLVE_IMPORT = "resolve_import"
    const val TOOL_RESOLVE_AND_INSERT_IMPORT = "resolve_and_insert_import"
    const val TOOL_GET_PROJECT_BUILD_CONFIGURATION = "get_project_build_configuration"
    const val TOOL_GET_CURRENT_BUILD_MODE = "get_current_build_mode"
    const val TOOL_GET_LAST_BUILD_RESULT = "get_last_build_result"
    const val TOOL_GET_BUILD_DIAGNOSTICS = "get_build_diagnostics"
    const val TOOL_GET_DIAGNOSTICS = "get_diagnostics"
    const val TOOL_READ_BUILD_LOG = "read_build_log"
    const val TOOL_GET_BUILD_LOG = "get_build_log"
    const val TOOL_BUILD_CURRENT_PROJECT = "build_current_project"
    const val TOOL_BUILD_PROJECT = "build_project"
    const val TOOL_APPLY_FILE_CHANGES = "apply_file_changes"
    const val TOOL_APPLY_PROJECT_PATCH = "apply_project_patch"
    const val TOOL_APPLY_PATCH = "apply_patch"
    const val TOOL_ROLLBACK_AGENT_BATCH = "rollback_agent_batch"
    const val TOOL_GET_HISTORICAL_TOOL_OUTPUT = "get_historical_tool_output"
    const val TOOL_RUN_TERMINAL_COMMAND = "run_terminal_command"
    const val TOOL_EXECUTE_COMMAND = "execute_command"
    const val TOOL_MANAGE_TERMINAL_PROCESS = "manage_terminal_process"
    const val TOOL_TERMINAL_PROCESS = "terminal_process"
    const val TOOL_INSPECT_HISTORICAL_OUTPUT = "inspect_historical_output"
    const val TOOL_MEMORY_UPDATE = "memory_update"
    const val TOOL_MEMORY_DELETE = "memory_delete"
    const val TOOL_LOAD_SKILL = "load_skill"
    const val TOOL_UPDATE_PLAN = "update_plan"
    const val TOOL_LAUNCH_ANDROID_APP = "launch_android_app"
    const val TOOL_READ_DEVICE_LOGCAT = "read_device_logcat"
    const val TOOL_RUN_HOST_SHELL = "run_host_shell"
    const val TOOL_ANALYZE_PROJECT_TOOLCHAIN = "analyze_project_toolchain"
    const val TOOL_LIST_IDE_PACKAGES = "list_ide_packages"
    const val TOOL_INSTALL_IDE_PACKAGE = "install_ide_package"
    const val TOOL_CONFIGURE_PROJECT_TOOLCHAIN = "configure_project_toolchain"
    const val TOOL_AUTO_FIX_AND_INIT_PROJECT = "auto_fix_and_init_project"

    data class McpRegisteredToolBinding(
        val exposedName: String,
        val serverId: String,
        val serverName: String,
        val originalToolName: String,
        val readOnlyHint: Boolean,
        val toolDefinition: ToolDefinition
    )

    private val mcpToolBindings = ConcurrentHashMap<String, McpRegisteredToolBinding>()
    private val mcpToolNamePattern = Regex("[^a-zA-Z0-9_-]")

    val webSearchToolDefinition = ToolDefinition(
        name = TOOL_WEB_SEARCH,
        description = "Search the live web for up-to-date documentation, libraries, error messages, APIs, or factual information. Returns titles, URLs, and text snippets.",
        parameters = listOf(
            ToolParameterProperty(
                name = "query",
                type = "string",
                description = "The search query string to look up on the web.",
                required = true
            ),
            ToolParameterProperty(
                name = "limit",
                type = "integer",
                description = "Optional maximum number of search results to return (1 to 10).",
                required = false
            )
        )
    )

    val openUrlToolDefinition = ToolDefinition(
        name = TOOL_OPEN_URL,
        description = "Fetch and read the text content of a specific public HTTP(S) web page URL to inspect documentation or articles in detail.",
        parameters = listOf(
            ToolParameterProperty(
                name = "url",
                type = "string",
                description = "The full http:// or https:// URL to open and read.",
                required = true
            )
        )
    )

    val inspectProjectToolDefinition = ToolDefinition(
        name = TOOL_INSPECT_PROJECT,
        description = "Inspect the active Android project root, active build configuration (Offline NDK Builder vs Gradle), native C/C++ sources, and manifest files.",
        parameters = emptyList()
    )

    val listProjectFilesToolDefinition = ToolDefinition(
        name = TOOL_LIST_PROJECT_FILES,
        description = "List source code, resource, and configuration files in the project or a given subdirectory.",
        parameters = listOf(
            ToolParameterProperty(
                name = "subDirectory",
                type = "string",
                description = "Optional relative sub-directory path within the project to list files from (e.g. 'app/src/main/jni').",
                required = false
            ),
            ToolParameterProperty(
                name = "limit",
                type = "integer",
                description = "Maximum number of files to return (default 80).",
                required = false
            )
        )
    )

    val listDirectoryToolDefinition = ToolDefinition(
        name = TOOL_LIST_DIRECTORY,
        description = "List all files and subdirectories directly inside a directory in the workspace (including extracted game folders, APKs, assets, libraries, and binaries) with [DIR] and [FILE] markers, item counts, and file sizes.",
        parameters = listOf(
            ToolParameterProperty(
                name = "subDirectory",
                type = "string",
                description = "Optional relative sub-directory path within the project to list (e.g. '', 'farming-simulator-23-mods_0.0.0.23-an1.com', 'app/src/main/jni').",
                required = false
            ),
            ToolParameterProperty(
                name = "limit",
                type = "integer",
                description = "Maximum number of items to return (default 120).",
                required = false
            )
        )
    )

    val inspectFileInfoToolDefinition = ToolDefinition(
        name = TOOL_INSPECT_FILE_INFO,
        description = "Inspect detailed file metadata: size, read/write permissions, binary/ELF/DEX header details (ARM64/armv7a, entry points), or first 30 lines of source code.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "Relative or absolute path to the target file or directory.",
                required = true
            )
        )
    )

    val createFileToolDefinition = ToolDefinition(
        name = TOOL_CREATE_FILE,
        description = "Create a new file or completely overwrite a file in the project workspace with the specified text content. Automatically creates any missing parent directories.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "The relative path of the file to create or write (e.g. 'app/src/main/jni/ModConfig.h').",
                required = true
            ),
            ToolParameterProperty(
                name = "content",
                type = "string",
                description = "The full text content to write to the file.",
                required = true
            )
        )
    )

    val deleteFileToolDefinition = ToolDefinition(
        name = TOOL_DELETE_FILE,
        description = "Delete a file or recursively delete an entire directory within the project workspace.",
        parameters = listOf(
            ToolParameterProperty(
                name = "targetPath",
                type = "string",
                description = "The relative or absolute path of the file or directory to delete.",
                required = true
            )
        )
    )

    val searchProjectToolDefinition = ToolDefinition(
        name = TOOL_SEARCH_PROJECT,
        description = "Search across project source files for a specific string or pattern.",
        parameters = listOf(
            ToolParameterProperty(
                name = "query",
                type = "string",
                description = "The text or symbol to search for across project files.",
                required = true
            ),
            ToolParameterProperty(
                name = "fileExtension",
                type = "string",
                description = "Optional file extension to restrict search (e.g. 'kt', 'java', 'xml', 'cpp').",
                required = false
            )
        )
    )

    val readProjectFileToolDefinition = ToolDefinition(
        name = TOOL_READ_PROJECT_FILE,
        description = "Read a file or a specific 1-based line range (startLine..endLine) within the project.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "The relative or absolute path of the project file to read.",
                required = true
            ),
            ToolParameterProperty(
                name = "startLine",
                type = "integer",
                description = "Optional 1-based starting line number.",
                required = false
            ),
            ToolParameterProperty(
                name = "endLine",
                type = "integer",
                description = "Optional 1-based ending line number.",
                required = false
            )
        )
    )

    val readFileRangeToolDefinition = ToolDefinition(
        name = TOOL_READ_FILE_RANGE,
        description = "Read a specific line range from a project file.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "The relative or absolute path of the file to inspect.",
                required = true
            ),
            ToolParameterProperty(
                name = "startLine",
                type = "integer",
                description = "The 1-based starting line number to read.",
                required = true
            ),
            ToolParameterProperty(
                name = "endLine",
                type = "integer",
                description = "The 1-based ending line number to read.",
                required = true
            )
        )
    )

    val inspectSymbolUsagesToolDefinition = ToolDefinition(
        name = TOOL_INSPECT_SYMBOL_USAGES,
        description = "Find all references, imports, and usages of a class, method, variable, or XML resource ID across the project.",
        parameters = listOf(
            ToolParameterProperty(
                name = "symbol",
                type = "string",
                description = "The symbol name (e.g. 'MainActivity', 'R.layout.activity_main', 'native_init').",
                required = true
            )
        )
    )

    val findSymbolDefinitionToolDefinition = ToolDefinition(
        name = TOOL_FIND_SYMBOL_DEFINITION,
        description = "Find where a class, interface, struct, function/method, enum, or macro is defined across project source files (C/C++, Java, Kotlin), returning exact file paths, line numbers, symbol kinds, and declaration signatures.",
        parameters = listOf(
            ToolParameterProperty(
                name = "symbol",
                type = "string",
                description = "The symbol or identifier name to look up (e.g. 'InitMenu', 'FloatingModMenu', 'MainActivity', 'MAX_BUFFER').",
                required = true
            ),
            ToolParameterProperty(
                name = "kind",
                type = "string",
                description = "Optional filter by symbol kind ('class', 'interface', 'struct', 'enum', 'func', 'macro').",
                required = false
            ),
            ToolParameterProperty(
                name = "exactMatch",
                type = "boolean",
                description = "Whether to require an exact case-sensitive match (true, default) or allow case-insensitive partial match (false).",
                required = false
            )
        )
    )

    val findSymbolReferencesToolDefinition = ToolDefinition(
        name = TOOL_FIND_SYMBOL_REFERENCES,
        description = "Find all references, usages, and call sites of a symbol across project files (C/C++, Java, Kotlin), distinguishing definition sites from call sites with enclosing scopes and line numbers.",
        parameters = listOf(
            ToolParameterProperty(
                name = "symbol",
                type = "string",
                description = "The symbol or identifier name to find usages and call-sites for (e.g. 'InitMenu', 'currentMode', 'FloatingModMenu').",
                required = true
            ),
            ToolParameterProperty(
                name = "fileHint",
                type = "string",
                description = "Optional file path hint to narrow down search or prioritize relevant files (e.g. 'Main.cpp').",
                required = false
            ),
            ToolParameterProperty(
                name = "limit",
                type = "integer",
                description = "Maximum number of references to return (default 50).",
                required = false
            )
        )
    )

    val getFileOutlineToolDefinition = ToolDefinition(
        name = TOOL_GET_FILE_OUTLINE,
        description = "Get a structured outline of all symbols (classes, methods, functions, structs, enums, macros, imports) declared in a project file, with exact line numbers and signatures.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "The relative or absolute path of the project file to inspect.",
                required = true
            )
        )
    )

    val getTypeHierarchyToolDefinition = ToolDefinition(
        name = TOOL_GET_TYPE_HIERARCHY,
        description = "Get the inheritance and type hierarchy for a given class, struct, or interface across the project, including its supertypes (base classes/interfaces), known subtypes/implementers, and overridden methods.",
        parameters = listOf(
            ToolParameterProperty(
                name = "typeName",
                type = "string",
                description = "The simple or qualified name of the class, struct, or interface to inspect (e.g. 'ModMenuController', 'Activity', 'BaseAdapter').",
                required = true
            )
        )
    )

    val resolveImportToolDefinition = ToolDefinition(
        name = TOOL_RESOLVE_IMPORT,
        description = "Resolve and optionally insert the correct import statement or C/C++ #include for an unresolved symbol by searching definitions in the project RepoMap.",
        parameters = listOf(
            ToolParameterProperty(
                name = "symbol",
                type = "string",
                description = "The unresolved symbol or type name (e.g. 'Environment', 'Setup', 'MenuState').",
                required = true
            ),
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "The target file where the symbol is referenced (e.g. 'Main.cpp', 'MainActivity.kt').",
                required = true
            ),
            ToolParameterProperty(
                name = "insert",
                type = "boolean",
                description = "Whether to safely insert the import/include statement into the file on disk (default true).",
                required = false
            )
        )
    )

    val getProjectBuildConfigurationToolDefinition = ToolDefinition(
        name = TOOL_GET_PROJECT_BUILD_CONFIGURATION,
        description = "Get detailed active build configuration, including whether Offline NDK Builder or Gradle is selected, NDK directory, and build options.",
        parameters = emptyList()
    )

    val getCurrentBuildModeToolDefinition = ToolDefinition(
        name = TOOL_GET_CURRENT_BUILD_MODE,
        description = "Returns whether the IDE is currently set to 'OFFLINE_NDK' (Standalone Offline Builder) or 'GRADLE' (Standard Gradle).",
        parameters = emptyList()
    )

    val getLastBuildResultToolDefinition = ToolDefinition(
        name = TOOL_GET_LAST_BUILD_RESULT,
        description = "Get the outcome, exit code, duration, APK output path, and summary of the most recent build executed.",
        parameters = emptyList()
    )

    val getBuildDiagnosticsToolDefinition = ToolDefinition(
        name = TOOL_GET_BUILD_DIAGNOSTICS,
        description = "Get all active project diagnostics and compiler errors (full access to the Errors / Problems tab, Gradle build output, and LSP diagnostics across all project files).",
        parameters = listOf(
            ToolParameterProperty(
                name = "runId",
                type = "string",
                description = "Optional run ID from build_current_project. If omitted, uses the last build run.",
                required = false
            )
        )
    )

    val readBuildLogToolDefinition = ToolDefinition(
        name = TOOL_READ_BUILD_LOG,
        description = "Read the raw compiler/build output log from a specific build run or the last build run.",
        parameters = listOf(
            ToolParameterProperty(
                name = "runId",
                type = "string",
                description = "Optional run ID. If omitted, uses the last build run.",
                required = false
            ),
            ToolParameterProperty(
                name = "maxLines",
                type = "integer",
                description = "Maximum lines to read from the log (default 500).",
                required = false
            )
        )
    )

    val buildCurrentProjectToolDefinition = ToolDefinition(
        name = TOOL_BUILD_CURRENT_PROJECT,
        description = "Executes the real build of the active project using the shared build orchestrator (never simulated). Returns build success/failure, runId, exit code, output APK path, and diagnostics.",
        parameters = listOf(
            ToolParameterProperty(
                name = "buildMode",
                type = "string",
                description = "Optional build mode override ('OFFLINE_NDK' or 'GRADLE'). If omitted, uses active IDE mode.",
                required = false
            )
        )
    )

    val applyFileChangesToolDefinition = ToolDefinition(
        name = TOOL_APPLY_FILE_CHANGES,
        description = "Create, modify, or patch project files atomically. For single-file edits, pass 'filePath' with either 'search'+'replace' (preferred for targeted edits) or 'content' (full-file create/overwrite). For multi-file batches, pass 'codeContent' with FILE_TO_MODIFY:/FILE_TO_CREATE:/FILE_TO_PATCH: blocks.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filePath",
                type = "string",
                description = "Relative path from project root for single-file edit or creation (e.g. 'app/src/main/jni/sukuna.cpp').",
                required = false
            ),
            ToolParameterProperty(
                name = "search",
                type = "string",
                description = "Exact existing text block in the file to replace (must be paired with 'replace').",
                required = false
            ),
            ToolParameterProperty(
                name = "replace",
                type = "string",
                description = "Replacement text for the matched 'search' block (pass empty string \"\" to delete the matched block).",
                required = false
            ),
            ToolParameterProperty(
                name = "content",
                type = "string",
                description = "Complete file text when creating a new file or overwriting an entire file at 'filePath'.",
                required = false
            ),
            ToolParameterProperty(
                name = "codeContent",
                type = "string",
                description = "Optional multi-file batch payload using FILE_TO_MODIFY:, FILE_TO_CREATE:, or FILE_TO_PATCH: blocks.",
                required = false
            )
        )
    )

    val applyProjectPatchToolDefinition = ToolDefinition(
        name = TOOL_APPLY_PROJECT_PATCH,
        description = "Atomically applies safe patches or modifications to active project files using FILE_TO_MODIFY, FILE_TO_CREATE, or FILE_TO_PATCH format.",
        parameters = listOf(
            ToolParameterProperty(
                name = "codeContent",
                type = "string",
                description = "The code content or patch containing target files and replacement code.",
                required = true
            )
        )
    )

    val rollbackAgentBatchToolDefinition = ToolDefinition(
        name = TOOL_ROLLBACK_AGENT_BATCH,
        description = "Rolls back the last applied atomic change-set if validation or build fails.",
        parameters = emptyList()
    )

    val getHistoricalToolOutputToolDefinition = ToolDefinition(
        name = TOOL_GET_HISTORICAL_TOOL_OUTPUT,
        description = "Retrieve or search specific sections from a previous tool execution output that was compacted or pruned from the context window, without re-reading the entire file or re-executing commands.",
        parameters = listOf(
            ToolParameterProperty(
                name = "callId",
                type = "string",
                description = "The tool call ID from an earlier turn (e.g. 'call_123').",
                required = true
            ),
            ToolParameterProperty(
                name = "query",
                type = "string",
                description = "Optional search query string to locate specific matching lines in the historical output.",
                required = false
            ),
            ToolParameterProperty(
                name = "startLine",
                type = "integer",
                description = "Optional 1-based start line number to inspect a specific line range.",
                required = false
            ),
            ToolParameterProperty(
                name = "endLine",
                type = "integer",
                description = "Optional 1-based end line number to inspect a specific line range.",
                required = false
            )
        )
    )

    val runTerminalCommandToolDefinition = ToolDefinition(
        name = TOOL_RUN_TERMINAL_COMMAND,
        description = "Execute a shell or terminal command in the project environment. Supports both synchronous commands and long-running background processes (dev servers, file watchers) via isBackground=true or action parameter ('start', 'poll', 'read_output', 'wait', 'terminate', 'list'). Commands that modify, delete, or clean files require explicit user approval.",
        parameters = listOf(
            ToolParameterProperty(
                name = "command",
                type = "string",
                description = "The terminal/shell command string to execute (e.g. 'git status', './gradlew tasks', etc.). Required when starting a process or running foreground commands.",
                required = false
            ),
            ToolParameterProperty(
                name = "workingDir",
                type = "string",
                description = "Optional sub-directory relative to project root.",
                required = false
            ),
            ToolParameterProperty(
                name = "isBackground",
                type = "boolean",
                description = "Whether to start the command as a managed long-running background process (e.g. dev server, file watcher).",
                required = false
            ),
            ToolParameterProperty(
                name = "action",
                type = "string",
                description = "Lifecycle action for managed processes: 'execute' (default foreground), 'start' (background), 'poll', 'read_output', 'wait', 'terminate', 'list'.",
                required = false
            ),
            ToolParameterProperty(
                name = "processId",
                type = "string",
                description = "Process ID returned from a background process start (required for poll, read_output, wait, terminate).",
                required = false
            ),
            ToolParameterProperty(
                name = "cursor",
                type = "integer",
                description = "Incremental line cursor for 'read_output' action (default 0).",
                required = false
            ),
            ToolParameterProperty(
                name = "maxLines",
                type = "integer",
                description = "Maximum lines to read during 'read_output' (default 100).",
                required = false
            ),
            ToolParameterProperty(
                name = "timeoutMs",
                type = "integer",
                description = "Timeout in milliseconds for foreground execution or 'wait' action.",
                required = false
            )
        )
    )

    val manageTerminalProcessToolDefinition = ToolDefinition(
        name = TOOL_MANAGE_TERMINAL_PROCESS,
        description = "Control and inspect long-running terminal processes (dev servers, file watchers, continuous test runners). Actions: 'start', 'poll', 'read_output', 'wait', 'terminate', 'list'.",
        parameters = runTerminalCommandToolDefinition.parameters
    )

    val WEB_TOOLS: List<ToolDefinition> = listOf(
        webSearchToolDefinition,
        openUrlToolDefinition
    )


    val memoryUpdateToolDefinition = ToolDefinition(
        name = TOOL_MEMORY_UPDATE,
        description = "Store or update a persistent long-term memory about developer preferences, coding guidelines, or project instructions.",
        parameters = listOf(
            ToolParameterProperty(
                name = "type",
                type = "string",
                description = "Category of memory: 'identity', 'workflow', 'voice', or 'instruction'.",
                required = true,
                enumValues = listOf("identity", "workflow", "voice", "instruction")
            ),
            ToolParameterProperty(
                name = "content",
                type = "string",
                description = "The fact or directive to remember permanently across sessions.",
                required = true
            )
        )
    )

    val memoryDeleteToolDefinition = ToolDefinition(
        name = TOOL_MEMORY_DELETE,
        description = "Delete a persistent long-term memory entry by its UUID id.",
        parameters = listOf(
            ToolParameterProperty(
                name = "id",
                type = "string",
                description = "The UUID of the memory entry to remove.",
                required = true
            )
        )
    )

    val loadSkillToolDefinition = ToolDefinition(
        name = TOOL_LOAD_SKILL,
        description = "Load the full SKILL.md instructions and companion files list for an enabled skill by its id or name.",
        parameters = listOf(
            ToolParameterProperty(
                name = "skillName",
                type = "string",
                description = "The skill id or name to load (e.g. 'android-ndk-fix', 'code-review').",
                required = true
            )
        )
    )

    val updatePlanToolDefinition = ToolDefinition(
        name = TOOL_UPDATE_PLAN,
        description = "Publish or update a concise step-by-step checklist (2-8 steps) for multi-step tasks.",
        parameters = emptyList(),
        rawInputSchemaJson = """
            {
              "type": "object",
              "properties": {
                "steps": {
                  "type": "array",
                  "description": "Ordered list of 2 to 8 short task steps.",
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": { "type": "string", "description": "Short step label (2-7 words)." },
                      "status": { "type": "string", "enum": ["pending", "in_progress", "completed"] }
                    },
                    "required": ["title", "status"]
                  }
                }
              },
              "required": ["steps"]
            }
        """.trimIndent()
    )

    val launchAndroidAppToolDefinition = ToolDefinition(
        name = TOOL_LAUNCH_ANDROID_APP,
        description = "Launch an installed Android app on-device via PackageManager startActivity (with rish, su, and host am fallbacks). Returns structured JSON {launched, method, packageName, component, error}.",
        parameters = listOf(
            ToolParameterProperty(
                name = "package_name",
                type = "string",
                description = "Target Android application package name (e.g. com.example.app).",
                required = true
            ),
            ToolParameterProperty(
                name = "activity",
                type = "string",
                description = "Optional explicit activity component name (e.g. .MainActivity or com.example.app.MainActivity).",
                required = false
            ),
            ToolParameterProperty(
                name = "force_stop_first",
                type = "boolean",
                description = "Force-stop the app via rish/su before launching (default false).",
                required = false
            )
        )
    )

    val readDeviceLogcatToolDefinition = ToolDefinition(
        name = TOOL_READ_DEVICE_LOGCAT,
        description = "Capture device logcat across Shizuku (rish UID 2000), su root, loopback ADB, and host logcat + project/Download native log file fallbacks.",
        parameters = listOf(
            ToolParameterProperty(
                name = "filter",
                type = "string",
                description = "Optional regex or case-insensitive substring filter.",
                required = false
            ),
            ToolParameterProperty(
                name = "package_name",
                type = "string",
                description = "Optional Android package name to filter by resolved PID / package name.",
                required = false
            ),
            ToolParameterProperty(
                name = "lines",
                type = "integer",
                description = "Number of trailing logcat lines to return (default 80).",
                required = false
            ),
            ToolParameterProperty(
                name = "crash_only",
                type = "boolean",
                description = "Capture crash/error logs only (*:E, AndroidRuntime, DEBUG, libc, Fatal signal).",
                required = false
            )
        )
    )

    val runHostShellToolDefinition = ToolDefinition(
        name = TOOL_RUN_HOST_SHELL,
        description = "Execute a shell command directly in the Android host environment (NOT inside PRoot), safely handling project folders with spaces/brackets (e.g. [Imgui] c++), full Termux/system PATH, ANDROID_HOME, ANDROID_NDK_HOME, and RISH_APPLICATION_ID.",
        parameters = listOf(
            ToolParameterProperty(
                name = "command",
                type = "string",
                description = "Shell command to execute in the Android host environment.",
                required = true
            ),
            ToolParameterProperty(
                name = "workdir",
                type = "string",
                description = "Optional working directory (defaults to active project root).",
                required = false
            ),
            ToolParameterProperty(
                name = "timeout_ms",
                type = "integer",
                description = "Timeout in milliseconds (default 120000).",
                required = false
            ),
            ToolParameterProperty(
                name = "prefer_privileged",
                type = "boolean",
                description = "If true and rish/su is active, run via rish -c / su -c with cwd preserved.",
                required = false
            )
        )
    )

    val analyzeProjectToolchainToolDefinition = ToolDefinition(
        name = TOOL_ANALYZE_PROJECT_TOOLCHAIN,
        description = "Inspect opened project build requirements (AGP, Gradle, JDK, NDK, compileSdk, CMake, Android.mk/Application.mk), compare with installed IDE packages, and return missing packages & toolchain mismatches.",
        parameters = listOf(
            ToolParameterProperty(
                name = "project_path",
                type = "string",
                description = "Optional project root directory path (defaults to active project root).",
                required = false
            )
        )
    )

    val listIdePackagesToolDefinition = ToolDefinition(
        name = TOOL_LIST_IDE_PACKAGES,
        description = "List all installed and downloadable JDK, Gradle, Online NDK, Offline NDK, SDK Platform, Build-Tools, CMake, and ARM64 aapt2 packages in CURSED ACS.",
        parameters = listOf(
            ToolParameterProperty(
                name = "category",
                type = "string",
                description = "Category filter: all, jdk, gradle, online_ndk, offline_ndk, ndk, sdk, build_tools, cmake, or aapt2.",
                required = false
            ),
            ToolParameterProperty(
                name = "fetch_remote_catalog",
                type = "boolean",
                description = "Include remote downloadable catalog alongside local packages (default true).",
                required = false
            )
        )
    )

    val installIdePackageToolDefinition = ToolDefinition(
        name = TOOL_INSTALL_IDE_PACKAGE,
        description = "Download and install a JDK, Gradle, Online NDK, Offline NDK, SDK Platform, Build-Tools, CMake, or ARM64 aapt2 package via ToolchainPackageManager.",
        parameters = listOf(
            ToolParameterProperty(
                name = "category",
                type = "string",
                description = "Package category: jdk, gradle, online_ndk, offline_ndk, ndk, sdk, build_tools, cmake, or aapt2.",
                required = true
            ),
            ToolParameterProperty(
                name = "version",
                type = "string",
                description = "Package version (e.g. '17', '8.11.1', '27.2.12479018', '35', '35.0.0', '3.22.1', 'aide_ndk_arm64', or 'latest').",
                required = true
            )
        )
    )

    val configureProjectToolchainToolDefinition = ToolDefinition(
        name = TOOL_CONFIGURE_PROJECT_TOOLCHAIN,
        description = "Switch Offline NDK vs Gradle build mode, activate JDK/Gradle/NDK versions in IDE settings, and safely patch local.properties/gradle.properties (with automatic .acs/autoconfig_backup snapshot).",
        parameters = listOf(
            ToolParameterProperty(
                name = "build_mode",
                type = "string",
                description = "Optional build mode: 'OFFLINE_NDK' or 'GRADLE'.",
                required = false
            ),
            ToolParameterProperty(
                name = "jdk_version",
                type = "string",
                description = "Optional JDK version to activate (e.g. '11', '17', '21').",
                required = false
            ),
            ToolParameterProperty(
                name = "gradle_version",
                type = "string",
                description = "Optional installed Gradle version to activate.",
                required = false
            ),
            ToolParameterProperty(
                name = "ndk_version",
                type = "string",
                description = "Optional NDK version to activate.",
                required = false
            ),
            ToolParameterProperty(
                name = "apply_arm64_aapt2",
                type = "boolean",
                description = "Write ARM64 aapt2 override to gradle.properties.",
                required = false
            ),
            ToolParameterProperty(
                name = "update_local_properties",
                type = "boolean",
                description = "Write clean local.properties (sdk.dir).",
                required = false
            ),
            ToolParameterProperty(
                name = "project_path",
                type = "string",
                description = "Optional project root directory path.",
                required = false
            )
        )
    )

    val autoFixAndInitProjectToolDefinition = ToolDefinition(
        name = TOOL_AUTO_FIX_AND_INIT_PROJECT,
        description = "Run ProjectAutoFixOrchestrator end-to-end: analyze project, download missing toolchains, configure IDE + properties (with backup), initialize project, and self-heal init errors (up to 5 attempts).",
        parameters = listOf(
            ToolParameterProperty(
                name = "allow_downloads",
                type = "boolean",
                description = "Allow automatic package downloads (default true).",
                required = false
            ),
            ToolParameterProperty(
                name = "max_attempts",
                type = "integer",
                description = "Max retry attempts (1..5, default 5).",
                required = false
            ),
            ToolParameterProperty(
                name = "project_path",
                type = "string",
                description = "Optional project root directory path.",
                required = false
            )
        )
    )

    /**
     * Curated non-overlapping core toolset exposed to the LLM schema (11 core + 2 conditional web tools).
     * All legacy canonical tool names and aliases remain registered in [ALL_REGISTERED_TOOLS]
     * for non-breaking argument coercion and execution.
     */
    val ENGINEERING_TOOLS: List<ToolDefinition> = listOf(
        webSearchToolDefinition,
        openUrlToolDefinition,
        inspectProjectToolDefinition,
        listDirectoryToolDefinition,
        searchProjectToolDefinition,
        readProjectFileToolDefinition,
        getFileOutlineToolDefinition,
        applyFileChangesToolDefinition,
        deleteFileToolDefinition,
        rollbackAgentBatchToolDefinition,
        getBuildDiagnosticsToolDefinition,
        buildCurrentProjectToolDefinition,
        runTerminalCommandToolDefinition,
        launchAndroidAppToolDefinition,
        readDeviceLogcatToolDefinition,
        runHostShellToolDefinition,
        analyzeProjectToolchainToolDefinition,
        listIdePackagesToolDefinition,
        installIdePackageToolDefinition,
        configureProjectToolchainToolDefinition,
        autoFixAndInitProjectToolDefinition,
        updatePlanToolDefinition
    )

    val ALL_REGISTERED_TOOLS: List<ToolDefinition> = listOf(
        webSearchToolDefinition,
        openUrlToolDefinition,
        inspectProjectToolDefinition,
        listDirectoryToolDefinition,
        listProjectFilesToolDefinition,
        inspectFileInfoToolDefinition,
        createFileToolDefinition,
        deleteFileToolDefinition,
        searchProjectToolDefinition,
        readProjectFileToolDefinition,
        readFileRangeToolDefinition,
        inspectSymbolUsagesToolDefinition,
        findSymbolDefinitionToolDefinition,
        findSymbolReferencesToolDefinition,
        getFileOutlineToolDefinition,
        getTypeHierarchyToolDefinition,
        resolveImportToolDefinition,
        getProjectBuildConfigurationToolDefinition,
        getCurrentBuildModeToolDefinition,
        getLastBuildResultToolDefinition,
        getBuildDiagnosticsToolDefinition,
        readBuildLogToolDefinition,
        buildCurrentProjectToolDefinition,
        applyFileChangesToolDefinition,
        applyProjectPatchToolDefinition,
        rollbackAgentBatchToolDefinition,
        getHistoricalToolOutputToolDefinition,
        runTerminalCommandToolDefinition,
        manageTerminalProcessToolDefinition,
        launchAndroidAppToolDefinition,
        readDeviceLogcatToolDefinition,
        runHostShellToolDefinition,
        analyzeProjectToolchainToolDefinition,
        listIdePackagesToolDefinition,
        installIdePackageToolDefinition,
        configureProjectToolchainToolDefinition,
        autoFixAndInitProjectToolDefinition,
        memoryUpdateToolDefinition,
        memoryDeleteToolDefinition,
        loadSkillToolDefinition,
        updatePlanToolDefinition
    )

    val MUTATING_TOOL_NAMES: Set<String> = setOf(
        TOOL_CREATE_FILE,
        TOOL_WRITE_FILE,
        TOOL_DELETE_FILE,
        TOOL_REMOVE_FILE,
        TOOL_APPLY_FILE_CHANGES,
        TOOL_APPLY_PROJECT_PATCH,
        TOOL_APPLY_PATCH,
        TOOL_ROLLBACK_AGENT_BATCH,
        TOOL_BUILD_CURRENT_PROJECT,
        TOOL_BUILD_PROJECT,
        TOOL_RUN_TERMINAL_COMMAND,
        TOOL_EXECUTE_COMMAND,
        TOOL_MANAGE_TERMINAL_PROCESS,
        TOOL_TERMINAL_PROCESS,
        TOOL_LAUNCH_ANDROID_APP,
        TOOL_RUN_HOST_SHELL,
        TOOL_INSTALL_IDE_PACKAGE,
        TOOL_CONFIGURE_PROJECT_TOOLCHAIN,
        TOOL_AUTO_FIX_AND_INIT_PROJECT
    )

    fun isMutatingTool(toolName: String): Boolean {
        val mcpBinding = findMcpBinding(toolName)
        if (mcpBinding != null) {
            return !mcpBinding.readOnlyHint
        }
        val canonical = canonicalToolName(toolName)
        return MUTATING_TOOL_NAMES.contains(canonical)
    }

    val PLAN_MODE_TOOLS: List<ToolDefinition> = listOf(
        webSearchToolDefinition,
        openUrlToolDefinition,
        inspectProjectToolDefinition,
        listDirectoryToolDefinition,
        searchProjectToolDefinition,
        readProjectFileToolDefinition,
        getFileOutlineToolDefinition,
        getBuildDiagnosticsToolDefinition,
        readDeviceLogcatToolDefinition,
        analyzeProjectToolchainToolDefinition,
        listIdePackagesToolDefinition,
        updatePlanToolDefinition
    )

    val READ_ONLY_ENGINEERING_TOOLS: List<ToolDefinition> = ENGINEERING_TOOLS.filter { tool ->
        !isMutatingTool(tool.name)
    }

    fun sanitizeMcpToolName(serverId: String, serverName: String, toolName: String): String {
        val srvPart = mcpToolNamePattern.replace(serverName.trim(), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .ifEmpty { "srv" }
        val toolPart = mcpToolNamePattern.replace(toolName.trim(), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .ifEmpty { "tool" }

        val candidate = "mcp_${srvPart}_${toolPart}"
        if (candidate.length <= 64) {
            return candidate
        }
        val hash = sha256Hex6("$serverId:$toolName")
        val maxPrefixLen = 64 - 1 - hash.length
        val prefix = candidate.take(maxPrefixLen).trimEnd('_', '-')
        return "${prefix}_$hash"
    }

    private fun sha256Hex6(input: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            digest.take(3).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            (input.hashCode().toUInt().toString(16)).padStart(6, '0').take(6)
        }
    }

    @Synchronized
    fun syncMcpTools(tools: List<McpDiscoveredTool>) {
        mcpToolBindings.clear()
        for (tool in tools) {
            var exposedName = sanitizeMcpToolName(tool.serverId, tool.serverName, tool.name)
            if (mcpToolBindings.containsKey(exposedName)) {
                val hash = sha256Hex6("${tool.serverId}:${tool.name}:${mcpToolBindings.size}")
                val baseMax = (64 - 1 - hash.length).coerceAtLeast(1)
                exposedName = "${exposedName.take(baseMax)}_$hash"
            }
            val cleanDesc = buildString {
                append("[MCP: ").append(tool.serverName).append("] ")
                append(tool.description.ifBlank { "External tool '${tool.name}' from MCP server '${tool.serverName}'." })
            }.take(512)
            val normalizedSchema = ToolDefinition.sanitizeMcpInputSchema(tool.inputSchemaJson).toString()
            val def = ToolDefinition(
                name = exposedName,
                description = cleanDesc,
                parameters = emptyList(),
                rawInputSchemaJson = normalizedSchema
            )
            mcpToolBindings[exposedName] = McpRegisteredToolBinding(
                exposedName = exposedName,
                serverId = tool.serverId,
                serverName = tool.serverName,
                originalToolName = tool.name,
                readOnlyHint = tool.readOnlyHint,
                toolDefinition = def
            )
        }
    }

    fun isMcpTool(toolName: String): Boolean = findMcpBinding(toolName) != null

    fun findMcpBinding(toolName: String): McpRegisteredToolBinding? {
        val trimmed = toolName.trim()
        return mcpToolBindings[trimmed]
            ?: mcpToolBindings.entries.firstOrNull { it.key.equals(trimmed, ignoreCase = true) }?.value
            ?: mcpToolBindings.values.firstOrNull { it.originalToolName.equals(trimmed, ignoreCase = true) }
    }

    fun getMcpToolDefinitions(readOnlyOnly: Boolean = false): List<ToolDefinition> {
        if (mcpToolBindings.isEmpty()) return emptyList()
        return mcpToolBindings.values
            .filter { !readOnlyOnly || it.readOnlyHint }
            .sortedBy { it.exposedName }
            .map { it.toolDefinition }
    }

    fun getExposedNameForMcpTool(serverId: String, originalToolName: String): String? {
        return mcpToolBindings.values.firstOrNull {
            it.serverId == serverId && it.originalToolName == originalToolName
        }?.exposedName
    }

    fun findToolDefinition(toolName: String): ToolDefinition? {
        findMcpBinding(toolName)?.let { return it.toolDefinition }
        val canonical = canonicalToolName(toolName)
        return ALL_REGISTERED_TOOLS.find { canonicalToolName(it.name) == canonical }
    }

    /**
     * Returns tool definitions advertised to the model based on the active agent execution mode.
     * - Zero Prompt Bloat: MCP tools and `load_skill` are ONLY included when active/enabled.
     */
    fun getToolsForExecutionMode(
        mode: com.tom.rv2ide.artificial.policy.AgentExecutionMode,
        isEditAuthorized: Boolean = false,
        webSearchReady: Boolean = true,
        includeMcpTools: Boolean = true,
        includeLoadSkill: Boolean = false
    ): List<ToolDefinition> {
        val baseTools = if (mode == com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE) {
            PLAN_MODE_TOOLS
        } else {
            ENGINEERING_TOOLS
        }
        val filteredBase = if (!webSearchReady) {
            baseTools.filter {
                val canonical = canonicalToolName(it.name)
                canonical != TOOL_WEB_SEARCH && canonical != TOOL_OPEN_URL
            }
        } else {
            baseTools
        }
        val mcpTools = if (includeMcpTools) {
            getMcpToolDefinitions(readOnlyOnly = (mode == com.tom.rv2ide.artificial.policy.AgentExecutionMode.PLAN_MODE))
        } else {
            emptyList()
        }
        val skillTools = if (includeLoadSkill) listOf(loadSkillToolDefinition) else emptyList()
        if (mcpTools.isEmpty() && skillTools.isEmpty()) return filteredBase
        return filteredBase + skillTools + mcpTools
    }

    /**
     * Resolves alias tool names to canonical registered names.
     */
    fun canonicalToolName(toolName: String): String {
        val trimmed = toolName.trim()
        findMcpBinding(trimmed)?.let { return it.exposedName }
        return when (trimmed.lowercase()) {
            "search_web", "google_search", "websearch" -> TOOL_WEB_SEARCH
            "fetch_url", "browse_url", "web_fetch", "openurl" -> TOOL_OPEN_URL
            TOOL_LIST_DIR, "dir", "ls" -> TOOL_LIST_DIRECTORY
            TOOL_WRITE_FILE, "new_file" -> TOOL_CREATE_FILE
            TOOL_REMOVE_FILE, "delete_directory", "remove_directory", "rm" -> TOOL_DELETE_FILE
            TOOL_FILE_INFO, "inspect_binary_file" -> TOOL_INSPECT_FILE_INFO
            TOOL_READ_FILE -> TOOL_READ_PROJECT_FILE
            TOOL_LIST_FILES -> TOOL_LIST_PROJECT_FILES
            TOOL_FIND_IN_PROJECT -> TOOL_SEARCH_PROJECT
            TOOL_LOOKUP_SYMBOL -> TOOL_FIND_SYMBOL_DEFINITION
            TOOL_FIND_REFERENCES -> TOOL_FIND_SYMBOL_REFERENCES
            TOOL_FILE_OUTLINE -> TOOL_GET_FILE_OUTLINE
            TOOL_TYPE_HIERARCHY -> TOOL_GET_TYPE_HIERARCHY
            TOOL_RESOLVE_AND_INSERT_IMPORT -> TOOL_RESOLVE_IMPORT
            TOOL_BUILD_PROJECT -> TOOL_BUILD_CURRENT_PROJECT
            TOOL_GET_DIAGNOSTICS -> TOOL_GET_BUILD_DIAGNOSTICS
            TOOL_GET_BUILD_LOG -> TOOL_READ_BUILD_LOG
            TOOL_APPLY_PROJECT_PATCH, TOOL_APPLY_PATCH -> TOOL_APPLY_FILE_CHANGES
            TOOL_PROJECT_INFO -> TOOL_INSPECT_PROJECT
            TOOL_INSPECT_HISTORICAL_OUTPUT -> TOOL_GET_HISTORICAL_TOOL_OUTPUT
            TOOL_EXECUTE_COMMAND, TOOL_MANAGE_TERMINAL_PROCESS, TOOL_TERMINAL_PROCESS, "run_command", "execute_command", "bash", "sh", "terminal", "exec", "shell" -> TOOL_RUN_TERMINAL_COMMAND
            "launch_app", "start_android_app", "open_android_app" -> TOOL_LAUNCH_ANDROID_APP
            "read_logcat", "logcat", "device_logcat" -> TOOL_READ_DEVICE_LOGCAT
            "host_shell", "run_android_shell" -> TOOL_RUN_HOST_SHELL
            "analyze_toolchain", "check_toolchain", "inspect_toolchain" -> TOOL_ANALYZE_PROJECT_TOOLCHAIN
            "list_packages", "list_toolchains" -> TOOL_LIST_IDE_PACKAGES
            "install_package", "download_ide_package", "download_toolchain" -> TOOL_INSTALL_IDE_PACKAGE
            "configure_toolchain", "switch_toolchain", "set_toolchain" -> TOOL_CONFIGURE_PROJECT_TOOLCHAIN
            "auto_fix_project", "auto_configure_project", "fix_project_init" -> TOOL_AUTO_FIX_AND_INIT_PROJECT
            else -> trimmed
        }
    }

    fun isRegistered(toolName: String): Boolean {
        if (isMcpTool(toolName)) return true
        val canonical = canonicalToolName(toolName)
        return ALL_REGISTERED_TOOLS.any { it.name == canonical } || canonical == TOOL_APPLY_FILE_CHANGES
    }

    fun getRegisteredToolNames(): List<String> {
        return ALL_REGISTERED_TOOLS.map { it.name }
    }
}
