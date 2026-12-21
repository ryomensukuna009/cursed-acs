package com.tom.rv2ide.artificial.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class McpTransportType {
    STDIO,
    SSE_HTTP
}

enum class McpServerStatus {
    DISABLED,
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}

data class McpServerRuntimeState(
    val serverId: String,
    val status: McpServerStatus = McpServerStatus.DISCONNECTED,
    val toolCount: Int = 0,
    val lastError: String? = null,
    val stderrLog: String = "",
    val protocolVersion: String? = null,
    val serverNameInfo: String? = null,
    val lastConnectedAtMs: Long = 0L,
    val latencyMs: Long = 0L
)

data class McpConnectionTestResult(
    val serverId: String,
    val serverName: String,
    val success: Boolean,
    val tools: List<McpDiscoveredTool> = emptyList(),
    val errorMessage: String? = null,
    val stderrTail: String = "",
    val latencyMs: Long = 0L,
    val probeToolName: String? = null,
    val probeSummary: String? = null
)

data class McpServerConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val transportType: McpTransportType = McpTransportType.STDIO,
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val endpointUrl: String = "",
    val enabled: Boolean = true,
    val isProjectScoped: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("transportType", transportType.name)
        put("command", command)
        put("args", JSONArray(args))
        val envObj = JSONObject()
        env.forEach { (k, v) -> envObj.put(k, v) }
        put("env", envObj)
        val headersObj = JSONObject()
        headers.forEach { (k, v) -> headersObj.put(k, v) }
        put("headers", headersObj)
        put("endpointUrl", endpointUrl)
        put("enabled", enabled)
    }

    /**
     * Serializes in standard Cursor / Claude / Antigravity `mcpServers` entry format.
     */
    fun toStandardEntryJson(): JSONObject = JSONObject().apply {
        put("id", id)
        if (transportType == McpTransportType.STDIO) {
            put("transport", "stdio")
            put("command", command)
            if (args.isNotEmpty()) put("args", JSONArray(args))
            if (env.isNotEmpty()) {
                val envObj = JSONObject()
                env.forEach { (k, v) -> envObj.put(k, v) }
                put("env", envObj)
            }
        } else {
            val isLegacySse = endpointUrl.trim().lowercase().endsWith("/sse")
            put("transport", if (isLegacySse) "sse" else "http")
            put("url", endpointUrl)
            if (headers.isNotEmpty()) {
                val headersObj = JSONObject()
                headers.forEach { (k, v) -> headersObj.put(k, v) }
                put("headers", headersObj)
            }
        }
        put("enabled", enabled)
    }

    companion object {
        const val PROTOCOL_VERSION = "2024-11-05"
        const val STREAMABLE_PROTOCOL_VERSION = "2025-03-26"

        fun stableIdForName(name: String): String {
            val slug = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "-").trim('-')
            return if (slug.isNotEmpty()) "mcp-$slug" else UUID.randomUUID().toString()
        }

        fun fromJson(obj: JSONObject, isProjectScoped: Boolean = false): McpServerConfig {
            val argsArr = obj.optJSONArray("args") ?: JSONArray()
            val argsList = (0 until argsArr.length()).mapNotNull { argsArr.optString(it).takeIf { s -> s.isNotEmpty() } }

            val envMap = mutableMapOf<String, String>()
            val envObj = obj.optJSONObject("env")
            if (envObj != null) {
                val keys = envObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    envMap[k] = envObj.optString(k, "")
                }
            }

            val headersMap = mutableMapOf<String, String>()
            val headersObj = obj.optJSONObject("headers")
            if (headersObj != null) {
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    headersMap[k] = headersObj.optString(k, "")
                }
            }

            val rawTransport = obj.optString("transport", obj.optString("type", obj.optString("transportType", ""))).trim()
            val command = obj.optString("command", "").trim()
            val url = obj.optString("url", obj.optString("baseUrl", obj.optString("endpointUrl", ""))).trim()

            val tType = when (rawTransport.lowercase()) {
                "stdio" -> McpTransportType.STDIO
                "sse", "http", "streamable-http", "streamable_http", "sse_http" -> McpTransportType.SSE_HTTP
                else -> if (command.isNotEmpty() || url.isEmpty()) McpTransportType.STDIO else McpTransportType.SSE_HTTP
            }

            val name = obj.optString("name", "New MCP Server").ifBlank { "New MCP Server" }
            val enabled = !obj.optBoolean("disabled", false) && obj.optBoolean("enabled", true)

            return McpServerConfig(
                id = obj.optString("id", "").ifBlank { stableIdForName(name) },
                name = name,
                transportType = tType,
                command = command,
                args = argsList,
                env = envMap,
                headers = headersMap,
                endpointUrl = url,
                enabled = enabled,
                isProjectScoped = isProjectScoped
            )
        }
    }
}

