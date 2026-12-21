package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.util.Log
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException
import com.tom.rv2ide.artificial.exceptions.RateLimitException
import com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.models.ReasoningEffort
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.stats.TokenTelemetryTracker
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.StreamEvent
import com.tom.rv2ide.artificial.transport.ToolCall
import com.tom.rv2ide.artificial.transport.ToolDefinition
import com.tom.rv2ide.artificial.transport.ToolResultMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import com.tom.rv2ide.artificial.transport.UnifiedTransportClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Embedded localhost-only (127.0.0.1) OpenAI-compatible LLM & MCP bridge proxy for Hermes Agent.
 *
 * Routes Hermes requests through CURSED ACS's active Provider, Model, OAuth/API Key Pool
 * (with automatic 429/402/401 rotation), QuotaRingView telemetry, and TokenTelemetryTracker.
 */
class LocalAgentLlmProxy private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workerPool: ExecutorService = Executors.newCachedThreadPool()
    private val transportClient = UnifiedTransportClient(callerTag = "HERMES")
    private val random = SecureRandom()

    data class ActiveTurnRoute(
        val providerId: String,
        val modelId: String,
        val chatSessionId: String? = null
    )

    data class TurnTelemetrySnapshot(
        val firstUpstreamTokenTtftMs: Long,
        val totalOutputTokens: Int,
        val liveOutputTokens: Int,
        val activeStreamMs: Long,
        val liveTokensPerSecond: Double,
        val finalTokensPerSecond: Double
    )

    private class TurnTelemetryState {
        private val lock = Any()
        private var firstUpstreamTokenTtftMs: Long = 0L
        private var totalOutputTokens: Int = 0
        private var streamedOutputTokens: Int = 0
        private var streamedActiveMs: Long = 0L
        private var fallbackOutputTokens: Int = 0
        private var fallbackElapsedMs: Long = 0L
        private var activeCallStartMs: Long = 0L
        private var activeCallFirstTokenMs: Long = 0L
        private var activeCallLastChunkMs: Long = 0L
        private var activeCallStreamChars: Int = 0

        fun onCallStarted(startMs: Long) {
            synchronized(lock) {
                activeCallStartMs = startMs
                activeCallFirstTokenMs = 0L
                activeCallLastChunkMs = 0L
                activeCallStreamChars = 0
            }
        }

        fun onFirstToken(callStartMs: Long, firstTokenMs: Long) {
            synchronized(lock) {
                if (activeCallFirstTokenMs == 0L) {
                    activeCallFirstTokenMs = firstTokenMs
                }
                activeCallLastChunkMs = firstTokenMs
                if (firstUpstreamTokenTtftMs == 0L) {
                    firstUpstreamTokenTtftMs = (firstTokenMs - callStartMs).coerceAtLeast(1L)
                }
            }
        }

        fun onStreamChars(deltaChars: Int, chunkMs: Long = System.currentTimeMillis()) {
            if (deltaChars <= 0) return
            synchronized(lock) {
                activeCallStreamChars += deltaChars
                if (chunkMs > activeCallLastChunkMs) {
                    activeCallLastChunkMs = chunkMs
                }
            }
        }

        fun onCallCompleted(
            callStartMs: Long,
            callFirstTokenMs: Long,
            callEndMs: Long,
            outTokens: Int
        ) {
            synchronized(lock) {
                if (firstUpstreamTokenTtftMs == 0L && outTokens > 0) {
                    firstUpstreamTokenTtftMs = (callEndMs - callStartMs).coerceAtLeast(1L)
                }
                totalOutputTokens += outTokens
                if (callFirstTokenMs > 0L) {
                    val effectiveEndMs = if (activeCallLastChunkMs >= callFirstTokenMs && (callEndMs - activeCallLastChunkMs) > 600L) {
                        activeCallLastChunkMs
                    } else {
                        callEndMs
                    }
                    streamedOutputTokens += outTokens
                    streamedActiveMs += (effectiveEndMs - callFirstTokenMs).coerceAtLeast(25L)
                } else if (outTokens > 0) {
                    fallbackOutputTokens += outTokens
                    fallbackElapsedMs += (callEndMs - callStartMs).coerceAtLeast(50L)
                }
                activeCallStartMs = 0L
                activeCallFirstTokenMs = 0L
                activeCallLastChunkMs = 0L
                activeCallStreamChars = 0
            }
        }

        fun snapshot(nowMs: Long = System.currentTimeMillis()): TurnTelemetrySnapshot {
            synchronized(lock) {
                val activeEstTokens = if (activeCallStreamChars > 0) ((activeCallStreamChars + 3) / 4).coerceAtLeast(1) else 0
                val liveOut = totalOutputTokens + activeEstTokens
                // Only compute live tok/s from active upstream LLM streaming windows (never from
                // TTFT-polluted fallbackElapsedMs or idle tool-execution wall-clock gaps).
                val (rateTokens, rateMs) = if (streamedActiveMs > 0L || activeCallFirstTokenMs > 0L) {
                    val liveStreamMs = if (activeCallFirstTokenMs > 0L) {
                        val effectiveEnd = if (activeCallLastChunkMs >= activeCallFirstTokenMs && (nowMs - activeCallLastChunkMs) > 600L) {
                            activeCallLastChunkMs
                        } else {
                            nowMs
                        }
                        (effectiveEnd - activeCallFirstTokenMs).coerceAtLeast(25L)
                    } else 0L
                    (streamedOutputTokens + activeEstTokens) to (streamedActiveMs + liveStreamMs)
                } else {
                    0 to 0L
                }
                val liveRate = if (rateTokens > 0 && rateMs > 0L) {
                    rateTokens / (rateMs.coerceAtLeast(100L) / 1000.0)
                } else 0.0

                val (finalTokens, finalMs) = if (streamedActiveMs > 0L) {
                    streamedOutputTokens to streamedActiveMs
                } else {
                    fallbackOutputTokens to fallbackElapsedMs
                }
                val finalRate = if (finalTokens > 0 && finalMs > 0L) {
                    finalTokens / (finalMs.coerceAtLeast(100L) / 1000.0)
                } else 0.0

                return TurnTelemetrySnapshot(
                    firstUpstreamTokenTtftMs = firstUpstreamTokenTtftMs,
                    totalOutputTokens = totalOutputTokens,
                    liveOutputTokens = liveOut,
                    activeStreamMs = finalMs,
                    liveTokensPerSecond = liveRate,
                    finalTokensPerSecond = finalRate
                )
            }
        }
    }

    @Volatile
    var port: Int = -1
        private set

    val localToken: String = generateSecretToken()

    @Volatile
    var activeProjectRoot: File? = null

    private val activeTurnRouteRef = AtomicReference<ActiveTurnRoute?>(null)
    private val turnTelemetryBySession = ConcurrentHashMap<String, TurnTelemetryState>()

    private val mcpServersById = ConcurrentHashMap<String, McpServerConfig>()
    private val mcpSessions = ConcurrentHashMap.newKeySet<String>()
    private val thoughtSignaturesByCallId = ConcurrentHashMap<String, String>()
    private val agyToOriginalToolName = ConcurrentHashMap<String, String>()

    fun setActiveTurnRoute(providerId: String, modelId: String, chatSessionId: String? = null) {
        val cleanSession = chatSessionId?.takeIf { it.isNotBlank() }
        if (cleanSession != null) {
            turnTelemetryBySession[cleanSession] = TurnTelemetryState()
        }
        activeTurnRouteRef.set(ActiveTurnRoute(providerId.trim(), modelId.trim(), cleanSession))
    }

    fun getTurnTelemetrySnapshot(chatSessionId: String?): TurnTelemetrySnapshot? {
        val key = chatSessionId?.takeIf { it.isNotBlank() } ?: return null
        return turnTelemetryBySession[key]?.snapshot()
    }

    fun clearActiveTurnRouteIfSession(chatSessionId: String?) {
        val cur = activeTurnRouteRef.get() ?: return
        if (chatSessionId.isNullOrBlank() || cur.chatSessionId == chatSessionId) {
            activeTurnRouteRef.compareAndSet(cur, null)
        }
    }

    fun ensureStarted(): Int {
        UnifiedTransportClient.attachAppContext(appContext)
        val existing = serverSocket
        if (running.get() && existing != null && !existing.isClosed && port > 0) {
            return port
        }
        synchronized(this) {
            val s = serverSocket
            if (running.get() && s != null && !s.isClosed && port > 0) {
                return port
            }
            val bound = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = bound
            port = bound.localPort
            running.set(true)
            acceptThread = Thread({
                while (running.get() && !bound.isClosed) {
                    try {
                        val client = bound.accept()
                        workerPool.execute { handleClient(client) }
                    } catch (_: Throwable) {
                        if (!running.get() || bound.isClosed) break
                    }
                }
            }, "cursed-hermes-llm-proxy").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "LocalAgentLlmProxy listening on 127.0.0.1:$port (token=${maskToken(localToken)})")
            return port
        }
    }

    fun registerLocalMcpBridge(server: McpServerConfig) {
        mcpServersById[server.id] = server
    }

    fun getOpenAiBaseUrl(): String = "http://127.0.0.1:${ensureStarted()}/v1"

    fun getUnifiedLocalMcpUrl(): String = "http://127.0.0.1:${ensureStarted()}/mcp"

    fun getLocalMcpBridgeUrl(serverId: String): String = "http://127.0.0.1:${ensureStarted()}/mcp/$serverId"

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        port = -1
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 180_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream(), 4096)

                val remoteAddr = sock.inetAddress
                if (remoteAddr == null || !remoteAddr.isLoopbackAddress) {
                    Log.w(TAG, "Rejected non-loopback connection from ${remoteAddr?.hostAddress}")
                    writeJsonResponse(
                        output,
                        403,
                        JSONObject().put("error", JSONObject().put("message", "Forbidden: loopback only"))
                    )
                    return
                }

                val req = readHttpRequest(input) ?: return
                val presentedToken = extractPresentedToken(req)
                if (presentedToken != localToken) {
                    Log.w(
                        TAG,
                        "401 Unauthorized on ${req.method} ${req.path} | headers=${req.headers.keys.sorted()} " +
                            "| presented=${maskToken(presentedToken)} | expected=${maskToken(localToken)}"
                    )
                    writeJsonResponse(
                        output,
                        401,
                        JSONObject().put("error", JSONObject().put("message", "Unauthorized local proxy token"))
                    )
                    return
                }

                val path = req.path.substringBefore("?")
                when {
                    req.method == "GET" && (path == "/v1/models" || path == "/models") -> {
                        handleListModels(output)
                    }
                    req.method == "POST" && (path == "/v1/chat/completions" || path == "/chat/completions") -> {
                        handleChatCompletions(req.body, output)
                    }
                    req.method == "POST" && (path == "/mcp" || path == "/mcp/") -> {
                        handleUnifiedLocalMcpRpc(req.headers, req.body, output)
                    }
                    req.method == "POST" && path.startsWith("/mcp/") -> {
                        val serverId = path.removePrefix("/mcp/").trim('/')
                        handleLocalMcpRpc(serverId, req.headers, req.body, output)
                    }
                    req.method == "GET" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        val accept = headerIgnoreCase(req.headers, "accept")?.lowercase(Locale.ROOT).orEmpty()
                        if (accept.contains("text/event-stream")) {
                            // Per MCP Streamable HTTP spec, return 405 when server does not open an unsolicited GET SSE stream.
                            writeMethodNotAllowed(output, "POST, DELETE, HEAD")
                        } else {
                            writeJsonResponse(output, 200, JSONObject().put("status", "ok").put("transport", "streamable-http"))
                        }
                    }
                    req.method == "HEAD" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
                        output.flush()
                    }
                    req.method == "DELETE" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        headerIgnoreCase(req.headers, "mcp-session-id")?.takeIf { it.isNotBlank() }?.let { mcpSessions.remove(it) }
                        writeEmptyAccepted(output)
                    }
                    else -> {
                        writeJsonResponse(
                            output,
                            404,
                            JSONObject().put("error", JSONObject().put("message", "Unsupported proxy route: ${req.method} $path"))
                        )
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Local proxy socket error: ${t.message}")
            }
        }
    }

    private fun resolveActiveRoute(): Triple<ProviderProfile, String, String?> {
        val reg = ProviderRegistryManager.getInstance(appContext)
        val route = activeTurnRouteRef.get()
        val profile = route?.providerId?.takeIf { it.isNotBlank() }?.let { reg.getProfile(it) }
            ?: reg.getActiveProfile()
        val agents = Agents(appContext)
        val fallbackModel = agents.getAgent().ifBlank { profile.selectedModelId }.ifBlank { "default" }
        val modelId = route?.modelId?.takeIf { it.isNotBlank() } ?: fallbackModel
        return Triple(profile, modelId, route?.chatSessionId)
    }

    private fun handleListModels(output: OutputStream) {
        val reg = ProviderRegistryManager.getInstance(appContext)
        val (profile, activeModel, _) = resolveActiveRoute()
        val discovered = reg.getCachedModels(profile.id)

        val arr = JSONArray()
        val seen = HashSet<String>()
        fun addModel(id: String) {
            if (id.isBlank() || !seen.add(id)) return
            arr.put(JSONObject().apply {
                put("id", id)
                put("object", "model")
                put("owned_by", profile.id)
            })
        }
        addModel(activeModel)
        discovered.forEach { addModel(it.id) }

        val resp = JSONObject().apply {
            put("object", "list")
            put("data", arr)
        }
        writeJsonResponse(output, 200, resp)
    }

    private fun handleChatCompletions(bodyStr: String, output: OutputStream) {
        val reqJson = try {
            JSONObject(bodyStr)
        } catch (e: Exception) {
            writeJsonResponse(output, 400, JSONObject().put("error", JSONObject().put("message", "Invalid JSON body")))
            return
        }

        val route = activeTurnRouteRef.get()
        val reg = ProviderRegistryManager.getInstance(appContext)
        val rawProfile = route?.providerId?.takeIf { it.isNotBlank() }?.let { reg.getProfile(it) }
            ?: reg.getActiveProfile()
        val isAntigravity = rawProfile.id.equals("antigravity", ignoreCase = true) ||
            rawProfile.id.equals("agy", ignoreCase = true) ||
            rawProfile.baseUrl.contains("cloudcode-pa", ignoreCase = true)
        // Ensure Antigravity uses the exact same ProviderProfile instance as CURSED
        val profile = if (isAntigravity) {
            reg.getProfile("antigravity") ?: rawProfile
        } else {
            rawProfile
        }
        val agents = Agents(appContext)
        val requestedModel = reqJson.optString("model", "").trim()
        val selectedModel = agents.getAgent().ifBlank { profile.selectedModelId }
        val modelId = when {
            route != null && route.modelId.isNotBlank() -> route.modelId
            requestedModel.isBlank() || requestedModel == "hermes-proxy" || requestedModel == "default" || requestedModel == "cursed-active" -> selectedModel
            else -> requestedModel
        }.ifBlank { "gpt-4o-mini" }
        val chatSessionId = route?.chatSessionId

        val stream = reqJson.optBoolean("stream", false)
        val isGemini = isAntigravity ||
            profile.protocol == ApiProtocol.GEMINI_NATIVE ||
            profile.protocol == ApiProtocol.GEMINI_OPENAI ||
            profile.id.contains("gemini", ignoreCase = true) ||
            profile.id.equals("google", ignoreCase = true)

        // Strip unsupported OpenAI-origin parameters (frequency_penalty, presence_penalty, parallel_tool_calls,
        // stream_options, store, max_completion_tokens, etc.) when routing to Antigravity; match CURSED defaults.
        val temperature = if (isAntigravity) {
            0.7
        } else if (reqJson.has("temperature") && !reqJson.isNull("temperature")) {
            reqJson.optDouble("temperature").takeIf { !it.isNaN() && !it.isInfinite() }
        } else null
        val maxTokens = if (isAntigravity) {
            4096
        } else if (reqJson.has("max_tokens") && !reqJson.isNull("max_tokens")) {
            reqJson.optInt("max_tokens").takeIf { it > 0 }
        } else if (reqJson.has("max_completion_tokens") && !reqJson.isNull("max_completion_tokens")) {
            reqJson.optInt("max_completion_tokens").takeIf { it > 0 }
        } else null

        val parsedMessages = parseOpenAiMessages(reqJson.optJSONArray("messages"), mapToolNamesForAntigravity = isAntigravity)
        val chatMessages = parsedMessages.second
        val latestUserText = chatMessages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val hasToolHistory = chatMessages.any { it.role == ChatRole.TOOL || it.toolCalls.isNotEmpty() }
        val hasBuildHistory = hasToolHistory && chatMessages.any {
            it.content.contains("ndk-build", ignoreCase = true) ||
                it.content.contains("android_host_build", ignoreCase = true) ||
                it.content.contains("exit code 127", ignoreCase = true)
        }
        val hasErrorHistory = hasToolHistory && chatMessages.any {
            it.content.contains("error:", ignoreCase = true) ||
                it.content.contains("failed", ignoreCase = true) ||
                it.content.contains("get_ide_diagnostics", ignoreCase = true)
        }
        val toolSelectionHint = buildString {
            append(latestUserText)
            if (hasBuildHistory) append(" android_host_build build")
            if (hasErrorHistory) append(" get_ide_diagnostics error diagnostic")
        }
        val isAntigravityFastChat = isAntigravity && !hasToolHistory && isSimpleConversationalTurn(latestUserText)

        val systemPrompt = if (isAntigravityFastChat) {
            compactGreetingSystemPromptForAntigravity(parsedMessages.first)
        } else if (isAntigravity) {
            slimSystemPromptForAntigravity(parsedMessages.first, maxChars = 1400)
        } else {
            parsedMessages.first
        }
        val tools = if (isAntigravityFastChat) {
            emptyList()
        } else {
            parseOpenAiTools(
                arr = reqJson.optJSONArray("tools"),
                sanitizeForGemini = isGemini,
                compactForAntigravity = isAntigravity,
                promptHint = toolSelectionHint
            )
        }

        val upstreamStream = if (isAntigravity) profile.streamingEnabled else stream
        val effectiveEffort = runCatching {
            com.tom.rv2ide.artificial.preferences.AIAgentPreferences.getEffectiveReasoningEffort(appContext, modelId)
        }.getOrDefault(ReasoningEffort.AUTO)

        val baseUnifiedRequest = UnifiedChatRequest(
            profile = profile,
            modelId = modelId,
            messages = chatMessages,
            systemPrompt = systemPrompt,
            tools = tools,
            enableGeminiNativeGrounding = false,
            stream = upstreamStream,
            temperature = temperature,
            maxTokens = maxTokens,
            reasoningEffort = effectiveEffort
        )
        val unifiedRequest = if (isAntigravity) {
            com.tom.rv2ide.artificial.auth.AntigravityManager.normalizeAntigravityChatRequest(baseUnifiedRequest, appContext)
        } else {
            baseUnifiedRequest
        }
        if (isAntigravity && BuildConfig.DEBUG) {
            runCatching {
                val rawArr = reqJson.optJSONArray("tools")
                val rawNames = if (rawArr != null) {
                    (0 until rawArr.length()).mapNotNull { i ->
                        val o = rawArr.optJSONObject(i)
                        (o?.optJSONObject("function") ?: o)?.optString("name", "")?.takeIf { it.isNotBlank() }
                    }
                } else emptyList()
                val keptNames = tools.map { it.name }
                Log.d(
                    "AG_WIRE_DEBUG",
                    "PROXY_IN model=$modelId stream=$stream msgCount=${chatMessages.size} rawTools=${rawNames.size} filteredTools=${keptNames.size} fastChat=$isAntigravityFastChat sysLen=${unifiedRequest.systemPrompt?.length ?: 0} | Hermes sent tools=$rawNames | kept=$keptNames"
                )
            }
        }

        if (stream) {
            // Defer SSE headers until the first token arrives so pre-stream failures return
            // non-retryable HTTP 400 (stopping Hermes OpenAI SDK from retrying 429/502 behind our back).
            var sseHeadersSent = false
            fun ensureSseHeaders() {
                if (!sseHeadersSent) {
                    writeSseHeaders(output)
                    sseHeadersSent = true
                }
            }
            val completionId = "chatcmpl-${UUID.randomUUID().toString().take(16)}"
            val createdSec = System.currentTimeMillis() / 1000L
            var sentRole = false
            var streamedTextChars = 0
            var streamedReasoningChars = 0

            fun sendChunk(deltaObj: JSONObject, finishReason: String? = null, usageObj: JSONObject? = null) {
                ensureSseHeaders()
                val chunk = JSONObject().apply {
                    put("id", completionId)
                    put("object", "chat.completion.chunk")
                    put("created", createdSec)
                    put("model", modelId)
                    put("choices", JSONArray().apply {
                        put(JSONObject().apply {
                            put("index", 0)
                            put("delta", deltaObj)
                            put("finish_reason", finishReason ?: JSONObject.NULL)
                        })
                    })
                    if (usageObj != null) put("usage", usageObj)
                }
                output.write("data: ${chunk}\n\n".toByteArray(StandardCharsets.UTF_8))
                output.flush()
            }

            val turnTelemetry = chatSessionId?.let { turnTelemetryBySession[it] }
            val callStartMs = System.currentTimeMillis()
            var callFirstTokenMs = 0L
            turnTelemetry?.onCallStarted(callStartMs)

            try {
                val finalResp = executeWithRotation(profile, modelId, chatSessionId, unifiedRequest) { ev ->
                    when (ev) {
                        is StreamEvent.ThinkingDelta -> {
                            if (ev.text.isNotEmpty()) {
                                val nowMs = System.currentTimeMillis()
                                if (callFirstTokenMs == 0L) {
                                    callFirstTokenMs = nowMs
                                    turnTelemetry?.onFirstToken(callStartMs, callFirstTokenMs)
                                }
                                turnTelemetry?.onStreamChars(ev.text.length, nowMs)
                                streamedReasoningChars += ev.text.length
                                val d = JSONObject().apply {
                                    if (!sentRole) {
                                        put("role", "assistant")
                                        sentRole = true
                                    }
                                    put("reasoning_content", ev.text)
                                }
                                sendChunk(d)
                            }
                        }
                        is StreamEvent.TextDelta -> {
                            if (ev.text.isNotEmpty()) {
                                val nowMs = System.currentTimeMillis()
                                if (callFirstTokenMs == 0L) {
                                    callFirstTokenMs = nowMs
                                    turnTelemetry?.onFirstToken(callStartMs, callFirstTokenMs)
                                }
                                turnTelemetry?.onStreamChars(ev.text.length, nowMs)
                                streamedTextChars += ev.text.length
                                val d = JSONObject().apply {
                                    if (!sentRole) {
                                        put("role", "assistant")
                                        sentRole = true
                                    }
                                    put("content", ev.text)
                                }
                                sendChunk(d)
                            }
                        }
                        else -> {}
                    }
                }
                val callEndMs = System.currentTimeMillis()
                val totalChars = streamedTextChars + streamedReasoningChars
                val estStreamOut = if (totalChars > 0) ((totalChars + 3) / 4).coerceAtLeast(1) else 0
                val callOutTokens = finalResp.usage?.completionTokens?.takeIf { it > 0 } ?: estStreamOut
                turnTelemetry?.onCallCompleted(callStartMs, callFirstTokenMs, callEndMs, callOutTokens)

                if (streamedReasoningChars == 0 && !finalResp.reasoningText.isNullOrBlank()) {
                    val d = JSONObject().apply {
                        if (!sentRole) {
                            put("role", "assistant")
                            sentRole = true
                        }
                        put("reasoning_content", finalResp.reasoningText)
                    }
                    sendChunk(d)
                }

                if (streamedTextChars == 0 && finalResp.text.isNotEmpty()) {
                    val d = JSONObject().apply {
                        if (!sentRole) {
                            put("role", "assistant")
                            sentRole = true
                        }
                        put("content", finalResp.text)
                    }
                    sendChunk(d)
                }

                if (finalResp.toolCalls.isNotEmpty()) {
                    val tcArr = JSONArray()
                    finalResp.toolCalls.forEachIndexed { idx, tc ->
                        val clientToolName = if (isAntigravity) fromAntigravityToolName(tc.name) else tc.name
                        tcArr.put(JSONObject().apply {
                            put("index", idx)
                            put("id", tc.id.ifBlank { "call_${UUID.randomUUID().toString().take(12)}" })
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", clientToolName)
                                put("arguments", normalizeToolArgumentsJson(tc.argumentsJson))
                            })
                        })
                    }
                    val d = JSONObject().apply {
                        if (!sentRole) {
                            put("role", "assistant")
                            sentRole = true
                        }
                        put("tool_calls", tcArr)
                    }
                    sendChunk(d)
                }

                val finishReason = if (finalResp.toolCalls.isNotEmpty()) "tool_calls" else "stop"
                val usageJson = finalResp.usage?.let { u ->
                    JSONObject().apply {
                        put("prompt_tokens", u.promptTokens)
                        put("completion_tokens", u.completionTokens)
                        put("total_tokens", u.totalTokens)
                    }
                }
                sendChunk(JSONObject(), finishReason = finishReason, usageObj = usageJson)
                output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
                output.flush()
            } catch (t: Throwable) {
                val safeMsg = t.message ?: "Upstream provider error"
                if (isAntigravity) {
                    // Return HTTP 200 completed SSE assistant turn so Hermes Python SDK / run_agent
                    // treats it as terminal and performs ZERO hidden retries.
                    val d = JSONObject().apply {
                        if (!sentRole) {
                            put("role", "assistant")
                            sentRole = true
                        }
                        put("content", if (sseHeadersSent) "\n\n⚠️ Antigravity error: $safeMsg" else "⚠️ Antigravity error: $safeMsg")
                    }
                    try {
                        sendChunk(d, finishReason = null)
                        sendChunk(JSONObject(), finishReason = "stop")
                        output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
                        output.flush()
                    } catch (_: Throwable) {}
                } else if (!sseHeadersSent) {
                    writeJsonResponse(
                        output,
                        400,
                        JSONObject().put(
                            "error",
                            JSONObject()
                                .put("message", safeMsg)
                                .put("type", "invalid_request_error")
                                .put("code", "upstream_error")
                        )
                    )
                } else {
                    try {
                        val d = JSONObject().apply {
                            if (!sentRole) put("role", "assistant")
                            put("content", "\n\n⚠️ Upstream error: $safeMsg")
                        }
                        sendChunk(d, finishReason = "stop")
                        output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
                        output.flush()
                    } catch (_: Throwable) {}
                }
            }
        } else {
            val turnTelemetry = chatSessionId?.let { turnTelemetryBySession[it] }
            val callStartMs = System.currentTimeMillis()
            turnTelemetry?.onCallStarted(callStartMs)
            try {
                val finalResp = executeWithRotation(profile, modelId, chatSessionId, unifiedRequest) {}
                val callEndMs = System.currentTimeMillis()
                val estNonStreamOut = ((finalResp.text.length + (finalResp.reasoningText?.length ?: 0) + 3) / 4)
                    .takeIf { it > 0 } ?: 0
                val callOutTokens = finalResp.usage?.completionTokens?.takeIf { it > 0 } ?: estNonStreamOut
                turnTelemetry?.onCallCompleted(callStartMs, 0L, callEndMs, callOutTokens)
                val messageObj = JSONObject().apply {
                    put("role", "assistant")
                    put("content", if (finalResp.text.isNotEmpty() || finalResp.toolCalls.isEmpty()) finalResp.text else JSONObject.NULL)
                    if (!finalResp.reasoningText.isNullOrBlank()) {
                        put("reasoning_content", finalResp.reasoningText)
                    }
                    if (finalResp.toolCalls.isNotEmpty()) {
                        put("tool_calls", JSONArray().apply {
                            for (tc in finalResp.toolCalls) {
                                val clientToolName = if (isAntigravity) fromAntigravityToolName(tc.name) else tc.name
                                put(JSONObject().apply {
                                    put("id", tc.id.ifBlank { "call_${UUID.randomUUID().toString().take(12)}" })
                                    put("type", "function")
                                    put("function", JSONObject().apply {
                                        put("name", clientToolName)
                                        put("arguments", normalizeToolArgumentsJson(tc.argumentsJson))
                                    })
                                })
                            }
                        })
                    }
                }
                val respJson = JSONObject().apply {
                    put("id", "chatcmpl-${UUID.randomUUID().toString().take(16)}")
                    put("object", "chat.completion")
                    put("created", System.currentTimeMillis() / 1000L)
                    put("model", modelId)
                    put("choices", JSONArray().apply {
                        put(JSONObject().apply {
                            put("index", 0)
                            put("message", messageObj)
                            put("finish_reason", if (finalResp.toolCalls.isNotEmpty()) "tool_calls" else "stop")
                        })
                    })
                    finalResp.usage?.let { u ->
                        put("usage", JSONObject().apply {
                            put("prompt_tokens", u.promptTokens)
                            put("completion_tokens", u.completionTokens)
                            put("total_tokens", u.totalTokens)
                        })
                    }
                }
                writeJsonResponse(output, 200, respJson)
            } catch (t: Throwable) {
                val safeMsg = t.message ?: "Upstream provider error"
                if (isAntigravity) {
                    val errResp = JSONObject().apply {
                        put("id", "chatcmpl-${UUID.randomUUID().toString().take(16)}")
                        put("object", "chat.completion")
                        put("created", System.currentTimeMillis() / 1000L)
                        put("model", modelId)
                        put("choices", JSONArray().apply {
                            put(JSONObject().apply {
                                put("index", 0)
                                put("message", JSONObject().apply {
                                    put("role", "assistant")
                                    put("content", "⚠️ Antigravity error: $safeMsg")
                                })
                                put("finish_reason", "stop")
                            })
                        })
                    }
                    writeJsonResponse(output, 200, errResp)
                } else {
                    writeJsonResponse(
                        output,
                        400,
                        JSONObject().put(
                            "error",
                            JSONObject()
                                .put("message", safeMsg)
                                .put("type", "invalid_request_error")
                                .put("code", "upstream_error")
                        )
                    )
                }
            }
        }
    }

    private fun executeWithRotation(
        profile: ProviderProfile,
        modelId: String,
        chatSessionId: String?,
        request: UnifiedChatRequest,
        onEvent: (StreamEvent) -> Unit
    ) = runBlocking {
        UnifiedTransportClient.attachAppContext(appContext)
        val oauthReg = OAuthAccountRegistry.getInstance(appContext)
        val keyPool = ProviderKeyPoolManager.getInstance(appContext)
        val isOpenCode = profile.id.equals("opencode", ignoreCase = true) || profile.baseUrl.contains("opencode.ai")
        val isAntigravity = profile.id.equals("antigravity", ignoreCase = true) ||
            profile.id.equals("agy", ignoreCase = true) ||
            profile.baseUrl.contains("cloudcode-pa", ignoreCase = true)

        // Antigravity from Hermes: completely bypass quota/cooldown reading & writing.
        // Always start with the user's active Antigravity account (same as CURSED); if 2+ accounts exist
        // and Account 1 genuinely returns HTTP 429, try Account 2 ONCE in-memory without modifying OAuthAccountRegistry.
        if (isAntigravity) {
            val allAgy = oauthReg.getAccounts("antigravity").filter { it.accessToken.isNotBlank() }
            val activeAgy = oauthReg.getActiveAccount("antigravity")?.takeIf { it.accessToken.isNotBlank() }
                ?: allAgy.firstOrNull()
            val candidateAccounts = if (activeAgy != null) {
                listOf(activeAgy) + allAgy.filter { it.id != activeAgy.id }.take(1)
            } else {
                emptyList()
            }
            val startTimeMs = System.currentTimeMillis()
            var agyLastError: Throwable? = null

            if (candidateAccounts.isEmpty()) {
                val fallbackKey = SecureKeyStore.getProviderApiKey(appContext, profile.id).orEmpty()
                return@runBlocking transportClient.executeChat(
                    request = request,
                    apiKey = fallbackKey,
                    maxRetries = 2,
                    onEvent = { ev ->
                        if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                    }
                )
            }

            for ((idx, acc) in candidateAccounts.withIndex()) {
                val refreshed = runCatching {
                    com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshOAuthTokenIfNeeded(appContext, acc)
                }.getOrNull() ?: acc
                val tokenToUse = refreshed.accessToken.ifBlank { acc.accessToken }
                if (BuildConfig.DEBUG) {
                    runCatching {
                        Log.d(
                            "AG_WIRE_DEBUG",
                            "PROXY_ACCT attempt=${idx + 1}/${candidateAccounts.size} acc=${acc.email.take(4)}*** proj=${acc.projectId} fallback429=${idx == candidateAccounts.lastIndex}"
                        )
                    }
                }
                try {
                    val resp = transportClient.executeChat(
                        request = request,
                        apiKey = tokenToUse,
                        maxRetries = 0,
                        allowAntigravity429Fallback = (idx == candidateAccounts.lastIndex),
                        onEvent = { ev ->
                            if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                        }
                    )
                    if (resp.toolCalls.isNotEmpty()) {
                        if (thoughtSignaturesByCallId.size > 200) thoughtSignaturesByCallId.clear()
                        for (tc in resp.toolCalls) {
                            val sig = tc.thoughtSignature?.takeIf { it.isNotBlank() }
                                ?: resp.thoughtSignature?.takeIf { it.isNotBlank() }
                            if (tc.id.isNotBlank() && sig != null) thoughtSignaturesByCallId[tc.id] = sig
                        }
                    }
                    resp.usage?.let { u ->
                        if (!chatSessionId.isNullOrBlank()) {
                            runCatching {
                                ConversationSessionManager.getInstance(appContext).recordSessionTurnTokenUsage(
                                    conversationId = chatSessionId,
                                    promptTokens = u.promptTokens,
                                    cachedTokens = u.cachedPromptTokens ?: 0,
                                    completionTokens = u.completionTokens,
                                    lastTurnPromptTokens = u.promptTokens
                                )
                            }
                        }
                        runCatching {
                            TokenTelemetryTracker.getInstance(appContext).recordTurnUsage(
                                promptTokens = u.promptTokens,
                                completionTokens = u.completionTokens,
                                cachedTokens = u.cachedPromptTokens ?: 0,
                                latencyMs = u.latencyMs
                            )
                        }
                    }
                    return@runBlocking resp
                } catch (e: Throwable) {
                    agyLastError = e
                    val msgLower = e.message.orEmpty().lowercase(Locale.ROOT)
                    val is429OrAuth = e is RateLimitException ||
                        e is InvalidApiKeyException ||
                        msgLower.contains("429") ||
                        msgLower.contains("401") ||
                        msgLower.contains("rate limit") ||
                        msgLower.contains("resource_exhausted")
                    if (is429OrAuth && idx < candidateAccounts.lastIndex) {
                        continue
                    }
                    if (e is RateLimitException) {
                        val elapsedMs = System.currentTimeMillis() - startTimeMs
                        throw RateLimitException(
                            message = "${e.message} (accountsTried=${idx + 1}, elapsedMs=$elapsedMs)",
                            retryAfterSeconds = e.retryAfterSeconds
                        )
                    }
                    throw e
                }
            }
            throw (agyLastError ?: IllegalStateException("Antigravity request failed"))
        }

        val excludedOAuthIds = mutableSetOf<String>()
        val excludedKeyIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        val maxAttempts = 4

        for (attempt in 0 until maxAttempts) {
            val allProviderAccounts = oauthReg.getAccounts(profile.id)
            val activeOAuth = oauthReg.getActiveAccount(profile.id)
                ?.takeIf { it.id !in excludedOAuthIds && !it.isQuotaExhausted && it.status != OAuthAccountStatus.RATE_LIMITED && it.status != OAuthAccountStatus.EXPIRED }
                ?: allProviderAccounts.firstOrNull {
                    it.id !in excludedOAuthIds && !it.isQuotaExhausted && it.status != OAuthAccountStatus.RATE_LIMITED && it.status != OAuthAccountStatus.EXPIRED
                }
            val poolPair = if (activeOAuth == null) keyPool.getActiveHealthyKey(profile.id, excludedKeyIds) else null
            val rawKey = activeOAuth?.accessToken?.takeIf { it.isNotBlank() }
                ?: poolPair?.second?.takeIf { it.isNotBlank() }
                ?: SecureKeyStore.getProviderApiKey(appContext, profile.id)?.takeIf { it.isNotBlank() }
                ?: if (isOpenCode) "public" else if (profile.authStyle == AuthStyle.NONE) "" else ""

            try {
                if (poolPair != null) {
                    runCatching { keyPool.recordRequestAttempt(profile.id, rawKey) }
                }
                val resp = transportClient.executeChat(
                    request = request,
                    apiKey = rawKey,
                    maxRetries = 2,
                    onEvent = { ev ->
                        if (request.stream || ev !is StreamEvent.Completed) {
                            onEvent(ev)
                        }
                    }
                )
                if (resp.toolCalls.isNotEmpty()) {
                    if (thoughtSignaturesByCallId.size > 200) {
                        thoughtSignaturesByCallId.clear()
                    }
                    for (tc in resp.toolCalls) {
                        val sig = tc.thoughtSignature?.takeIf { it.isNotBlank() }
                            ?: resp.thoughtSignature?.takeIf { it.isNotBlank() }
                        if (tc.id.isNotBlank() && sig != null) {
                            thoughtSignaturesByCallId[tc.id] = sig
                        }
                    }
                }
                resp.usage?.let { u ->
                    if (!chatSessionId.isNullOrBlank()) {
                        runCatching {
                            ConversationSessionManager.getInstance(appContext).recordSessionTurnTokenUsage(
                                conversationId = chatSessionId,
                                promptTokens = u.promptTokens,
                                cachedTokens = u.cachedPromptTokens ?: 0,
                                completionTokens = u.completionTokens,
                                lastTurnPromptTokens = u.promptTokens
                            )
                        }
                    }
                    runCatching {
                        TokenTelemetryTracker.getInstance(appContext).recordTurnUsage(
                            promptTokens = u.promptTokens,
                            completionTokens = u.completionTokens,
                            cachedTokens = u.cachedPromptTokens ?: 0,
                            latencyMs = u.latencyMs
                        )
                    }
                    if (poolPair != null) {
                        runCatching {
                            keyPool.recordTokenUsage(
                                providerId = profile.id,
                                plaintextKey = rawKey,
                                tokensDelta = u.totalTokens.toLong()
                            )
                        }
                    }
                }
                return@runBlocking resp
            } catch (e: Throwable) {
                lastError = e
                val msg = e.message.orEmpty().lowercase(Locale.ROOT)
                val isRateOrAuth = e is RateLimitException ||
                    e is InvalidApiKeyException ||
                    msg.contains("429") ||
                    msg.contains("402") ||
                    msg.contains("401") ||
                    msg.contains("quota") ||
                    msg.contains("rate limit")

                if (!isRateOrAuth) throw e

                val isConfirmedExhausted = OAuthAccountRegistry.isConfirmedQuotaExhaustion(e.message)
                val isAuthInvalid = e is InvalidApiKeyException || msg.contains("401")

                if (activeOAuth != null) {
                    excludedOAuthIds.add(activeOAuth.id)
                    val (_, nextAcc) = oauthReg.rotateToNextHealthyAccount(
                        provider = profile.id,
                        failingAccountId = activeOAuth.id,
                        isExhausted = isConfirmedExhausted,
                        isExpired = isAuthInvalid,
                        cooldownSeconds = 60L,
                        summary = when {
                            isAuthInvalid -> "Session expired"
                            isConfirmedExhausted -> "Quota exhausted"
                            else -> "429 Cooldown"
                        },
                        excludedAccountIds = excludedOAuthIds,
                        confirmedExhaustion = isConfirmedExhausted
                    )
                    if (nextAcc != null && nextAcc.id !in excludedOAuthIds) {
                        SecureKeyStore.putProviderApiKey(appContext, profile.id, nextAcc.accessToken)
                        continue
                    }
                } else if (poolPair != null) {
                    excludedKeyIds.add(poolPair.first.id)
                    val status = when {
                        isAuthInvalid -> KeyEntryStatus.INVALID
                        ProviderKeyPoolManager.isConfirmedQuotaExhaustion(null, e.message) -> KeyEntryStatus.EXHAUSTED
                        else -> KeyEntryStatus.RATE_LIMITED
                    }
                    val rot = keyPool.rotateToNextHealthyKey(
                        providerId = profile.id,
                        failingKeyPlaintext = rawKey,
                        newStatus = status,
                        cooldownSeconds = 60L,
                        summary = e.message?.take(80),
                        excludedKeyIds = excludedKeyIds
                    )
                    if (rot.nextEntry != null) {
                        continue
                    }
                }
                throw e
            }
        }
        throw (lastError ?: IllegalStateException("All credentials exhausted for ${profile.displayName}"))
    }

    private fun negotiateMcpProtocolVersion(params: JSONObject): String {
        val requested = params.optString("protocolVersion", "").trim()
        return when (requested) {
            "2025-03-26", "2024-11-05" -> requested
            else -> com.tom.rv2ide.artificial.mcp.McpServerConfig.STREAMABLE_PROTOCOL_VERSION
        }
    }

    private fun handleUnifiedLocalMcpRpc(reqHeaders: Map<String, String>, bodyStr: String, output: OutputStream) {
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

        val enabledBuiltIns = McpClientManager.getInstance(appContext)
            .getServers(activeProjectRoot)
            .filter { it.enabled && BuiltInMcpServerBridge.isBuiltInServer(it) }

        var responseSessionId: String? = incomingSessionId
        val resultObj = when (method) {
            "initialize" -> {
                val sid = incomingSessionId ?: UUID.randomUUID().toString()
                mcpSessions.add(sid)
                responseSessionId = sid
                val negotiatedVersion = negotiateMcpProtocolVersion(params)
                JSONObject().apply {
                    put("protocolVersion", negotiatedVersion)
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
                JSONObject().apply {
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", textOut)
                        })
                    })
                    put("isError", textOut.startsWith("[MCP Tool Error]"))
                }
            }
            else -> {
                writeJsonResponse(output, 200, JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", JSONObject().put("code", -32601).put("message", "Method not found: $method"))
                }, sessionId = responseSessionId)
                return
            }
        }

        writeJsonResponse(output, 200, JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", resultObj)
        }, sessionId = responseSessionId)
    }

    private fun handleLocalMcpRpc(serverId: String, reqHeaders: Map<String, String>, bodyStr: String, output: OutputStream) {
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
                    put("protocolVersion", negotiateMcpProtocolVersion(params))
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
                JSONObject().apply {
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", textOut)
                        })
                    })
                    put("isError", textOut.startsWith("[MCP Tool Error]"))
                }
            }
            else -> {
                writeJsonResponse(output, 200, JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("error", JSONObject().put("code", -32601).put("message", "Method not found: $method"))
                }, sessionId = responseSessionId)
                return
            }
        }

        writeJsonResponse(output, 200, JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", resultObj)
        }, sessionId = responseSessionId)
    }

    private fun parseOpenAiMessages(
        arr: JSONArray?,
        mapToolNamesForAntigravity: Boolean = false
    ): Pair<String?, List<UnifiedChatMessage>> {
        if (arr == null) return null to emptyList()
        val sysParts = mutableListOf<String>()
        val msgs = mutableListOf<UnifiedChatMessage>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val roleStr = obj.optString("role", "user").lowercase(Locale.ROOT)
            val contentText = extractContentText(obj.opt("content"))
            when (roleStr) {
                "system", "developer" -> if (contentText.isNotBlank()) sysParts.add(contentText)
                "user" -> msgs.add(UnifiedChatMessage(role = ChatRole.USER, content = contentText))
                "assistant" -> {
                    val tcArr = obj.optJSONArray("tool_calls")
                    val tcs = mutableListOf<ToolCall>()
                    if (tcArr != null) {
                        for (j in 0 until tcArr.length()) {
                            val tcObj = tcArr.optJSONObject(j) ?: continue
                            val fn = tcObj.optJSONObject("function") ?: continue
                            val tcId = tcObj.optString("id", "call_$j")
                            val rawToolName = fn.optString("name", "")
                            val mappedName = if (mapToolNamesForAntigravity) toAntigravityToolName(rawToolName) else rawToolName
                            tcs.add(
                                ToolCall(
                                    id = tcId,
                                    name = mappedName,
                                    argumentsJson = fn.optString("arguments", "{}"),
                                    thoughtSignature = thoughtSignaturesByCallId[tcId]
                                )
                            )
                        }
                    }
                    msgs.add(
                        UnifiedChatMessage(
                            role = ChatRole.ASSISTANT,
                            content = contentText,
                            toolCalls = tcs
                        )
                    )
                }
                "tool" -> {
                    val tcId = obj.optString("tool_call_id", "call_0")
                    val rawName = obj.optString("name", "")
                    val mappedName = if (mapToolNamesForAntigravity) toAntigravityToolName(rawName) else rawName
                    msgs.add(
                        UnifiedChatMessage(
                            role = ChatRole.TOOL,
                            content = contentText,
                            toolResult = ToolResultMessage(
                                toolCallId = tcId,
                                toolName = mappedName,
                                content = contentText,
                                isError = false
                            )
                        )
                    )
                }
            }
        }
        val sys = sysParts.joinToString("\n\n").takeIf { it.isNotBlank() }
        return sys to msgs
    }

    private fun extractContentText(raw: Any?): String {
        return when (raw) {
            is String -> raw
            is JSONArray -> buildString {
                for (i in 0 until raw.length()) {
                    val part = raw.optJSONObject(i)
                    if (part != null) {
                        val pType = part.optString("type", "")
                        if (pType == "text" || pType == "input_text" || pType == "output_text" || pType.isBlank()) {
                            val txt = part.optString("text", "")
                            if (txt.isNotEmpty()) append(txt)
                        }
                    } else if (raw.opt(i) is String) {
                        append(raw.optString(i))
                    }
                }
            }
            else -> ""
        }
    }

    private fun isSimpleConversationalTurn(prompt: String): Boolean {
        val raw = prompt.trim()
        if (raw.isEmpty() || raw.length > 60) return false
        if (raw.contains("```") || raw.contains("@") || raw.startsWith("/") || raw.contains("http")) return false
        if (raw.contains("/") || raw.contains("\\")) return false
        if (Regex("""\b[A-Za-z0-9_-]+\.[A-Za-z0-9]{1,8}\b""").containsMatchIn(raw)) return false

        val clean = raw.lowercase(Locale.ROOT).trimEnd('.', '!', '?', ',', ' ')
        val exactConversational = setOf(
            "hi", "hii", "hiii", "hello", "helo", "hey", "heyy", "hola", "namaste",
            "yo", "sup", "ok", "okay", "k", "kk", "thanks", "thank you", "thx", "ty",
            "test", "testing", "ping", "gm", "gn", "bye", "goodbye", "cya",
            "good morning", "good evening", "good afternoon", "good night",
            "how are you", "who are you", "what are you", "what can you do", "help"
        )
        if (clean in exactConversational) return true

        val codeOrTaskKeywords = setOf(
            "file", "folder", "project", "code", "build", "compile", "error", "fix", "bug",
            "issue", "crash", "app", "apk", "xml", "kt", "kotlin", "java", "cpp", "c++",
            "jni", "ndk", "imgui", "gradle", "manifest", "smali", "dex", "run", "edit",
            "create", "delete", "update", "modify", "write", "add", "remove", "find",
            "search", "show", "inspect", "explain", "check", "debug", "refactor", "read",
            "logcat", "git", "sql", "sqlite", "mcp", "skill", "plugin", "hermes", "proot"
        )
        val tokens = clean.split(Regex("""\s+""")).filter { it.isNotBlank() }
        if (tokens.any { it in codeOrTaskKeywords }) return false

        val casualPrefixes = listOf(
            "hi ", "hello ", "hey ", "good morning", "good afternoon", "good evening",
            "thanks", "thank you", "how are you", "who are you"
        )
        return casualPrefixes.any { clean.startsWith(it) } || (tokens.size <= 3 && !clean.contains("?"))
    }

    private fun compactGreetingSystemPromptForAntigravity(raw: String?): String {
        val base = "You are \"Cursed AI\" (Hermes Agent) in CURSED ACS. Reply directly, concisely, and naturally to greetings or casual queries. No tools are attached on this turn."
        if (raw.isNullOrBlank()) return base
        val rulesMarkers = listOf("=== GLOBAL", "=== PROJECT", "AGENTS.md", ".acsrules")
        val extraRules = raw.split(Regex("\n{2,}"))
            .map { it.trim() }
            .filter { blk -> blk.isNotEmpty() && rulesMarkers.any { m -> blk.contains(m, ignoreCase = true) } }
            .joinToString("\n\n")
        val combined = if (extraRules.isNotBlank()) "$base\n\n${extraRules.take(400)}" else base
        return if (combined.length > 800) combined.take(780).trimEnd() + "..." else combined
    }

    private fun slimSystemPromptForAntigravity(raw: String?, maxChars: Int = 1400): String {
        // Use CURSED's proven Antigravity coding identity instead of Hermes/Nous Research boilerplate,
        // while preserving any workspace context, memory, or AGENTS.md user rules.
        val cursedHeader = "You are \"Cursed AI\", the expert Android software engineering & reverse-engineering assistant in CURSED ACS. Use the provided tools directly to inspect, read, edit, search, and run commands in the active workspace. Verify comment-only or single-line edits with read_file only (never run compilers, ndk-build, or /tmp scripts), and give one concise final summary."
        val workspaceLine = activeProjectRoot?.absolutePath?.let { "Active workspace root: $it" }.orEmpty()
        if (raw.isNullOrBlank()) {
            return listOf(cursedHeader, workspaceLine).filter { it.isNotBlank() }.joinToString("\n\n")
        }
        val blocks = raw.split(Regex("\n{2,}"))
        val priorityBlocks = ArrayList<String>()
        val otherBlocks = ArrayList<String>()
        val seen = HashSet<String>()
        for (block in blocks) {
            val trimmed = block.trim()
            if (trimmed.isEmpty()) continue
            val lower = trimmed.lowercase(Locale.ROOT)
            if (lower.contains("hermes agent") ||
                lower.contains("nous research") ||
                lower.contains("hermes-agent.nousresearch.com") ||
                lower.startsWith("# finishing the job") ||
                lower.startsWith("# parallel tool calls") ||
                lower.startsWith("<available_skills>") ||
                (lower.contains("cronjob") && lower.contains("schedule")) ||
                lower.contains("## tools") ||
                lower.contains("### tool") ||
                lower.contains("you have access to the following tools") ||
                lower.contains("skills_list") ||
                lower.contains("delegate_task") ||
                lower.contains("mixture_of_agents") ||
                lower.contains("hermes-verify-") ||
                lower.contains("ad-hoc verification")
            ) {
                continue
            }
            val normKey = trimmed.replace(Regex("\\s+"), " ")
            if (seen.add(normKey)) {
                val isPriority = lower.contains("cursed acs") ||
                    lower.contains("mandatory user") ||
                    lower.contains("layer ") ||
                    lower.contains("android_host_build") ||
                    lower.contains("offline_ndk") ||
                    lower.contains("execution & build rules")
                if (isPriority) priorityBlocks.add(trimmed) else otherBlocks.add(trimmed)
            }
        }
        val kept = priorityBlocks + otherBlocks
        val body = buildString {
            append(cursedHeader)
            if (workspaceLine.isNotBlank()) append("\n").append(workspaceLine)
            if (kept.isNotEmpty()) {
                append("\n\n")
                append(kept.joinToString("\n\n"))
            }
        }.trim()
        return if (body.length > maxChars) {
            body.take((maxChars - 16).coerceAtLeast(120)).trimEnd()
        } else {
            body
        }
    }

    private fun compactText(raw: String, maxChars: Int): String {
        val collapsed = raw.replace(Regex("\\s+"), " ").trim()
        if (collapsed.length <= maxChars) return collapsed
        val slice = collapsed.take(maxChars)
        val lastSpace = slice.lastIndexOf(' ')
        return if (lastSpace > maxChars / 2) slice.substring(0, lastSpace).trimEnd('.', ',', ';') + "." else slice
    }

    private fun sanitizeGeminiToolSchema(schema: JSONObject?, maxDescChars: Int = 180): JSONObject {
        if (schema == null) {
            return JSONObject().put("type", "object").put("properties", JSONObject())
        }
        val defs = schema.optJSONObject("\$defs") ?: schema.optJSONObject("definitions")
        val out = sanitizeGeminiSchemaNode(schema, defs, emptySet(), 0, isRoot = true, maxDescChars = maxDescChars)
        out.put("type", "object")
        if (out.optJSONObject("properties") == null) {
            out.put("properties", JSONObject())
        }
        return out
    }

    private fun sanitizeGeminiSchemaNode(
        node: JSONObject,
        defs: JSONObject?,
        visitedRefs: Set<String>,
        depth: Int,
        isRoot: Boolean = false,
        maxDescChars: Int = 180
    ): JSONObject {
        if (depth > 8) return JSONObject().put("type", "string")

        var source = node
        val ref = node.optString("\$ref", "").trim()
        if (ref.isNotEmpty() && defs != null && ref !in visitedRefs) {
            val refName = ref.substringAfterLast('/')
            val resolved = defs.optJSONObject(refName)
            if (resolved != null) {
                val nextVisited = visitedRefs + ref
                val merged = sanitizeGeminiSchemaNode(resolved, defs, nextVisited, depth + 1, isRoot, maxDescChars)
                node.optString("description", "").takeIf { it.isNotBlank() }?.let { d ->
                    if (!merged.has("description")) merged.put("description", compactText(d, maxDescChars))
                }
                return merged
            }
        }

        // Flatten anyOf / oneOf nullable or multi-type unions cleanly
        val unionArr = source.optJSONArray("anyOf") ?: source.optJSONArray("oneOf")
        if (unionArr != null && unionArr.length() > 0 && !source.has("properties")) {
            val candidates = mutableListOf<JSONObject>()
            for (i in 0 until unionArr.length()) {
                val cand = unionArr.optJSONObject(i) ?: continue
                if (!cand.optString("type", "").equals("null", ignoreCase = true)) {
                    candidates.add(cand)
                }
            }
            if (candidates.isNotEmpty()) {
                val preferred = candidates.firstOrNull { it.optString("type").equals("object", ignoreCase = true) || it.has("properties") }
                    ?: candidates.firstOrNull { it.optString("type").equals("array", ignoreCase = true) || it.has("items") }
                    ?: candidates.firstOrNull { it.optString("type").equals("string", ignoreCase = true) }
                    ?: candidates.first()
                val sanitized = sanitizeGeminiSchemaNode(preferred, defs, visitedRefs, depth + 1, isRoot, maxDescChars)
                source.optString("description", "").takeIf { it.isNotBlank() }?.let { d ->
                    if (!sanitized.has("description")) sanitized.put("description", compactText(d, maxDescChars))
                }
                return sanitized
            }
        }

        val out = JSONObject()
        val rawType = source.opt("type")
        val resolvedType = when (rawType) {
            is JSONArray -> {
                (0 until rawType.length())
                    .map { rawType.optString(it, "").trim().lowercase(Locale.ROOT) }
                    .firstOrNull { it.isNotBlank() && it != "null" }
                    ?: "string"
            }
            is String -> rawType.trim().lowercase(Locale.ROOT).ifBlank {
                when {
                    source.has("properties") -> "object"
                    source.has("items") -> "array"
                    isRoot -> "object"
                    else -> "string"
                }
            }
            else -> when {
                source.has("properties") -> "object"
                source.has("items") -> "array"
                isRoot -> "object"
                else -> "string"
            }
        }.let { t ->
            when (t) {
                "string", "integer", "number", "boolean", "array", "object" -> t
                "int" -> "integer"
                "float", "double" -> "number"
                "bool" -> "boolean"
                else -> if (isRoot || source.has("properties")) "object" else "string"
            }
        }
        out.put("type", resolvedType)

        source.optString("description", "").takeIf { it.isNotBlank() }?.let { desc ->
            out.put("description", compactText(desc, maxDescChars))
        }

        val enumArr = source.optJSONArray("enum")
        if (enumArr != null && enumArr.length() > 0) {
            val cleanEnum = JSONArray()
            for (i in 0 until enumArr.length()) {
                val v = enumArr.opt(i)
                if (v != null && v != JSONObject.NULL) cleanEnum.put(v)
            }
            if (cleanEnum.length() > 0) out.put("enum", cleanEnum)
        }

        if (resolvedType == "object") {
            val propsObj = source.optJSONObject("properties")
            val cleanProps = JSONObject()
            if (propsObj != null) {
                val keys = propsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val propNode = propsObj.optJSONObject(key) ?: continue
                    val sanitizedChild = sanitizeGeminiSchemaNode(propNode, defs, visitedRefs, depth + 1, isRoot = false, maxDescChars = maxDescChars)
                    // Gemini rejects nested OBJECT nodes with empty properties: {}
                    if (sanitizedChild.optString("type") == "object" &&
                        (sanitizedChild.optJSONObject("properties")?.length() ?: 0) == 0
                    ) {
                        val fallbackChild = JSONObject().put("type", "string")
                        sanitizedChild.optString("description", "").takeIf { it.isNotBlank() }?.let {
                            fallbackChild.put("description", it)
                        }
                        cleanProps.put(key, fallbackChild)
                    } else {
                        cleanProps.put(key, sanitizedChild)
                    }
                }
            }
            if (cleanProps.length() > 0 || isRoot) {
                out.put("properties", cleanProps)
            }

            val reqArr = source.optJSONArray("required")
            if (reqArr != null && reqArr.length() > 0) {
                val cleanReq = JSONArray()
                for (i in 0 until reqArr.length()) {
                    val reqKey = reqArr.optString(i, "").trim()
                    if (reqKey.isNotEmpty() && cleanProps.has(reqKey)) {
                        cleanReq.put(reqKey)
                    }
                }
                if (cleanReq.length() > 0) out.put("required", cleanReq)
            }
        } else if (resolvedType == "array") {
            val itemsObj = source.optJSONObject("items")
                ?: source.optJSONArray("items")?.optJSONObject(0)
            val sanitizedItems = if (itemsObj != null) {
                sanitizeGeminiSchemaNode(itemsObj, defs, visitedRefs, depth + 1, isRoot = false, maxDescChars = maxDescChars)
            } else {
                JSONObject().put("type", "string")
            }
            if (sanitizedItems.optString("type") == "object" &&
                (sanitizedItems.optJSONObject("properties")?.length() ?: 0) == 0
            ) {
                out.put("items", JSONObject().put("type", "string"))
            } else {
                out.put("items", sanitizedItems)
            }
        }

        return out
    }

    private fun antigravityToolPriority(name: String, promptHint: String = ""): Int {
        val n = name.lowercase(Locale.ROOT)
        if (n in setOf(
                "read_file", "search_files", "patch", "write_file", "terminal",
                "execute_command", "run_command", "bash", "shell",
                "edit_file", "replace_in_file", "grep", "glob", "find_files",
                "list_files", "list_dir", "list_directory"
            )
        ) return 0

        val hint = promptHint.lowercase(Locale.ROOT)
        val wantsRe = hint.contains("apk") || hint.contains("dex") || hint.contains(".so") ||
            hint.contains("elf") || hint.contains("il2cpp") || hint.contains("dump.cs") ||
            hint.contains("offset") || hint.contains("hook") || hint.contains("reverse") ||
            hint.contains("symbol") || hint.contains("manifest") || hint.contains("arm64")
        val wantsGit = hint.contains("git") || hint.contains("diff") || hint.contains("commit")
        val wantsDb = hint.contains("sqlite") || hint.contains(".db") || hint.contains("database") || hint.contains("room")
        val wantsWeb = hint.contains("http") || hint.contains("docs") || hint.contains("context7") || hint.contains("fetch")
        val wantsMem = hint.contains("memory") || hint.contains("remember") || hint.contains("note")
        val wantsBuild = hint.contains("build") || hint.contains("compile") || hint.contains("ndk") ||
            hint.contains("gradle") || hint.contains("assemble") || hint.contains("android.mk") ||
            hint.contains("application.mk") || hint.contains("cmake") || hint.contains("apk") ||
            hint.contains("rebuild") || hint.contains("android_host_build") || hint.contains("offline")
        val wantsDiag = hint.contains("error") || hint.contains("fix") || hint.contains("diagnostic") ||
            hint.contains("crash") || hint.contains("log") || hint.contains("warning") ||
            hint.contains("problem") || hint.contains("fail") || hint.contains("undefined") ||
            hint.contains("unresolved") || hint.contains("get_ide_diagnostics")
        val wantsMcpExplicit = hint.contains("mcp")

        val isCoreHostTool = n.contains("android_host_build") || n.contains("get_ide_diagnostics")
        val isRelevantMcp = when {
            (wantsBuild || wantsDiag || wantsMcpExplicit) && n.contains("android_host_build") -> true
            (wantsBuild || wantsDiag || wantsMcpExplicit) && n.contains("get_ide_diagnostics") -> true
            (wantsRe || wantsMcpExplicit) && (n.contains("apk_") || n.contains("dex_") || n.contains("elf_") || n.contains("il2cpp_") || n.contains("arm_patch")) -> true
            (wantsGit || wantsMcpExplicit) && n.contains("git_") -> true
            (wantsDb || wantsMcpExplicit) && n.contains("sqlite_") -> true
            (wantsWeb || wantsMcpExplicit) && (n.contains("web_fetch") || n.contains("resolve-library") || n.contains("get-library")) -> true
            (wantsMem || wantsMcpExplicit) && n.contains("memory_") -> true
            wantsMcpExplicit && (n.contains("mcp_") || n.contains("android_")) -> true
            else -> false
        }
        return when {
            isRelevantMcp -> 1
            isCoreHostTool -> 2
            n.startsWith("file_") || n.startsWith("project_") || n.startsWith("build_") || n.startsWith("acs_") -> 2
            else -> 3
        }
    }

    private fun toAntigravityToolName(hermesName: String): String {
        val raw = hermesName.trim()
        val lower = raw.lowercase(Locale.ROOT)
        val mapped = when {
            raw == "terminal" -> "run_terminal_command"
            raw == "read_file" -> "read_project_file"
            raw == "search_files" -> "search_project"
            raw == "write_file" -> "write_project_file"
            raw == "patch" -> "patch_project_file"
            raw == "list_dir" || raw == "list_files" -> "list_directory"
            lower.endsWith("android_host_build") -> "android_host_build"
            lower.endsWith("get_ide_diagnostics") -> "get_ide_diagnostics"
            else -> sanitizeGeminiToolName(raw)
        }
        if (raw.isNotBlank() && mapped != raw) {
            agyToOriginalToolName[mapped] = raw
        }
        return mapped
    }

    private fun fromAntigravityToolName(agyName: String): String {
        val clean = agyName.trim()
        agyToOriginalToolName[clean]?.let { return it }
        return when (clean) {
            "run_terminal_command" -> "terminal"
            "read_project_file" -> "read_file"
            "search_project" -> "search_files"
            "write_project_file" -> "write_file"
            "patch_project_file" -> "patch"
            else -> clean
        }
    }

    private fun sanitizeGeminiToolName(rawName: String): String {
        val cleaned = rawName.trim().replace(Regex("[^a-zA-Z0-9_.-]"), "_")
        val validStart = if (cleaned.isEmpty() || (!cleaned[0].isLetter() && cleaned[0] != '_')) {
            "t_$cleaned"
        } else {
            cleaned
        }
        return validStart.take(64)
    }

    private fun parseOpenAiTools(
        arr: JSONArray?,
        sanitizeForGemini: Boolean = false,
        compactForAntigravity: Boolean = false,
        promptHint: String = ""
    ): List<ToolDefinition> {
        if (arr == null) return emptyList()
        val hasRelevantMcpHint = compactForAntigravity && promptHint.isNotBlank()
        val maxTools = if (compactForAntigravity) (if (hasRelevantMcpHint) 9 else 8) else Int.MAX_VALUE
        val maxToolDesc = if (compactForAntigravity) 70 else if (sanitizeForGemini) 280 else Int.MAX_VALUE
        val maxParamDesc = if (compactForAntigravity) 50 else 180

        val rawItems = mutableListOf<Triple<Int, Int, JSONObject>>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fn = obj.optJSONObject("function") ?: obj
            val name = fn.optString("name", "").trim()
            if (name.isBlank()) continue
            val prio = if (compactForAntigravity) antigravityToolPriority(name, promptHint) else 0
            if (compactForAntigravity && prio >= 3) continue
            rawItems.add(Triple(prio, i, fn))
        }

        val selected = if (compactForAntigravity) {
            val core = rawItems.filter { it.first == 0 }.sortedBy { it.second }.take(5)
            val mcpOrExtra = rawItems.filter { it.first in 1..2 }.sortedWith(compareBy<Triple<Int, Int, JSONObject>> { it.first }.thenBy { it.second }).take((maxTools - core.size).coerceAtLeast(0))
            core + mcpOrExtra
        } else {
            rawItems
        }

        val list = mutableListOf<ToolDefinition>()
        for ((_, _, fn) in selected) {
            val rawName = fn.optString("name", "").trim()
            val name = if (compactForAntigravity) {
                toAntigravityToolName(rawName)
            } else if (sanitizeForGemini) {
                sanitizeGeminiToolName(rawName)
            } else {
                rawName
            }
            val rawDesc = fn.optString("description", "")
            val desc = if (sanitizeForGemini || compactForAntigravity) compactText(rawDesc, maxToolDesc) else rawDesc
            val rawParams = fn.optJSONObject("parameters")
            val sanitizedObj = if (sanitizeForGemini || compactForAntigravity) {
                sanitizeGeminiToolSchema(rawParams, maxDescChars = maxParamDesc)
            } else {
                rawParams ?: JSONObject().put("type", "object").put("properties", JSONObject())
            }
            val propsObj = sanitizedObj.optJSONObject("properties")
            val hasNonEmptyProps = propsObj != null && propsObj.length() > 0
            // Gemini/Antigravity rejects OBJECT schemas with empty properties: {}
            if (compactForAntigravity && !hasNonEmptyProps) {
                val fallbackProps = JSONObject().put(
                    "input",
                    JSONObject().put("type", "string").put("description", "Optional input")
                )
                sanitizedObj.put("properties", fallbackProps)
            }
            list.add(
                ToolDefinition(
                    name = name,
                    description = desc,
                    parameters = emptyList(),
                    rawInputSchemaJson = sanitizedObj.toString()
                )
            )
        }
        return list
    }

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var prev = -1
        var cur: Int
        var blankLineFound = false
        var crlfState = 0
        while (input.read().also { cur = it } != -1) {
            headerBytes.write(cur)
            if (headerBytes.size() > 65536) return null
            if (cur == '\n'.code) {
                if (prev == '\n'.code || (prev == '\r'.code && crlfState == 2)) {
                    blankLineFound = true
                    break
                }
                crlfState = 1
            } else if (cur == '\r'.code && crlfState == 1) {
                crlfState = 2
            } else {
                crlfState = 0
            }
            prev = cur
        }
        if (!blankLineFound) return null
        val headerText = headerBytes.toString("UTF-8")
        val lines = headerText.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqLineParts = lines[0].split(" ")
        if (reqLineParts.size < 2) return null
        val method = reqLineParts[0].uppercase(Locale.ROOT)
        val path = reqLineParts[1]
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) {
                headers[lines[i].substring(0, idx).trim().lowercase(Locale.ROOT)] = lines[i].substring(idx + 1).trim()
            }
        }
        val transferEnc = headerIgnoreCase(headers, "transfer-encoding")?.lowercase(Locale.ROOT).orEmpty()
        val bodyStr = if (transferEnc.contains("chunked")) {
            readChunkedBody(input)
        } else {
            val contentLength = headerIgnoreCase(headers, "content-length")?.toIntOrNull()?.coerceIn(0, 16 * 1024 * 1024) ?: 0
            val bodyBuf = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBuf, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            String(bodyBuf, 0, readTotal, StandardCharsets.UTF_8)
        }
        return ParsedHttpRequest(method, path, headers, bodyStr)
    }

    private fun readChunkedBody(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 16 * 1024 * 1024) {
            val sizeLine = readAsciiLine(input) ?: break
            val hexSize = sizeLine.substringBefore(';').trim()
            val chunkSize = hexSize.toIntOrNull(16) ?: break
            if (chunkSize == 0) {
                // Consume optional trailing headers until empty line
                while (true) {
                    val trailer = readAsciiLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            val buf = ByteArray(chunkSize)
            var read = 0
            while (read < chunkSize) {
                val n = input.read(buf, read, chunkSize - read)
                if (n <= 0) break
                read += n
            }
            out.write(buf, 0, read)
            readAsciiLine(input) // consume CRLF after chunk
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            b = input.read()
        }
        return sb.toString()
    }

    private fun headerIgnoreCase(headers: Map<String, String>, name: String): String? {
        headers[name.lowercase(Locale.ROOT)]?.let { return it }
        return headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private fun extractPresentedToken(req: ParsedHttpRequest): String {
        val rawAuth = headerIgnoreCase(req.headers, "authorization")?.trim().orEmpty()
        if (rawAuth.isNotEmpty()) {
            val stripped = rawAuth.replaceFirst(Regex("(?i)^bearer\\s+"), "").trim()
            if (stripped.isNotEmpty()) return stripped
        }
        val xApiKey = headerIgnoreCase(req.headers, "x-api-key")?.trim().orEmpty()
        if (xApiKey.isNotEmpty()) return xApiKey
        val apiKey = headerIgnoreCase(req.headers, "api-key")?.trim().orEmpty()
        if (apiKey.isNotEmpty()) return apiKey

        val query = req.path.substringAfter("?", "")
        if (query.isNotEmpty()) {
            for (pair in query.split("&")) {
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    val k = pair.substring(0, eq).trim()
                    if (k.equals("token", ignoreCase = true)) {
                        val rawVal = pair.substring(eq + 1).trim()
                        val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
                        if (decoded.isNotEmpty()) return decoded
                    }
                }
            }
        }
        return ""
    }

    private fun maskToken(token: String): String {
        if (token.isBlank()) return "<empty>"
        if (token.length <= 14) return token.take(4) + "***"
        return token.take(12) + "..." + token.takeLast(4)
    }

    private fun writeSseHeaders(output: OutputStream) {
        val hdr = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeJsonResponse(output: OutputStream, status: Int, json: JSONObject, sessionId: String? = null) {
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

    private fun writeEmptyAccepted(output: OutputStream, sessionId: String? = null) {
        val sessionHdr = if (!sessionId.isNullOrBlank()) "Mcp-Session-Id: $sessionId\r\n" else ""
        val hdr = "HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n${sessionHdr}Connection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun writeMethodNotAllowed(output: OutputStream, allowMethods: String) {
        val hdr = "HTTP/1.1 405 Method Not Allowed\r\nAllow: $allowMethods\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun normalizeToolArgumentsJson(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "{}"
        if (runCatching { JSONObject(trimmed) }.isSuccess) return trimmed
        // Strip markdown fences if a model wrapped JSON arguments in ```json ... ```
        val unfenced = trimmed
            .removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            .removeSuffix("```").trim()
        if (unfenced.startsWith("{") && runCatching { JSONObject(unfenced) }.isSuccess) {
            return unfenced
        }
        // Repair simple trailing commas before } or ]
        val cleaned = unfenced.replace(Regex(",\\s*([}\\]])"), "$1")
        if (cleaned.startsWith("{") && runCatching { JSONObject(cleaned) }.isSuccess) {
            return cleaned
        }
        return "{}"
    }

    private fun generateSecretToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return "sk-cursed-local-" + bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "LocalAgentLlmProxy"

        @Volatile
        private var instance: LocalAgentLlmProxy? = null

        fun getInstance(context: Context): LocalAgentLlmProxy {
            return instance ?: synchronized(this) {
                instance ?: LocalAgentLlmProxy(context).also { instance = it }
            }
        }
    }
}
