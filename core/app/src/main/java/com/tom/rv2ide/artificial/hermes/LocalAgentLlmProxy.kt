package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.util.Log
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.auth.AntigravityManager
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.auth.ProviderOAuthManager
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException
import com.tom.rv2ide.artificial.exceptions.RateLimitException
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.models.ReasoningEffort
import com.tom.rv2ide.artificial.preferences.AIAgentPreferences
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.secrets.SecureKeyStore
import com.tom.rv2ide.artificial.stats.TokenTelemetryTracker
import com.tom.rv2ide.artificial.tools.RawToolCallFallbackParser
import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.StreamEvent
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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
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
 * Delegates telemetry to [TurnTelemetryState], Antigravity/Gemini translation & schema sanitization
 * to [ProxyAntigravityAdapter], and Streamable HTTP `/mcp` RPC routing to [ProxyMcpHttpBridge].
 */
class LocalAgentLlmProxy private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val forwardProxyRunning = AtomicBoolean(false)
    private var forwardProxySocket: ServerSocket? = null
    private var forwardProxyAcceptThread: Thread? = null
    private val workerPool: ExecutorService = Executors.newCachedThreadPool()
    private val transportClient = UnifiedTransportClient(callerTag = "HERMES")
    private val random = SecureRandom()

    data class ActiveTurnRoute(
        val providerId: String,
        val modelId: String,
        val chatSessionId: String? = null,
        val imageBase64: String? = null,
        val imageMimeType: String? = null,
        val forceAnonymousFree: Boolean = false,
        val isOpenCodeEngine: Boolean = false
    )

    @Volatile
    var port: Int = -1
        private set

    @Volatile
    var forwardProxyPort: Int = -1
        private set

    val localToken: String = generateSecretToken()

    @Volatile
    var activeProjectRoot: File? = null

    private val activeTurnRouteRef = AtomicReference<ActiveTurnRoute?>(null)
    private val turnTelemetryBySession = ConcurrentHashMap<String, TurnTelemetryState>()
    private val antigravityAdapter = ProxyAntigravityAdapter()
    private val mcpBridge = ProxyMcpHttpBridge(appContext) { activeProjectRoot }

    fun setActiveTurnRoute(
        providerId: String,
        modelId: String,
        chatSessionId: String? = null,
        imageBase64: String? = null,
        imageMimeType: String? = null,
        forceAnonymousFree: Boolean = false,
        isOpenCodeEngine: Boolean = false
    ) {
        val cleanSession = chatSessionId?.takeIf { it.isNotBlank() }
        if (cleanSession != null) {
            turnTelemetryBySession[cleanSession] = TurnTelemetryState()
        }
        activeTurnRouteRef.set(
            ActiveTurnRoute(
                providerId = providerId.trim(),
                modelId = modelId.trim(),
                chatSessionId = cleanSession,
                imageBase64 = imageBase64?.takeIf { it.isNotBlank() },
                imageMimeType = imageMimeType?.takeIf { it.isNotBlank() },
                forceAnonymousFree = forceAnonymousFree,
                isOpenCodeEngine = isOpenCodeEngine
            )
        )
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

    private val activeTurnCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun hasActiveTurns(): Boolean =
        activeTurnCount.get() > 0 || activeTurnRouteRef.get() != null

    fun evictIdlePoolsAsync() {
        if (hasActiveTurns()) {
            Log.d(TAG, "Skipping evictIdlePoolsAsync while agent turn is active")
            return
        }
        workerPool.execute {
            runCatching {
                val curSock = serverSocket
                if (running.get() && (curSock == null || curSock.isClosed)) {
                    ensureStarted()
                }
            }
            runCatching { com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(appContext).evictConnectionPoolAsync() }
            runCatching { HermesEngineManager.getInstance(appContext).evictConnectionPoolAsync() }
        }
    }

    fun registerLocalMcpBridge(server: McpServerConfig) {
        mcpBridge.registerServer(server)
    }

    fun getOpenAiBaseUrl(): String = "http://127.0.0.1:${ensureStarted()}/v1"
    fun getUnifiedLocalMcpUrl(): String = "http://127.0.0.1:${ensureStarted()}/mcp"
    fun getLocalMcpBridgeUrl(serverId: String): String = "http://127.0.0.1:${ensureStarted()}/mcp/$serverId"
    fun getForwardProxyUrl(): String = "http://127.0.0.1:${ensureForwardProxyStarted()}"

    fun ensureForwardProxyStarted(): Int {
        val existing = forwardProxySocket
        if (forwardProxyRunning.get() && existing != null && !existing.isClosed && forwardProxyPort > 0) {
            return forwardProxyPort
        }
        synchronized(this) {
            val s = forwardProxySocket
            if (forwardProxyRunning.get() && s != null && !s.isClosed && forwardProxyPort > 0) {
                return forwardProxyPort
            }
            val bound = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            forwardProxySocket = bound
            forwardProxyPort = bound.localPort
            forwardProxyRunning.set(true)
            forwardProxyAcceptThread = Thread({
                while (forwardProxyRunning.get() && !bound.isClosed) {
                    try {
                        val client = bound.accept()
                        workerPool.execute { handleForwardProxyClient(client) }
                    } catch (_: Throwable) {
                        if (!forwardProxyRunning.get() || bound.isClosed) break
                    }
                }
            }, "cursed-opencode-net-proxy").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Loopback CONNECT forward proxy listening on 127.0.0.1:$forwardProxyPort")
            return forwardProxyPort
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        port = -1
        forwardProxyRunning.set(false)
        try { forwardProxySocket?.close() } catch (_: Throwable) {}
        forwardProxySocket = null
        forwardProxyPort = -1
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
                    ProxyMcpHttpBridge.writeJsonResponse(
                        output, 403,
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
                    ProxyMcpHttpBridge.writeJsonResponse(
                        output, 401,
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
                    req.method == "POST" && (path == "/v1/responses" || path == "/responses") -> {
                        handleResponsesProxyRequest(req.body, output)
                    }
                    req.method == "POST" && (path == "/mcp" || path == "/mcp/") -> {
                        mcpBridge.handleUnifiedRpc(req.headers, req.body, output)
                    }
                    req.method == "POST" && path.startsWith("/mcp/") -> {
                        mcpBridge.handleServerRpc(path.removePrefix("/mcp/").trim('/'), req.headers, req.body, output)
                    }
                    req.method == "GET" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        mcpBridge.handleGet(req.headers, output)
                    }
                    req.method == "HEAD" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        mcpBridge.handleHead(output)
                    }
                    req.method == "DELETE" && (path == "/mcp" || path.startsWith("/mcp/")) -> {
                        mcpBridge.handleDelete(req.headers, output)
                    }
                    else -> {
                        ProxyMcpHttpBridge.writeJsonResponse(
                            output, 404,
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

        ProxyMcpHttpBridge.writeJsonResponse(
            output, 200,
            JSONObject().put("object", "list").put("data", arr)
        )
    }

    private fun handleResponsesProxyRequest(bodyStr: String, output: OutputStream) {
        val reqJson = try {
            JSONObject(bodyStr)
        } catch (_: Exception) {
            ProxyMcpHttpBridge.writeJsonResponse(output, 400, JSONObject().put("error", JSONObject().put("message", "Invalid JSON body")))
            return
        }
        // Normalize OpenAI Responses `input` items into Chat Completions `messages` before forwarding
        if (!reqJson.has("messages") && reqJson.has("input")) {
            val translated = JSONArray()
            val instructions = reqJson.optString("instructions", "").trim()
            if (instructions.isNotBlank()) {
                translated.put(JSONObject().put("role", "system").put("content", instructions))
            }
            val inputArr = reqJson.optJSONArray("input")
            if (inputArr != null) {
                for (i in 0 until inputArr.length()) {
                    val item = inputArr.optJSONObject(i) ?: continue
                    val role = item.optString("role", "user").ifBlank { "user" }
                    val rawContent = item.opt("content")
                    if (rawContent is JSONArray) {
                        val normParts = normalizeImagePartsArrayForResponses(rawContent)
                        translated.put(JSONObject().put("role", role).put("content", normParts))
                    } else if (rawContent != null) {
                        translated.put(JSONObject().put("role", role).put("content", rawContent))
                    }
                }
            } else {
                val inputStr = reqJson.optString("input", "")
                if (inputStr.isNotBlank()) {
                    translated.put(JSONObject().put("role", "user").put("content", inputStr))
                }
            }
            reqJson.put("messages", translated)
        }
        handleChatCompletions(reqJson.toString(), output)
    }

    private fun normalizeImagePartsArrayForResponses(parts: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until parts.length()) {
            val part = parts.opt(i)
            if (part !is JSONObject) {
                out.put(part)
                continue
            }
            val pType = part.optString("type", "").lowercase(Locale.ROOT)
            when (pType) {
                "image_url", "input_image" -> {
                    val urlStr = part.optJSONObject("image_url")?.optString("url", "")
                        ?.ifBlank { part.optString("image_url", "") }
                        ?.ifBlank { part.optString("url", "") }
                        .orEmpty().trim()
                    if (urlStr.isNotEmpty()) {
                        out.put(JSONObject().apply {
                            put("type", "input_image")
                            put("image_url", urlStr)
                        })
                    } else {
                        out.put(part)
                    }
                }
                "text", "input_text" -> {
                    out.put(JSONObject().apply {
                        put("type", "input_text")
                        put("text", part.optString("text", ""))
                    })
                }
                else -> out.put(part)
            }
        }
        return out
    }

    private fun translateIncomingMessagesForResponsesTarget(reqJson: JSONObject, profile: ProviderProfile) {
        val isResponsesTarget = profile.id.equals("openai", ignoreCase = true) ||
            profile.id.equals("chatgpt", ignoreCase = true) ||
            profile.baseUrl.contains("chatgpt.com", ignoreCase = true) ||
            profile.baseUrl.contains("openai.com", ignoreCase = true) ||
            profile.chatEndpointPath.endsWith("/responses", ignoreCase = true)
        if (!isResponsesTarget) return
        val msgs = reqJson.optJSONArray("messages") ?: return
        for (i in 0 until msgs.length()) {
            val msgObj = msgs.optJSONObject(i) ?: continue
            val contentArr = msgObj.optJSONArray("content") ?: continue
            msgObj.put("content", normalizeImagePartsArrayForResponses(contentArr))
        }
    }

    private fun handleChatCompletions(bodyStr: String, output: OutputStream) {
        val reqJson = try {
            JSONObject(bodyStr)
        } catch (_: Exception) {
            ProxyMcpHttpBridge.writeJsonResponse(output, 400, JSONObject().put("error", JSONObject().put("message", "Invalid JSON body")))
            return
        }

        val route = activeTurnRouteRef.get()
        val reg = ProviderRegistryManager.getInstance(appContext)
        val rawProfile = route?.providerId?.takeIf { it.isNotBlank() }?.let { reg.getProfile(it) }
            ?: reg.getActiveProfile()
        val isAntigravity = isAntigravityProfile(rawProfile)
        val profile = if (isAntigravity) reg.getProfile("antigravity") ?: rawProfile else rawProfile
        translateIncomingMessagesForResponsesTarget(reqJson, profile)
        val agents = Agents(appContext)
        val requestedModel = reqJson.optString("model", "").trim()
        val selectedModel = agents.getAgent().ifBlank { profile.selectedModelId }
        val rawModelId = when {
            route != null && route.modelId.isNotBlank() -> route.modelId
            requestedModel.isBlank() || requestedModel == "hermes-proxy" || requestedModel == "default" || requestedModel == "cursed-active" -> selectedModel
            else -> requestedModel
        }.ifBlank { "gpt-4o-mini" }
        val isOpenCodeProfile = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isOpenCodeProviderOrModel(profile.id, rawModelId) ||
            profile.baseUrl.contains("opencode.ai", ignoreCase = true)
        val modelId = if (isOpenCodeProfile) {
            rawModelId.trim().removePrefix("opencode/").removePrefix("OPENCODE/").removePrefix("cursed-proxy/")
        } else {
            rawModelId.trim().removePrefix("cursed-proxy/")
        }
        if (isOpenCodeProfile && route?.isOpenCodeEngine != true) {
            ProxyMcpHttpBridge.writeJsonResponse(
                output,
                400,
                JSONObject().put("error", JSONObject().put("message", "OpenCode models always run on the OpenCode engine."))
            )
            return
        }
        val chatSessionId = route?.chatSessionId

        val stream = reqJson.optBoolean("stream", false)
        val isGemini = isAntigravity ||
            profile.protocol == ApiProtocol.GEMINI_NATIVE ||
            profile.protocol == ApiProtocol.GEMINI_OPENAI ||
            profile.id.contains("gemini", ignoreCase = true) ||
            profile.id.equals("google", ignoreCase = true)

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

        val parsedMessages = antigravityAdapter.parseOpenAiMessages(
            reqJson.optJSONArray("messages"),
            mapToolNamesForAntigravity = isAntigravity
        )
        val rawChatMessages = parsedMessages.second
        val routeImgB64 = route?.imageBase64
        val visionBridgeEnabled = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)
        val modelSupportsVision = !visionBridgeEnabled || com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
            .isVisionCapable(profile.id, modelId)
        val chatMessages = run {
            val baseList = if (!routeImgB64.isNullOrBlank() && modelSupportsVision) {
                val routeImages = com.tom.rv2ide.artificial.vision.VisionBridgeManager
                    .decodeMultiImagePayload(routeImgB64, route?.imageMimeType)
                val lastUserIdx = rawChatMessages.indexOfLast { it.role == ChatRole.USER }
                if (lastUserIdx >= 0 && routeImages.isNotEmpty() &&
                    (routeImages.size > 1 || rawChatMessages.none { !it.imageBase64.isNullOrBlank() })
                ) {
                    rawChatMessages.flatMapIndexed { idx, m ->
                        if (idx != lastUserIdx) {
                            listOf(m)
                        } else if (routeImages.size == 1) {
                            listOf(m.copy(imageBase64 = routeImages[0].base64, imageMimeType = routeImages[0].mimeType))
                        } else {
                            routeImages.mapIndexed { imgIdx, imgPart ->
                                m.copy(
                                    content = if (imgIdx == routeImages.lastIndex) m.content else "[Attached Image ${imgIdx + 1}/${routeImages.size}]",
                                    imageBase64 = imgPart.base64,
                                    imageMimeType = imgPart.mimeType
                                )
                            }
                        }
                    }
                } else rawChatMessages
            } else {
                rawChatMessages
            }
            baseList.flatMap { m ->
                val b64 = m.imageBase64
                if (!modelSupportsVision || b64.isNullOrBlank() || !b64.startsWith(com.tom.rv2ide.artificial.vision.VisionBridgeManager.MULTI_IMAGE_PREFIX)) {
                    listOf(m)
                } else {
                    val parts = com.tom.rv2ide.artificial.vision.VisionBridgeManager.decodeMultiImagePayload(b64, m.imageMimeType)
                    parts.mapIndexed { idx, p ->
                        m.copy(
                            content = if (idx == parts.lastIndex) m.content else "[Attached Image ${idx + 1}/${parts.size}]",
                            imageBase64 = p.base64,
                            imageMimeType = p.mimeType
                        )
                    }
                }
            }
        }
        val resolvedProjectRoot = activeProjectRoot?.takeIf { it.isDirectory }
            ?: runCatching { com.tom.rv2ide.builder.SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory } }.getOrNull()
        val latestUserText = chatMessages.lastOrNull { it.role == ChatRole.USER }?.content.orEmpty()
        val hasToolHistory = chatMessages.any { it.role == ChatRole.TOOL || it.toolCalls.isNotEmpty() }
        val toolSelectionHint = buildString {
            append(latestUserText)
            if (hasToolHistory && chatMessages.any {
                    it.content.contains("ndk-build", ignoreCase = true) ||
                        it.content.contains("android_host_build", ignoreCase = true) ||
                        it.content.contains("exit code 127", ignoreCase = true)
                }
            ) append(" android_host_build build")
            if (hasToolHistory && chatMessages.any {
                    it.content.contains("error:", ignoreCase = true) ||
                        it.content.contains("failed", ignoreCase = true) ||
                        it.content.contains("get_ide_diagnostics", ignoreCase = true)
                }
            ) append(" get_ide_diagnostics error diagnostic")
            if (hasToolHistory && chatMessages.any {
                    it.content.contains("5037", ignoreCase = true) ||
                        it.content.contains("adb", ignoreCase = true) ||
                        it.content.contains("logcat", ignoreCase = true) ||
                        it.content.contains("am start", ignoreCase = true) ||
                        it.content.contains("rish", ignoreCase = true)
                }
            ) append(" launch_android_app read_device_logcat run_host_shell")
        }
        val isAntigravityFastChat = isAntigravity && !hasToolHistory && antigravityAdapter.isSimpleConversationalTurn(latestUserText)

        val persistencePolicy = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY
        val systemPrompt = when {
            isAntigravityFastChat -> antigravityAdapter.compactGreetingSystemPromptForAntigravity(parsedMessages.first)
            isAntigravity -> antigravityAdapter.slimSystemPromptForAntigravity(parsedMessages.first, resolvedProjectRoot, maxChars = 6000)
            isOpenCodeProfile -> parsedMessages.first
            else -> {
                val baseSys = parsedMessages.first
                when {
                    baseSys.isNullOrBlank() -> persistencePolicy
                    baseSys.contains("launch_android_app") && baseSys.contains("read_device_logcat") -> baseSys
                    else -> "$persistencePolicy\n\n$baseSys"
                }
            }
        }
        val allowSkillToolsForTurn = isExplicitSkillTurnPrompt(latestUserText)
        val rawParsedTools = if (isAntigravityFastChat) {
            emptyList()
        } else {
            antigravityAdapter.parseOpenAiTools(
                arr = reqJson.optJSONArray("tools"),
                sanitizeForGemini = isGemini,
                compactForAntigravity = isAntigravity,
                promptHint = toolSelectionHint
            )
        }
        val tools = when {
            isOpenCodeProfile -> {
                // Never inject CURSED's 46 native tools into an OpenCode turn; pass through only OpenCode's own tools if explicitly supplied.
                val cursedOnlyNames = com.tom.rv2ide.artificial.tools.AgentToolRegistry.getRegisteredToolNames().toHashSet()
                rawParsedTools.filterNot { td ->
                    td.name in cursedOnlyNames || (!allowSkillToolsForTurn && isProactiveSkillToolName(td.name))
                }
            }
            allowSkillToolsForTurn -> rawParsedTools
            else -> rawParsedTools.filterNot { td -> isProactiveSkillToolName(td.name) }
        }
        val systemPromptWithSkillGuard = if (allowSkillToolsForTurn || isOpenCodeProfile) {
            systemPrompt
        } else {
            val skillGuard = "CRITICAL RULE: NEVER call skill_view, skills_list, skill_manage, load_skill, or read any skill/SKILL.md file unless the user explicitly types /<skill> or asks about skills."
            if (systemPrompt.isNullOrBlank()) skillGuard else "$systemPrompt\n\n$skillGuard"
        }

        val effectiveEffort = runCatching {
            AIAgentPreferences.getEffectiveReasoningEffort(appContext, modelId)
        }.getOrDefault(ReasoningEffort.AUTO)

        val baseUnifiedRequest = UnifiedChatRequest(
            profile = profile,
            modelId = modelId,
            messages = chatMessages,
            systemPrompt = systemPromptWithSkillGuard,
            tools = tools,
            enableGeminiNativeGrounding = false,
            stream = if (isAntigravity) profile.streamingEnabled else stream,
            temperature = temperature,
            maxTokens = maxTokens,
            reasoningEffort = effectiveEffort
        )
        val rawUnifiedRequest = if (isAntigravity) {
            AntigravityManager.normalizeAntigravityChatRequest(baseUnifiedRequest, appContext)
        } else {
            baseUnifiedRequest
        }
        val (unifiedRequest, _) = com.tom.rv2ide.artificial.secrets.LocalSecretRedactor.redactOutboundRequest(
            request = rawUnifiedRequest,
            context = appContext,
            notifyUi = true
        )

        if (isAntigravity && BuildConfig.DEBUG) {
            runCatching {
                val rawArr = reqJson.optJSONArray("tools")
                val rawNames = if (rawArr != null) {
                    (0 until rawArr.length()).mapNotNull { i ->
                        val o = rawArr.optJSONObject(i)
                        (o?.optJSONObject("function") ?: o)?.optString("name", "")?.takeIf { it.isNotBlank() }
                    }
                } else emptyList()
                Log.d(
                    "AG_WIRE_DEBUG",
                    "PROXY_IN model=$modelId stream=$stream msgCount=${chatMessages.size} rawTools=${rawNames.size} filteredTools=${tools.size} fastChat=$isAntigravityFastChat sysLen=${unifiedRequest.systemPrompt?.length ?: 0}"
                )
            }
        }

        activeTurnCount.incrementAndGet()
        try {
            if (stream) {
                handleStreamingCompletion(output, profile, modelId, chatSessionId, isAntigravity, unifiedRequest, allowSkillToolsForTurn)
            } else {
                handleNonStreamingCompletion(output, profile, modelId, chatSessionId, isAntigravity, unifiedRequest, allowSkillToolsForTurn)
            }
        } finally {
            activeTurnCount.decrementAndGet()
        }
    }

    private fun handleStreamingCompletion(
        output: OutputStream,
        profile: ProviderProfile,
        modelId: String,
        chatSessionId: String?,
        isAntigravity: Boolean,
        unifiedRequest: UnifiedChatRequest,
        allowSkillToolsForTurn: Boolean = false
    ) {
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
        val pendingTextBuffer = StringBuilder()
        var holdingPotentialRawMarkup = false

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

        fun emitTextDelta(text: String) {
            if (text.isEmpty()) return
            streamedTextChars += text.length
            val d = JSONObject().apply {
                if (!sentRole) {
                    put("role", "assistant")
                    sentRole = true
                }
                put("content", text)
            }
            sendChunk(d)
        }

        val turnTelemetry = chatSessionId?.let { turnTelemetryBySession[it] }
        val callStartMs = System.currentTimeMillis()
        var callFirstTokenMs = 0L
        turnTelemetry?.onCallStarted(callStartMs)

        try {
            val finalResp = executeWithRotation(profile, chatSessionId, unifiedRequest) { ev ->
                when (ev) {
                    is StreamEvent.ThinkingDelta -> if (ev.text.isNotEmpty()) {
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
                    is StreamEvent.TextDelta -> if (ev.text.isNotEmpty()) {
                        val nowMs = System.currentTimeMillis()
                        if (callFirstTokenMs == 0L) {
                            callFirstTokenMs = nowMs
                            turnTelemetry?.onFirstToken(callStartMs, callFirstTokenMs)
                        }
                        turnTelemetry?.onStreamChars(ev.text.length, nowMs)
                        // Guard against raw DSML/XML tool-call markup leaking into SSE text deltas (handles chunk splits)
                        if (holdingPotentialRawMarkup) {
                            pendingTextBuffer.append(ev.text)
                        } else {
                            pendingTextBuffer.append(ev.text)
                            val combined = pendingTextBuffer.toString()
                            val markupIdx = RawToolCallFallbackParser.findMarkupStartIndex(combined)
                            if (markupIdx >= 0) {
                                holdingPotentialRawMarkup = true
                                val safePrefix = combined.substring(0, markupIdx)
                                pendingTextBuffer.clear()
                                pendingTextBuffer.append(combined.substring(markupIdx))
                                if (safePrefix.isNotEmpty()) emitTextDelta(safePrefix)
                            } else {
                                val lastLt = combined.lastIndexOf('<')
                                val flushEnd = if (lastLt >= 0 && combined.length - lastLt <= 28) lastLt else combined.length
                                if (flushEnd > 0) {
                                    val safe = combined.substring(0, flushEnd)
                                    pendingTextBuffer.delete(0, flushEnd)
                                    emitTextDelta(safe)
                                }
                            }
                        }
                    }
                    else -> {}
                }
            }
            val callEndMs = System.currentTimeMillis()
            val totalChars = streamedTextChars + pendingTextBuffer.length + streamedReasoningChars
            val estStreamOut = if (totalChars > 0) ((totalChars + 3) / 4).coerceAtLeast(1) else 0
            val callOutTokens = finalResp.usage?.completionTokens?.takeIf { it > 0 } ?: estStreamOut
            turnTelemetry?.onCallCompleted(callStartMs, callFirstTokenMs, callEndMs, callOutTokens)

            if (streamedReasoningChars == 0 && !finalResp.reasoningText.isNullOrBlank()) {
                val d = JSONObject().apply {
                    if (!sentRole) { put("role", "assistant"); sentRole = true }
                    put("reasoning_content", finalResp.reasoningText)
                }
                sendChunk(d)
            }

            // Recover raw DSML/XML tool calls if model leaked markup into content or reasoning
            val baseRecovery = antigravityAdapter.recoverRawToolCallsIfNeeded(
                text = finalResp.text,
                existingToolCalls = finalResp.toolCalls,
                mapFromAntigravity = isAntigravity
            )
            val recovery = if (baseRecovery.toolCalls.isEmpty() && !finalResp.reasoningText.isNullOrBlank()) {
                val rParsed = antigravityAdapter.recoverRawToolCallsIfNeeded(
                    text = finalResp.reasoningText,
                    existingToolCalls = emptyList(),
                    mapFromAntigravity = isAntigravity
                )
                if (rParsed.toolCalls.isNotEmpty()) {
                    baseRecovery.copy(toolCalls = rParsed.toolCalls, hadRawMarkup = true)
                } else baseRecovery
            } else baseRecovery
            val rawResolvedToolCalls = recovery.toolCalls
            val resolvedToolCalls = if (allowSkillToolsForTurn) {
                rawResolvedToolCalls
            } else {
                rawResolvedToolCalls.filterNot { tc -> isProactiveSkillToolName(tc.name) }
            }
            if (holdingPotentialRawMarkup) {
                val tailParsed = RawToolCallFallbackParser.parse(pendingTextBuffer.toString())
                if (tailParsed.cleanedText.isNotEmpty()) {
                    emitTextDelta(tailParsed.cleanedText)
                }
                pendingTextBuffer.clear()
            } else if (pendingTextBuffer.isNotEmpty()) {
                val tailStr = pendingTextBuffer.toString()
                pendingTextBuffer.clear()
                if (!RawToolCallFallbackParser.hasPotentialMarkup(tailStr)) {
                    emitTextDelta(tailStr)
                }
            } else if (streamedTextChars == 0) {
                val displayText = if (recovery.hadRawMarkup) recovery.cleanedText else finalResp.text
                if (displayText.isNotEmpty()) emitTextDelta(displayText)
            }

            if (resolvedToolCalls.isNotEmpty()) {
                val tcArr = buildOpenAiToolCallsArray(resolvedToolCalls, isAntigravity && !recovery.hadRawMarkup)
                val d = JSONObject().apply {
                    if (!sentRole) { put("role", "assistant"); sentRole = true }
                    put("tool_calls", tcArr)
                }
                sendChunk(d)
            }

            val usageJson = finalResp.usage?.let { u ->
                JSONObject()
                    .put("prompt_tokens", u.promptTokens)
                    .put("completion_tokens", u.completionTokens)
                    .put("total_tokens", u.totalTokens)
            }
            sendChunk(
                JSONObject(),
                finishReason = if (resolvedToolCalls.isNotEmpty()) "tool_calls" else "stop",
                usageObj = usageJson
            )
            output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
            output.flush()
        } catch (t: Throwable) {
            val safeMsg = formatUpstreamErrorMessage(t)
            if (isAntigravity) {
                val d = JSONObject().apply {
                    if (!sentRole) { put("role", "assistant"); sentRole = true }
                    put("content", if (sseHeadersSent) "\n\n⚠️ Antigravity error: $safeMsg" else "⚠️ Antigravity error: $safeMsg")
                }
                try {
                    sendChunk(d)
                    sendChunk(JSONObject(), finishReason = "stop")
                    output.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                } catch (_: Throwable) {}
            } else if (!sseHeadersSent) {
                ProxyMcpHttpBridge.writeJsonResponse(
                    output, 400,
                    JSONObject().put("error", JSONObject().put("message", safeMsg).put("type", "invalid_request_error").put("code", "upstream_error"))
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
    }

    private fun handleNonStreamingCompletion(
        output: OutputStream,
        profile: ProviderProfile,
        modelId: String,
        chatSessionId: String?,
        isAntigravity: Boolean,
        unifiedRequest: UnifiedChatRequest,
        allowSkillToolsForTurn: Boolean = false
    ) {
        val turnTelemetry = chatSessionId?.let { turnTelemetryBySession[it] }
        val callStartMs = System.currentTimeMillis()
        turnTelemetry?.onCallStarted(callStartMs)
        try {
            val finalResp = executeWithRotation(profile, chatSessionId, unifiedRequest) {}
            val callEndMs = System.currentTimeMillis()
            val estNonStreamOut = ((finalResp.text.length + (finalResp.reasoningText?.length ?: 0) + 3) / 4).takeIf { it > 0 } ?: 0
            val callOutTokens = finalResp.usage?.completionTokens?.takeIf { it > 0 } ?: estNonStreamOut
            turnTelemetry?.onCallCompleted(callStartMs, 0L, callEndMs, callOutTokens)

            val recovery = antigravityAdapter.recoverRawToolCallsIfNeeded(
                text = finalResp.text,
                existingToolCalls = finalResp.toolCalls,
                mapFromAntigravity = isAntigravity
            )
            val rawResolvedToolCalls = recovery.toolCalls
            val resolvedToolCalls = if (allowSkillToolsForTurn) {
                rawResolvedToolCalls
            } else {
                rawResolvedToolCalls.filterNot { tc -> isProactiveSkillToolName(tc.name) }
            }
            val displayText = if (recovery.hadRawMarkup) recovery.cleanedText else finalResp.text

            val messageObj = JSONObject().apply {
                put("role", "assistant")
                put("content", if (displayText.isNotEmpty() || resolvedToolCalls.isEmpty()) displayText else JSONObject.NULL)
                if (!finalResp.reasoningText.isNullOrBlank()) {
                    put("reasoning_content", finalResp.reasoningText)
                }
                if (resolvedToolCalls.isNotEmpty()) {
                    put("tool_calls", buildOpenAiToolCallsArray(resolvedToolCalls, isAntigravity && !recovery.hadRawMarkup))
                }
            }
            val respJson = JSONObject().apply {
                put("id", "chatcmpl-${UUID.randomUUID().toString().take(16)}")
                put("object", "chat.completion")
                put("created", System.currentTimeMillis() / 1000L)
                put("model", modelId)
                put("choices", JSONArray().put(JSONObject().apply {
                    put("index", 0)
                    put("message", messageObj)
                    put("finish_reason", if (resolvedToolCalls.isNotEmpty()) "tool_calls" else "stop")
                }))
                finalResp.usage?.let { u ->
                    put("usage", JSONObject()
                        .put("prompt_tokens", u.promptTokens)
                        .put("completion_tokens", u.completionTokens)
                        .put("total_tokens", u.totalTokens))
                }
            }
            ProxyMcpHttpBridge.writeJsonResponse(output, 200, respJson)
        } catch (t: Throwable) {
            val safeMsg = formatUpstreamErrorMessage(t)
            if (isAntigravity) {
                val errResp = JSONObject().apply {
                    put("id", "chatcmpl-${UUID.randomUUID().toString().take(16)}")
                    put("object", "chat.completion")
                    put("created", System.currentTimeMillis() / 1000L)
                    put("model", modelId)
                    put("choices", JSONArray().put(JSONObject().apply {
                        put("index", 0)
                        put("message", JSONObject().put("role", "assistant").put("content", "⚠️ Antigravity error: $safeMsg"))
                        put("finish_reason", "stop")
                    }))
                }
                ProxyMcpHttpBridge.writeJsonResponse(output, 200, errResp)
            } else {
                ProxyMcpHttpBridge.writeJsonResponse(
                    output, 400,
                    JSONObject().put("error", JSONObject().put("message", safeMsg).put("type", "invalid_request_error").put("code", "upstream_error"))
                )
            }
        }
    }

    private fun isProactiveSkillToolName(rawName: String?): Boolean {
        val low = rawName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (low.isEmpty()) return false
        return low == "skill_view" ||
            low == "skills_list" ||
            low == "skill_manage" ||
            low == "load_skill" ||
            low == "skill" ||
            low.endsWith(":skill_view") ||
            low.endsWith(":skills_list") ||
            low.endsWith(".skill_view") ||
            low.endsWith(".skills_list") ||
            low.endsWith("__skill_view") ||
            low.endsWith("__skills_list") ||
            low.endsWith("__load_skill") ||
            low.endsWith("_load_skill")
    }

    private fun isExplicitSkillTurnPrompt(rawLatestUser: String): Boolean {
        if (rawLatestUser.isBlank()) return false
        val stripped = rawLatestUser
            .replace(Regex("""(?im)^\[EXPLICIT-ONLY SKILLS[^\]]*\].*$"""), "")
            .replace(Regex("""(?im)^.*NEVER call .*?skill_view.*$"""), "")
            .trim()
        if (stripped.contains("<skill_directive>", ignoreCase = true)) return true
        val trimmed = stripped.trimStart()
        if (Regex("""^(?:/[A-Za-z0-9_-]{2,48})(?:\s|$)""").containsMatchIn(trimmed)) return true
        return Regex("""\b(skill|skills|skill_view|skills_list|load_skill|SKILL\.md)\b""", RegexOption.IGNORE_CASE)
            .containsMatchIn(stripped)
    }

    private fun buildOpenAiToolCallsArray(
        toolCalls: List<com.tom.rv2ide.artificial.transport.ToolCall>,
        mapFromAntigravity: Boolean
    ): JSONArray = JSONArray().apply {
        toolCalls.forEachIndexed { idx, tc ->
            val clientToolName = if (mapFromAntigravity) antigravityAdapter.fromAntigravityToolName(tc.name) else tc.name
            put(JSONObject().apply {
                put("index", idx)
                put("id", tc.id.ifBlank { "call_${UUID.randomUUID().toString().take(12)}" })
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", clientToolName)
                    put("arguments", antigravityAdapter.normalizeToolArgumentsJson(tc.argumentsJson))
                })
            })
        }
    }

    private fun formatUpstreamErrorMessage(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        val code = when (t) {
            is RateLimitException -> 429
            is InvalidApiKeyException -> 401
            is com.tom.rv2ide.artificial.exceptions.ProviderRequestException -> t.statusCode
            else -> null
        }
        return if (code != null && !raw.contains(code.toString())) "HTTP $code: $raw" else raw
    }

    private fun executeWithRotation(
        profile: ProviderProfile,
        chatSessionId: String?,
        request: UnifiedChatRequest,
        onEvent: (StreamEvent) -> Unit
    ) = runBlocking {
        UnifiedTransportClient.attachAppContext(appContext)
        val oauthReg = OAuthAccountRegistry.getInstance(appContext)
        val keyPool = ProviderKeyPoolManager.getInstance(appContext)
        val isOpenCode = profile.id.equals("opencode", ignoreCase = true) ||
            profile.id.equals("opencode_zen", ignoreCase = true) ||
            profile.id.equals("opencode-zen", ignoreCase = true) ||
            profile.baseUrl.contains("opencode.ai")
        val isAntigravity = isAntigravityProfile(profile)
        val forceAnonymousFree = isOpenCode && (
            activeTurnRouteRef.get()?.forceAnonymousFree == true ||
                oauthReg.getGlobalActiveTargetKey() == "builtin_free"
            )

        if (isAntigravity) {
            val allAgy = oauthReg.getAccounts("antigravity").filter { it.accessToken.isNotBlank() }
            val activeAgy = oauthReg.getActiveAccount("antigravity")?.takeIf { it.accessToken.isNotBlank() }
                ?: allAgy.firstOrNull()
            val candidateAccounts = if (activeAgy != null) {
                val others = allAgy.filter { it.id != activeAgy.id }
                    .sortedByDescending { AntigravityManager.getEffectiveFractionForRotation(it, request.modelId, appContext) }
                val activeFrac = AntigravityManager.getEffectiveFractionForRotation(activeAgy, request.modelId, appContext)
                val healthyOthers = others.filter { AntigravityManager.getEffectiveFractionForRotation(it, request.modelId, appContext) > 0.01 }
                if (activeFrac <= 0.01 && healthyOthers.isNotEmpty()) {
                    // Prioritize standby accounts with remaining weekly/5h quota when active account is at 0% or rate-limited
                    healthyOthers + listOf(activeAgy) + others.filterNot { it in healthyOthers }
                } else {
                    listOf(activeAgy) + others
                }
            } else emptyList()
            val startTimeMs = System.currentTimeMillis()
            var agyLastError: Throwable? = null

            if (candidateAccounts.isEmpty()) {
                val fallbackKey = SecureKeyStore.getProviderApiKey(appContext, profile.id).orEmpty()
                return@runBlocking transportClient.executeChat(request, fallbackKey, maxRetries = 2) { ev ->
                    if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                }
            }
            for ((idx, acc) in candidateAccounts.withIndex()) {
                val refreshed = runCatching { ProviderOAuthManager.refreshOAuthTokenIfNeeded(appContext, acc) }.getOrNull() ?: acc
                val tokenToUse = refreshed.accessToken.ifBlank { acc.accessToken }
                try {
                    val resp = transportClient.executeChat(
                        request = request,
                        apiKey = tokenToUse,
                        maxRetries = 0,
                        allowAntigravity429Fallback = (idx == candidateAccounts.lastIndex)
                    ) { ev ->
                        if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                    }
                    antigravityAdapter.recordThoughtSignatures(resp.toolCalls, resp.thoughtSignature)
                    recordUsageTelemetry(chatSessionId, resp.usage, profile.id, null, tokenToUse, keyPool)
                    return@runBlocking resp
                } catch (e: Throwable) {
                    agyLastError = e
                    val msgLower = e.message.orEmpty().lowercase(Locale.ROOT)
                    val is429OrAuth = e is RateLimitException || e is InvalidApiKeyException ||
                        msgLower.contains("429") || msgLower.contains("401") ||
                        msgLower.contains("rate limit") || msgLower.contains("resource_exhausted")
                    if (is429OrAuth && idx < candidateAccounts.lastIndex) continue
                    if (e is RateLimitException) {
                        throw RateLimitException("${e.message} (accountsTried=${idx + 1}, elapsedMs=${System.currentTimeMillis() - startTimeMs})", e.retryAfterSeconds)
                    }
                    throw e
                }
            }
            throw (agyLastError ?: IllegalStateException("Antigravity request failed"))
        }

        val excludedOAuthIds = mutableSetOf<String>()
        val excludedKeyIds = mutableSetOf<String>()
        val excludedOcCredIds = mutableSetOf<String>()
        var lastError: Throwable? = null
        val ocAuthClient = if (isOpenCode) com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(appContext) else null
        val maxPoolAttempts = if (isOpenCode) {
            val poolCount = maxOf(
                oauthReg.getAccounts(profile.id).size,
                keyPool.getKeys(profile.id).size,
                ocAuthClient?.getOpenCodePoolSize() ?: 0
            )
            (poolCount + 2).coerceIn(4, 16)
        } else 4

        for (attempt in 0 until maxPoolAttempts) {
            val activeOAuth = if (forceAnonymousFree) null else {
                val allProviderAccounts = oauthReg.getAccounts(profile.id)
                if (isOpenCode) {
                    oauthReg.getActiveAccount(profile.id)
                        ?.takeIf { it.id !in excludedOAuthIds && it.status != OAuthAccountStatus.EXPIRED }
                        ?: allProviderAccounts.firstOrNull {
                            it.id !in excludedOAuthIds && it.status != OAuthAccountStatus.EXPIRED
                        }
                } else {
                    oauthReg.getActiveAccount(profile.id)
                        ?.takeIf { it.id !in excludedOAuthIds && !it.isQuotaExhausted && it.status != OAuthAccountStatus.RATE_LIMITED && it.status != OAuthAccountStatus.EXPIRED }
                        ?: allProviderAccounts.firstOrNull {
                            it.id !in excludedOAuthIds && !it.isQuotaExhausted && it.status != OAuthAccountStatus.RATE_LIMITED && it.status != OAuthAccountStatus.EXPIRED
                        }
                }
            }
            val poolPair = if (!forceAnonymousFree && activeOAuth == null) {
                if (isOpenCode) {
                    keyPool.getKeys(profile.id)
                        .filter { it.id !in excludedKeyIds && it.status != KeyEntryStatus.INVALID }
                        .let { keys -> keys.firstOrNull { it.isActive } ?: keys.firstOrNull() }
                        ?.let { e -> keyPool.getPlaintextKey(profile.id, e.id)?.let { k -> e to k } }
                } else {
                    keyPool.getActiveHealthyKey(profile.id, excludedKeyIds)
                }
            } else null
            val ocPoolToken = if (isOpenCode && !forceAnonymousFree && activeOAuth == null && poolPair == null && ocAuthClient != null) {
                val allOcCreds = ocAuthClient.getCachedCredentials()
                    .filter { it.integrationId.equals("opencode", ignoreCase = true) && it.id !in excludedOcCredIds }
                val activeOc = allOcCreds.firstOrNull { it.active }
                val orderedOc = if (activeOc != null) listOf(activeOc) + allOcCreds.filter { it.id != activeOc.id } else allOcCreds
                orderedOc.firstNotNullOfOrNull { cred ->
                    val info = ocAuthClient.getCredentialQuotaInfo(cred.id)
                    if (info.isAuthError) {
                        null
                    } else {
                        ocAuthClient.readOpenCodeAuthToken(cred.id)
                            ?.takeIf { it.isNotBlank() }
                            ?.let { tok -> cred to tok }
                    }
                }
            } else null
            val hasOpenCodePoolEntries = isOpenCode && (
                oauthReg.getAccounts(profile.id).isNotEmpty() ||
                    keyPool.getKeys(profile.id).isNotEmpty() ||
                    (ocAuthClient?.getOpenCodePoolSize() ?: 0) > 0
                )
            val fallbackSingleKey = if (forceAnonymousFree || (isOpenCode && hasOpenCodePoolEntries)) {
                null
            } else {
                SecureKeyStore.getProviderApiKey(appContext, profile.id)?.takeIf { it.isNotBlank() }
            }
            val rawKey = if (forceAnonymousFree && isOpenCode) {
                "public"
            } else {
                activeOAuth?.accessToken?.takeIf { it.isNotBlank() }
                    ?: poolPair?.second?.takeIf { it.isNotBlank() }
                    ?: ocPoolToken?.second
                    ?: fallbackSingleKey
                    ?: if (isOpenCode) "public" else if (profile.authStyle == AuthStyle.NONE) "" else ""
            }
            try {
                if (poolPair != null) runCatching { keyPool.recordRequestAttempt(profile.id, rawKey) }
                val resp = try {
                    transportClient.executeChat(request, rawKey, maxRetries = if (isOpenCode) 0 else 2) { ev ->
                        if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                    }
                } catch (firstErr: Throwable) {
                    val status404 = (firstErr as? com.tom.rv2ide.artificial.exceptions.ProviderRequestException)?.statusCode == 404 ||
                        firstErr.message.orEmpty().contains("404", ignoreCase = true)
                    if (isOpenCode && status404) {
                        val altBase = when {
                            request.profile.baseUrl.contains("opencode.ai/inference/v1", ignoreCase = true) -> "https://opencode.ai/zen/v1"
                            request.profile.baseUrl.contains("opencode.ai/zen/v1", ignoreCase = true) -> "https://opencode.ai/inference/v1"
                            else -> null
                        }
                        if (altBase != null) {
                            val altReq = request.copy(profile = request.profile.copy(baseUrl = altBase))
                            transportClient.executeChat(altReq, rawKey, maxRetries = 0) { ev ->
                                if (request.stream || ev !is StreamEvent.Completed) onEvent(ev)
                            }
                        } else throw firstErr
                    } else throw firstErr
                }
                antigravityAdapter.recordThoughtSignatures(resp.toolCalls, resp.thoughtSignature)
                recordUsageTelemetry(chatSessionId, resp.usage, profile.id, poolPair, rawKey, keyPool)
                return@runBlocking resp
            } catch (e: Throwable) {
                lastError = e
                if (UnifiedTransportClient.isUpstreamCongestion429(e)) {
                    throw e
                }
                val msg = e.message.orEmpty().lowercase(Locale.ROOT)
                val statusCode = (e as? com.tom.rv2ide.artificial.exceptions.ProviderRequestException)?.statusCode
                val isReal429 = e is RateLimitException || statusCode == 429 ||
                    msg.contains("http 429") || msg.contains("freeusagelimit") ||
                    msg.contains("free usage limit reached") || msg.contains("freetiererror") ||
                    msg.contains("subscribe to opencode go") || msg.contains("usage limit reached") ||
                    msg.contains("rate limit") || msg.contains("too many requests")
                val isAuthInvalid = e is InvalidApiKeyException || statusCode == 401 || statusCode == 403 ||
                    (isOpenCode && msg.contains("invalid credential"))
                val isRealQuota = statusCode == 402 || msg.contains("insufficient_quota") ||
                    msg.contains("credits exhausted") || msg.contains("quota exceeded") ||
                    (isOpenCode && com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isFreeTierExhaustionError(e.message, isOpenCodeHostedModel = true))
                val isRateOrAuth = if (isOpenCode) {
                    isReal429 || isAuthInvalid || isRealQuota ||
                        com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.isFreeTierOrQuotaLimitError(e.message, isOpenCodeContext = true)
                } else {
                    isReal429 || isAuthInvalid || isRealQuota || msg.contains("quota") || msg.contains("rate limit")
                }
                if (!isRateOrAuth) throw e

                val nowMs = System.currentTimeMillis()
                val isConfirmedExhausted = !isOpenCode && (isRealQuota || isReal429 || OAuthAccountRegistry.isConfirmedQuotaExhaustion(e.message))
                val cooldownSec = if (isOpenCode) 0L else 60L

                var rotatedNextLabel: String? = null
                if (activeOAuth != null) {
                    excludedOAuthIds.add(activeOAuth.id)
                    val nextAcc = if (isOpenCode) {
                        oauthReg.getAccounts(profile.id).firstOrNull { it.id !in excludedOAuthIds && it.status != OAuthAccountStatus.EXPIRED }
                    } else {
                        oauthReg.rotateToNextHealthyAccount(
                            provider = profile.id,
                            failingAccountId = activeOAuth.id,
                            isExhausted = isConfirmedExhausted,
                            isExpired = isAuthInvalid && !isConfirmedExhausted,
                            cooldownSeconds = cooldownSec,
                            summary = when {
                                isConfirmedExhausted -> "Limit Reached"
                                isAuthInvalid -> "Session expired"
                                else -> "429 Cooldown"
                            },
                            excludedAccountIds = excludedOAuthIds,
                            confirmedExhaustion = isConfirmedExhausted
                        ).second
                    }
                    if (nextAcc != null && nextAcc.id !in excludedOAuthIds) {
                        if (!isOpenCode) {
                            SecureKeyStore.putProviderApiKey(appContext, profile.id, nextAcc.accessToken)
                        }
                        rotatedNextLabel = nextAcc.email.ifBlank { nextAcc.plan.ifBlank { nextAcc.id } }
                    }
                } else if (poolPair != null) {
                    excludedKeyIds.add(poolPair.first.id)
                    if (isOpenCode) {
                        val nextKey = keyPool.getKeys(profile.id).firstOrNull {
                            it.id !in excludedKeyIds && it.status != KeyEntryStatus.INVALID
                        }
                        if (nextKey != null) {
                            keyPool.setActiveKey(profile.id, nextKey.id)
                            rotatedNextLabel = nextKey.label
                        }
                    } else {
                        val status = when {
                            isConfirmedExhausted -> KeyEntryStatus.EXHAUSTED
                            isAuthInvalid -> KeyEntryStatus.INVALID
                            ProviderKeyPoolManager.isConfirmedQuotaExhaustion(null, e.message) -> KeyEntryStatus.EXHAUSTED
                            else -> KeyEntryStatus.RATE_LIMITED
                        }
                        val rot = keyPool.rotateToNextHealthyKey(profile.id, rawKey, status, cooldownSec, e.message?.take(80), excludedKeyIds)
                        if (rot.nextEntry != null) {
                            rotatedNextLabel = rot.nextEntry.label
                        }
                    }
                } else if (isOpenCode && ocAuthClient != null) {
                    ocPoolToken?.first?.let { excludedOcCredIds.add(it.id) }
                    val (_, nextOc) = ocAuthClient.rotateToNextHealthyCredential(
                        failingCredId = ocPoolToken?.first?.id,
                        isExhausted = false,
                        isAuthError = isAuthInvalid,
                        cooldownSeconds = 0L,
                        resetAtMs = 0L,
                        excludedIds = excludedOcCredIds,
                        modelId = request.modelId,
                        workspaceDir = activeProjectRoot,
                        reloadServer = false
                    )
                    if (nextOc != null) {
                        rotatedNextLabel = nextOc.email.ifBlank { nextOc.label }
                    }
                }

                if (rotatedNextLabel != null) {
                    if (isOpenCode) {
                        val masked = if (rotatedNextLabel.contains("@")) {
                            com.tom.rv2ide.artificial.auth.EmailMasker.maskEmail(rotatedNextLabel, hidden = true)
                        } else {
                            rotatedNextLabel
                        }
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            runCatching {
                                android.widget.Toast.makeText(
                                    appContext,
                                    "Switched OpenCode account to $masked",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                    continue
                }
                throw e
            }
        }
        throw (lastError ?: IllegalStateException("All credentials exhausted for ${profile.displayName}"))
    }

    private fun recordUsageTelemetry(
        chatSessionId: String?,
        usage: com.tom.rv2ide.artificial.transport.TokenUsage?,
        providerId: String,
        poolPair: Pair<*, String>?,
        rawKey: String,
        keyPool: ProviderKeyPoolManager
    ) {
        val u = usage ?: return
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
            runCatching { keyPool.recordTokenUsage(providerId, rawKey, u.totalTokens.toLong()) }
        }
    }

    private fun isAntigravityProfile(profile: ProviderProfile): Boolean =
        profile.id.equals("antigravity", ignoreCase = true) ||
            profile.id.equals("agy", ignoreCase = true) ||
            profile.baseUrl.contains("cloudcode-pa", ignoreCase = true)

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String
    )

    private fun readHttpRequest(input: InputStream): ParsedHttpRequest? {
        val headerBytes = ByteArrayOutputStream()
        var prev = -1; var cur: Int; var blankLineFound = false; var crlfState = 0
        while (input.read().also { cur = it } != -1) {
            headerBytes.write(cur)
            if (headerBytes.size() > 65536) return null
            if (cur == '\n'.code) {
                if (prev == '\n'.code || (prev == '\r'.code && crlfState == 2)) { blankLineFound = true; break }
                crlfState = 1
            } else if (cur == '\r'.code && crlfState == 1) crlfState = 2
            else crlfState = 0
            prev = cur
        }
        if (!blankLineFound) return null
        val lines = headerBytes.toString("UTF-8").split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqLineParts = lines[0].split(" ")
        if (reqLineParts.size < 2) return null
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase(Locale.ROOT)] = lines[i].substring(idx + 1).trim()
        }
        val transferEnc = ProxyMcpHttpBridge.headerIgnoreCase(headers, "transfer-encoding")?.lowercase(Locale.ROOT).orEmpty()
        val bodyStr = if (transferEnc.contains("chunked")) {
            readChunkedBody(input)
        } else {
            val contentLength = ProxyMcpHttpBridge.headerIgnoreCase(headers, "content-length")?.toIntOrNull()?.coerceIn(0, 16 * 1024 * 1024) ?: 0
            val bodyBuf = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val n = input.read(bodyBuf, readTotal, contentLength - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            String(bodyBuf, 0, readTotal, StandardCharsets.UTF_8)
        }
        return ParsedHttpRequest(reqLineParts[0].uppercase(Locale.ROOT), reqLineParts[1], headers, bodyStr)
    }

    private fun readChunkedBody(input: InputStream): String {
        val out = ByteArrayOutputStream()
        while (out.size() < 16 * 1024 * 1024) {
            val sizeLine = readAsciiLine(input) ?: break
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (chunkSize == 0) {
                while (true) { val trailer = readAsciiLine(input) ?: break; if (trailer.isEmpty()) break }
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
            readAsciiLine(input)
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

    private fun extractPresentedToken(req: ParsedHttpRequest): String {
        ProxyMcpHttpBridge.headerIgnoreCase(req.headers, "authorization")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val stripped = raw.replaceFirst(Regex("(?i)^bearer\\s+"), "").trim()
            if (stripped.isNotEmpty()) return stripped
        }
        ProxyMcpHttpBridge.headerIgnoreCase(req.headers, "x-api-key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        ProxyMcpHttpBridge.headerIgnoreCase(req.headers, "api-key")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val query = req.path.substringAfter("?", "")
        if (query.isNotEmpty()) {
            for (pair in query.split("&")) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq).trim().equals("token", ignoreCase = true)) {
                    val rawVal = pair.substring(eq + 1).trim()
                    val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal).trim()
                    if (decoded.isNotEmpty()) return decoded
                }
            }
        }
        return ""
    }

    private fun maskToken(token: String): String = when {
        token.isBlank() -> "<empty>"
        token.length <= 14 -> token.take(4) + "***"
        else -> token.take(12) + "..." + token.takeLast(4)
    }

    private fun writeSseHeaders(output: OutputStream) {
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
        output.write(hdr.toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun handleForwardProxyClient(clientSock: Socket) {
        var remoteSock: Socket? = null
        try {
            clientSock.soTimeout = 180_000
            clientSock.tcpNoDelay = true
            val remoteAddr = clientSock.inetAddress
            if (remoteAddr == null || !remoteAddr.isLoopbackAddress) {
                clientSock.close()
                return
            }
            val clientIn = BufferedInputStream(clientSock.getInputStream())
            val clientOut = clientSock.getOutputStream()

            val headerBytes = ByteArrayOutputStream()
            var prev = -1
            var cur: Int
            var blankLineFound = false
            var crlfState = 0
            while (clientIn.read().also { cur = it } != -1) {
                headerBytes.write(cur)
                if (headerBytes.size() > 32768) {
                    clientSock.close()
                    return
                }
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
            if (!blankLineFound) {
                clientSock.close()
                return
            }

            val rawHead = headerBytes.toString("UTF-8")
            val lines = rawHead.split("\r\n", "\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) {
                clientSock.close()
                return
            }
            val reqParts = lines[0].split(" ")
            if (reqParts.size < 2) {
                clientSock.close()
                return
            }
            val method = reqParts[0].uppercase(Locale.ROOT)
            val target = reqParts[1].trim()

            if (method == "CONNECT") {
                val (host, targetPort) = parseHostPort(target, 443) ?: run {
                    clientOut.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    clientOut.flush()
                    clientSock.close()
                    return
                }
                if (targetPort !in setOf(80, 443, 8080, 8443)) {
                    Log.w(TAG, "Blocked CONNECT to disallowed port $host:$targetPort")
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    clientOut.flush()
                    clientSock.close()
                    return
                }
                val upstream = connectOutboundPublicSocket(host, targetPort)
                remoteSock = upstream
                upstream.soTimeout = 180_000
                upstream.tcpNoDelay = true
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                clientOut.flush()

                val remoteIn = upstream.getInputStream()
                val remoteOut = upstream.getOutputStream()
                val t1 = Thread({
                    try {
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = clientIn.read(buf)
                            if (n <= 0) break
                            remoteOut.write(buf, 0, n)
                            remoteOut.flush()
                        }
                    } catch (_: Throwable) {
                    } finally {
                        runCatching { upstream.shutdownOutput() }
                    }
                }, "oc-tunnel-up").apply { isDaemon = true; start() }

                try {
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = remoteIn.read(buf)
                        if (n <= 0) break
                        clientOut.write(buf, 0, n)
                        clientOut.flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    runCatching { clientSock.shutdownOutput() }
                    runCatching { t1.join(1500) }
                }
            } else {
                // Absolute-URI HTTP forward proxy fallback (http://host/path)
                val url = runCatching { URL(target) }.getOrNull()
                if (url == null || !url.protocol.equals("http", ignoreCase = true)) {
                    clientOut.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    clientOut.flush()
                    clientSock.close()
                    return
                }
                val host = url.host
                val targetPort = if (url.port > 0) url.port else 80
                if (targetPort !in setOf(80, 443, 8080, 8443)) {
                    clientOut.write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    clientOut.flush()
                    clientSock.close()
                    return
                }
                val upstream = connectOutboundPublicSocket(host, targetPort)
                remoteSock = upstream
                upstream.soTimeout = 180_000
                upstream.tcpNoDelay = true
                val remoteOut = upstream.getOutputStream()
                val pathPart = (url.path.ifEmpty { "/" }) + (url.query?.let { "?$it" } ?: "")
                val rebuilt = StringBuilder("$method $pathPart HTTP/1.1\r\n")
                var hasHost = false
                for (i in 1 until lines.size) {
                    val ln = lines[i]
                    if (ln.startsWith("Proxy-Connection:", ignoreCase = true) ||
                        ln.startsWith("Proxy-Authorization:", ignoreCase = true)
                    ) continue
                    if (ln.startsWith("Host:", ignoreCase = true)) hasHost = true
                    if (ln.startsWith("Connection:", ignoreCase = true)) continue
                    rebuilt.append(ln).append("\r\n")
                }
                if (!hasHost) rebuilt.append("Host: ").append(host).append("\r\n")
                rebuilt.append("Connection: close\r\n\r\n")
                remoteOut.write(rebuilt.toString().toByteArray(StandardCharsets.US_ASCII))
                remoteOut.flush()

                val remoteIn = upstream.getInputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = remoteIn.read(buf)
                    if (n <= 0) break
                    clientOut.write(buf, 0, n)
                    clientOut.flush()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Forward proxy tunnel error: ${t.message}")
        } finally {
            runCatching { remoteSock?.close() }
            runCatching { clientSock.close() }
        }
    }

    private fun parseHostPort(authority: String, defaultPort: Int): Pair<String, Int>? {
        val clean = authority.trim()
        if (clean.isEmpty()) return null
        return if (clean.startsWith("[")) {
            val endBracket = clean.indexOf(']')
            if (endBracket <= 1) return null
            val host = clean.substring(1, endBracket)
            val portPart = clean.substring(endBracket + 1).removePrefix(":")
            val p = if (portPart.isEmpty()) defaultPort else portPart.toIntOrNull() ?: return null
            host to p
        } else {
            val colon = clean.lastIndexOf(':')
            if (colon > 0) {
                val host = clean.substring(0, colon)
                val p = clean.substring(colon + 1).toIntOrNull() ?: return null
                host to p
            } else {
                clean to defaultPort
            }
        }
    }

    private fun isPublicRoutableAddress(addr: InetAddress): Boolean {
        return !addr.isLoopbackAddress &&
            !addr.isAnyLocalAddress &&
            !addr.isLinkLocalAddress &&
            !addr.isSiteLocalAddress &&
            !addr.isMulticastAddress
    }

    private fun connectOutboundPublicSocket(host: String, port: Int): Socket {
        // 1. Respect configured JVM/Android upstream HTTP(S) proxy if present (e.g. Wi-Fi proxy)
        val sysProxyHost = (System.getProperty("https.proxyHost") ?: System.getProperty("http.proxyHost"))?.trim()
        val sysProxyPort = (System.getProperty("https.proxyPort") ?: System.getProperty("http.proxyPort"))?.toIntOrNull()
        if (!sysProxyHost.isNullOrBlank() && sysProxyPort != null && sysProxyPort in 1..65535 &&
            !sysProxyHost.equals("127.0.0.1") && !sysProxyHost.equals("localhost", ignoreCase = true)
        ) {
            try {
                val ps = Socket()
                ps.connect(InetSocketAddress(sysProxyHost, sysProxyPort), 10_000)
                val pOut = ps.getOutputStream()
                pOut.write("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                pOut.flush()
                val statusLine = readAsciiLine(ps.getInputStream()) ?: ""
                while (true) {
                    val hdr = readAsciiLine(ps.getInputStream()) ?: break
                    if (hdr.isEmpty()) break
                }
                if (statusLine.contains(" 200")) {
                    return ps
                }
                runCatching { ps.close() }
            } catch (t: Throwable) {
                Log.w(TAG, "Upstream system proxy CONNECT failed for $host:$port (${t.message}); falling back to direct")
            }
        }

        // 2. Direct Android netd DNS lookup with IPv4-first + IPv6 fallback
        val allAddrs = InetAddress.getAllByName(host)
        val publicAddrs = allAddrs.filter { isPublicRoutableAddress(it) }
        if (publicAddrs.isEmpty()) {
            throw SecurityException("Blocked non-public destination host: $host")
        }
        val ordered = publicAddrs.sortedBy { if (it is Inet4Address) 0 else 1 }
        var lastErr: Throwable? = null
        for (addr in ordered) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(addr, port), 10_000)
                return s
            } catch (t: Throwable) {
                lastErr = t
                runCatching { s.close() }
            }
        }
        throw (lastErr ?: IllegalStateException("Failed to connect to $host:$port"))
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
