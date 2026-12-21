package com.tom.rv2ide.artificial.skills

import com.tom.rv2ide.artificial.mcp.McpServerConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class SkillScope {
    GLOBAL,
    WORKSPACE,
    BUILTIN
}

data class SkillFrontmatter(
    val name: String,
    val description: String,
    val aliases: List<String> = emptyList(),
    val allowedTools: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val enabled: Boolean = true,
    val body: String
) {
    companion object {
        fun parse(markdown: String): SkillFrontmatter {
            val text = markdown.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
            val lines = text.lines()

            var name = ""
            var description = ""
            val aliases = mutableListOf<String>()
            val allowedTools = mutableListOf<String>()
            val tags = mutableListOf<String>()
            var enabled = true
            var body = text

            if (lines.isNotEmpty() && lines.first().trim() == "---") {
                val endIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
                if (endIdx != -1) {
                    val yamlLines = lines.subList(1, endIdx + 1)
                    body = lines.drop(endIdx + 2).joinToString("\n")

                    var activeListKey: String? = null
                    for (yLine in yamlLines) {
                        val trimmed = yLine.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

                        if (trimmed.startsWith("- ") && activeListKey != null) {
                            val item = trimmed.removePrefix("- ").trim(' ', '"', '\'')
                            if (item.isNotEmpty()) {
                                when (activeListKey) {
                                    "aliases", "triggers" -> aliases.add(item)
                                    "allowed-tools" -> allowedTools.add(item)
                                    "tags" -> tags.add(item)
                                }
                            }
                            continue
                        }

                        activeListKey = null
                        val colonIdx = trimmed.indexOf(':')
                        if (colonIdx <= 0) continue
                        val key = trimmed.substring(0, colonIdx).trim().lowercase()
                        val rawVal = trimmed.substring(colonIdx + 1).trim()

                        when (key) {
                            "name" -> name = rawVal.trim(' ', '"', '\'')
                            "description" -> description = rawVal.trim(' ', '"', '\'')
                            "enabled" -> enabled = !rawVal.equals("false", ignoreCase = true)
                            "aliases", "triggers" -> {
                                if (rawVal.isEmpty()) {
                                    activeListKey = key
                                } else {
                                    aliases.addAll(parseInlineList(rawVal))
                                }
                            }
                            "tags" -> {
                                if (rawVal.isEmpty()) {
                                    activeListKey = "tags"
                                } else {
                                    tags.addAll(parseInlineList(rawVal))
                                }
                            }
                            "allowed-tools", "allowedtools" -> {
                                if (rawVal.isEmpty()) {
                                    activeListKey = "allowed-tools"
                                } else {
                                    allowedTools.addAll(parseInlineList(rawVal))
                                }
                            }
                        }
                    }
                }
            }

            if (name.isBlank()) {
                val firstHeader = lines.firstOrNull { it.trimStart().startsWith("#") }
                name = firstHeader?.trimStart('#', ' ') ?: "unnamed-skill"
            }

            return SkillFrontmatter(
                name = name,
                description = description,
                aliases = aliases.distinct(),
                allowedTools = allowedTools.distinct(),
                tags = tags.distinct(),
                enabled = enabled,
                body = body
            )
        }

        private fun parseInlineList(rawVal: String): List<String> {
            val inner = rawVal.trim().removePrefix("[").removeSuffix("]")
            if (inner.isBlank()) return emptyList()
            return inner.split(',')
                .map { it.trim(' ', '"', '\'') }
                .filter { it.isNotEmpty() }
        }
    }
}

data class SkillRecord(
    val id: String,
    val name: String,
    val description: String,
    val dirPath: String,
    val skillMdPath: String,
    val enabled: Boolean = true,
    val scope: SkillScope = SkillScope.GLOBAL,
    val pluginName: String? = null,
    val icon: String = "⚡",
    val aliases: List<String> = emptyList(),
    val allowedTools: List<String> = emptyList(),
    val tags: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("description", description)
        put("dirPath", dirPath)
        put("skillMdPath", skillMdPath)
        put("enabled", enabled)
        put("scope", scope.name)
        put("pluginName", pluginName ?: "")
        put("icon", icon)
    }

    companion object {
        fun fromJson(obj: JSONObject): SkillRecord {
            val sc = try {
                SkillScope.valueOf(obj.optString("scope", SkillScope.GLOBAL.name))
            } catch (_: Exception) {
                SkillScope.GLOBAL
            }
            return SkillRecord(
                id = obj.optString("id", ""),
                name = obj.optString("name", ""),
                description = obj.optString("description", ""),
                dirPath = obj.optString("dirPath", ""),
                skillMdPath = obj.optString("skillMdPath", ""),
                enabled = obj.optBoolean("enabled", true),
                scope = sc,
                pluginName = obj.optString("pluginName").takeIf { !it.isNullOrBlank() },
                icon = obj.optString("icon", "⚡")
            )
        }
    }
}

