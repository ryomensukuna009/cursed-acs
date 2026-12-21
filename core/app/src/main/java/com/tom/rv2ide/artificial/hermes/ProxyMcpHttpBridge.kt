package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.util.Log
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Streamable HTTP `/mcp` JSON-RPC bridge used by [LocalAgentLlmProxy].
 * Supports `initialize`, `Mcp-Session-Id`, `2025-03-26` protocol negotiation, `202 Accepted`
 * notifications, `405` on unsolicited `GET /mcp` SSE streams, `tools/list`, and `tools/call`.
 */
internal class ProxyMcpHttpBridge(
    private val appContext: Context,
    private val activeProjectRootProvider: () -> java.io.File?
) {
    private val mcpServersById = ConcurrentHashMap<String, McpServerConfig>()
    private val mcpSessions = ConcurrentHashMap.newKeySet<String>()

    fun registerServer(server: McpServerConfig) {
        mcpServersById[server.id] = server
    }

    fun handleGet(headers: Map<String, String>, output: OutputStream) {
        val accept = headerIgnoreCase(headers, "accept")?.lowercase(Locale.ROOT).orEmpty()
        if (accept.contains("text/event-stream")) {
            writeMethodNotAllowed(output, "POST, DELETE, HEAD")
        } else {
            writeJsonResponse(output, 200, JSONObject().put("status", "ok").put("transport", "streamable-http"))
        }
    }

    fun handleHead(output: OutputStream) {
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    fun handleDelete(headers: Map<String, String>, output: OutputStream) {
        headerIgnoreCase(headers, "mcp-session-id")?.takeIf { it.isNotBlank() }?.let { mcpSessions.remove(it) }
        writeEmptyAccepted(output)
    }

    fun handleUnifiedRpc(reqHeaders: Map<String, String>, bodyStr: String, output: OutputStream) {
        val req = try {
            JSONObject(bodyStr)
        } catch (_: Exception) {
            writeJsonResponse(output, 400, JSONObject().put("error", "Invalid JSON-RPC"))
            return
        }
        val id = req.opt("id")
        val method = req.optString("method", "")
        val params = req.optJSONObject("params") ?: JSONObject()
        val incomingSessionId = headerIgnoreCase(reqHeaders, "mcp-session-id")?.takeIf { it.isNotBlank() }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Unified /mcp RPC method=$method id=$id session=${incomingSessionId ?: "<new>"}")
        }

        if (method == "notifications/initialized" || method.startsWith("notifications/") || id == null || id === JSONObject.NULL) {
            writeEmptyAccepted(output, incomingSessionId)
            return
        }

        val activeProjectRoot = activeProjectRootProvider()
        val enabledBuiltIns = McpClientManager.getInstance(appContext)
            .getServers(activeProjectRoot)
            .filter { it.enabled && BuiltInMcpServerBridge.isBuiltInServer(it) }

        var responseSessionId: String? = incomingSessionId
        val resultObj = when (method) {
            "initialize" -> {
                val sid = incomingSessionId ?: UUID.randomUUID().toString()
                mcpSessions.add(sid)
                responseSessionId = sid
                JSONObject().apply {
                    put("protocolVersion", negotiateProtocolVersion(params))
                    put("capabilities", JSONObject().apply {
                        put("tools", JSONObject().apply { put("listChanged", false) })
                    })
                    put("serverInfo", JSONObject().apply {
                        put("name", "cursed-acs-builtin-mcp")
                        put("version", "1.0.0")
                    })
                }
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                val seenNames = HashSet<String>()
                val toolNames = mutableListOf<String>()
                val arr = JSONArray()
                val coreHostTools = listOf(
                    BuiltInMcpServerBridge.androidHostBuildToolDef(),
                    BuiltInMcpServerBridge.getIdeDiagnosticsToolDef()
                )
                for (coreTool in coreHostTools) {
                    if (seenNames.add(coreTool.name)) {
                        toolNames.add(coreTool.name)
                        arr.put(JSONObject().apply {
                            put("name", coreTool.name)
                            put("description", coreTool.description)
                            put("inputSchema", runCatching { JSONObject(coreTool.inputSchemaJson) }.getOrDefault(JSONObject()))
                        })
                    }
                }
                val mcpMgr = McpClientManager.getInstance(appContext)
                for (srv in enabledBuiltIns) {
                    val disabled = mcpMgr.getDisabledTools(srv.id)
                    for (t in BuiltInMcpServerBridge.listTools(srv)) {
                        if (t.name in disabled) continue
                        if (!seenNames.add(t.name)) continue
                        toolNames.add(t.name)
                        arr.put(JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("inputSchema", runCatching { JSONObject(t.inputSchemaJson) }.getOrDefault(JSONObject()))
                        })
                    }
                }
                Log.i(TAG, "MCP tools/list returned ${arr.length()} tools: $toolNames")
                JSONObject().put("tools", arr)
            }
            "tools/call" -> {
                val toolName = params.optString("name", "")
                val toolArgs = params.optJSONObject("arguments") ?: JSONObject()
                val textOut = when (toolName) {
                    BuiltInMcpServerBridge.TOOL_ANDROID_HOST_BUILD -> {
                        BuiltInMcpServerBridge.executeAndroidHostBuild(appContext, toolArgs, activeProjectRoot)
                    }
                    BuiltInMcpServerBridge.TOOL_GET_IDE_DIAGNOSTICS -> {
                        BuiltInMcpServerBridge.executeGetIdeDiagnostics(appContext, toolArgs, activeProjectRoot)
                    }
                    else -> {
                        val owner = enabledBuiltIns.firstOrNull { srv ->
                            BuiltInMcpServerBridge.listTools(srv).any { it.name == toolName }
                        }
                        if (owner != null) {
                            BuiltInMcpServerBridge.callTool(appContext, owner, toolName, toolArgs, activeProjectRoot)
                        } else {
                            "[MCP Tool Error] Built-in MCP tool '$toolName' is not enabled or not found."
                        }
                    }
                }
                buildToolCallResultJson(textOut)
            }
            else -> {
                writeJsonRpcMethodNotFound(output, id, method, responseSessionId)
                return
            }
        }

        writeJsonRpcResult(output, id, resultObj, responseSessionId)
    }

    fun handleServerRpc(serverId: String, reqHeaders: Map<String, String>, bodyStr: String, output: OutputStream) {
        val activeProjectRoot = activeProjectRootProvider()
        val server = mcpServersById[serverId]
            ?: McpClientManager.getInstance(appContext).getServer(serverId, activeProjectRoot)
        if (server == null) {
            writeJsonResponse(output, 404, JSONObject().put("error", "Unknown MCP bridge: $serverId"))
            return
        }
        val req = try {
            JSONObject(bodyStr)
        } catch (_: Exception) {
            writeJsonResponse(output, 400, JSONObject().put("error", "Invalid JSON-RPC"))
            return
        }
        val id = req.opt("id")
        val method = req.optString("method", "")
        val params = req.optJSONObject("params") ?: JSONObject()
        val incomingSessionId = headerIgnoreCase(reqHeaders, "mcp-session-id")?.takeIf { it.isNotBlank() }
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "Local /mcp/$serverId RPC method=$method id=$id")
        }

        if (method == "notifications/initialized" || method.startsWith("notifications/") || id == null || id === JSONObject.NULL) {
            writeEmptyAccepted(output, incomingSessionId)
            return
        }

        var responseSessionId: String? = incomingSessionId
        val resultObj = when (method) {
            "initialize" -> {
                val sid = incomingSessionId ?: UUID.randomUUID().toString()
                mcpSessions.add(sid)
                responseSessionId = sid
                JSONObject().apply {
                    put("protocolVersion", negotiateProtocolVersion(params))
                    put("capabilities", JSONObject().apply {
                        put("tools", JSONObject().apply { put("listChanged", false) })
                    })
                    put("serverInfo", JSONObject().apply {
                        put("name", server.name)
                        put("version", "1.0.0")
                    })
                }
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                val tools = if (BuiltInMcpServerBridge.isBuiltInServer(server)) {
                    BuiltInMcpServerBridge.listTools(server)
                } else {
                    McpClientManager.getInstance(appContext).getToolsForServer(server.id)
                }
                JSONObject().apply {
                    put("tools", JSONArray().apply {
                        for (t in tools) {
                            put(JSONObject().apply {
                                put("name", t.name)
                                put("description", t.description)
                                put("inputSchema", runCatching { JSONObject(t.inputSchemaJson) }.getOrDefault(JSONObject()))
                            })
                        }
                    })
                }
            }
            "tools/call" -> {
                val toolName = params.optString("name", "")
                val toolArgs = params.optJSONObject("arguments") ?: JSONObject()
                val textOut = if (BuiltInMcpServerBridge.isBuiltInServer(server)) {
                    BuiltInMcpServerBridge.callTool(appContext, server, toolName, toolArgs, activeProjectRoot)
                } else {
                    runBlocking { McpClientManager.getInstance(appContext).callTool(server, toolName, toolArgs) }
                }
                buildToolCallResultJson(textOut)
            }
            else -> {
                writeJsonRpcMethodNotFound(output, id, method, responseSessionId)
                return
            }
        }

        writeJsonRpcResult(output, id, resultObj, responseSessionId)
    }

    private fun negotiateProtocolVersion(params: JSONObject): String {
        val requested = params.optString("protocolVersion", "").trim()
        return when (requested) {
            "2025-03-26", "2024-11-05" -> requested
            else -> McpServerConfig.STREAMABLE_PROTOCOL_VERSION
        }
    }

    private fun buildToolCallResultJson(textOut: String): JSONObject {
        return JSONObject().apply {
            put("content", JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "text")
                    put("text", textOut)
                })
            })
            put("isError", textOut.startsWith("[MCP Tool Error]"))
        }
    }

    private fun writeJsonRpcResult(output: OutputStream, id: Any, resultObj: JSONObject, sessionId: String?) {
        writeJsonResponse(output, 200, JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", resultObj)
        }, sessionId = sessionId)
    }

    private fun writeJsonRpcMethodNotFound(output: OutputStream, id: Any, method: String, sessionId: String?) {
        writeJsonResponse(output, 200, JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("error", JSONObject().put("code", -32601).put("message", "Method not found: $method"))
        }, sessionId = sessionId)
    }

    companion object {
        private const val TAG = "ProxyMcpHttpBridge"

        internal fun headerIgnoreCase(headers: Map<String, String>, name: String): String? {
            headers[name.lowercase(Locale.ROOT)]?.let { return it }
            return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        }

        internal fun writeJsonResponse(
            output: OutputStream,
            status: Int,
            json: JSONObject,
            sessionId: String? = null
        ) {
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            val statusText = when (status) {
                200 -> "OK"
                400 -> "Bad Request"
                401 -> "Unauthorized"
                404 -> "Not Found"
                405 -> "Method Not Allowed"
                else -> "Error"
            }
            val sessionHdr = if (!sessionId.isNullOrBlank()) "Mcp-Session-Id: $sessionId\r\n" else ""
            val hdr = "HTTP/1.1 $status $statusText\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                sessionHdr +
                "Connection: close\r\n\r\n"
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }

        internal fun writeEmptyAccepted(output: OutputStream, sessionId: String? = null) {
            val sessionHdr = if (!sessionId.isNullOrBlank()) "Mcp-Session-Id: $sessionId\r\n" else ""
            val hdr = "HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n${sessionHdr}Connection: close\r\n\r\n"
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        }

        internal fun writeMethodNotAllowed(output: OutputStream, allowMethods: String) {
            val hdr = "HTTP/1.1 405 Method Not Allowed\r\nAllow: $allowMethods\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        }
    }
}