data class McpDiscoveredTool(
    val name: String,
    val description: String,
    val inputSchemaJson: String,
    val serverId: String,
    val serverName: String,
    val readOnlyHint: Boolean = false
)

object McpConfigImporter {
    /**
     * Parses standard MCP server configuration JSON (Cursor / Claude Desktop / Antigravity format).
     * Supports:
     * - {"mcpServers": { "name": { "command": "...", "args": [...], "env": {...}, "url": "...", "headers": {...}, "transport": "...", "enabled": true } }}
     * - Direct object of servers: { "name": { "command": "..." } }
     * - Array of server definitions: [ { "name": "...", "command": "..." } ]
     */
    fun parseMcpConfig(jsonString: String, isProjectScoped: Boolean = false): List<McpServerConfig> {
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty()) return emptyList()
        val result = mutableListOf<McpServerConfig>()

        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                result.add(McpServerConfig.fromJson(obj, isProjectScoped = isProjectScoped))
            }
            return result
        }

        val root = JSONObject(trimmed)
        val serversObj = if (root.has("mcpServers")) {
            root.optJSONObject("mcpServers") ?: JSONObject()
        } else {
            root
        }

        val keys = serversObj.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val cfgObj = serversObj.optJSONObject(name) ?: continue
            val typeStr = cfgObj.optString("transport", cfgObj.optString("type", cfgObj.optString("transportType", ""))).lowercase()
            val command = cfgObj.optString("command", "").trim()
            val url = cfgObj.optString("url", cfgObj.optString("baseUrl", cfgObj.optString("endpointUrl", ""))).trim()

            val isStdio = when (typeStr) {
                "stdio" -> true
                "http", "sse", "streamable-http", "streamable_http", "sse_http" -> false
                else -> command.isNotEmpty() || url.isEmpty()
            }
            val transport = if (isStdio) McpTransportType.STDIO else McpTransportType.SSE_HTTP

            val argsList = mutableListOf<String>()
            val argsArr = cfgObj.optJSONArray("args")
            if (argsArr != null) {
                for (a in 0 until argsArr.length()) {
                    val v = argsArr.optString(a)
                    if (v.isNotEmpty()) argsList.add(v)
                }
            }

            val envMap = mutableMapOf<String, String>()
            val envObj = cfgObj.optJSONObject("env")
            if (envObj != null) {
                val envKeys = envObj.keys()
                while (envKeys.hasNext()) {
                    val k = envKeys.next()
                    envMap[k] = envObj.optString(k)
                }
            }

            val headersMap = mutableMapOf<String, String>()
            val headersObj = cfgObj.optJSONObject("headers")
            if (headersObj != null) {
                val hKeys = headersObj.keys()
                while (hKeys.hasNext()) {
                    val k = hKeys.next()
                    headersMap[k] = headersObj.optString(k)
                }
            }

            val enabled = !cfgObj.optBoolean("disabled", false) && cfgObj.optBoolean("enabled", true)
            val id = cfgObj.optString("id", "").ifBlank { McpServerConfig.stableIdForName(name) }

            result.add(
                McpServerConfig(
                    id = id,
                    name = name,
                    transportType = transport,
                    command = command,
                    args = argsList,
                    env = envMap,
                    headers = headersMap,
                    endpointUrl = url,
                    enabled = enabled,
                    isProjectScoped = isProjectScoped
                )
            )
        }
        return result
    }

    fun serializeMcpConfig(servers: List<McpServerConfig>): String {
        val mcpServersObj = JSONObject()
        for (srv in servers) {
            val key = srv.name.ifBlank { srv.id }
            mcpServersObj.put(key, srv.toStandardEntryJson())
        }
        return JSONObject().apply {
            put("mcpServers", mcpServersObj)
        }.toString(2)
    }
}
