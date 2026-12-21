package com.tom.rv2ide.artificial.plugins

import org.json.JSONArray
import org.json.JSONObject

enum class PluginHookEvent {
    ON_PRE_BUILD,
    ON_POST_EDIT,
    ON_ERROR_DETECTED
}

data class PluginHookRule(
    val event: PluginHookEvent,
    val name: String,
    val checkId: String,
    val description: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("event", event.name)
        put("name", name)
        put("checkId", checkId)
        put("description", description)
    }

    companion object {
        fun fromJson(obj: JSONObject): PluginHookRule? {
            val ev = runCatching {
                PluginHookEvent.valueOf(obj.optString("event", PluginHookEvent.ON_POST_EDIT.name))
            }.getOrNull() ?: return null
            val name = obj.optString("name", "").trim()
            val checkId = obj.optString("checkId", "").trim()
            if (name.isBlank() || checkId.isBlank()) return null
            return PluginHookRule(
                event = ev,
                name = name,
                checkId = checkId,
                description = obj.optString("description", "")
            )
        }
    }
}

data class PluginSkillSpec(
    val id: String,
    val name: String,
    val description: String,
    val aliases: List<String> = emptyList(),
    val allowedTools: List<String> = emptyList(),
    val body: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("description", description)
        put("aliases", JSONArray(aliases))
        put("allowedTools", JSONArray(allowedTools))
        put("body", body)
    }

    companion object {
        fun fromJson(obj: JSONObject): PluginSkillSpec? {
            val id = obj.optString("id", "").trim()
            if (id.isBlank()) return null
            val aliases = obj.optJSONArray("aliases")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty()
            val tools = obj.optJSONArray("allowedTools")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty()
            return PluginSkillSpec(
                id = id,
                name = obj.optString("name", id),
                description = obj.optString("description", ""),
                aliases = aliases,
                allowedTools = tools,
                body = obj.optString("body", "")
            )
        }
    }
}

data class AcsPlugin(
    val id: String,
    val name: String,
    val displayName: String,
    val description: String,
    val version: String = "1.0.0",
    val author: String = "CURSED ACS",
    val icon: String = "📦",
    val enabled: Boolean = false,
    val rulesMarkdown: String = "",
    val skills: List<PluginSkillSpec> = emptyList(),
    val mcpServerIds: List<String> = emptyList(),
    val hooks: List<PluginHookRule> = emptyList(),
    val isBuiltInPack: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("displayName", displayName)
        put("description", description)
        put("version", version)
        put("author", author)
        put("icon", icon)
        put("enabled", enabled)
        put("rulesMarkdown", rulesMarkdown)
        put("skills", JSONArray().apply { skills.forEach { put(it.toJson()) } })
        put("mcpServerIds", JSONArray(mcpServerIds))
        put("hooks", JSONArray().apply { hooks.forEach { put(it.toJson()) } })
        put("isBuiltInPack", isBuiltInPack)
    }

    companion object {
        fun fromJson(obj: JSONObject): AcsPlugin? {
            val id = obj.optString("id", "").trim()
            if (id.isBlank()) return null
            val skArr = obj.optJSONArray("skills")
            val skills = if (skArr != null) {
                (0 until skArr.length()).mapNotNull { skArr.optJSONObject(it)?.let { j -> PluginSkillSpec.fromJson(j) } }
            } else emptyList()
            val mcpIds = obj.optJSONArray("mcpServerIds")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.orEmpty()
            val hooksArr = obj.optJSONArray("hooks")
            val hooks = if (hooksArr != null) {
                (0 until hooksArr.length()).mapNotNull { hooksArr.optJSONObject(it)?.let { j -> PluginHookRule.fromJson(j) } }
            } else emptyList()
            return AcsPlugin(
                id = id,
                name = obj.optString("name", id),
                displayName = obj.optString("displayName", id),
                description = obj.optString("description", ""),
                version = obj.optString("version", "1.0.0"),
                author = obj.optString("author", "CURSED ACS"),
                icon = obj.optString("icon", "📦"),
                enabled = obj.optBoolean("enabled", false),
                rulesMarkdown = obj.optString("rulesMarkdown", ""),
                skills = skills,
                mcpServerIds = mcpIds,
                hooks = hooks,
                isBuiltInPack = obj.optBoolean("isBuiltInPack", false)
            )
        }
    }
}

data class HookExecutionLogEntry(
    val timestampMs: Long,
    val pluginId: String,
    val pluginName: String,
    val event: PluginHookEvent,
    val hookName: String,
    val passed: Boolean,
    val message: String
)

data class PluginDiagnosticResult(
    val pluginId: String,
    val pluginName: String,
    val passed: Boolean,
    val rulesOk: Boolean,
    val rulesDetail: String,
    val skillsOk: Boolean,
    val skillsDetail: String,
    val mcpOk: Boolean,
    val mcpDetail: String,
    val hooksOk: Boolean,
    val hooksDetail: String,
    val summary: String
)
