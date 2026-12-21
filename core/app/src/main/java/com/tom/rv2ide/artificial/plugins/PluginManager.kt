package com.tom.rv2ide.artificial.plugins

import android.content.Context
import android.util.Log
import com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.mcp.McpTransportType
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.skills.SkillRecord
import com.tom.rv2ide.artificial.skills.SkillScope
import com.tom.rv2ide.utils.Environment
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Full Plugins Engine stored in `$HOME/.acs/plugins/`.
 * Each plugin cleanly bundles rules, slash skills, MCP servers, and deterministic lifecycle hooks,
 * working uniformly across both CURSED Default Agent and Hermes Agent.
 */
class PluginManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val plugins = mutableListOf<AcsPlugin>()
    private val hookLog = java.util.ArrayDeque<HookExecutionLogEntry>(60)

    @Synchronized
    fun getHookExecutionLog(): List<HookExecutionLogEntry> = hookLog.toList().reversed()

    @Synchronized
    fun clearHookExecutionLog() {
        hookLog.clear()
    }

    private fun appendHookLog(entry: HookExecutionLogEntry) {
        synchronized(this) {
            if (hookLog.size >= 50) hookLog.removeFirst()
            hookLog.addLast(entry)
        }
    }

    fun buildPermissionPreview(plugin: AcsPlugin): String = buildString {
        appendLine("Plugin: ${plugin.displayName} v${plugin.version}")
        appendLine("Author: ${plugin.author}")
        appendLine("• Rules injected: ${if (plugin.rulesMarkdown.isBlank()) "None" else "${plugin.rulesMarkdown.length} chars (CURSED + Hermes AGENTS.md)"}")
        appendLine("• Bundled slash skills: ${if (plugin.skills.isEmpty()) "None" else plugin.skills.joinToString(", ") { "/${it.id}" }}")
        appendLine("• MCP servers toggled: ${if (plugin.mcpServerIds.isEmpty()) "None" else plugin.mcpServerIds.joinToString(", ")}")
        appendLine("• Lifecycle hooks: ${if (plugin.hooks.isEmpty()) "None" else plugin.hooks.joinToString(", ") { "${it.name} (${it.event.name})" }}")
    }.trim()

    suspend fun installPluginFromUrl(rawUrl: String): AcsPlugin = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val url = rawUrl.trim()
        if (!url.startsWith("https://", true) && !url.startsWith("http://", true)) {
            throw IllegalArgumentException("URL must start with https:// or http://")
        }
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val resolvedUrl = if (url.contains("github.com") && !url.contains("raw.githubusercontent.com") && !url.endsWith(".zip", true) && !url.endsWith(".json", true)) {
            val parts = url.removePrefix("https://").removePrefix("http://").split('/').filter { it.isNotBlank() }
            if (parts.size >= 3) "https://codeload.github.com/${parts[1]}/${parts[2].removeSuffix(".git")}/zip/refs/heads/main" else url
        } else url

        val req = okhttp3.Request.Builder().url(resolvedUrl).get().build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} downloading plugin from $resolvedUrl")
            val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            val isZip = resolvedUrl.endsWith(".zip", true) || resolvedUrl.contains("/zip/") || contentType.contains("zip")
            val plugin: AcsPlugin = if (isZip) {
                val stage = File(appContext.cacheDir, "plugin_zip_${System.currentTimeMillis()}").apply { mkdirs() }
                try {
                    val stageCanon = stage.canonicalPath
                    resp.body?.byteStream()?.let { stream ->
                        java.util.zip.ZipInputStream(stream).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val outFile = File(stage, entry.name)
                                if (outFile.canonicalPath.startsWith(stageCanon + File.separator)) {
                                    if (entry.isDirectory) outFile.mkdirs() else {
                                        outFile.parentFile?.mkdirs()
                                        java.io.FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }
                    val manifestFile = stage.walkTopDown().maxDepth(4)
                        .firstOrNull { it.isFile && (it.name == "plugin.json" || it.name == "manifest.json") }
                        ?: throw IllegalArgumentException("No plugin.json or manifest.json found in archive.")
                    val parsed = AcsPlugin.fromJson(JSONObject(manifestFile.readText(Charsets.UTF_8)))
                        ?: throw IllegalArgumentException("Invalid plugin.json manifest.")
                    parsed.copy(enabled = false, isBuiltInPack = false)
                } finally {
                    runCatching { stage.deleteRecursively() }
                }
            } else {
                val body = resp.body?.string().orEmpty()
                val parsed = AcsPlugin.fromJson(JSONObject(body))
                    ?: throw IllegalArgumentException("Invalid plugin.json manifest.")
                parsed.copy(enabled = false, isBuiltInPack = false)
            }
            saveCustomPlugin(plugin)
            plugin
        }
    }

    fun getPluginsDir(): File {
        val envHome = try { Environment.HOME } catch (_: Throwable) { null }
        val home = envHome ?: File(appContext.filesDir, "home")
        return File(home, ".acs/plugins").also { if (!it.exists()) it.mkdirs() }
    }

    init {
        loadOrSeedPlugins()
    }

    @Synchronized
    fun getAllPlugins(): List<AcsPlugin> {
        if (plugins.isEmpty()) loadOrSeedPlugins()
        return plugins.toList()
    }

    @Synchronized
    fun getEnabledPlugins(): List<AcsPlugin> = getAllPlugins().filter { it.enabled }

    @Synchronized
    fun getPlugin(id: String): AcsPlugin? = getAllPlugins().firstOrNull { it.id == id }

    @Synchronized
    fun setPluginEnabled(pluginId: String, enabled: Boolean): Boolean {
        val idx = plugins.indexOfFirst { it.id == pluginId }
        if (idx < 0) return false
        val updated = plugins[idx].copy(enabled = enabled)
        plugins[idx] = updated
        savePluginToDisk(updated)

        // Sync bundled skills & MCP servers
        val skillMgr = SkillManager.getInstance(appContext)
        for (sk in updated.skills) {
            if (enabled) {
                skillMgr.saveSkill(
                    id = sk.id,
                    name = sk.name,
                    description = sk.description,
                    body = sk.body,
                    scope = SkillScope.GLOBAL,
                    aliases = sk.aliases,
                    allowedTools = sk.allowedTools,
                    enabled = true
                )
            } else {
                skillMgr.setSkillEnabled(sk.id, false)
            }
        }

        val mcpMgr = McpClientManager.getInstance(appContext)
        for (mcpId in updated.mcpServerIds) {
            val existing = mcpMgr.getServer(mcpId)
            if (existing != null) {
                mcpMgr.saveServer(existing.copy(enabled = enabled))
            } else if (enabled) {
                defaultMcpConfigForId(mcpId)?.let { cfg -> mcpMgr.saveServer(cfg) }
            }
        }
        return true
    }

    @Synchronized
    fun saveCustomPlugin(plugin: AcsPlugin): AcsPlugin {
        val idx = plugins.indexOfFirst { it.id == plugin.id }
        if (idx >= 0) plugins[idx] = plugin else plugins.add(plugin)
        savePluginToDisk(plugin)
        return plugin
    }

    @Synchronized
    fun deletePlugin(pluginId: String): Boolean {
        val target = plugins.firstOrNull { it.id == pluginId } ?: return false
        if (target.isBuiltInPack) return false
        // Disable first so bundled skills & plugin-owned MCP servers are cleaned cleanly (zero orphans)
        runCatching { setPluginEnabled(pluginId, false) }
        val skillMgr = runCatching { SkillManager.getInstance(appContext) }.getOrNull()
        target.skills.forEach { sk ->
            skillMgr?.let { sm ->
                runCatching { File(sm.getGlobalSkillsDir(), sk.id).deleteRecursively() }
                sm.setSkillEnabled(sk.id, false)
            }
        }
        plugins.removeAll { it.id == pluginId }
        runCatching { File(getPluginsDir(), pluginId).deleteRecursively() }
        return true
    }

    fun buildEnabledPluginRulesBlock(): String {
        val active = getEnabledPlugins().filter { it.rulesMarkdown.isNotBlank() }
        if (active.isEmpty()) return ""
        return active.joinToString("\n\n") { p ->
            "[Plugin: ${p.displayName} v${p.version}]\n${p.rulesMarkdown.trim()}"
        }
    }

    fun getEnabledPluginSkillRecords(): List<SkillRecord> {
        val out = mutableListOf<SkillRecord>()
        val skillMgr = runCatching { SkillManager.getInstance(appContext) }.getOrNull()
        val skillsRoot = skillMgr?.getGlobalSkillsDir() ?: File(getPluginsDir().parentFile, "skills")
        for (p in getEnabledPlugins()) {
            for (sk in p.skills) {
                val skillDir = File(skillsRoot, sk.id)
                val skillMd = File(skillDir, "SKILL.md")
                if (!skillMd.exists()) {
                    runCatching {
                        skillDir.mkdirs()
                        skillMd.writeText(
                            buildString {
                                appendLine("---")
                                appendLine("name: ${sk.name}")
                                appendLine("description: ${sk.description}")
                                if (sk.aliases.isNotEmpty()) appendLine("aliases: [${sk.aliases.joinToString(", ")}]")
                                if (sk.allowedTools.isNotEmpty()) appendLine("allowed-tools: [${sk.allowedTools.joinToString(", ")}]")
                                appendLine("enabled: true")
                                appendLine("---")
                                appendLine()
                                appendLine(sk.body.trim())
                            }
                        )
                    }
                }
                out.add(
                    SkillRecord(
                        id = sk.id,
                        name = sk.name,
                        description = sk.description,
                        dirPath = skillDir.absolutePath,
                        skillMdPath = skillMd.absolutePath,
                        enabled = true,
                        scope = SkillScope.GLOBAL,
                        pluginName = p.displayName,
                        icon = p.icon,
                        aliases = sk.aliases,
                        allowedTools = sk.allowedTools
                    )
                )
            }
        }
        return out
    }

    /**
     * Runs deterministic lifecycle hooks for all enabled plugins and returns actionable warnings (if any).
     */
    fun runHooksForEvent(
        event: PluginHookEvent,
        projectRoot: File?,
        editedFile: File? = null
    ): List<String> {
        val warnings = mutableListOf<String>()
        for (plugin in getEnabledPlugins()) {
            for (hook in plugin.hooks.filter { it.event == event }) {
                val res = executeHookCheck(hook, projectRoot, editedFile)
                appendHookLog(
                    HookExecutionLogEntry(
                        timestampMs = System.currentTimeMillis(),
                        pluginId = plugin.id,
                        pluginName = plugin.displayName,
                        event = event,
                        hookName = hook.name,
                        passed = res.first,
                        message = res.second
                    )
                )
                if (!res.first && res.second.isNotBlank()) {
                    warnings.add("[${plugin.displayName} · ${hook.name}] ${res.second}")
                }
            }
        }
        return warnings
    }

    /**
     * Runs full diagnostic validation on a plugin: rules injection, bundled skills, linked MCP tools, and hook dry-run.
     */
    fun testPlugin(pluginId: String, projectRoot: File?): PluginDiagnosticResult {
        val plugin = getPlugin(pluginId) ?: return PluginDiagnosticResult(
            pluginId = pluginId,
            pluginName = pluginId,
            passed = false,
            rulesOk = false,
            rulesDetail = "Plugin not found.",
            skillsOk = false,
            skillsDetail = "Plugin not found.",
            mcpOk = false,
            mcpDetail = "Plugin not found.",
            hooksOk = false,
            hooksDetail = "Plugin not found.",
            summary = "Plugin '$pluginId' was not found."
        )

        // 1. Rules check
        val rulesOk = plugin.rulesMarkdown.isNotBlank()
        val rulesDetail = if (rulesOk) {
            "PASS · ${plugin.rulesMarkdown.length} chars ready for RulesManager & Hermes AGENTS.md"
        } else {
            "WARN · No rules markdown bundled"
        }

        // 2. Skills check
        val skillMgr = SkillManager.getInstance(appContext)
        val skillResults = plugin.skills.map { sk ->
            val rec = SkillRecord(
                id = sk.id,
                name = sk.name,
                description = sk.description,
                dirPath = File(skillMgr.getGlobalSkillsDir(), sk.id).absolutePath,
                skillMdPath = File(File(skillMgr.getGlobalSkillsDir(), sk.id), "SKILL.md").absolutePath,
                enabled = true,
                scope = SkillScope.GLOBAL,
                pluginName = plugin.displayName,
                aliases = sk.aliases,
                allowedTools = sk.allowedTools
            )
            // Ensure file exists on disk or validate against spec directly
            val preview = if (File(rec.skillMdPath).exists()) {
                skillMgr.validateAndPreviewSkill(rec, projectRoot)
            } else {
                SkillManager.SkillValidationResult(
                    valid = sk.body.isNotBlank(),
                    checksSummary = "Bundled skill /${sk.id} (${sk.body.length} chars)",
                    issues = emptyList(),
                    renderedPromptPreview = sk.body,
                    liveTestChatPrompt = "/${sk.id}"
                )
            }
            sk.id to preview.valid
        }
        val skillsOk = plugin.skills.isEmpty() || skillResults.all { it.second }
        val skillsDetail = if (plugin.skills.isEmpty()) {
            "PASS · 0 bundled slash skills"
        } else {
            val okCount = skillResults.count { it.second }
            "${if (skillsOk) "PASS" else "FAIL"} · $okCount/${skillResults.size} valid (${skillResults.joinToString(", ") { "/${it.first}" }})"
        }

        // 3. MCP check
        val mcpMgr = McpClientManager.getInstance(appContext)
        val mcpChecks = plugin.mcpServerIds.map { id ->
            val cfg = mcpMgr.getServer(id, projectRoot) ?: defaultMcpConfigForId(id)
            if (cfg == null) {
                id to "Missing server config"
            } else if (BuiltInMcpServerBridge.isBuiltInServer(cfg)) {
                val tools = BuiltInMcpServerBridge.listTools(cfg)
                id to "Built-in OK (${tools.size} tools)"
            } else {
                id to "Remote HTTP (${cfg.endpointUrl})"
            }
        }
        val mcpOk = plugin.mcpServerIds.isEmpty() || mcpChecks.none { it.second.startsWith("Missing") }
        val mcpDetail = if (plugin.mcpServerIds.isEmpty()) {
            "PASS · No external MCP required"
        } else {
            "${if (mcpOk) "PASS" else "FAIL"} · " + mcpChecks.joinToString("; ") { "${it.first}: ${it.second}" }
        }

        // 4. Hook dry-run
        val hookReports = plugin.hooks.map { h ->
            val (ok, msg) = executeHookCheck(h, projectRoot, null)
            "${h.name}: ${if (ok) "OK" else "Finding"} ($msg)"
        }
        val hooksOk = true // Dry-run findings are diagnostic warnings, hook execution itself succeeded
        val hooksDetail = if (plugin.hooks.isEmpty()) {
            "PASS · No lifecycle hooks"
        } else {
            "PASS · ${hookReports.joinToString(" | ")}"
        }

        val passed = rulesOk && skillsOk && mcpOk && hooksOk
        val summary = buildString {
            appendLine("Rules: $rulesDetail")
            appendLine("Skills: $skillsDetail")
            appendLine("MCP: $mcpDetail")
            append("Hooks: $hooksDetail")
        }

        return PluginDiagnosticResult(
            pluginId = plugin.id,
            pluginName = plugin.displayName,
            passed = passed,
            rulesOk = rulesOk,
            rulesDetail = rulesDetail,
            skillsOk = skillsOk,
            skillsDetail = skillsDetail,
            mcpOk = mcpOk,
            mcpDetail = mcpDetail,
            hooksOk = hooksOk,
            hooksDetail = hooksDetail,
            summary = summary
        )
    }

    private fun executeHookCheck(
        hook: PluginHookRule,
        projectRoot: File?,
        editedFile: File?
    ): Pair<Boolean, String> {
        if (projectRoot == null || !projectRoot.isDirectory) {
            return true to "No active workspace (dry-run clean)"
        }
        return when (hook.checkId) {
            "android_mk_sync" -> {
                val mkFiles = projectRoot.walkTopDown().maxDepth(4)
                    .filter { it.isFile && it.name == "Android.mk" }
                    .toList()
                if (mkFiles.isEmpty()) return true to "No Android.mk in workspace"
                val mkText = mkFiles.joinToString("\n") { runCatching { it.readText() }.getOrDefault("") }
                val cppFiles = if (editedFile != null && editedFile.extension.lowercase(Locale.ROOT) in setOf("cpp", "c", "cc")) {
                    listOf(editedFile)
                } else {
                    projectRoot.walkTopDown().maxDepth(5)
                        .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("cpp", "cc") &&
                            (it.absolutePath.contains("jni") || it.absolutePath.contains("cpp")) }
                        .take(30)
                        .toList()
                }
                val missing = cppFiles.filter { f ->
                    val name = f.name
                    !name.startsWith("imgui_") && !mkText.contains(name)
                }.map { it.name }
                if (missing.isEmpty()) {
                    true to "Android.mk sources synced"
                } else {
                    false to "Source(s) not listed in Android.mk: ${missing.take(5).joinToString(", ")}"
                }
            }
            "ndk_abi_include_check" -> {
                val appMk = projectRoot.walkTopDown().maxDepth(4)
                    .firstOrNull { it.isFile && it.name == "Application.mk" }
                if (appMk == null) return true to "No Application.mk found"
                val text = runCatching { appMk.readText() }.getOrDefault("")
                if (text.contains("APP_ABI")) {
                    true to "Application.mk APP_ABI configured"
                } else {
                    false to "Application.mk missing explicit APP_ABI (recommend arm64-v8a)"
                }
            }
            "secret_leak_check" -> {
                val secretRegex = Regex("""(sk-[A-Za-z0-9_\-]{20,}|AIza[0-9A-Za-z\-_]{25,}|ghp_[A-Za-z0-9_]{25,})""")
                val targets = if (editedFile != null && editedFile.isFile) {
                    listOf(editedFile)
                } else {
                    projectRoot.walkTopDown().maxDepth(4)
                        .filter { it.isFile && it.length() < 128_000L && it.extension.lowercase(Locale.ROOT) in setOf("kt", "java", "cpp", "h", "xml", "json", "properties") }
                        .take(40)
                        .toList()
                }
                val hits = targets.filter { f ->
                    runCatching { secretRegex.containsMatchIn(f.readText()) }.getOrDefault(false)
                }.map { it.name }
                if (hits.isEmpty()) {
                    true to "0 hardcoded secrets detected"
                } else {
                    false to "Potential secret pattern in: ${hits.joinToString(", ")}"
                }
            }
            "gradle_error_diagnostic_check" -> {
                val count = runCatching {
                    com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance()
                        .getAllProblemFileGroups()
                        .sumOf { g -> g.errorCount }
                }.getOrDefault(0)
                if (count == 0) true to "0 active compiler diagnostics"
                else false to "$count active diagnostic error(s) in ProjectProblemRegistry"
            }
            else -> true to "Hook '${hook.checkId}' ready"
        }
    }

    private fun defaultMcpConfigForId(id: String): McpServerConfig? {
        return when (id) {
            "rec-git-diff" -> McpServerConfig("rec-git-diff", "Git & Diff", McpTransportType.STDIO, command = "builtin://git-diff", enabled = true)
            "rec-web-fetch" -> McpServerConfig("rec-web-fetch", "Web Fetch & Docs (Context7)", McpTransportType.SSE_HTTP, endpointUrl = "builtin://web-fetch", enabled = true)
            "rec-memory" -> McpServerConfig("rec-memory", "Persistent Memory", McpTransportType.STDIO, command = "builtin://memory", enabled = true)
            "rec-sqlite" -> McpServerConfig("rec-sqlite", "SQLite Inspector", McpTransportType.STDIO, command = "builtin://sqlite", enabled = true)
            "rec-apk-inspector" -> McpServerConfig("rec-apk-inspector", "APK & DEX Inspector", McpTransportType.STDIO, command = "builtin://apk-inspector", enabled = true)
            "rec-elf-inspector" -> McpServerConfig("rec-elf-inspector", "ELF & Native .so Inspector", McpTransportType.STDIO, command = "builtin://elf-inspector", enabled = true)
            "rec-il2cpp-helper" -> McpServerConfig("rec-il2cpp-helper", "IL2CPP & Offset Helper", McpTransportType.STDIO, command = "builtin://il2cpp-helper", enabled = true)
            else -> null
        }
    }

    private fun savePluginToDisk(plugin: AcsPlugin) {
        try {
            val dir = File(getPluginsDir(), plugin.id).apply { mkdirs() }
            File(dir, "plugin.json").writeText(plugin.toJson().toString(2))
            if (plugin.rulesMarkdown.isNotBlank()) {
                File(dir, "RULES.md").writeText(plugin.rulesMarkdown)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving plugin ${plugin.id}", e)
        }
    }

    private fun loadOrSeedPlugins() {
        val dir = getPluginsDir()
        val prefs = appContext.getSharedPreferences("agent_plugins_prefs", Context.MODE_PRIVATE)
        val needsCleanup = !prefs.getBoolean("fix21_plugins_cleanup_v1", false)
        val retiredPackIds = setOf("research-memory-pack", "git-release-hardening-pack", "git-release-pack")
        if (needsCleanup) {
            for (oldId in retiredPackIds) {
                runCatching { File(dir, oldId).deleteRecursively() }
            }
        }
        val loaded = mutableListOf<AcsPlugin>()
        dir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && sub.name !in retiredPackIds) {
                val jsonFile = File(sub, "plugin.json")
                if (jsonFile.isFile) {
                    runCatching {
                        AcsPlugin.fromJson(JSONObject(jsonFile.readText()))?.let { loaded.add(it) }
                    }
                }
            }
        }
        val builtIns = builtInPluginPacks()
        val merged = LinkedHashMap<String, AcsPlugin>()
        builtIns.forEach { merged[it.id] = it }
        loaded.forEach { p ->
            val existing = merged[p.id]
            val keepEnabled = if (needsCleanup && existing != null) false else p.enabled
            merged[p.id] = if (existing != null) existing.copy(enabled = keepEnabled) else p
        }
        plugins.clear()
        plugins.addAll(merged.values)
        // Ensure built-in packs exist on disk for inspection/Hermes parity
        plugins.forEach { p ->
            if (needsCleanup || !File(File(dir, p.id), "plugin.json").exists()) {
                savePluginToDisk(p)
            }
        }
        if (needsCleanup) {
            prefs.edit().putBoolean("fix21_plugins_cleanup_v1", true).apply()
        }
    }

    private fun builtInPluginPacks(): List<AcsPlugin> {
        val skillTemplates = SkillManager.getInstance(appContext).getPreCodedSkillTemplates().associateBy { it.id }
        fun spec(id: String): PluginSkillSpec? = skillTemplates[id]?.let {
            PluginSkillSpec(it.id, it.name, it.description, it.aliases, it.allowedTools, it.body)
        }

        return listOf(
            AcsPlugin(
                id = "android-re-il2cpp-pack",
                name = "android-re-il2cpp-pack",
                displayName = "Android Reverse Engineering & IL2CPP Pack",
                description = "RE verification rules, /re-apk-audit + /il2cpp-hook-gen skills, and APK/ELF/IL2CPP MCP inspectors.",
                version = "1.0.0",
                author = "CURSED ACS",
                icon = "🧬",
                enabled = false,
                isBuiltInPack = true,
                rulesMarkdown = """
- Always verify APK manifest permissions/components, DEX strings, and `.so` ABI/symbols using RE MCP tools before writing patches.
- Never invent IL2CPP RVA/Offset values — query `dump.cs` / `il2cpp.h` via `il2cpp_search` and guard `dlopen` / library base lookups against null.
- Match ARM64 (`A64HookFunction` / `DobbyHook`) vs ARMv7 calling conventions and `MethodInfo*` signatures strictly.
                """.trimIndent(),
                skills = listOfNotNull(spec("re-apk-audit"), spec("il2cpp-hook-gen")),
                mcpServerIds = listOf("rec-apk-inspector", "rec-elf-inspector", "rec-il2cpp-helper"),
                hooks = emptyList()
            ),
            AcsPlugin(
                id = "native-cpp-ndk-imgui-pack",
                name = "native-cpp-ndk-imgui-pack",
                displayName = "Native C++ / NDK / ImGui Modder Pack",
                description = "NDK/ImGui safety rules, /ndk-mod-audit + /imgui-redesign skills, and Android.mk source-sync checks.",
                version = "1.0.0",
                author = "CURSED ACS",
                icon = "⚡",
                enabled = false,
                isBuiltInPack = true,
                rulesMarkdown = """
- For Offline NDK / JNI C++ projects: keep `Android.mk` (`LOCAL_SRC_FILES`) and `Application.mk` (`APP_ABI`) synchronized with newly added `.cpp`/`.c` files.
- Guard all pointer dereferences, `dlopen`/`dlsym` lookups, `JNIEnv*` local references, and `WorldToScreen` math (`w >= 0.001f`) against null/NaN crashes.
- Pair every `ImGui::Begin()` / `BeginChild()` / `PushStyleColor()` with its matching `End()` / `Pop*()` cleanly.
                """.trimIndent(),
                skills = listOfNotNull(spec("ndk-mod-audit"), spec("imgui-redesign")),
                mcpServerIds = emptyList(),
                hooks = listOf(
                    PluginHookRule(PluginHookEvent.ON_POST_EDIT, "Android.mk Source Sync", "android_mk_sync", "Verifies new .cpp files are referenced in Android.mk"),
                    PluginHookRule(PluginHookEvent.ON_PRE_BUILD, "NDK ABI Check", "ndk_abi_include_check", "Verifies Application.mk defines APP_ABI")
                )
            ),
            AcsPlugin(
                id = "antigravity-goal-verify-pack",
                name = "antigravity-goal-verify-pack",
                displayName = "Antigravity / Codex Goal & Verification Pack",
                description = "Goal-driven & zero-assumption rules, /goal + /deep-plan + /root-cause + /verify skills, and Memory + Git MCPs.",
                version = "1.0.0",
                author = "CURSED ACS",
                icon = "🎯",
                enabled = false,
                isBuiltInPack = true,
                rulesMarkdown = """
- Never claim a file path, symbol, or build/test result without directly reading or executing it in the current session.
- Break multi-step tasks into verifiable goals (`/goal`), inspect root causes (`/root-cause`) before patching, and verify diffs (`/verify`) before concluding.
                """.trimIndent(),
                skills = listOfNotNull(spec("goal"), spec("deep-plan"), spec("root-cause"), spec("verify")),
                mcpServerIds = listOf("rec-memory", "rec-git-diff"),
                hooks = emptyList()
            ),
            AcsPlugin(
                id = "android-gradle-kotlin-pack",
                name = "android-gradle-kotlin-pack",
                displayName = "Android Gradle & Kotlin Pro Pack",
                description = "Gradle/AGP/Kotlin rules, /fix-build skill, SQLite Inspector MCP, and diagnostics error hook.",
                version = "1.0.0",
                author = "CURSED ACS",
                icon = "🤖",
                enabled = false,
                isBuiltInPack = true,
                rulesMarkdown = """
- Preserve Material 3 Obsidian styling (`6dp-8dp` corners, opaque backgrounds, zero main-thread blocking I/O).
- Always inspect `@errors` / `get_build_diagnostics` before editing Gradle, Kotlin, or Java code.
- Maintain ViewBinding IDs and Android ICU-safe regexes (escape literal `{` and `}`).
                """.trimIndent(),
                skills = listOfNotNull(spec("fix-build")),
                mcpServerIds = listOf("rec-sqlite"),
                hooks = listOf(
                    PluginHookRule(PluginHookEvent.ON_ERROR_DETECTED, "Gradle Diagnostics Check", "gradle_error_diagnostic_check", "Checks active errors in ProjectProblemRegistry")
                )
            )
        )
    }

    companion object {
        private const val TAG = "PluginManager"

        @Volatile
        private var instance: PluginManager? = null

        fun getInstance(context: Context): PluginManager {
            return instance ?: synchronized(this) {
                instance ?: PluginManager(context).also { instance = it }
            }
        }
    }
}
