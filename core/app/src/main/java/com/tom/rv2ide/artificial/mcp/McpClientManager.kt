package com.tom.rv2ide.artificial.mcp

import android.content.Context
import android.util.Log
import com.tom.rv2ide.artificial.secrets.SecretRedactor
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class McpClientManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val legacyMcpDir = File(appContext.filesDir, "mcp")
    private val legacyMcpConfigFile = File(legacyMcpDir, "servers.json")

    private val servers = mutableListOf<McpServerConfig>()
    private val discoveredToolsByServer = ConcurrentHashMap<String, List<McpDiscoveredTool>>()
    private val runtimeStates = ConcurrentHashMap<String, McpServerRuntimeState>()
    private val nextRequestId = AtomicInteger(1)

    private val stdioSessions = ConcurrentHashMap<String, StdioProcessSession>()
    private val httpSessions = ConcurrentHashMap<String, HttpMcpSession>()
    private val initializedServers = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var activeProjectRoot: File? = null

    private val baseHttpClient = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

    private val callHttpClient = baseHttpClient.newBuilder()
        .readTimeout(TOOL_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
        .writeTimeout(TOOL_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
        .callTimeout(TOOL_CALL_TIMEOUT_SEC + 5L, TimeUnit.SECONDS)
        .build()

    private val sseStreamClient = baseHttpClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    init {
        loadFromDisk()
        try {
            Runtime.getRuntime().addShutdownHook(Thread {
                disconnectAllSync()
            })
        } catch (_: Throwable) {}
    }

    fun getGlobalHomeDir(): File {
        val envHome = try { Environment.HOME } catch (_: Throwable) { null }
        val home = envHome ?: File(appContext.filesDir, "home")
        if (!home.exists()) home.mkdirs()
        return home
    }

    fun getMcpConfigFile(): File {
        val acsDir = File(getGlobalHomeDir(), ".acs")
        if (!acsDir.exists()) acsDir.mkdirs()
        return File(acsDir, "mcp_config.json")
    }

    fun getProjectMcpConfigFile(projectRoot: File?): File? {
        if (projectRoot == null || !projectRoot.isDirectory) return null
        return File(File(projectRoot, ".acs"), "mcp.json")
    }

    fun setActiveProjectRoot(projectRoot: File?) {
        activeProjectRoot = projectRoot?.takeIf { it.isDirectory }
    }

    @Synchronized
    fun getServers(projectRoot: File? = activeProjectRoot): List<McpServerConfig> {
        val globalList = servers.toList()
        val projFile = getProjectMcpConfigFile(projectRoot)
        val mergedList = if (projFile != null && projFile.exists() && projFile.isFile) {
            try {
                val projServers = McpConfigImporter.parseMcpConfig(projFile.readText(), isProjectScoped = true)
                if (projServers.isEmpty()) globalList else {
                    val merged = LinkedHashMap<String, McpServerConfig>()
                    for (srv in globalList) merged[srv.name.lowercase()] = srv
                    for (srv in projServers) merged[srv.name.lowercase()] = srv
                    merged.values.toList()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse project mcp.json at ${projFile.absolutePath}", e)
                globalList
            }
        } else {
            globalList
        }
        return mergedList.map { srv ->
            val wsKey = getWorkspaceOverrideKey(projectRoot, srv.id)
            if (wsKey != null && mcpPrefs.contains(wsKey)) {
                srv.copy(enabled = mcpPrefs.getBoolean(wsKey, srv.enabled))
            } else srv
        }
    }

    @Synchronized
    fun getServer(serverId: String, projectRoot: File? = activeProjectRoot): McpServerConfig? {
        return getServers(projectRoot).firstOrNull { it.id == serverId }
    }

    @Synchronized
    fun hasEnabledServers(projectRoot: File? = activeProjectRoot): Boolean {
        return getServers(projectRoot).any { it.enabled }
    }

    @Synchronized
    fun saveServer(config: McpServerConfig) {
        val cleanName = config.name.trim().ifBlank { "MCP Server" }
        val normalized = config.copy(
            id = config.id.ifBlank { McpServerConfig.stableIdForName(cleanName) },
            name = cleanName,
            isProjectScoped = false
        )
        val idx = servers.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) {
            servers[idx] = normalized
        } else {
            servers.add(normalized)
        }
        closeServerTransport(normalized.id)
        if (!normalized.enabled) {
            discoveredToolsByServer.remove(normalized.id)
            runtimeStates[normalized.id] = McpServerRuntimeState(
                serverId = normalized.id,
                status = McpServerStatus.DISABLED
            )
            syncToolsToRegistry()
        } else {
            runtimeStates[normalized.id] = McpServerRuntimeState(
                serverId = normalized.id,
                status = McpServerStatus.DISCONNECTED
            )
        }
        saveToDisk()
    }

    @Synchronized
    fun deleteServer(id: String): Boolean {
        closeServerTransport(id)
        discoveredToolsByServer.remove(id)
        runtimeStates.remove(id)
        val removed = servers.removeAll { it.id == id }
        if (removed) {
            saveToDisk()
            syncToolsToRegistry()
        }
        return removed
    }

    @Synchronized
    fun readRawMcpConfigJson(): String {
        val cfgFile = getMcpConfigFile()
        if (cfgFile.exists() && cfgFile.isFile) {
            val content = cfgFile.readText()
            if (content.isNotBlank()) return content
        }
        return McpConfigImporter.serializeMcpConfig(servers)
    }

    @Synchronized
    fun writeRawMcpConfigJson(rawJson: String): List<McpServerConfig> {
        val parsed = McpConfigImporter.parseMcpConfig(rawJson, isProjectScoped = false)
        disconnectAllSync()
        servers.clear()
        servers.addAll(parsed)
        saveToDisk()
        for (srv in servers) {
            runtimeStates[srv.id] = McpServerRuntimeState(
                serverId = srv.id,
                status = if (srv.enabled) McpServerStatus.DISCONNECTED else McpServerStatus.DISABLED
            )
        }
        syncToolsToRegistry()
        return servers.toList()
    }

    private val mcpPrefs by lazy {
        appContext.getSharedPreferences("agent_mcp_prefs", Context.MODE_PRIVATE)
    }

    fun getDisabledTools(serverId: String): Set<String> {
        return mcpPrefs.getStringSet("disabled_tools_$serverId", null)?.toSet().orEmpty()
    }

    fun isToolEnabled(serverId: String, toolName: String): Boolean {
        return toolName !in getDisabledTools(serverId)
    }

    fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        val current = getDisabledTools(serverId).toMutableSet()
        if (enabled) current.remove(toolName) else current.add(toolName)
        mcpPrefs.edit().putStringSet("disabled_tools_$serverId", current).apply()
        syncToolsToRegistry()
    }

    fun getWorkspaceOverrideKey(projectRoot: File?, serverId: String): String? {
        val root = projectRoot?.takeIf { it.isDirectory } ?: return null
        val hash = root.canonicalPath.hashCode().toUInt().toString(16)
        return "ws_srv_${hash}_$serverId"
    }

    fun setServerEnabledForWorkspace(serverId: String, projectRoot: File?, enabled: Boolean) {
        val key = getWorkspaceOverrideKey(projectRoot, serverId) ?: run {
            getServer(serverId, projectRoot)?.let { saveServer(it.copy(enabled = enabled)) }
            return
        }
        mcpPrefs.edit().putBoolean(key, enabled).apply()
        if (!enabled) {
            closeServerTransport(serverId)
            discoveredToolsByServer.remove(serverId)
        }
        syncToolsToRegistry()
    }

    @Synchronized
    fun importMcpConfigJsonMerge(rawJson: String): List<McpServerConfig> {
        val parsed = McpConfigImporter.parseMcpConfig(rawJson, isProjectScoped = false)
        for (srv in parsed) {
            saveServer(srv)
        }
        return parsed
    }

    fun isDestructiveToolCall(tool: McpDiscoveredTool, args: JSONObject): Boolean {
        if (tool.readOnlyHint) return false
        val n = tool.name.lowercase()
        val raw = args.toString().lowercase()
        val destructiveWords = listOf("delete", "remove", "drop", "destroy", "wipe", "reset", "uninstall", "kill", "format", "rm -rf")
        return destructiveWords.any { n.contains(it) || raw.contains(it) }
    }

    fun getDiscoveredTools(): List<McpDiscoveredTool> {
        return discoveredToolsByServer.entries.flatMap { (srvId, tools) ->
            val disabled = getDisabledTools(srvId)
            tools.filterNot { it.name in disabled }
        }
    }

    fun getToolsForServer(serverId: String): List<McpDiscoveredTool> {
        val disabled = getDisabledTools(serverId)
        return discoveredToolsByServer[serverId].orEmpty().filterNot { it.name in disabled }
    }

    fun getAllRawToolsForServer(serverId: String): List<McpDiscoveredTool> {
        return discoveredToolsByServer[serverId].orEmpty()
    }

    fun getServerState(serverId: String): McpServerRuntimeState {
        val cfg = getServer(serverId)
        val existing = runtimeStates[serverId]
        if (cfg != null && !cfg.enabled) {
            return existing?.copy(status = McpServerStatus.DISABLED, toolCount = 0)
                ?: McpServerRuntimeState(serverId = serverId, status = McpServerStatus.DISABLED)
        }
        return existing ?: McpServerRuntimeState(serverId = serverId, status = McpServerStatus.DISCONNECTED)
    }

    suspend fun disconnectServer(serverId: String) = withContext(Dispatchers.IO) {
        closeServerTransport(serverId)
        discoveredToolsByServer.remove(serverId)
        val cfg = getServer(serverId)
        runtimeStates[serverId] = McpServerRuntimeState(
            serverId = serverId,
            status = if (cfg?.enabled == false) McpServerStatus.DISABLED else McpServerStatus.DISCONNECTED
        )
        syncToolsToRegistry()
    }

    fun disconnectAllSync() {
        val allIds = (stdioSessions.keys + httpSessions.keys + initializedServers).toSet()
        for (id in allIds) {
            closeServerTransport(id)
        }
        discoveredToolsByServer.clear()
        syncToolsToRegistry()
    }

    private fun closeServerTransport(serverId: String) {
        initializedServers.remove(serverId)
        stdioSessions.remove(serverId)?.close()
        httpSessions.remove(serverId)?.close()
    }

    suspend fun testAndConnectServer(
        serverId: String,
        projectRoot: File? = activeProjectRoot
    ): McpConnectionTestResult = withContext(Dispatchers.IO) {
        if (projectRoot != null) activeProjectRoot = projectRoot
        val server = getServer(serverId, projectRoot)
            ?: return@withContext McpConnectionTestResult(
                serverId = serverId,
                serverName = serverId,
                success = false,
                errorMessage = "MCP server not found."
            )

        val startMs = System.currentTimeMillis()
        closeServerTransport(server.id)
        runtimeStates[server.id] = McpServerRuntimeState(
            serverId = server.id,
            status = McpServerStatus.CONNECTING
        )

        return@withContext try {
            val tools = listToolsForServer(server, projectRoot)
            discoveredToolsByServer[server.id] = tools
            syncToolsToRegistry()

            var probeTool: String? = null
            var probePreview: String? = null
            if (BuiltInMcpServerBridge.isBuiltInServer(server)) {
                BuiltInMcpServerBridge.runSmokeProbe(appContext, server, projectRoot)?.let { (tName, prev) ->
                    probeTool = tName
                    probePreview = prev
                }
            } else {
                val safeTool = tools.firstOrNull { tool ->
                    tool.readOnlyHint && runCatching {
                        val reqArr = org.json.JSONObject(tool.inputSchemaJson).optJSONArray("required")
                        reqArr == null || reqArr.length() == 0
                    }.getOrDefault(false)
                }
                if (safeTool != null) {
                    val out = runCatching { callTool(server, safeTool.name, JSONObject()) }.getOrNull()
                    if (!out.isNullOrBlank()) {
                        probeTool = safeTool.name
                        probePreview = out.lineSequence().firstOrNull { it.isNotBlank() }?.take(120)
                    }
                }
            }

            val prev = runtimeStates[server.id]
            val elapsedMs = System.currentTimeMillis() - startMs
            runtimeStates[server.id] = McpServerRuntimeState(
                serverId = server.id,
                status = McpServerStatus.CONNECTED,
                toolCount = tools.count { it.name !in getDisabledTools(server.id) },
                lastError = null,
                stderrLog = stdioSessions[server.id]?.getStderrTail().orEmpty(),
                protocolVersion = prev?.protocolVersion,
                serverNameInfo = prev?.serverNameInfo,
                lastConnectedAtMs = System.currentTimeMillis(),
                latencyMs = elapsedMs
            )
            McpConnectionTestResult(
                serverId = server.id,
                serverName = server.name,
                success = true,
                tools = tools,
                stderrTail = stdioSessions[server.id]?.getStderrTail().orEmpty(),
                latencyMs = System.currentTimeMillis() - startMs,
                probeToolName = probeTool,
                probeSummary = probePreview
            )
        } catch (e: Exception) {
            val stderrTail = stdioSessions[server.id]?.getStderrTail().orEmpty()
            val errMsg = SecretRedactor.redact(e.message ?: e.javaClass.simpleName)
            closeServerTransport(server.id)
            discoveredToolsByServer.remove(server.id)
            syncToolsToRegistry()
            runtimeStates[server.id] = McpServerRuntimeState(
                serverId = server.id,
                status = McpServerStatus.ERROR,
                toolCount = 0,
                lastError = errMsg,
                stderrLog = stderrTail
            )
            McpConnectionTestResult(
                serverId = server.id,
                serverName = server.name,
                success = false,
                errorMessage = errMsg,
                stderrTail = stderrTail,
                latencyMs = System.currentTimeMillis() - startMs
            )
        }
    }

    /**
     * Connects to all enabled servers and refreshes the tool list via JSON-RPC 2.0 `tools/list`.
     * Zero-work fast path when no servers are enabled.
     */
    suspend fun refreshAllTools(projectRoot: File? = activeProjectRoot): List<McpDiscoveredTool> = withContext(Dispatchers.IO) {
        if (projectRoot != null) activeProjectRoot = projectRoot
        val activeServers = getServers(projectRoot).filter { it.enabled }
        val activeIds = activeServers.map { it.id }.toSet()

        // Clean up any servers that were disabled or removed
        val staleIds = (discoveredToolsByServer.keys + stdioSessions.keys + httpSessions.keys) - activeIds
        for (staleId in staleIds) {
            closeServerTransport(staleId)
            discoveredToolsByServer.remove(staleId)
            val cfg = getServer(staleId, projectRoot)
            if (cfg != null && !cfg.enabled) {
                runtimeStates[staleId] = McpServerRuntimeState(staleId, McpServerStatus.DISABLED)
            }
        }

        if (activeServers.isEmpty()) {
            syncToolsToRegistry()
            return@withContext emptyList()
        }

        val allTools = mutableListOf<McpDiscoveredTool>()
        for (server in activeServers) {
            try {
                runtimeStates[server.id] = McpServerRuntimeState(
                    serverId = server.id,
                    status = McpServerStatus.CONNECTING,
                    toolCount = discoveredToolsByServer[server.id]?.size ?: 0
                )
                val serverTools = listToolsForServer(server, projectRoot)
                discoveredToolsByServer[server.id] = serverTools
                allTools.addAll(serverTools)
                val prev = runtimeStates[server.id]
                runtimeStates[server.id] = McpServerRuntimeState(
                    serverId = server.id,
                    status = McpServerStatus.CONNECTED,
                    toolCount = serverTools.size,
                    stderrLog = stdioSessions[server.id]?.getStderrTail().orEmpty(),
                    protocolVersion = prev?.protocolVersion,
                    serverNameInfo = prev?.serverNameInfo,
                    lastConnectedAtMs = System.currentTimeMillis()
                )
            } catch (e: Exception) {
                val stderrTail = stdioSessions[server.id]?.getStderrTail().orEmpty()
                val errMsg = SecretRedactor.redact(e.message ?: "Connection failed")
                Log.w(TAG, "Failed to list tools for MCP server '${server.name}': $errMsg")
                closeServerTransport(server.id)
                discoveredToolsByServer.remove(server.id)
                runtimeStates[server.id] = McpServerRuntimeState(
                    serverId = server.id,
                    status = McpServerStatus.ERROR,
                    toolCount = 0,
                    lastError = errMsg,
                    stderrLog = stderrTail
                )
            }
        }

        syncToolsToRegistry()
        allTools
    }

    private fun syncToolsToRegistry() {
        try {
            com.tom.rv2ide.artificial.tools.AgentToolRegistry.syncMcpTools(getDiscoveredTools())
        } catch (t: Throwable) {
            Log.w(TAG, "Failed syncing MCP tools to AgentToolRegistry", t)
        }
    }

    private fun ensureInitialized(server: McpServerConfig, projectRoot: File? = activeProjectRoot) {
        val builtInKind = BuiltInMcpServerBridge.resolveBuiltInKind(server)
        if (builtInKind != null) {
            val prev = runtimeStates[server.id]
            runtimeStates[server.id] = (prev ?: McpServerRuntimeState(server.id, McpServerStatus.CONNECTING)).copy(
                protocolVersion = McpServerConfig.PROTOCOL_VERSION,
                serverNameInfo = "${builtInKind.serverName} v${builtInKind.serverVersion}"
            )
            initializedServers.add(server.id)
            return
        }

        if (initializedServers.contains(server.id)) {
            if (server.transportType == McpTransportType.STDIO) {
                val sess = stdioSessions[server.id]
                if (sess != null && sess.isAlive()) return
                initializedServers.remove(server.id)
            } else {
                return
            }
        }

        val initReq = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", nextRequestId.getAndIncrement())
            put("method", "initialize")
            put("params", JSONObject().apply {
                put("protocolVersion", McpServerConfig.PROTOCOL_VERSION)
                put("capabilities", JSONObject().apply {
                    put("roots", JSONObject().apply { put("listChanged", true) })
                })
                put("clientInfo", JSONObject().apply {
                    put("name", "CURSED-ACS")
                    put("version", "2.0.0")
                })
            })
        }

        val respObj = sendJsonRpc(server, initReq, timeoutMs = CONNECT_TIMEOUT_SEC * 1000L, projectRoot = projectRoot)
        val rpcError = respObj.optJSONObject("error")
        if (rpcError != null) {
            throw IOException("MCP initialize error (${rpcError.optInt("code")}): ${rpcError.optString("message", "Unknown error")}")
        }

        val resultObj = respObj.optJSONObject("result")
        val serverProto = resultObj?.optString("protocolVersion")?.takeIf { it.isNotBlank() }
        val serverInfoObj = resultObj?.optJSONObject("serverInfo")
        val serverInfoStr = serverInfoObj?.let {
            val n = it.optString("name", "")
            val v = it.optString("version", "")
            if (n.isNotBlank() && v.isNotBlank()) "$n v$v" else n.ifBlank { null }
        }
        val prev = runtimeStates[server.id]
        runtimeStates[server.id] = (prev ?: McpServerRuntimeState(server.id, McpServerStatus.CONNECTING)).copy(
            protocolVersion = serverProto,
            serverNameInfo = serverInfoStr
        )

        val notif = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", "notifications/initialized")
            put("params", JSONObject())
        }
        try {
            sendNotification(server, notif, projectRoot = projectRoot)
        } catch (e: Exception) {
            Log.d(TAG, "notifications/initialized warning for '${server.name}': ${e.message}")
        }

        initializedServers.add(server.id)
    }

    private fun listToolsForServer(server: McpServerConfig, projectRoot: File? = activeProjectRoot): List<McpDiscoveredTool> {
        ensureInitialized(server, projectRoot)
        if (BuiltInMcpServerBridge.isBuiltInServer(server)) {
            return BuiltInMcpServerBridge.listTools(server)
        }

        val list = mutableListOf<McpDiscoveredTool>()
        var cursor: String? = null
        var pageCount = 0
        do {
            val paramsObj = JSONObject()
            if (!cursor.isNullOrBlank()) {
                paramsObj.put("cursor", cursor)
            }
            val reqObj = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", nextRequestId.getAndIncrement())
                put("method", "tools/list")
                put("params", paramsObj)
            }

            val respObj = sendJsonRpc(server, reqObj, timeoutMs = CONNECT_TIMEOUT_SEC * 1000L, projectRoot = projectRoot)
            val rpcError = respObj.optJSONObject("error")
            if (rpcError != null) {
                throw IOException("MCP tools/list error (${rpcError.optInt("code")}): ${rpcError.optString("message", "Unknown error")}")
            }

            val resultObj = respObj.optJSONObject("result") ?: break
            val toolsArr = resultObj.optJSONArray("tools") ?: break

            for (i in 0 until toolsArr.length()) {
                val tObj = toolsArr.optJSONObject(i) ?: continue
                val name = tObj.optString("name", "").trim()
                if (name.isBlank()) continue
                val desc = tObj.optString("description", "").trim()
                val schema = tObj.optJSONObject("inputSchema")?.toString() ?: """{"type":"object","properties":{}}"""
                val annotations = tObj.optJSONObject("annotations")
                val readOnlyHint = annotations?.optBoolean("readOnlyHint", false) == true

                list.add(
                    McpDiscoveredTool(
                        name = name,
                        description = desc,
                        inputSchemaJson = schema,
                        serverId = server.id,
                        serverName = server.name,
                        readOnlyHint = readOnlyHint
                    )
                )
            }

            cursor = resultObj.optString("nextCursor", "").takeIf { it.isNotBlank() && it != "null" }
            pageCount++
        } while (cursor != null && pageCount < 10)

        return list
    }

    /**
     * Calls a tool on an MCP server via JSON-RPC 2.0 `tools/call`.
     */
    suspend fun callTool(
        server: McpServerConfig,
        toolName: String,
        arguments: JSONObject
    ): String = withContext(Dispatchers.IO) {
        ensureInitialized(server, activeProjectRoot)
        if (BuiltInMcpServerBridge.isBuiltInServer(server)) {
            return@withContext BuiltInMcpServerBridge.callTool(
                context = appContext,
                server = server,
                toolName = toolName,
                arguments = arguments,
                projectRoot = activeProjectRoot
            )
        }

        val reqObj = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", nextRequestId.getAndIncrement())
            put("method", "tools/call")
            put(
                "params",
                JSONObject().apply {
                    put("name", toolName)
                    put("arguments", arguments)
                }
            )
        }

        val respObj = sendJsonRpc(server, reqObj, timeoutMs = TOOL_CALL_TIMEOUT_SEC * 1000L, projectRoot = activeProjectRoot)
        val error = respObj.optJSONObject("error")
        if (error != null) {
            val code = error.optInt("code")
            val msg = error.optString("message", "MCP Tool Error")
            return@withContext "Error ($code): $msg"
        }

        val result = respObj.optJSONObject("result") ?: return@withContext respObj.toString()
        val isError = result.optBoolean("isError", false)
        val contentArr = result.optJSONArray("content")
        if (contentArr != null && contentArr.length() > 0) {
            val sb = StringBuilder()
            if (isError) {
                sb.append("[MCP Tool Error]\n")
            }
            for (i in 0 until contentArr.length()) {
                val item = contentArr.optJSONObject(i) ?: continue
                val type = item.optString("type", "text")
                when (type) {
                    "text" -> {
                        val text = item.optString("text", "")
                        if (text.isNotEmpty()) sb.append(text).append('\n')
                    }
                    "resource" -> {
                        val res = item.optJSONObject("resource")
                        val uri = res?.optString("uri", "").orEmpty()
                        val txt = res?.optString("text", "").orEmpty()
                        if (uri.isNotBlank()) sb.append("[Resource: $uri]\n")
                        if (txt.isNotBlank()) sb.append(txt).append('\n')
                    }
                    "image" -> {
                        val mime = item.optString("mimeType", "image/*")
                        sb.append("[Image content ($mime) returned]\n")
                    }
                    else -> {
                        val text = item.optString("text", "")
                        if (text.isNotEmpty()) sb.append(text).append('\n')
                        else sb.append(item.toString()).append('\n')
                    }
                }
            }
            val formatted = sb.toString().trim()
            if (formatted.isNotEmpty()) return@withContext formatted
        }

        return@withContext (if (isError) "[MCP Tool Error] " else "") + result.toString()
    }

    private fun sendJsonRpc(
        server: McpServerConfig,
        payload: JSONObject,
        timeoutMs: Long,
        projectRoot: File?
    ): JSONObject {
        return when (server.transportType) {
            McpTransportType.SSE_HTTP -> sendViaHttpOrSse(server, payload, timeoutMs)
            McpTransportType.STDIO -> sendViaStdio(server, payload, timeoutMs, projectRoot)
        }
    }

    private fun sendNotification(server: McpServerConfig, payload: JSONObject, projectRoot: File?) {
        when (server.transportType) {
            McpTransportType.STDIO -> {
                val session = getOrCreateStdioSession(server, projectRoot)
                session.sendNotification(payload)
            }
            McpTransportType.SSE_HTTP -> {
                val session = httpSessions.getOrPut(server.id) { HttpMcpSession(server.id, server.endpointUrl) }
                val targetUrl = session.legacyPostUrl ?: server.endpointUrl
                if (targetUrl.isBlank()) return
                val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .post(body)
                    .header("Accept", "application/json, text/event-stream")
                session.sessionId?.let { reqBuilder.header("Mcp-Session-Id", it) }
                session.protocolVersion?.let { reqBuilder.header("MCP-Protocol-Version", it) }
                server.headers.forEach { (k, v) -> if (k.isNotBlank()) reqBuilder.header(k.trim(), v) }
                baseHttpClient.newCall(reqBuilder.build()).execute().close()
            }
        }
    }

    // =========================================================================
    // Remote Transport: Streamable HTTP + Legacy HTTP/SSE
    // =========================================================================

    private fun sendViaHttpOrSse(
        server: McpServerConfig,
        payload: JSONObject,
        timeoutMs: Long
    ): JSONObject {
        val url = server.endpointUrl.trim()
        if (url.isBlank()) throw IOException("MCP server '${server.name}' has an empty endpoint URL.")

        val session = httpSessions.getOrPut(server.id) { HttpMcpSession(server.id, url) }
        val reqId = payload.optInt("id", -1)

        // If already bound to legacy SSE stream, dispatch via SSE channel
        if (session.useLegacySse && session.isSseAlive()) {
            return sendViaLegacySse(server, session, payload, reqId, timeoutMs)
        }

        // Heuristic: URL explicitly ending in /sse uses Legacy SSE first; otherwise try Streamable HTTP
        val preferLegacySse = url.lowercase().substringBefore("?").endsWith("/sse")
        if (preferLegacySse) {
            return try {
                ensureLegacySseConnected(server, session)
                sendViaLegacySse(server, session, payload, reqId, timeoutMs)
            } catch (legacyErr: Exception) {
                // Fallback to Streamable HTTP in case endpoint handles POST directly on /sse
                try {
                    sendViaStreamableHttp(server, session, payload, reqId, timeoutMs)
                } catch (_: Exception) {
                    throw legacyErr
                }
            }
        }

        return try {
            sendViaStreamableHttp(server, session, payload, reqId, timeoutMs)
        } catch (httpErr: HttpMethodOrNotFoundException) {
            // Streamable HTTP rejected with 404/405 -> fallback to Legacy SSE GET handshake
            ensureLegacySseConnected(server, session)
            sendViaLegacySse(server, session, payload, reqId, timeoutMs)
        }
    }

    private class HttpMethodOrNotFoundException(message: String) : IOException(message)

    private fun sendViaStreamableHttp(
        server: McpServerConfig,
        session: HttpMcpSession,
        payload: JSONObject,
        reqId: Int,
        timeoutMs: Long
    ): JSONObject {
        val client = if (timeoutMs > CONNECT_TIMEOUT_SEC * 1000L) callHttpClient else baseHttpClient
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val reqBuilder = Request.Builder()
            .url(server.endpointUrl.trim())
            .post(body)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")

        session.sessionId?.let { reqBuilder.header("Mcp-Session-Id", it) }
        session.protocolVersion?.let { reqBuilder.header("MCP-Protocol-Version", it) }
        server.headers.forEach { (k, v) -> if (k.isNotBlank()) reqBuilder.header(k.trim(), v) }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val newSessionId = resp.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }
                ?: resp.header("mcp-session-id")?.takeIf { it.isNotBlank() }
            if (newSessionId != null) {
                session.sessionId = newSessionId
            }

            if (resp.code == 404 || resp.code == 405) {
                throw HttpMethodOrNotFoundException("HTTP ${resp.code} at ${server.endpointUrl}")
            }
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty().take(400)
                throw IOException("MCP HTTP ${resp.code}: ${errBody.ifBlank { resp.message }}")
            }

            if (resp.code == 202) {
                return JSONObject().apply { put("jsonrpc", "2.0") }
            }

            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            val bodyStream = resp.body ?: return JSONObject().apply { put("jsonrpc", "2.0") }

            if (contentType.contains("text/event-stream")) {
                bodyStream.charStream().buffered().use { reader ->
                    val matched = readJsonRpcFromSseReader(reader, reqId)
                    if (matched != null) {
                        extractProtocolVersionFromInit(payload, matched, session)
                        return matched
                    }
                }
                throw IOException("MCP SSE response ended without JSON-RPC result for id=$reqId")
            }

            val rawStr = bodyStream.string().trim()
            if (rawStr.isEmpty()) {
                return JSONObject().apply { put("jsonrpc", "2.0") }
            }
            if (rawStr.startsWith("data:") || rawStr.startsWith("event:")) {
                val matched = readJsonRpcFromSseReader(BufferedReader(rawStr.reader()), reqId)
                if (matched != null) {
                    extractProtocolVersionFromInit(payload, matched, session)
                    return matched
                }
            }
            val json = JSONObject(rawStr)
            extractProtocolVersionFromInit(payload, json, session)
            return json
        }
    }

    private fun extractProtocolVersionFromInit(req: JSONObject, resp: JSONObject, session: HttpMcpSession) {
        if (req.optString("method") == "initialize") {
            val proto = resp.optJSONObject("result")?.optString("protocolVersion")?.takeIf { it.isNotBlank() }
            if (proto != null) session.protocolVersion = proto
        }
    }

    private fun readJsonRpcFromSseReader(reader: BufferedReader, expectedId: Int): JSONObject? {
        val dataLines = StringBuilder()
        var lastValidJson: JSONObject? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) {
                if (dataLines.isNotEmpty()) {
                    val dataPayload = dataLines.toString().trim()
                    dataLines.setLength(0)
                    if (dataPayload.startsWith("{")) {
                        try {
                            val obj = JSONObject(dataPayload)
                            lastValidJson = obj
                            if (expectedId == -1 || obj.optInt("id", -1) == expectedId) {
                                return obj
                            }
                        } catch (_: Exception) {}
                    }
                }
                continue
            }
            if (line.startsWith("data:")) {
                if (dataLines.isNotEmpty()) dataLines.append('\n')
                dataLines.append(line.removePrefix("data:").trimStart())
            }
        }
        if (dataLines.isNotEmpty()) {
            val dataPayload = dataLines.toString().trim()
            if (dataPayload.startsWith("{")) {
                try {
                    val obj = JSONObject(dataPayload)
                    if (expectedId == -1 || obj.optInt("id", -1) == expectedId) {
                        return obj
                    }
                    lastValidJson = obj
                } catch (_: Exception) {}
            }
        }
        return lastValidJson
    }

    private fun ensureLegacySseConnected(server: McpServerConfig, session: HttpMcpSession) {
        if (session.isSseAlive() && !session.legacyPostUrl.isNullOrBlank()) return
        session.closeSseOnly()

        val reqBuilder = Request.Builder()
            .url(server.endpointUrl.trim())
            .get()
            .header("Accept", "text/event-stream")
        server.headers.forEach { (k, v) -> if (k.isNotBlank()) reqBuilder.header(k.trim(), v) }

        val call = sseStreamClient.newCall(reqBuilder.build())
        val resp = call.execute()
        if (!resp.isSuccessful) {
            val errBody = resp.body?.string().orEmpty().take(300)
            resp.close()
            throw IOException("MCP SSE connect failed HTTP ${resp.code}: ${errBody.ifBlank { resp.message }}")
        }

        val endpointFuture = CompletableFuture<String>()
        session.bindLegacySse(call, resp, endpointFuture, server.endpointUrl.trim())

        try {
            val postUrl = endpointFuture.get(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            session.legacyPostUrl = postUrl
            session.useLegacySse = true
        } catch (e: Exception) {
            session.closeSseOnly()
            throw IOException("Timed out waiting for MCP SSE endpoint event from ${server.endpointUrl}", e)
        }
    }

    private fun sendViaLegacySse(
        server: McpServerConfig,
        session: HttpMcpSession,
        payload: JSONObject,
        reqId: Int,
        timeoutMs: Long
    ): JSONObject {
        val postUrl = session.legacyPostUrl
            ?: throw IOException("MCP SSE message endpoint not initialized.")
        val future = CompletableFuture<JSONObject>()
        session.pendingResponses[reqId] = future

        try {
            val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            val reqBuilder = Request.Builder()
                .url(postUrl)
                .post(body)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
            session.sessionId?.let { reqBuilder.header("Mcp-Session-Id", it) }
            server.headers.forEach { (k, v) -> if (k.isNotBlank()) reqBuilder.header(k.trim(), v) }

            val client = if (timeoutMs > CONNECT_TIMEOUT_SEC * 1000L) callHttpClient else baseHttpClient
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful && resp.code != 202) {
                    val errBody = resp.body?.string().orEmpty().take(300)
                    throw IOException("MCP SSE POST HTTP ${resp.code}: ${errBody.ifBlank { resp.message }}")
                }
                // Some servers reply directly in HTTP body even over /sse
                val directBody = resp.body?.string().orEmpty().trim()
                if (directBody.startsWith("{")) {
                    try {
                        val obj = JSONObject(directBody)
                        if (obj.optInt("id", -1) == reqId || obj.has("result") || obj.has("error")) {
                            session.pendingResponses.remove(reqId)
                            return obj
                        }
                    } catch (_: Exception) {}
                }
            }

            return future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IOException("MCP SSE tool call timed out after ${timeoutMs / 1000}s")
        } finally {
            session.pendingResponses.remove(reqId)
        }
    }

    private class HttpMcpSession(
        val serverId: String,
        val baseUrl: String
    ) {
        @Volatile var sessionId: String? = null
        @Volatile var protocolVersion: String? = null
        @Volatile var useLegacySse: Boolean = false
        @Volatile var legacyPostUrl: String? = null

        val pendingResponses = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
        private var sseCall: Call? = null
        private var sseResponse: Response? = null
        private var sseThread: Thread? = null
        private val closed = AtomicBoolean(false)

        fun isSseAlive(): Boolean = !closed.get() && sseResponse != null && sseThread?.isAlive == true

        fun bindLegacySse(
            call: Call,
            response: Response,
            endpointFuture: CompletableFuture<String>,
            originUrl: String
        ) {
            closed.set(false)
            sseCall = call
            sseResponse = response
            sseThread = Thread({
                try {
                    val reader = response.body?.charStream()?.buffered() ?: return@Thread
                    var currentEvent = ""
                    val dataBuf = StringBuilder()

                    fun dispatchEvent() {
                        val data = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (data.isEmpty()) {
                            currentEvent = ""
                            return
                        }
                        if (currentEvent == "endpoint" || (!endpointFuture.isDone && !data.startsWith("{"))) {
                            val resolved = resolveRelativeEndpoint(originUrl, data)
                            endpointFuture.complete(resolved)
                        } else if (data.startsWith("{")) {
                            try {
                                val json = JSONObject(data)
                                val id = json.optInt("id", -1)
                                if (id != -1) {
                                    pendingResponses.remove(id)?.complete(json)
                                }
                            } catch (_: Exception) {}
                        }
                        currentEvent = ""
                    }

                    while (!closed.get()) {
                        val line = reader.readLine() ?: break
                        when {
                            line.isBlank() -> dispatchEvent()
                            line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(line.removePrefix("data:").trimStart())
                            }
                        }
                    }
                    if (dataBuf.isNotEmpty()) dispatchEvent()
                } catch (e: Exception) {
                    if (!endpointFuture.isDone) endpointFuture.completeExceptionally(e)
                    failAllPending(e)
                } finally {
                    if (!endpointFuture.isDone) {
                        endpointFuture.completeExceptionally(EOFException("SSE stream closed before endpoint received"))
                    }
                    failAllPending(EOFException("MCP SSE stream disconnected"))
                }
            }, "mcp-sse-$serverId").apply {
                isDaemon = true
                start()
            }
        }

        private fun resolveRelativeEndpoint(originUrl: String, endpointData: String): String {
            if (endpointData.startsWith("http://") || endpointData.startsWith("https://")) {
                return endpointData
            }
            val parsedOrigin = originUrl.toHttpUrlOrNull() ?: return endpointData
            return parsedOrigin.resolve(endpointData)?.toString() ?: endpointData
        }

        private fun failAllPending(t: Throwable) {
            val keys = pendingResponses.keys.toList()
            for (k in keys) {
                pendingResponses.remove(k)?.completeExceptionally(t)
            }
        }

        fun closeSseOnly() {
            closed.set(true)
            try { sseCall?.cancel() } catch (_: Throwable) {}
            try { sseResponse?.close() } catch (_: Throwable) {}
            sseCall = null
            sseResponse = null
            failAllPending(IOException("MCP SSE session closed"))
        }

        fun close() {
            closeSseOnly()
            sessionId = null
            legacyPostUrl = null
            useLegacySse = false
        }
    }

    // =========================================================================
    // Local Stdio Transport (On-Device Termux / $PREFIX Environment)
    // =========================================================================

    private class StdioProcessSession(
        val serverId: String,
        val process: Process,
        val writer: BufferedWriter,
        val stdoutReader: BufferedReader,
        val stderrReader: BufferedReader
    ) {
        private val writeLock = Any()
        private val pendingRequests = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
        private val stderrLines = ArrayDeque<String>(STDERR_MAX_LINES)
        private val closed = AtomicBoolean(false)

        init {
            Thread({
                try {
                    while (!closed.get()) {
                        val line = stdoutReader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                            try {
                                val json = JSONObject(trimmed)
                                if (json.has("id") && !json.isNull("id")) {
                                    val id = json.optInt("id", -1)
                                    if (id != -1) {
                                        pendingRequests.remove(id)?.complete(json)
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                } catch (e: Exception) {
                    failAllPending(e)
                } finally {
                    val tail = getStderrTail()
                    val msg = buildString {
                        append("MCP stdio server '$serverId' closed")
                        if (tail.isNotBlank()) append("\nStderr:\n$tail")
                    }
                    failAllPending(EOFException(msg))
                }
            }, "mcp-stdio-out-$serverId").apply {
                isDaemon = true
                start()
            }

            Thread({
                try {
                    while (!closed.get()) {
                        val line = stderrReader.readLine() ?: break
                        synchronized(stderrLines) {
                            if (stderrLines.size >= STDERR_MAX_LINES) {
                                stderrLines.removeFirst()
                            }
                            stderrLines.addLast(line.take(400))
                        }
                    }
                } catch (_: Exception) {}
            }, "mcp-stdio-err-$serverId").apply {
                isDaemon = true
                start()
            }
        }

        fun getStderrTail(): String {
            synchronized(stderrLines) {
                return stderrLines.joinToString("\n")
            }
        }

        fun sendNotification(payload: JSONObject) {
            synchronized(writeLock) {
                writer.write(payload.toString())
                writer.newLine()
                writer.flush()
            }
        }

        fun send(payload: JSONObject, timeoutMs: Long): JSONObject {
            if (!isAlive()) {
                val tail = getStderrTail()
                throw EOFException("MCP stdio process '$serverId' is not running" + if (tail.isNotBlank()) ": $tail" else "")
            }
            val reqId = payload.optInt("id", -1)
            val future = CompletableFuture<JSONObject>()
            pendingRequests[reqId] = future

            try {
                synchronized(writeLock) {
                    writer.write(payload.toString())
                    writer.newLine()
                    writer.flush()
                }
                return future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                val tail = getStderrTail()
                throw IOException(
                    "MCP stdio request timed out after ${timeoutMs / 1000}s" +
                        if (tail.isNotBlank()) "\nStderr:\n$tail" else "",
                    e
                )
            } catch (e: java.util.concurrent.ExecutionException) {
                throw (e.cause as? Exception) ?: IOException(e.message, e)
            } finally {
                pendingRequests.remove(reqId)
            }
        }

        private fun failAllPending(t: Throwable) {
            val keys = pendingRequests.keys.toList()
            for (k in keys) {
                pendingRequests.remove(k)?.completeExceptionally(t)
            }
        }

        fun isAlive(): Boolean {
            return try {
                !closed.get() && process.isAlive
            } catch (_: Throwable) {
                false
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            failAllPending(IOException("MCP stdio session closed"))
            try { writer.close() } catch (_: Throwable) {}
            try { stdoutReader.close() } catch (_: Throwable) {}
            try { stderrReader.close() } catch (_: Throwable) {}
            try {
                process.destroy()
                if (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            } catch (_: Throwable) {
                try { process.destroyForcibly() } catch (_: Throwable) {}
            }
        }

        companion object {
            private const val STDERR_MAX_LINES = 40
        }
    }

    private fun resolveStdioCommand(rawCmd: String): String {
        val trimmed = rawCmd.trim()
        if (trimmed.contains('/')) return trimmed
        val binDir = try { Environment.BIN_DIR } catch (_: Throwable) { null }
        val prefix = try { Environment.PREFIX } catch (_: Throwable) { null }
        val home = try { Environment.HOME } catch (_: Throwable) { null }
        val candidates = listOfNotNull(
            home?.let { File(it, ".acs/mcp/bin/$trimmed") },
            home?.let { File(it, ".acs/bin/$trimmed") },
            binDir?.let { File(it, trimmed) },
            prefix?.let { File(it, "bin/$trimmed") }
        )
        for (c in candidates) {
            if (c.exists() && c.isFile) {
                try { c.setExecutable(true) } catch (_: Throwable) {}
                return c.absolutePath
            }
        }
        return trimmed
    }

    private fun getOrCreateStdioSession(server: McpServerConfig, projectRoot: File?): StdioProcessSession {
        synchronized(stdioSessions) {
            val existing = stdioSessions[server.id]
            if (existing != null && existing.isAlive()) {
                return existing
            }
            existing?.close()

            if (server.command.isBlank()) {
                throw IOException("MCP STDIO server '${server.name}' has an empty command.")
            }

            val resolvedCmd = resolveStdioCommand(server.command)
            val cmdList = mutableListOf(resolvedCmd).apply { addAll(server.args) }

            val pb = ProcessBuilder(cmdList)
            val env = pb.environment()

            try {
                val homeDir = try { Environment.HOME } catch (_: Throwable) { null }
                val prefixDir = try { Environment.PREFIX } catch (_: Throwable) { null }
                if (homeDir != null && prefixDir != null) {
                    Environment.putEnvironment(env, false)
                    env["PREFIX"] = prefixDir.absolutePath
                    val pathParts = mutableListOf<String>()
                    pathParts.add("${homeDir.absolutePath}/.acs/bin")
                    pathParts.add("${homeDir.absolutePath}/.acs/mcp/bin")
                    Environment.BIN_DIR?.absolutePath?.let { pathParts.add(it) }
                    pathParts.add("${prefixDir.absolutePath}/bin")
                    Environment.JAVA_HOME?.let { pathParts.add("${it.absolutePath}/bin") }
                    System.getenv("PATH")?.takeIf { it.isNotBlank() }?.let { pathParts.add(it) }
                    env["PATH"] = pathParts.distinct().joinToString(":")

                    val prefixLib = "${prefixDir.absolutePath}/lib"
                    val existingLd = env["LD_LIBRARY_PATH"].orEmpty()
                    env["LD_LIBRARY_PATH"] = if (existingLd.isBlank()) prefixLib else "$prefixLib:$existingLd"
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Environment.putEnvironment fallback for MCP stdio", t)
            }

            // User-defined env overrides take highest precedence
            for ((k, v) in server.env) {
                if (k.isNotBlank()) env[k] = v
            }

            val workDir = projectRoot?.takeIf { it.isDirectory }
                ?: activeProjectRoot?.takeIf { it.isDirectory }
                ?: getGlobalHomeDir()
            pb.directory(workDir)
            pb.redirectErrorStream(false)

            val proc = try {
                pb.start()
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                if (msg.contains("error=2", ignoreCase = true) || msg.contains("No such file", ignoreCase = true)) {
                    throw IOException(
                        "Cannot run '${server.command}': binary not found in Termux (\$PREFIX/bin) or \$HOME/.acs/mcp/bin. " +
                            "Install the required runtime in Termux (e.g. 'pkg install nodejs' or 'pkg install python') or enter its full path.",
                        e
                    )
                }
                throw e
            }
            val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            val stdoutReader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            val stderrReader = BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8))

            val session = StdioProcessSession(server.id, proc, writer, stdoutReader, stderrReader)
            stdioSessions[server.id] = session
            return session
        }
    }

    private fun sendViaStdio(
        server: McpServerConfig,
        payload: JSONObject,
        timeoutMs: Long,
        projectRoot: File?
    ): JSONObject {
        val session = getOrCreateStdioSession(server, projectRoot)
        return try {
            session.send(payload, timeoutMs)
        } catch (e: Exception) {
            val stderrTail = session.getStderrTail()
            session.close()
            stdioSessions.remove(server.id)
            initializedServers.remove(server.id)
            if (stderrTail.isNotBlank() && e.message?.contains(stderrTail) != true) {
                throw IOException("${e.message}\nStderr:\n$stderrTail", e)
            }
            throw e
        }
    }

    // =========================================================================
    // Standard PC `$HOME/.acs/mcp_config.json` Persistence
    // =========================================================================

    private fun loadFromDisk() {
        try {
            val prefs = appContext.getSharedPreferences("agent_mcp_prefs", Context.MODE_PRIVATE)
            val needsCleanup = !prefs.getBoolean("fix20_mcp_cleanup_v1", false)
            val legacyJunkIds = setOf(
                "rec-filesystem",
                "rec-android-tools",
                "mcp-agy-cloudcode",
                "mcp-rea",
                "mcp-android-cli",
                "mcp-chrome-devtools",
                "mcp-postgres-inspector",
                "mcp-git-tools",
                "mcp-web-search",
                "mcp-memory-graph",
                "mcp-modern-web"
            )

            val cfgFile = getMcpConfigFile()
            if (cfgFile.exists() && cfgFile.isFile) {
                val str = cfgFile.readText()
                if (str.isNotBlank()) {
                    val parsed = McpConfigImporter.parseMcpConfig(str, isProjectScoped = false).toMutableList()
                    if (needsCleanup) {
                        val removed = parsed.removeAll { it.id in legacyJunkIds }
                        prefs.edit().putBoolean("fix20_mcp_cleanup_v1", true).apply()
                        servers.clear()
                        servers.addAll(parsed)
                        if (removed) saveToDisk()
                    } else {
                        servers.clear()
                        servers.addAll(parsed)
                    }
                    for (srv in servers) {
                        runtimeStates[srv.id] = McpServerRuntimeState(
                            serverId = srv.id,
                            status = if (srv.enabled) McpServerStatus.DISCONNECTED else McpServerStatus.DISABLED
                        )
                    }
                    return
                }
            }

            if (needsCleanup) {
                prefs.edit().putBoolean("fix20_mcp_cleanup_v1", true).apply()
            }

            // Migrate legacy filesDir/mcp/servers.json if present
            if (legacyMcpConfigFile.exists() && legacyMcpConfigFile.isFile) {
                val str = legacyMcpConfigFile.readText()
                if (str.isNotBlank()) {
                    val parsed = McpConfigImporter.parseMcpConfig(str, isProjectScoped = false)
                        .filterNot { it.id in legacyJunkIds }
                    servers.clear()
                    servers.addAll(parsed)
                    saveToDisk()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load MCP servers from disk", e)
        }
    }

    private fun saveToDisk() {
        try {
            val cfgFile = getMcpConfigFile()
            cfgFile.parentFile?.mkdirs()
            cfgFile.writeText(McpConfigImporter.serializeMcpConfig(servers))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save MCP servers to disk", e)
        }
    }

    companion object {
        private const val TAG = "McpClientManager"
        private const val CONNECT_TIMEOUT_SEC = 15L
        private const val TOOL_CALL_TIMEOUT_SEC = 45L

        @Volatile
        private var instance: McpClientManager? = null

        fun getInstance(context: Context): McpClientManager {
            return instance ?: synchronized(this) {
                instance ?: McpClientManager(context).also { instance = it }
            }
        }
    }
}
