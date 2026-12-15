/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *  REA (Reverse Engineer Anything) Manager adapted from ANTIGEM for CURSED ACS.
 *  Manages reverse engineering toolchains (JADX, Apktool, Node.js, REA MCP, proot-distro, native tools).
 */

package com.tom.rv2ide.artificial.rea

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object ReaManager {
    private const val TAG = "ReaManager"
    private const val PREFS = "rea_settings"

    const val DEFAULT_SOURCE = "Santoshkurmi/antigem_plugins@main"
    const val PLUGIN_ID = "reverse-engineer-anything"
    const val CONTAINER = "ubuntu"
    const val REA_HOMEPAGE = "https://github.com/morluto/rea"

    private const val TERMUX_FILES = "/data/data/com.tom.rv2ide/files"
    const val LAUNCHER = "$TERMUX_FILES/usr/bin/rea-mcp"
    private const val JAVA_BIN = "usr/lib/jvm/java-21-openjdk-arm64/bin/java"
    private const val JADX_JAR = "root/tools/jadx-headless-mcp-0.7.1-all.jar"

    enum class Component(
        val step: String,
        val label: String,
        val description: String,
        val size: String,
        val required: Boolean
    ) {
        CONTAINER("container", "Ubuntu container", "proot-distro Ubuntu container for REA analysis.", "≈150 MB", true),
        BASE("base", "Base tools", "curl, Python, git, unzip, procps. Required for decompilers.", "≈60 MB", true),
        JAVA("java", "Java 21", "OpenJDK 21 headless for JADX and apktool execution.", "≈290 MB", true),
        NODE("node", "Node.js 24", "Node runtime for REA MCP server.", "≈240 MB", true),
        REA("rea", "REA Core", "REA's command and MCP server (npm rea-agents).", "≈60 MB", true),
        JADX("jadx", "JADX decompiler", "jadx-headless-mcp: decompiles APK/DEX to Java/Kotlin source.", "≈45 MB", true),
        APKTOOL("apktool", "Apktool", "Extracts and decodes AndroidManifest.xml, resources, and smali.", "≈16 MB", true),
        LAUNCHER("launcher", "MCP launcher", "rea-mcp launcher and tool group filters.", "<1 MB", true),
        NATIVE("native", "Native code tools", "objdump and rizin for ELF .so binaries and JNI analysis.", "≈40 MB", false),
        ADB("adb", "ADB Bridge", "Bridge for inspecting live device packages, logs, and screenshots.", "≈10 MB", false),
        HERMES("hermes", "React Native (hermes-dec)", "Decompiles Hermes bytecode index.android.bundle.", "≈40 MB", false),
        DEBUG("debug", "GDB Debugger", "GDB debugger for native binaries.", "≈70 MB", false),
        FIRMWARE("firmware", "Firmware (binwalk)", "Binwalk to scan and extract firmware archives.", "≈30 MB", false);

        val needs: List<Component>
            get() = when (this) {
                CONTAINER, ADB -> emptyList()
                BASE, JAVA, LAUNCHER, NATIVE, DEBUG, FIRMWARE -> listOf(CONTAINER)
                NODE -> listOf(CONTAINER, BASE)
                REA -> listOf(CONTAINER, BASE, NODE)
                JADX, APKTOOL -> listOf(CONTAINER, BASE, JAVA)
                HERMES -> listOf(CONTAINER, BASE)
            }
    }

    data class Tool(
        val name: String,
        val title: String,
        val description: String,
        val required: List<String> = emptyList(),
        val bytes: Int = 0,
        val changes: Boolean = false
    )

    enum class Mode(val env: String) {
        ON_DEMAND("lazy"),
        DIRECT("direct")
    }

    data class Group(
        val id: String,
        val name: String,
        val description: String,
        val builtin: Boolean,
        val tools: List<String>
    )

    data class State(
        val ready: Boolean = false,
        val installed: Set<Component> = emptySet(),
        val reaVersion: String? = null,
        val tools: List<Tool> = emptyList(),
        val mode: Mode = Mode.ON_DEMAND,
        val isBusy: Boolean = false,
        val message: String? = null
    )

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val BUILTIN_GROUPS = listOf(
        Group("android", "Android Packages", "APKs, DEX bytecode, JADX decompilation, manifests, and resources", true, listOf(
            "inspect_android_package", "decompile_class", "get_manifest_info", "list_apk_classes", "search_symbols", "extract_apk_resources"
        )),
        Group("native", "Native Binaries", "ELF, .so shared libraries, JNI exports, and assembly disassembly", true, listOf(
            "open_binary", "inspect_artifact", "disassemble_function", "get_exported_symbols", "find_cross_references"
        )),
        Group("instrumentation", "Dynamic Hooks & Frida", "Frida hooking, memory inspection, and runtime trace", true, listOf(
            "generate_frida_hook", "trace_method_calls", "patch_memory_offset", "list_loaded_modules"
        )),
        Group("web", "JavaScript & Hermes", "React Native Hermes bytecode and Electron bundles", true, listOf(
            "analyze_javascript_application", "decompile_hermes_bundle"
        ))
    )

    fun init(context: Context) {
        scope.launch {
            checkInstallationStatus(context)
        }
    }

    suspend fun checkInstallationStatus(context: Context): State = withContext(Dispatchers.IO) {
        val installed = mutableSetOf<Component>()
        val filesDir = context.filesDir

        val termuxPrefix = File(filesDir, "usr")
        val prootUbuntu = File(termuxPrefix, "var/lib/proot-distro/installed-rootfs/$CONTAINER")
        if (prootUbuntu.exists()) {
            installed.add(Component.CONTAINER)
        }

        val launcherFile = File(LAUNCHER)
        if (launcherFile.exists() && launcherFile.canExecute()) {
            installed.add(Component.LAUNCHER)
        }

        val jadxFile = File(prootUbuntu, JADX_JAR)
        if (jadxFile.exists()) {
            installed.add(Component.JADX)
        }

        val defaultTools = BUILTIN_GROUPS.flatMap { it.tools }.distinct().map {
            Tool(name = it, title = it.replace('_', ' ').replaceFirstChar { c -> if (c.isLowerCase()) c.titlecase() else c.toString() }, description = "REA tool: $it")
        }

        val newState = State(
            ready = installed.contains(Component.CONTAINER) || File(".agents/skills/rea").exists(),
            installed = installed,
            tools = defaultTools,
            mode = Mode.ON_DEMAND
        )
        _state.value = newState
        newState
    }

    fun getBuiltinGroups(): List<Group> = BUILTIN_GROUPS

    fun isReaAvailable(): Boolean {
        return _state.value.ready || File(".agents/skills/rea/SKILL.md").exists() || File(".agents/skills/reverse-engineer-anything/SKILL.md").exists()
    }
}