data class InstalledPlugin(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val version: String = "1.0.0",
    val author: String = "Google Antigravity / ANTIGEM",
    val isGlobal: Boolean = true,
    val enabled: Boolean = true,
    val installPath: String = "",
    val skills: List<SkillRecord> = emptyList(),
    val mcpServers: List<McpServerConfig> = emptyList(),
    val icon: String = "📦"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("displayName", displayName)
        put("description", description)
        put("version", version)
        put("author", author)
        put("isGlobal", isGlobal)
        put("enabled", enabled)
        put("installPath", installPath)
        put("icon", icon)
        val skArr = JSONArray()
        skills.forEach { skArr.put(it.toJson()) }
        put("skills", skArr)
        val mcpArr = JSONArray()
        mcpServers.forEach { mcpArr.put(it.toJson()) }
        put("mcpServers", mcpArr)
    }

    companion object {
        fun fromJson(obj: JSONObject): InstalledPlugin {
            val skArr = obj.optJSONArray("skills") ?: JSONArray()
            val skList = (0 until skArr.length()).mapNotNull { i ->
                skArr.optJSONObject(i)?.let { SkillRecord.fromJson(it) }
            }
            val mcpArr = obj.optJSONArray("mcpServers") ?: JSONArray()
            val mcpList = (0 until mcpArr.length()).mapNotNull { i ->
                mcpArr.optJSONObject(i)?.let { McpServerConfig.fromJson(it) }
            }
            return InstalledPlugin(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", "plugin"),
                displayName = obj.optString("displayName", "Plugin"),
                description = obj.optString("description", ""),
                version = obj.optString("version", "1.0.0"),
                author = obj.optString("author", "Antigravity"),
                isGlobal = obj.optBoolean("isGlobal", true),
                enabled = obj.optBoolean("enabled", true),
                installPath = obj.optString("installPath", ""),
                skills = skList,
                mcpServers = mcpList,
                icon = obj.optString("icon", "📦")
            )
        }
    }
}

data class MarketplacePluginItem(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val category: String = "DEVELOPER_TOOLS",
    val author: String = "Google / ANTIGEM",
    val version: String = "1.2.0",
    val trustLevel: String = "TRUSTED",
    val skillsCount: Int = 1,
    val mcpCount: Int = 1,
    val icon: String = "📦",
    val defaultSkillName: String = "",
    val defaultSkillDescription: String = "",
    val defaultSkillContent: String = "",
    val defaultMcpConfig: McpServerConfig? = null
)

data class GitHubSkillRef(
    val owner: String,
    val repo: String,
    val ref: String? = null,
    val subdir: String? = null,
    val isRawMarkdown: Boolean = false
) {
    companion object {
        fun tryParse(raw: String): GitHubSkillRef? {
            var text = raw.trim()
            if (text.isEmpty()) return null
            if (!text.contains("://")) text = "https://$text"
            val uri = try { java.net.URI(text) } catch (_: Exception) { return null }
            val host = uri.host?.lowercase() ?: return null
            val path = uri.path?.trim('/') ?: ""
            val segments = path.split('/').filter { it.isNotEmpty() }

            if (host == "raw.githubusercontent.com") {
                if (segments.size < 3) return null
                val owner = segments[0]
                val repo = segments[1].removeSuffix(".git")
                val ref = segments[2]
                val rest = segments.drop(3).joinToString("/")
                return GitHubSkillRef(owner, repo, ref, if (rest.isEmpty()) null else rest, isRawMarkdown = true)
            }

            if (host != "github.com" && host != "www.github.com") return null
            if (segments.size < 2) return null
            val owner = segments[0]
            val repo = segments[1].removeSuffix(".git")
            if (segments.size == 2) {
                return GitHubSkillRef(owner, repo)
            }

            val kind = segments[2]
            if (kind != "tree" && kind != "blob" && kind != "raw") {
                return GitHubSkillRef(owner, repo)
            }
            if (segments.size < 4) {
                return GitHubSkillRef(owner, repo)
            }
            val ref = segments[3]
            val rest = segments.drop(4).joinToString("/")
            val isRaw = (kind == "blob" || kind == "raw") && rest.endsWith(".md", ignoreCase = true)
            return GitHubSkillRef(owner, repo, ref, if (rest.isEmpty()) null else rest, isRawMarkdown = isRaw)
        }
    }
}
