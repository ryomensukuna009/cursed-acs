package com.tom.rv2ide.artificial.skills

import android.content.Context
import android.util.Log
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.mcp.McpTransportType
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

class SkillManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val legacyGlobalSkillsDir = File(appContext.filesDir, "skills")
    @get:JvmName("internalGlobalSkillsDir")
    private val globalSkillsDir: File
        get() {
            val envHome = try { com.tom.rv2ide.utils.Environment.HOME } catch (_: Throwable) { null }
            val home = envHome ?: File(appContext.filesDir, "home")
            return File(home, ".acs/skills").also { if (!it.exists()) it.mkdirs() }
        }
    private val pluginsConfigFile = File(appContext.filesDir, "installed_plugins.json")

    private val prefs by lazy {
        appContext.getSharedPreferences("agent_skills_prefs", Context.MODE_PRIVATE)
    }

    private val installedPlugins = mutableListOf<InstalledPlugin>()

    fun getGlobalSkillsDir(): File = globalSkillsDir

    fun isSkillEnabled(skillId: String, defaultFromFrontmatter: Boolean = true): Boolean {
        val key = "skill_enabled_$skillId"
        return if (prefs.contains(key)) prefs.getBoolean(key, true) else defaultFromFrontmatter
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean) {
        prefs.edit().putBoolean("skill_enabled_$skillId", enabled).apply()
    }

    init {
        if (!globalSkillsDir.exists()) globalSkillsDir.mkdirs()
        seedStarterSkillsIfEmpty()
        loadInstalledPluginsFromDisk()
    }

    // =========================================================================
    // Skills Discovery & Management ($HOME/.acs/skills + <projectRoot>/.acs/skills)
    // =========================================================================

    /**
     * Scans project-level `.acs/skills/`, `.agents/skills/`, `.gemini/skills/` (overriding global on name collision)
     * and global `$HOME/.acs/skills/` (plus legacy `filesDir/skills/`).
     */
    @Synchronized
    fun discoverSkills(projectRoot: File? = null): List<SkillRecord> {
        val results = mutableListOf<SkillRecord>()

        // 1. Project local skills (highest priority - overrides global on collision)
        if (projectRoot != null && projectRoot.isDirectory) {
            val projectAcsSkills = File(projectRoot, ".acs/skills")
            if (projectAcsSkills.exists()) {
                results.addAll(scanDirectoryForSkills(projectAcsSkills, defaultScope = SkillScope.WORKSPACE))
            }
            val projectAgentsSkills = File(projectRoot, ".agents/skills")
            if (projectAgentsSkills.exists()) {
                results.addAll(scanDirectoryForSkills(projectAgentsSkills, defaultScope = SkillScope.WORKSPACE))
            }
            val projectGeminiSkills = File(projectRoot, ".gemini/skills")
            if (projectGeminiSkills.exists()) {
                results.addAll(scanDirectoryForSkills(projectGeminiSkills, defaultScope = SkillScope.WORKSPACE))
            }
        }

        // 2. Global skills ($HOME/.acs/skills)
        results.addAll(scanDirectoryForSkills(globalSkillsDir, defaultScope = SkillScope.GLOBAL))

        // 3. Legacy global skills (filesDir/skills) fallback
        if (legacyGlobalSkillsDir.exists() && legacyGlobalSkillsDir.canonicalPath != globalSkillsDir.canonicalPath) {
            results.addAll(scanDirectoryForSkills(legacyGlobalSkillsDir, defaultScope = SkillScope.GLOBAL))
        }

        return results.distinctBy { it.id }
    }

    fun hasEnabledSkills(projectRoot: File? = null): Boolean {
        return discoverSkills(projectRoot).any { it.enabled }
    }

    private fun scanDirectoryForSkills(parentDir: File, defaultScope: SkillScope): List<SkillRecord> {
        val list = mutableListOf<SkillRecord>()
        if (!parentDir.exists() || !parentDir.isDirectory) return list

        val children = parentDir.listFiles() ?: return list
        for (child in children) {
            if (!child.isDirectory) continue
            val skillMd = File(child, "SKILL.md")
            if (skillMd.exists() && skillMd.isFile) {
                try {
                    val content = skillMd.readText()
                    val fm = SkillFrontmatter.parse(content)
                    val skillId = child.name.lowercase().replace(" ", "-")
                    val name = fm.name.ifBlank { child.name }
                    val desc = fm.description.ifBlank { "Skill in ${child.name}" }

                    val icon = when {
                        skillId.contains("ndk") || skillId.contains("cpp") -> "⚡"
                        skillId.contains("review") || skillId.contains("audit") -> "🔍"
                        skillId.contains("refactor") -> "🧹"
                        skillId.contains("android") || skillId.contains("compose") -> "🎨"
                        skillId.contains("bug") || skillId.contains("debug") -> "🐛"
                        skillId.contains("ui") || skillId.contains("design") -> "✨"
                        skillId.contains("search") || skillId.contains("web") -> "🌐"
                        skillId.contains("git") -> "🐙"
                        skillId.contains("db") || skillId.contains("sql") -> "🗄️"
                        skillId.contains("mcp") || skillId.contains("cloud") -> "☁️"
                        else -> "🛠️"
                    }

                    list.add(
                        SkillRecord(
                            id = skillId,
                            name = name,
                            description = desc,
                            dirPath = child.absolutePath,
                            skillMdPath = skillMd.absolutePath,
                            enabled = isSkillEnabled(skillId, fm.enabled),
                            scope = defaultScope,
                            pluginName = findPluginNameForSkill(skillId),
                            icon = icon,
                            aliases = fm.aliases,
                            allowedTools = fm.allowedTools
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse skill at ${child.absolutePath}", e)
                }
            }
        }
        return list.sortedBy { it.id }
    }

    private fun findPluginNameForSkill(skillId: String): String? {
        return synchronized(installedPlugins) {
            installedPlugins.firstOrNull { p ->
                p.skills.any { it.id == skillId } || p.id == skillId || p.name.contains(skillId, ignoreCase = true)
            }?.displayName
        }
    }

    /**
     * Imports a skill from an input stream containing a `.zip` archive.
     * Prevents Zip Slip vulnerabilities by verifying canonical output paths.
     */
    @Synchronized
    fun importSkillFromZip(zipInputStream: InputStream, targetSkillName: String? = null): SkillRecord? {
        val destDir = if (targetSkillName != null) {
            File(globalSkillsDir, targetSkillName.trim().lowercase().replace(" ", "-"))
        } else {
            File(globalSkillsDir, "imported-skill-${System.currentTimeMillis()}")
        }
        if (!destDir.exists()) destDir.mkdirs()

        val destCanonical = destDir.canonicalPath

        ZipInputStream(zipInputStream).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            while (entry != null) {
                val newFile = File(destDir, entry.name)
                // Security traversal check against Zip Slip
                if (!newFile.canonicalPath.startsWith(destCanonical)) {
                    Log.e(TAG, "Zip Slip rejection for entry: ${entry.name}")
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }

                if (entry.isDirectory) {
                    newFile.mkdirs()
                } else {
                    newFile.parentFile?.mkdirs()
                    FileOutputStream(newFile).use { fos ->
                        zis.copyTo(fos)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        var skillMd = File(destDir, "SKILL.md")
        var finalDir = destDir
        if (!skillMd.exists()) {
            val foundFile = destDir.walkTopDown().firstOrNull { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }
            if (foundFile != null) {
                skillMd = foundFile
                finalDir = foundFile.parentFile ?: destDir
            }
        }

        if (skillMd.exists()) {
            val fm = SkillFrontmatter.parse(skillMd.readText())
            val id = finalDir.name.lowercase().replace(" ", "-")
            return SkillRecord(
                id = id,
                name = fm.name.ifBlank { finalDir.name },
                description = fm.description,
                dirPath = finalDir.absolutePath,
                skillMdPath = skillMd.absolutePath,
                enabled = true,
                scope = SkillScope.GLOBAL,
                icon = "📦"
            )
        }
        return null
    }

    /**
     * Imports a skill directly from markdown text (e.g. pasted SKILL.md or prompt).
     */
    @Synchronized
    fun importFromMarkdown(markdown: String, targetSkillName: String? = null): SkillRecord {
        val fm = SkillFrontmatter.parse(markdown)
        val rawName = targetSkillName?.takeIf { it.isNotBlank() } ?: fm.name.ifBlank { "custom-skill" }
        val slug = rawName.lowercase().trim().replace(Regex("[^a-z0-9_-]"), "-").trim('-').ifBlank { "skill-${System.currentTimeMillis()}" }
        val destDir = File(globalSkillsDir, slug)
        if (!destDir.exists()) destDir.mkdirs()

        val skillMd = File(destDir, "SKILL.md")
        val cleanMarkdown = if (!markdown.removePrefix("\uFEFF").trimStart().startsWith("---")) {
            """---
name: ${fm.name.ifBlank { rawName }}
description: ${fm.description.ifBlank { "Custom agent skill: $rawName" }}
---

$markdown"""
        } else {
            markdown
        }
        skillMd.writeText(cleanMarkdown)
        setSkillEnabled(slug, true)

        val icon = when {
            slug.contains("android") || slug.contains("compose") -> "🎨"
            slug.contains("ndk") || slug.contains("cpp") -> "⚡"
            slug.contains("bug") || slug.contains("debug") -> "🐛"
            slug.contains("ui") || slug.contains("design") -> "✨"
            slug.contains("git") -> "🐙"
            slug.contains("db") || slug.contains("sql") -> "🗄️"
            slug.contains("mcp") || slug.contains("cloud") -> "☁️"
            else -> "🛠️"
        }

        return SkillRecord(
            id = slug,
            name = fm.name.ifBlank { rawName },
            description = fm.description.ifBlank { "Custom agent skill: $rawName" },
            dirPath = destDir.absolutePath,
            skillMdPath = skillMd.absolutePath,
            enabled = true,
            scope = SkillScope.GLOBAL,
            icon = icon
        )
    }

    /**
     * Imports a skill from a local File (.md or .zip archive).
     */
    @Synchronized
    fun importFromFile(file: File): SkillRecord? {
        if (!file.exists()) return null
        val ext = file.extension.lowercase()
        return when (ext) {
            "md" -> importFromMarkdown(file.readText(), file.nameWithoutExtension)
            "zip" -> FileInputStream(file).use { fis -> importSkillFromZip(fis, file.nameWithoutExtension) }
            else -> null
        }
    }

    /**
     * Imports a skill from GitHub (repo URL, tree/branch URL, or raw SKILL.md URL).
     */
    suspend fun importFromGitHub(url: String, onProgress: ((String) -> Unit)? = null): SkillRecord? = withContext(Dispatchers.IO) {
        val ref = GitHubSkillRef.tryParse(url) ?: throw IllegalArgumentException("Invalid GitHub URL: $url")
        onProgress?.invoke("Resolving GitHub repository...")

        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        if (ref.isRawMarkdown) {
            onProgress?.invoke("Downloading SKILL.md...")
            val rawUrl = if (url.contains("raw.githubusercontent.com")) {
                url
            } else {
                "https://raw.githubusercontent.com/${ref.owner}/${ref.repo}/${ref.ref ?: "main"}/${ref.subdir ?: "SKILL.md"}"
            }
            val req = Request.Builder().url(rawUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw java.io.IOException("Failed to download raw file: HTTP ${resp.code}")
                val text = resp.body?.string().orEmpty()
                return@withContext importFromMarkdown(text, ref.subdir?.substringAfterLast('/')?.removeSuffix(".md") ?: ref.repo)
            }
        }

        // Try downloading zip archive from branch
        val branchesToTry = if (!ref.ref.isNullOrBlank()) listOf(ref.ref) else listOf("main", "master")
        for (branch in branchesToTry) {
            try {
                onProgress?.invoke("Downloading repository archive ($branch)...")
                val downloadUrl = "https://codeload.github.com/${ref.owner}/${ref.repo}/zip/refs/heads/$branch"
                val req = Request.Builder().url(downloadUrl).get().build()
                val resp = client.newCall(req).execute()
                if (resp.isSuccessful) {
                    val stream = resp.body?.byteStream() ?: continue
                    onProgress?.invoke("Extracting and installing skill...")
                    val imported = importSkillFromZip(stream, ref.repo)
                    if (imported != null) {
                        onProgress?.invoke("Skill imported successfully!")
                        return@withContext imported
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed downloading GitHub zip from branch $branch", e)
            }
        }
        null
    }

    /**
     * Progressive catalog block: ZERO prompt bloat when no skills are enabled.
     * When >= 1 skill is enabled, injects only a compact list (`- /id: 1-line description`).
     */
    fun buildAvailableSkillsPromptBlock(projectRoot: File? = null): String {
        val skills = discoverSkills(projectRoot).filter { it.enabled }
        if (skills.isEmpty()) return ""

        return buildString {
            append("<available_skills>\n")
            append("Enabled skills (call load_skill with skillName when relevant):\n")
            for (skill in skills.take(20)) {
                val desc = skill.description.take(120).replace("\n", " ").trim()
                val aliasNote = if (skill.aliases.isNotEmpty()) " (aliases: ${skill.aliases.joinToString(", ")})" else ""
                append("- /${skill.id}$aliasNote: $desc\n")
            }
            append("</available_skills>\n\n")
        }
    }

    data class SkillInvocationResolution(
        val skill: SkillRecord,
        val cleanedUserPrompt: String,
        val systemDirective: String
    )

    fun findSkillByNameOrAlias(query: String, projectRoot: File? = null, includeDisabled: Boolean = false): SkillRecord? {
        val q = query.trim().removePrefix("/").lowercase()
        if (q.isEmpty()) return null
        val candidates = discoverSkills(projectRoot).filter { includeDisabled || it.enabled }
        return candidates.firstOrNull { it.id.equals(q, ignoreCase = true) }
            ?: candidates.firstOrNull { it.name.equals(q, ignoreCase = true) }
            ?: candidates.firstOrNull { sk -> sk.aliases.any { it.equals(q, ignoreCase = true) } }
    }

    fun loadSkillFullContent(skillIdOrName: String, projectRoot: File? = null): String? {
        val skill = findSkillByNameOrAlias(skillIdOrName, projectRoot) ?: return null
        return buildSkillDirectivePayload(skill)
    }

    fun resolveSlashSkillInvocation(rawPrompt: String, projectRoot: File? = null): SkillInvocationResolution? {
        val trimmed = rawPrompt.trim()
        if (!trimmed.startsWith("/")) return null
        val firstSpace = trimmed.indexOfFirst { it.isWhitespace() }
        val commandToken = if (firstSpace == -1) trimmed.substring(1) else trimmed.substring(1, firstSpace)
        if (commandToken.isBlank()) return null

        val skill = findSkillByNameOrAlias(commandToken, projectRoot) ?: return null
        val remainder = if (firstSpace == -1) "" else trimmed.substring(firstSpace + 1).trim()
        val cleanedPrompt = remainder.ifBlank {
            "Follow the '${skill.name}' skill instructions for the current project workspace."
        }
        val directive = buildSkillDirectivePayload(skill)
        return SkillInvocationResolution(
            skill = skill,
            cleanedUserPrompt = cleanedPrompt,
            systemDirective = directive
        )
    }

    private fun buildSkillDirectivePayload(skill: SkillRecord): String {
        val mdFile = File(skill.skillMdPath)
        val rawMd = try { mdFile.readText() } catch (_: Exception) { "" }
        val fm = SkillFrontmatter.parse(rawMd)
        val skillDir = File(skill.dirPath)
        val bodyText = fm.body.trim()

        // Safely load companion files inside the skill's own folder if mentioned in SKILL.md
        val companionSnippets = StringBuilder()
        val companionFiles = skillDir.listFiles()
            ?.filter { it.isFile && !it.name.equals("SKILL.md", ignoreCase = true) && it.length() in 1..24_000 }
            .orEmpty()
        var companionChars = 0
        for (cf in companionFiles) {
            if (companionChars >= 4000) break
            if (bodyText.contains(cf.name, ignoreCase = true)) {
                try {
                    val snippet = cf.readText().take(2000)
                    companionSnippets.append("\n[Companion File: ${cf.name}]\n").append(snippet).append('\n')
                    companionChars += snippet.length
                } catch (_: Exception) {}
            }
        }

        return buildString {
            append("<active_skill id=\"${skill.id}\" name=\"${skill.name}\" scope=\"${skill.scope.name}\">\n")
            if (skill.allowedTools.isNotEmpty()) {
                append("Preferred tools: ${skill.allowedTools.joinToString(", ")}\n")
            }
            append("Follow these instructions step-by-step using available IDE and MCP tools:\n\n")
            append(bodyText.take(8000))
            if (companionFiles.isNotEmpty()) {
                append("\n\nSkill folder files: ${companionFiles.joinToString(", ") { it.name }}")
            }
            if (companionSnippets.isNotEmpty()) {
                append(companionSnippets)
            }
            append("\n</active_skill>")
        }
    }

    @Synchronized
    fun saveSkill(
        id: String,
        name: String,
        description: String,
        body: String,
        scope: SkillScope = SkillScope.GLOBAL,
        projectRoot: File? = null,
        aliases: List<String> = emptyList(),
        allowedTools: List<String> = emptyList(),
        enabled: Boolean = true
    ): SkillRecord {
        val slug = (id.ifBlank { name }).trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-').ifBlank {
            "skill-${System.currentTimeMillis()}"
        }
        val baseDir = if (scope == SkillScope.WORKSPACE && projectRoot != null && projectRoot.isDirectory) {
            File(projectRoot, ".acs/skills").also { if (!it.exists()) it.mkdirs() }
        } else {
            globalSkillsDir
        }
        val skillDir = File(baseDir, slug).also { if (!it.exists()) it.mkdirs() }
        val skillMd = File(skillDir, "SKILL.md")
        val cleanMd = buildString {
            append("---\n")
            append("name: ${name.ifBlank { slug }}\n")
            append("description: ${description.replace("\n", " ").trim()}\n")
            if (aliases.isNotEmpty()) {
                append("aliases: [${aliases.joinToString(", ")}]\n")
            }
            if (allowedTools.isNotEmpty()) {
                append("allowed-tools: [${allowedTools.joinToString(", ")}]\n")
            }
            append("enabled: $enabled\n")
            append("---\n\n")
            append(body.trim()).append('\n')
        }
        skillMd.writeText(cleanMd)
        setSkillEnabled(slug, enabled)
        return SkillRecord(
            id = slug,
            name = name.ifBlank { slug },
            description = description,
            dirPath = skillDir.absolutePath,
            skillMdPath = skillMd.absolutePath,
            enabled = enabled,
            scope = if (scope == SkillScope.WORKSPACE && projectRoot != null) SkillScope.WORKSPACE else SkillScope.GLOBAL,
            aliases = aliases,
            allowedTools = allowedTools
        )
    }

    fun readSkillMarkdown(skill: SkillRecord): String {
        return try {
            File(skill.skillMdPath).readText()
        } catch (_: Exception) {
            ""
        }
    }

    @Synchronized
    fun deleteSkill(skill: SkillRecord): Boolean {
        return try {
            val dir = File(skill.dirPath)
            val deleted = if (dir.exists()) dir.deleteRecursively() else true
            prefs.edit().remove("skill_enabled_${skill.id}").apply()
            deleted
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete skill ${skill.id}", e)
            false
        }
    }

    /**
     * Installs or registers a preset recommended skill directly into `globalSkillsDir`.
     */
    @Synchronized
    fun installPresetSkill(id: String, name: String, description: String, instructions: String): Boolean {
        return try {
            val skillDir = File(globalSkillsDir, id.trim().lowercase().replace(" ", "-"))
            if (!skillDir.exists()) skillDir.mkdirs()
            val skillMd = File(skillDir, "SKILL.md")
            val content = """---
name: $name
description: $description
---
# $name

$instructions
"""
            skillMd.writeText(content)
            setSkillEnabled(id.trim().lowercase().replace(" ", "-"), true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to install preset skill $id", e)
            false
        }
    }

    // =========================================================================
    // Plugin System (ANTIGEM Architecture)
    // =========================================================================

    @Synchronized
    fun getInstalledPlugins(): List<InstalledPlugin> {
        return synchronized(installedPlugins) {
            installedPlugins.toList()
        }
    }

    @Synchronized
    fun getPlugin(id: String): InstalledPlugin? {
        return synchronized(installedPlugins) {
            installedPlugins.firstOrNull { it.id == id }
        }
    }

    @Synchronized
    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        synchronized(installedPlugins) {
            val idx = installedPlugins.indexOfFirst { it.id == pluginId }
            if (idx >= 0) {
                val current = installedPlugins[idx]
                val updated = current.copy(enabled = enabled)
                installedPlugins[idx] = updated

                // Also toggle associated skills
                for (sk in updated.skills) {
                    setSkillEnabled(sk.id, enabled)
                }

                // Also toggle associated MCP servers
                val mcpManager = McpClientManager.getInstance(appContext)
                for (mcp in updated.mcpServers) {
                    mcpManager.saveServer(mcp.copy(enabled = enabled))
                }

                saveInstalledPluginsToDisk()
            }
        }
    }

    @Synchronized
    fun uninstallPlugin(pluginId: String): Boolean {
        return synchronized(installedPlugins) {
            val plugin = installedPlugins.firstOrNull { it.id == pluginId } ?: return false

            // 1. Remove associated skill directories if located inside filesDir/skills
            for (sk in plugin.skills) {
                try {
                    val sDir = File(sk.dirPath)
                    if (sDir.exists() && sDir.canonicalPath.startsWith(globalSkillsDir.canonicalPath)) {
                        sDir.deleteRecursively()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to delete skill directory for plugin $pluginId", e)
                }
            }

            // 2. Remove associated MCP servers
            val mcpManager = McpClientManager.getInstance(appContext)
            for (mcp in plugin.mcpServers) {
                mcpManager.deleteServer(mcp.id)
            }

            // 3. Remove plugin directory if dedicated
            if (plugin.installPath.isNotBlank()) {
                try {
                    val pDir = File(plugin.installPath)
                    if (pDir.exists()) pDir.deleteRecursively()
                } catch (_: Exception) {}
            }

            installedPlugins.removeAll { it.id == pluginId }
            saveInstalledPluginsToDisk()
            true
        }
    }

    @Synchronized
    fun installMarketplacePlugin(item: MarketplacePluginItem): InstalledPlugin {
        val skillRecords = mutableListOf<SkillRecord>()
        val mcpConfigs = mutableListOf<McpServerConfig>()

        // 1. If it includes a default skill, install it
        if (item.defaultSkillName.isNotBlank() && item.defaultSkillContent.isNotBlank()) {
            val skillId = item.id.trim().lowercase().replace(" ", "-")
            val skillDir = File(globalSkillsDir, skillId)
            if (!skillDir.exists()) skillDir.mkdirs()
            val skillMd = File(skillDir, "SKILL.md")
            val content = """---
name: ${item.defaultSkillName}
description: ${item.defaultSkillDescription}
---
# ${item.defaultSkillName}

${item.defaultSkillContent}
"""
            skillMd.writeText(content)
            setSkillEnabled(skillId, true)

            skillRecords.add(
                SkillRecord(
                    id = skillId,
                    name = item.defaultSkillName,
                    description = item.defaultSkillDescription,
                    dirPath = skillDir.absolutePath,
                    skillMdPath = skillMd.absolutePath,
                    enabled = true,
                    scope = SkillScope.GLOBAL,
                    pluginName = item.displayName,
                    icon = item.icon
                )
            )
        }

        // 2. If it includes a default MCP config, register it
        if (item.defaultMcpConfig != null) {
            val mcpManager = McpClientManager.getInstance(appContext)
            mcpManager.saveServer(item.defaultMcpConfig)
            mcpConfigs.add(item.defaultMcpConfig)
        }

        val plugin = InstalledPlugin(
            id = item.id,
            name = item.name,
            displayName = item.displayName,
            description = item.description,
            version = item.version,
            author = item.author,
            isGlobal = true,
            enabled = true,
            installPath = File(globalSkillsDir, item.id).absolutePath,
            skills = skillRecords,
            mcpServers = mcpConfigs,
            icon = item.icon
        )

        synchronized(installedPlugins) {
            installedPlugins.removeAll { it.id == plugin.id }
            installedPlugins.add(plugin)
            saveInstalledPluginsToDisk()
        }

        return plugin
    }

    /**
     * Curated high-powered ANTIGEM & Antigravity Developer Marketplace catalog.
     * Contains 8 verified official plugins with authentic MCP tools and Skills.
     */
    fun getMarketplaceCatalog(): List<MarketplacePluginItem> {
        return listOf(
            MarketplacePluginItem(
                id = "antigravity-cloudcode-suite",
                name = "antigravity-suite",
                displayName = "Google Antigravity & CloudCode Suite",
                description = "Full Google CloudCode telemetry, Cloud Logging, Workspace integrations, and multi-agent Antigravity workflows.",
                category = "DEVELOPER_TOOLS",
                author = "Google Antigravity Team",
                version = "2.4.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "⚡",
                defaultSkillName = "Antigravity CloudCode Specialist",
                defaultSkillDescription = "Deep pairing with Google CloudCode APIs, project telemetry, quota orchestration, and companion agents.",
                defaultSkillContent = """1. Pair program with Antigravity agents across multi-turn sessions.
2. Monitor quota buckets and gracefully fallback between Gemini 3.8 and Claude Sonnet.
3. Use transactional code editing with atomic syntax validation.
4. Auto-inspect compiler logs and diagnostics.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-agy-cloudcode",
                    name = "Google CloudCode Companion MCP",
                    transportType = McpTransportType.SSE_HTTP,
                    endpointUrl = "https://cloudcode-pa.googleapis.com/v1internal",
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "reverse-engineer-anything-rea",
                name = "reverse-engineer-anything",
                displayName = "REA (Reverse Engineer Anything)",
                description = "Reverse engineer APKs, DEX bytecode, native .so libraries, smali, Frida hooks, and mod menus via JADX and Apktool.",
                category = "REVERSE_ENGINEERING",
                author = "morluto / Santosh Kurmi / ANTIGEM",
                version = "6.8.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🔓",
                defaultSkillName = "Reverse Engineer Anything (REA)",
                defaultSkillDescription = "Decompile APKs, inspect AndroidManifest, analyze smali, trace native symbols, and generate Frida / Mod Menu hooks.",
                defaultSkillContent = """1. Decompile and analyze APKs, DEX classes, methods, and manifest permissions via JADX and Apktool.
2. Inspect native libraries (.so), JNI exports, and symbols with objdump/rizin/ghidra.
3. Build Frida hooking scripts, inline memory patches, and Zygisk modules.
4. Inject and construct Android Mod Menus, ImGui overlays, and bypass signature verification.
5. Extract assets, resources, and decode React Native (Hermes bytecode) or Flutter binaries.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-rea",
                    name = "REA MCP Server",
                    transportType = McpTransportType.STDIO,
                    command = "rea-mcp",
                    args = listOf("--mode", "gateway"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "android-cli-device-bridge",
                name = "android-cli",
                displayName = "Android CLI & Device Bridge",
                description = "Automates physical and virtual Android devices via adb, logcat streaming, layout inspection, and fastboot tooling.",
                category = "MOBILE_DEVELOPMENT",
                author = "CURSED ACS & Android Open Source",
                version = "1.8.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "📱",
                defaultSkillName = "Android Native Device QA & Layout",
                defaultSkillDescription = "High-speed Android UI automation, touch input, screencap review, and logcat crash tracing.",
                defaultSkillContent = """1. Execute adb commands safely without shell injection.
2. Capture logcat buffer crashes immediately on FATAL EXCEPTION.
3. Inspect View hierarchy bounds and touch targets against Material 3 standards.
4. Stream frame rates and monitor JankStats during heavy animations.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-android-cli",
                    name = "Android CLI Device Bridge",
                    transportType = McpTransportType.STDIO,
                    command = "android-agent-mcp",
                    args = listOf("--device", "auto", "--logcat", "true"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "chrome-devtools-protocol",
                name = "chrome-devtools",
                displayName = "Chrome DevTools Protocol MCP",
                description = "Inspects web apps, Chrome WebView, DOM nodes, network waterfalls, memory heap leaks, and lighthouse vitals.",
                category = "WEB_INSPECTION",
                author = "Google Chrome DevTools",
                version = "3.1.2",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🌐",
                defaultSkillName = "Chrome DevTools & Web Performance",
                defaultSkillDescription = "Uses Chrome DevTools via MCP for accessibility audits, console logs, and network diagnostics.",
                defaultSkillContent = """1. Connect to Chrome or WebView remote debugging port (9222).
2. Inspect DOM tree hierarchy and CSS cascade rules.
3. Audit Core Web Vitals (LCP, INP, CLS) and diagnose memory leaks.
4. Test accessibility tap targets (48x48dp) and WCAG AA contrast.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-chrome-devtools",
                    name = "Chrome DevTools Protocol",
                    transportType = McpTransportType.STDIO,
                    command = "npx",
                    args = listOf("-y", "@modelcontextprotocol/server-chrome-devtools"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "postgres-database-inspector",
                name = "postgres-sqlite-inspector",
                displayName = "PostgreSQL & SQLite Database Inspector",
                description = "Schema inspection, query benchmarking, Room database migration verification, and SQL table visualization.",
                category = "DATABASE",
                author = "ANTIGEM Data Engineering",
                version = "1.4.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🗄️",
                defaultSkillName = "SQL Schema & Room Migration Expert",
                defaultSkillDescription = "Inspects relational schemas, analyzes query plans, and prevents Room DB migration crashes.",
                defaultSkillContent = """1. Verify Room @Entity schemas and @TypeConverter registrations.
2. Check Migration(1, 2) scripts for missing NOT NULL or DEFAULT constraints.
3. Profile sqlite EXPLAIN QUERY PLAN to avoid full table scans.
4. Keep transactional atomic integrity during database updates.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-postgres-inspector",
                    name = "Database Schema Inspector",
                    transportType = McpTransportType.STDIO,
                    command = "npx",
                    args = listOf("-y", "@modelcontextprotocol/server-postgres"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "github-git-version-control",
                name = "git-hub-tools",
                displayName = "GitHub & Git Version Control",
                description = "Direct Git diff analysis, branch orchestration, conflict resolution, PR inspection, and commit staging.",
                category = "DEVELOPER_TOOLS",
                author = "ANTIGEM Core",
                version = "2.0.1",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🐙",
                defaultSkillName = "Git Workflow & Branching Strategy",
                defaultSkillDescription = "Automated git diff verification, atomic commits, and safe conflict resolution.",
                defaultSkillContent = """1. Always review git status and git diff before generating patches.
2. Keep commit messages imperative, concise, and structured.
3. Protect against uncommitted loss by creating safety stashes.
4. Never force push to protected branches.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-git-tools",
                    name = "Git Version Control MCP",
                    transportType = McpTransportType.STDIO,
                    command = "git-mcp-server",
                    args = listOf("--safe-mode"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "web-search-tavily-engine",
                name = "web-search-engine",
                displayName = "Web Search & Tavily Research Engine",
                description = "Autonomous technical documentation fetcher, StackOverflow indexing, and real-time SDK documentation scraping.",
                category = "RESEARCH",
                author = "Tavily & Google Research",
                version = "1.5.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🔍",
                defaultSkillName = "Deep Technical Web Research",
                defaultSkillDescription = "Fetches upstream technical documentation, library release notes, and official APIs.",
                defaultSkillContent = """1. Search upstream documentation for current, non-deprecated SDK methods.
2. Prefer official documentation and GitHub source over outdated blog posts.
3. Extract exact method signatures and parameter types.
4. Report concrete snippets rather than hypothetical speculation.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-web-search",
                    name = "Tavily Web Search MCP",
                    transportType = McpTransportType.SSE_HTTP,
                    endpointUrl = "https://api.tavily.com/mcp",
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "memory-knowledge-graph",
                name = "memory-graph",
                displayName = "Memory & Knowledge Graph",
                description = "Persistent long-term conversation memory, entity relation mapping, and semantic project indexing.",
                category = "MEMORY",
                author = "ANTIGEM Core",
                version = "1.3.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "🧠",
                defaultSkillName = "Persistent Memory & Knowledge Graph",
                defaultSkillDescription = "Maintains cross-turn memory of user preferences, coding patterns, and architectural rules.",
                defaultSkillContent = """1. Store user coding preferences (e.g. Clean Architecture, Material 3, NDK conventions).
2. Retrieve relevant historical decisions during new feature design.
3. Map project component relationships and critical data flows.
4. Keep memory records verified and prune stale entries.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-memory-graph",
                    name = "Memory Knowledge Graph MCP",
                    transportType = McpTransportType.STDIO,
                    command = "npx",
                    args = listOf("-y", "@modelcontextprotocol/server-memory"),
                    enabled = true
                )
            ),
            MarketplacePluginItem(
                id = "modern-web-guidance",
                name = "modern-web-guidance",
                displayName = "Modern Web Guidance & Frontend Suite",
                description = "Best practices search engine for HTML5, CSS Grid/Flexbox, View Transitions, Vite, and modern Web APIs.",
                category = "FRONTEND",
                author = "Web Standards Group",
                version = "2.1.0",
                trustLevel = "VERIFIED",
                skillsCount = 1,
                mcpCount = 1,
                icon = "✨",
                defaultSkillName = "Modern Web & Frontend Architect",
                defaultSkillDescription = "Enforces modern CSS, responsive layouts, web accessibility, and performance best practices.",
                defaultSkillContent = """1. Use standard semantic HTML5 elements and ARIA roles.
2. Prefer CSS Container Queries and modern CSS variables over rigid pixels.
3. Optimize Core Web Vitals (minimize DOM size and avoid layout shifts).
4. Maintain clean responsive behavior across desktop, tablet, and mobile.""",
                defaultMcpConfig = McpServerConfig(
                    id = "mcp-modern-web",
                    name = "Modern Web Frontend MCP",
                    transportType = McpTransportType.STDIO,
                    command = "npx",
                    args = listOf("-y", "modern-web-mcp"),
                    enabled = true
                )
            )
        )
    }

    private fun loadInstalledPluginsFromDisk() {
        if (!pluginsConfigFile.exists()) return
        try {
            val content = pluginsConfigFile.readText()
            val arr = JSONArray(content)
            synchronized(installedPlugins) {
                installedPlugins.clear()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    installedPlugins.add(InstalledPlugin.fromJson(obj))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load installed plugins config", e)
        }
    }

    private fun saveInstalledPluginsToDisk() {
        try {
            val arr = JSONArray()
            synchronized(installedPlugins) {
                installedPlugins.forEach { arr.put(it.toJson()) }
            }
            pluginsConfigFile.writeText(arr.toString(2))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist installed plugins config", e)
        }
    }

    private fun seedStarterSkillsIfEmpty() {
        if (prefs.getBoolean(KEY_STARTER_SKILLS_SEEDED, false)) return
        val existing = globalSkillsDir.listFiles()?.any { it.isDirectory && File(it, "SKILL.md").exists() } == true
        if (existing) {
            prefs.edit().putBoolean(KEY_STARTER_SKILLS_SEEDED, true).apply()
            return
        }

        val starters = listOf(
            Triple(
                "android-ndk-fix",
                "Debug JNI, Android.mk, CMakeLists, ld.lld, ImGui, and ABI mismatch issues",
                """---
name: android-ndk-fix
description: Debug JNI, Android.mk, CMakeLists, ld.lld, ImGui, and ABI mismatch issues
aliases: [ndk, jni]
allowed-tools: [inspect_project, read_project_file, search_project, apply_file_changes, build_current_project, get_build_diagnostics]
---
# Android NDK & JNI Debugging Workflow

1. Inspect `Android.mk`, `Application.mk`, or `CMakeLists.txt` and check active `APP_ABI` / `abiFilters` (`arm64-v8a`, `armeabi-v7a`).
2. Read compiler/linker (`ld.lld`) diagnostics via `get_build_diagnostics` or `read_build_log` before editing.
3. Verify JNI function signatures match Java/Kotlin `external` / `native` package + class names (`Java_pkg_Class_method`), and check `LOCAL_LDLIBS` (`-llog`, `-landroid`, `-lEGL`, `-lGLESv3`) for ImGui / native rendering.
4. Apply minimal, targeted fixes with `apply_file_changes` and re-run `build_current_project` to confirm zero linker/ABI errors.
"""
            ),
            Triple(
                "code-review",
                "Deep bug, security, memory-leak, concurrency, and performance audit",
                """---
name: code-review
description: Deep bug, security, memory-leak, concurrency, and performance audit
aliases: [review, audit]
allowed-tools: [list_directory, search_project, read_project_file, get_file_outline, get_build_diagnostics]
---
# Deep Code Review & Audit Workflow

1. Identify changed or target files and inspect their full context (callers, lifecycle, threading, and error paths).
2. Audit systematically for:
   - Nullability, edge-case crashes, and unclosed streams/processes/resources.
   - Main-thread blocking I/O, race conditions, and memory/Context leaks.
   - Security flaws (path traversal, command injection, leaked secrets, unsafe intents).
   - Performance regressions (allocations in hot loops, N+1 queries, UI jank).
3. Report concrete findings with exact `file:line` references, severity, root cause, and minimal fix recommendations.
"""
            ),
            Triple(
                "refactor-clean",
                "Safe surgical multi-file refactor with caller checks and build verification",
                """---
name: refactor-clean
description: Safe surgical multi-file refactor with caller checks and build verification
aliases: [refactor]
allowed-tools: [search_project, get_file_outline, read_project_file, apply_file_changes, build_current_project, get_build_diagnostics]
---
# Safe Multi-File Refactor Workflow

1. Map every definition and reference of the target symbols across the workspace before making edits.
2. Preserve public API compatibility or update all call sites atomically in a clear sequence.
3. Extract shared helpers cleanly to eliminate duplication without changing unrelated behavior or comments.
4. Run `build_current_project` and `get_build_diagnostics` after edits to verify everything compiles cleanly.
"""
            )
        )

        for ((id, _, md) in starters) {
            try {
                val dir = File(globalSkillsDir, id)
                if (!dir.exists()) dir.mkdirs()
                File(dir, "SKILL.md").writeText(md)
                setSkillEnabled(id, true)
            } catch (e: Exception) {
                Log.w(TAG, "Failed seeding starter skill $id", e)
            }
        }
        prefs.edit().putBoolean(KEY_STARTER_SKILLS_SEEDED, true).apply()
    }

    companion object {
        private const val TAG = "SkillManager"
        private const val KEY_STARTER_SKILLS_SEEDED = "seeded_default_skills_v12"

        @Volatile
        private var instance: SkillManager? = null

        fun getInstance(context: Context): SkillManager {
            return instance ?: synchronized(this) {
                instance ?: SkillManager(context).also { instance = it }
            }
        }
    }
}
