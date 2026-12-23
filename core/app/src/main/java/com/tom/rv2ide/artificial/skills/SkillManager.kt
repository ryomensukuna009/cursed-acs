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

    fun isSkillEnabled(skillId: String, defaultFromFrontmatter: Boolean = false): Boolean {
        val key = "skill_enabled_$skillId"
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else defaultFromFrontmatter
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean) {
        prefs.edit().putBoolean("skill_enabled_$skillId", enabled).apply()
    }

    init {
        if (!globalSkillsDir.exists()) globalSkillsDir.mkdirs()
        migrateLegacyClutterFix20()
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
            listOf(".acs/skills", ".agents/skills", ".gemini/skills", ".claude/skills").forEach { rel ->
                val dir = File(projectRoot, rel)
                if (dir.exists()) {
                    results.addAll(scanDirectoryForSkills(dir, defaultScope = SkillScope.WORKSPACE))
                }
            }
        }

        // 2. Global skills ($HOME/.acs/skills, $HOME/.agents/skills, $HOME/.claude/skills)
        results.addAll(scanDirectoryForSkills(globalSkillsDir, defaultScope = SkillScope.GLOBAL))
        val homeDir = runCatching { com.tom.rv2ide.utils.Environment.HOME }.getOrNull() ?: File(appContext.filesDir, "home")
        listOf(".agents/skills", ".claude/skills").forEach { rel ->
            val extraDir = File(homeDir, rel)
            if (extraDir.exists() && extraDir.isDirectory) {
                results.addAll(scanDirectoryForSkills(extraDir, defaultScope = SkillScope.GLOBAL))
            }
        }

        // 3. Legacy global skills (filesDir/skills) fallback
        if (legacyGlobalSkillsDir.exists() && legacyGlobalSkillsDir.canonicalPath != globalSkillsDir.canonicalPath) {
            results.addAll(scanDirectoryForSkills(legacyGlobalSkillsDir, defaultScope = SkillScope.GLOBAL))
        }

        // 4. Enabled Plugin skills (auto-registered when plugin is enabled)
        try {
            val pluginSkills = com.tom.rv2ide.artificial.plugins.PluginManager.getInstance(appContext).getEnabledPluginSkillRecords()
            results.addAll(pluginSkills)
        } catch (_: Throwable) {}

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
                        skillId == "goal" -> "🎯"
                        skillId.contains("plan") -> "🧭"
                        skillId.contains("root") -> "🔬"
                        skillId.contains("verify") -> "✅"
                        skillId.contains("il2cpp") || skillId.contains("re-") -> "🧬"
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
                            allowedTools = fm.allowedTools,
                            tags = fm.tags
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
    /**
     * Installs one or many AgentSkills (`SKILL.md`) from a GitHub repo pack URL,
     * GitHub blob/tree URL, or raw `SKILL.md` URL (Zip-Slip protected, capped at 40 skills).
     */
    suspend fun importSkillsFromGitHubPack(
        url: String,
        onProgress: ((String) -> Unit)? = null
    ): List<SkillRecord> = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        val ref = GitHubSkillRef.tryParse(trimmed)
        if (ref == null) {
            // Support direct raw HTTP(S) SKILL.md URL outside github.com
            if (trimmed.startsWith("https://", true) || trimmed.startsWith("http://", true)) {
                onProgress?.invoke("Downloading SKILL.md...")
                val client = OkHttpClient.Builder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    .readTimeout(45, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .build()
                val req = Request.Builder().url(trimmed).get().build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw java.io.IOException("HTTP ${resp.code} fetching $trimmed")
                    val body = resp.body?.string().orEmpty()
                    val fallbackName = trimmed.substringBefore('?').substringAfterLast('/').removeSuffix(".md").ifBlank { "remote-skill" }
                    return@withContext listOf(importFromMarkdown(body, fallbackName))
                }
            }
            throw IllegalArgumentException("Invalid GitHub or SKILL.md URL: $trimmed")
        }

        if (ref.isRawMarkdown) {
            return@withContext listOfNotNull(importFromGitHub(trimmed, onProgress))
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val branches = if (!ref.ref.isNullOrBlank()) listOf(ref.ref) else listOf("main", "master")
        val installed = mutableListOf<SkillRecord>()
        for (branch in branches) {
            onProgress?.invoke("Downloading ${ref.owner}/${ref.repo}@$branch...")
            val zipUrl = "https://codeload.github.com/${ref.owner}/${ref.repo}/zip/refs/heads/$branch"
            val req = Request.Builder().url(zipUrl).get().build()
            val resp = runCatching { client.newCall(req).execute() }.getOrNull() ?: continue
            resp.use { r ->
                if (!r.isSuccessful) return@use
                val stageDir = File(appContext.cacheDir, "skill_pack_${System.currentTimeMillis()}").apply { mkdirs() }
                try {
                    val stageCanon = stageDir.canonicalPath
                    r.body?.byteStream()?.let { stream ->
                        ZipInputStream(stream).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val outFile = File(stageDir, entry.name)
                                if (outFile.canonicalPath.startsWith(stageCanon + File.separator)) {
                                    if (entry.isDirectory) outFile.mkdirs() else {
                                        outFile.parentFile?.mkdirs()
                                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }
                    val subRoot = ref.subdir?.takeIf { it.isNotBlank() }
                    val skillFiles = stageDir.walkTopDown()
                        .maxDepth(6)
                        .filter { it.isFile && it.name.equals("SKILL.md", ignoreCase = true) }
                        .filter { f ->
                            subRoot == null || f.path.replace('\\', '/').contains("/$subRoot/")
                        }
                        .take(40)
                        .toList()
                    for (mdFile in skillFiles) {
                        val content = runCatching { mdFile.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                        val fm = SkillFrontmatter.parse(content)
                        val folderSlug = (mdFile.parentFile?.name?.takeIf { it.isNotBlank() && it != stageDir.name }
                            ?: fm.name.ifBlank { ref.repo })
                            .lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
                        val rec = importFromMarkdown(content, folderSlug)
                        runCatching {
                            File(rec.dirPath, ".acs-source.json").writeText(
                                JSONObject()
                                    .put("repo", "${ref.owner}/${ref.repo}")
                                    .put("ref", branch)
                                    .put("url", trimmed)
                                    .put("installedAt", System.currentTimeMillis())
                                    .toString(2)
                            )
                        }
                        installed.add(rec)
                    }
                } finally {
                    runCatching { stageDir.deleteRecursively() }
                }
            }
            if (installed.isNotEmpty()) break
        }
        onProgress?.invoke(if (installed.isEmpty()) "No SKILL.md found in repository." else "Installed ${installed.size} skill(s)!")
        installed
    }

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
     * Progressive lazy-loading catalog block: ZERO prompt bloat when no skills are enabled.
     * Injects ONLY a compact 1-line-per-skill index; full skill body expands ONLY on `/skill-name`.
     */
    fun buildAvailableSkillsPromptBlock(projectRoot: File? = null): String {
        val skills = discoverSkills(projectRoot).filter { it.enabled }
        if (skills.isEmpty()) return ""

        return buildString {
            append("<available_skills>\n")
            for (skill in skills.take(12)) {
                val desc = skill.description.take(80).replace("\n", " ").trim()
                append("- /${skill.id}: $desc\n")
            }
            append("</available_skills>")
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

        // Safely load companion files & references/scripts inside the skill's own folder (original REA compatibility)
        val companionSnippets = StringBuilder()
        val companionFiles = skillDir.walkTopDown()
            .maxDepth(3)
            .filter { it.isFile && !it.name.equals("SKILL.md", ignoreCase = true) && it.length() in 1..32_000 }
            .toList()
        var companionChars = 0
        for (cf in companionFiles) {
            if (companionChars >= 6000) break
            val relName = cf.relativeTo(skillDir).path.replace('\\', '/')
            if (bodyText.contains(relName, ignoreCase = true) || bodyText.contains(cf.name, ignoreCase = true)) {
                try {
                    val snippet = cf.readText().take(2400)
                    companionSnippets.append("\n[Companion File: $relName]\n").append(snippet).append('\n')
                    companionChars += snippet.length
                } catch (_: Exception) {}
            }
        }

        val acsBinDir = File(runCatching { com.tom.rv2ide.utils.Environment.HOME }.getOrNull() ?: File(appContext.filesDir, "home"), ".acs/bin")
        val installedAcsTools = acsBinDir.listFiles()?.filter { it.isFile }?.map { it.name }?.sorted().orEmpty()

        return buildString {
            append("<active_skill id=\"${skill.id}\" name=\"${skill.name}\" scope=\"${skill.scope.name}\" dir=\"${skillDir.absolutePath}\">\n")
            if (skill.allowedTools.isNotEmpty()) {
                append("Preferred tools: ${skill.allowedTools.joinToString(", ")}\n")
            }
            if (installedAcsTools.isNotEmpty()) {
                append("Installed CLI tools on PATH (${acsBinDir.absolutePath}): ${installedAcsTools.joinToString(", ")}\n")
            }
            append("Follow these instructions step-by-step using available IDE, CLI, and MCP tools:\n\n")
            append(bodyText.take(8000))
            if (companionFiles.isNotEmpty()) {
                val relList = companionFiles.take(20).joinToString(", ") { it.relativeTo(skillDir).path.replace('\\', '/') }
                append("\n\nSkill folder files: $relList")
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

    private fun migrateLegacyClutterFix20() {
        if (prefs.getBoolean(KEY_FIX20_SKILLS_CLEANUP, false)) return
        val legacyAutoIds = setOf(
            "android-ndk-fix",
            "refactor-clean",
            "git-commit-pro",
            "antigravity-cloudcode-suite",
            "reverse-engineer-anything-rea",
            "android-cli-device-bridge",
            "chrome-devtools-protocol",
            "postgres-database-inspector",
            "github-git-version-control",
            "web-search-tavily-engine",
            "memory-knowledge-graph",
            "modern-web-guidance",
            "android-system-doctor",
            "persistent-memory"
        )
        val editor = prefs.edit()
        for (id in legacyAutoIds) {
            runCatching { File(globalSkillsDir, id).deleteRecursively() }
            runCatching { File(legacyGlobalSkillsDir, id).deleteRecursively() }
            editor.remove("skill_enabled_$id")
        }
        // Also ensure any previously auto-enabled starter skills aren't silently active
        editor.putBoolean("skill_enabled_code-review", false)
        // Clear legacy Marketplace plugins JSON so noisy legacy cards never reappear
        synchronized(installedPlugins) {
            installedPlugins.clear()
        }
        runCatching {
            if (pluginsConfigFile.exists()) pluginsConfigFile.delete()
        }
        editor.putBoolean(KEY_FIX20_SKILLS_CLEANUP, true).apply()
    }

    /**
     * Legacy marketplace catalog removed in Fix 20 (kept empty for API compatibility).
     */
    fun getMarketplaceCatalog(): List<MarketplacePluginItem> = emptyList()

    private fun loadInstalledPluginsFromDisk() {
        // Legacy marketplace plugins retired in Fix 20
        synchronized(installedPlugins) {
            installedPlugins.clear()
        }
    }

    private fun saveInstalledPluginsToDisk() {
        // Legacy marketplace plugins retired in Fix 20
    }

    private fun seedStarterSkillsIfEmpty() {
        // Fix 20: NONE auto-enabled by default; user explicitly installs from Templates (5) or + Add Skill
        if (!prefs.getBoolean(KEY_STARTER_SKILLS_SEEDED, false)) {
            prefs.edit().putBoolean(KEY_STARTER_SKILLS_SEEDED, true).apply()
        }
    }

    data class SkillValidationResult(
        val valid: Boolean,
        val checksSummary: String,
        val issues: List<String>,
        val renderedPromptPreview: String,
        val liveTestChatPrompt: String
    )

    data class PreCodedSkillTemplate(
        val id: String,
        val name: String,
        val description: String,
        val icon: String,
        val aliases: List<String>,
        val allowedTools: List<String>,
        val body: String
    )

    fun getPreCodedSkillTemplates(): List<PreCodedSkillTemplate> = listOf(
        PreCodedSkillTemplate(
            id = "goal",
            name = "Goal-Driven Execution Loop",
            description = "Extracts explicit verifiable goals, creates a step checklist, iterates systematically, and verifies every criterion before finishing.",
            icon = "🎯",
            aliases = listOf("goals", "execute-goal"),
            allowedTools = listOf("inspect_project", "list_directory", "read_project_file", "search_project", "apply_file_changes", "get_build_diagnostics"),
            body = """
# Goal-Driven Execution Loop

Execute the user's request on `{{project_name}}` (`{{workspace}}`) with disciplined, verifiable milestones:
1. **Decompose into Verifiable Goals**: Restate the objective as concrete acceptance criteria (files, symbols, behavior, build/runtime checks).
2. **Inspect Before Acting**: Read the exact target files and callers before proposing or writing edits.
3. **Iterative Execution**: Implement one coherent milestone at a time, preserving unrelated code, comments, and invariants.
4. **Verify Every Criterion**: Check diagnostics (`get_build_diagnostics`), re-read modified sections, and explicitly confirm each goal item is satisfied with observed file/command evidence before reporting completion.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "deep-plan",
            name = "Deep Architecture & Implementation Plan",
            description = "Read-only codebase audit producing exact files, risks, invariants, and a concrete step-by-step plan before any edits.",
            icon = "🧭",
            aliases = listOf("plan", "architect"),
            allowedTools = listOf("inspect_project", "list_directory", "search_project", "read_project_file", "get_file_outline"),
            body = """
# Deep Architecture & Implementation Plan (Read-Only First)

Do NOT modify any files during planning on `{{project_name}}`:
1. **Map Affected Surface**: Locate all relevant files, entry points, state owners, and callers via `search_project` and `read_project_file`.
2. **Identify Invariants & Risks**: Document threading constraints, ABI/Android lifecycle rules, backwards compatibility, and failure modes.
3. **Produce Concrete Blueprint**:
   - Exact files to modify and symbol-level changes per file.
   - Edge cases and rollback/safety guards.
   - Ordered implementation steps + verification checks.
4. Present the concise plan and wait for confirmation if destructive or build-gating actions are involved.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "root-cause",
            name = "Root-Cause Bug & Crash Investigator",
            description = "Traces crash, logcat, tombstone, or logic bugs to their exact root cause, validates the hypothesis, and applies a minimal surgical fix.",
            icon = "🔬",
            aliases = listOf("rca", "debug-crash"),
            allowedTools = listOf("read_project_file", "search_project", "get_build_diagnostics", "read_build_log", "apply_file_changes"),
            body = """
# Root-Cause Bug & Crash Investigator

Investigate the failure in `{{project_name}}` (`{{workspace}}`) systematically — never guess or mask symptoms:
1. **Capture Exact Evidence**: Read stack traces, compiler errors, logcat/tombstone signals, and failing inputs.
2. **Trace the Call Chain**: Inspect every state transition from trigger to failure site using `read_project_file` and `search_project`.
3. **Validate Hypothesis**: Confirm why the observed symptom occurs (and why alternative causes are ruled out).
4. **Apply Surgical Fix**: Fix the underlying defect minimally without breaking sibling code paths, then re-check diagnostics.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "verify",
            name = "Independent Verification & Regression Audit",
            description = "Audits diffs for compile issues, null derefs, ABI mismatches, edge cases, and requirement completeness.",
            icon = "✅",
            aliases = listOf("audit-diff", "regression-check"),
            allowedTools = listOf("list_directory", "search_project", "read_project_file", "get_build_diagnostics"),
            body = """
# Independent Verification & Regression Audit

Audit recent edits in `{{project_name}}` (`{{workspace}}`) like a strict senior reviewer:
1. **Requirement Completeness**: Cross-check every requested change against the actual modified files.
2. **Static & Runtime Safety**: Check for null dereferences, unclosed streams/processes, main-thread I/O, Android ICU unescaped `{`/`}` in `Regex(...)`, and ABI mismatches.
3. **Diagnostics Check**: Run `get_build_diagnostics` and inspect any warnings/errors introduced.
4. **Report Only Observed Facts**: List concrete pass/fail items with exact `file:line` references.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "re-apk-audit",
            name = "APK, Manifest, DEX & .so Surface Audit",
            description = "Systematic APK, binary AndroidManifest.xml, classes*.dex, and native .so surface analysis using built-in RE MCP tools.",
            icon = "🧬",
            aliases = listOf("apk-audit", "re-audit"),
            allowedTools = listOf("apk_inspect", "apk_manifest", "dex_search", "elf_header", "elf_symbols", "elf_strings", "read_project_file"),
            body = """
# APK, Manifest, DEX & Native .so Surface Audit

Analyze target Android binaries inside `{{workspace}}` using the built-in Reverse-Engineering MCP tools:
1. **Archive Overview**: Run `apk_inspect` to inventory `classes*.dex`, `lib/<abi>/*.so`, signing `META-INF`, and assets.
2. **Manifest & Attack/Export Surface**: Run `apk_manifest` to extract package name, SDK levels, permissions, and exported components (`activity`, `service`, `receiver`, `provider`).
3. **DEX & Native Inspection**:
   - Use `dex_search` to locate target classes (`Lcom/...;`), entry points, and string constants.
   - Use `elf_header`, `elf_symbols`, and `elf_strings` on native `.so` libraries to identify ABI (`arm64-v8a` / `armeabi-v7a`), `DT_NEEDED` dependencies, `JNI_OnLoad`, and `Java_*` exports.
4. Summarize findings clearly with exact offsets, symbols, and ABI details.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "il2cpp-hook-gen",
            name = "IL2CPP Offset Lookup & Hook Generator",
            description = "Queries dump.cs offsets via il2cpp_search and writes null-safe ARM64/ARMv7 DobbyHook/A64HookFunction + KittyMemory C++ hooks and trampolines.",
            icon = "🧬",
            aliases = listOf("il2cpp", "hook-gen"),
            allowedTools = listOf("il2cpp_search", "arm_patch_calc", "elf_symbols", "read_project_file", "apply_file_changes"),
            body = """
# IL2CPP Offset Lookup & Safe C++ Hook Generator

1. **Locate Exact Metadata**: Run `il2cpp_search` on `dump.cs` / `il2cpp.h` / `script.json` to retrieve exact class names, method signatures, `RVA` / `Offset`, and field offsets (`// 0x...`). Never invent offsets.
2. **Verify ABI & Patch Bytes**: Confirm target ABI (`arm64-v8a` vs `armeabi-v7a`) via `elf_header` and compute deterministic patch bytes via `arm_patch_calc` if needed.
3. **Generate Null-Safe Native Hook Boilerplate**:
   - Wait safely for `libil2cpp.so` base address (`dlopen` / `KittyMemory::getLibraryBaseAddress`), never dereference null base pointers.
   - Declare exact `orig_<Fn>` trampoline function pointer matching calling convention and parameters (`void* instance` for instance methods, omit for static methods).
   - Wire `DobbyHook` / `A64HookFunction` (arm64) or `MSHookFunction` (armv7) with null checks, `MethodInfo*` trailing parameter where applicable, and clean logging.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "ndk-mod-audit",
            name = "NDK / ImGui Mod Audit",
            description = "Audits C++/JNI/ImGui code for null derefs, WorldToScreen matrix/viewport bugs, draw-list layer errors, Android.mk missing sources, and ABI mismatches.",
            icon = "⚡",
            aliases = listOf("mod-audit", "ndk-audit"),
            allowedTools = listOf("inspect_project", "read_project_file", "search_project", "get_build_diagnostics"),
            body = """
# NDK, JNI & ImGui Mod Audit Checklist

Run this systematic audit on `{{project_name}}` (`{{workspace}}`):
1. **Build & ABI Consistency**:
   - Inspect `Android.mk`, `Application.mk`, and `CMakeLists.txt`.
   - Verify EVERY `.cpp` / `.c` source file in `jni/` or `cpp/` is listed in `LOCAL_SRC_FILES` or `add_library(...)`.
   - Confirm `APP_ABI` (`arm64-v8a` / `armeabi-v7a`) matches linked `.a`/`.so` prebuilts and `LOCAL_LDLIBS` includes `-llog -landroid -lEGL -lGLESv3` when using ImGui OpenGL ES3.
2. **Memory & Pointer Safety**:
   - Flag unchecked `dlopen`/`dlsym`, `FindClass`, `GetMethodID`, `GetFieldID`, and raw pointer dereferences.
   - Verify `WorldToScreen` / ESP projection checks `w >= 0.001f` (behind-camera clip), uses live viewport dimensions (`ImGui::GetIO().DisplaySize`), and guards NaN/Inf.
3. **ImGui Draw-List & Lifecycle Hygiene**:
   - Verify `ImGui::GetBackgroundDrawList()` / `GetForegroundDrawList()` calls happen strictly between `ImGui::NewFrame()` and `ImGui::Render()`.
   - Confirm `ImGui::End()` is paired unconditionally with `ImGui::Begin()`, and `JNI_OnLoad` / `RegisterNatives` releases local refs and detaches threads cleanly.
4. Report exact `file:line` findings ordered by crash severity before suggesting minimal patches.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "imgui-redesign",
            name = "ImGui Mobile Window Architect",
            description = "Structured workflow to design clean, responsive mobile ImGui windows with proper styling, touch ergonomics, and zero draw-list bleed.",
            icon = "✨",
            aliases = listOf("imgui", "mod-ui"),
            allowedTools = listOf("read_project_file", "search_project", "apply_file_changes", "get_build_diagnostics"),
            body = """
# ImGui Mobile UI & Touch Ergonomics Workflow

1. Inspect existing ImGui setup (`imgui.h`, `imgui_impl_android.*`, `imgui_impl_opengl3.*`, and menu theme setup).
2. Apply mobile-first ergonomics:
   - Scale padding/touch targets cleanly (`TouchExtraPadding`, minimum `36dp`-equivalent button heights, readable DPI-scaled font).
   - Use an Obsidian dark palette (`ImGuiCol_WindowBg`, crisp `1px` borders, `FrameRounding = 6.0f`, `WindowRounding = 8.0f`, subtle accent highlights).
   - Guard all `Begin`/`End`, `BeginChild`/`EndChild`, and `PushStyleColor`/`PopStyleColor` counts symmetrically so stack mismatches never crash.
   - Keep floating toggle pill / collapse logic touch-friendly without blocking underlying game touches when collapsed.
3. Preserve all existing mod hooks and JNI callbacks while upgrading the ImGui layout.
            """.trimIndent()
        ),
        PreCodedSkillTemplate(
            id = "fix-build",
            name = "Systematic Build & Linker Resolver",
            description = "Systematic compiler/linker error resolver: reads exact @errors, inspects referenced lines, and applies minimal surgical fixes.",
            icon = "🔧",
            aliases = listOf("fix", "build-fix"),
            allowedTools = listOf("get_build_diagnostics", "read_build_log", "read_project_file", "search_project", "apply_file_changes", "build_current_project"),
            body = """
# Systematic Compiler & Linker Error Resolver

1. Read exact build diagnostics via `get_build_diagnostics` and `read_build_log` first — never guess error causes.
2. Group errors by root cause (missing symbol/import, ABI/linker `ld.lld` undefined reference, Gradle/Kotlin type mismatch, or XML resource error).
3. Inspect the exact failing lines + surrounding declarations in each referenced file using `read_project_file`.
4. Apply minimal, surgical patches with `apply_file_changes` without altering unrelated code.
5. Respect the user's Build Confirmation Gate before invoking `build_current_project`.
            """.trimIndent()
        )
    )

    @Synchronized
    fun installPreCodedTemplate(templateId: String, projectRoot: File? = null): SkillRecord? {
        val tpl = getPreCodedSkillTemplates().firstOrNull { it.id == templateId } ?: return null
        return saveSkill(
            id = tpl.id,
            name = tpl.name,
            description = tpl.description,
            body = tpl.body,
            scope = SkillScope.GLOBAL,
            projectRoot = projectRoot,
            aliases = tpl.aliases,
            allowedTools = tpl.allowedTools,
            enabled = true
        )
    }

    /**
     * Validates a skill's SKILL.md frontmatter/instructions and renders the exact
     * `<active_skill>` block injected during agent turns with live workspace context.
     */
    fun validateAndPreviewSkill(skill: SkillRecord, projectRoot: File?): SkillValidationResult {
        return try {
            val raw = readSkillMarkdown(skill)
            val issues = mutableListOf<String>()
            if (raw.isBlank()) {
                issues.add("SKILL.md is missing or empty (${skill.skillMdPath}).")
            }
            val fm = SkillFrontmatter.parse(raw)
            if (fm.name.isBlank()) issues.add("Frontmatter 'name' is missing.")
            if (fm.description.isBlank()) issues.add("Frontmatter 'description' is recommended for trigger matching.")
            if (fm.body.isBlank()) issues.add("Skill body instructions are empty.")

            val unresolvedVars = TEMPLATE_PARAM_REGEX
                .findAll(fm.body)
                .mapNotNull { it.groupValues[1].ifBlank { it.groupValues[2] }.takeIf { v -> v.isNotBlank() } }
                .distinct()
                .filterNot { it in setOf("workspace", "project_name", "project_root", "skill_id") }
                .toList()

            val wsRoot = projectRoot?.absolutePath ?: "(no workspace open)"
            val wsName = projectRoot?.name ?: "Workspace"
            val resolvedBody = fm.body
                .replace("{{workspace}}", wsRoot)
                .replace("\${workspace}", wsRoot)
                .replace("{{project_root}}", wsRoot)
                .replace("\${project_root}", wsRoot)
                .replace("{{project_name}}", wsName)
                .replace("\${project_name}", wsName)
                .replace("{{skill_id}}", skill.id)
                .replace("\${skill_id}", skill.id)
                .trim()

            val rendered = buildString {
                appendLine("<active_skill id=\"${skill.id}\" name=\"${fm.name.ifBlank { skill.name }}\" enabled=\"${skill.enabled}\" scope=\"${skill.scope.name}\">")
                if (fm.allowedTools.isNotEmpty()) {
                    appendLine("  <allowed_tools>${fm.allowedTools.joinToString(", ")}</allowed_tools>")
                }
                appendLine("  <workspace name=\"$wsName\" path=\"$wsRoot\" />")
                appendLine(resolvedBody)
                append("</active_skill>")
            }

            val summary = buildString {
                appendLine("File: ${skill.skillMdPath}")
                appendLine("Frontmatter: ${if (issues.isEmpty()) "Valid" else "${issues.size} warning(s)"}")
                appendLine("Triggers: /${skill.id}" + if (fm.aliases.isNotEmpty()) " (${fm.aliases.joinToString(", ") { "/$it" }})" else "")
                appendLine("Allowed tools: ${if (fm.allowedTools.isEmpty()) "All active tools" else fm.allowedTools.joinToString(", ")}")
                if (unresolvedVars.isNotEmpty()) {
                    appendLine("Template params (filled at runtime): ${unresolvedVars.joinToString(", ")}")
                }
                append("Body size: ${fm.body.length} chars · Project: $wsName")
            }

            val livePrompt = "/${skill.id} Verify your understanding of this skill against the current workspace '$wsName' and list the top 3 concrete checks or steps you would execute next (read-only dry run)."
            SkillValidationResult(
                valid = raw.isNotBlank() && fm.body.isNotBlank(),
                checksSummary = summary,
                issues = issues,
                renderedPromptPreview = rendered,
                liveTestChatPrompt = livePrompt
            )
        } catch (t: Throwable) {
            val errMsg = t.message ?: t.javaClass.simpleName
            SkillValidationResult(
                valid = false,
                checksSummary = "Validation error in /${skill.id}: $errMsg",
                issues = listOf("Skill validation failed: $errMsg"),
                renderedPromptPreview = "Unable to render skill preview due to validation error:\n$errMsg",
                liveTestChatPrompt = "/${skill.id}"
            )
        }
    }

    companion object {
        private const val TAG = "SkillManager"
        private const val KEY_STARTER_SKILLS_SEEDED = "seeded_default_skills_v12"
        private const val KEY_FIX20_SKILLS_CLEANUP = "fix20_skills_cleanup_v1"
        private val TEMPLATE_PARAM_REGEX = Regex("""\{\{\s*([a-zA-Z0-9_.-]+)\s*\}\}|\$\{\s*([a-zA-Z0-9_.-]+)\s*\}""")

        @Volatile
        private var instance: SkillManager? = null

        fun getInstance(context: Context): SkillManager {
            return instance ?: synchronized(this) {
                instance ?: SkillManager(context).also { instance = it }
            }
        }
    }
}
