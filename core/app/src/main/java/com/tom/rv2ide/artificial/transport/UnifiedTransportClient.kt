package com.tom.rv2ide.artificial.transport

import com.tom.rv2ide.artificial.chat.ConversationCompactor
import com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException
import com.tom.rv2ide.artificial.exceptions.NetworkErrorException
import com.tom.rv2ide.artificial.exceptions.ProviderRequestException
import com.tom.rv2ide.artificial.exceptions.RateLimitException
import com.tom.rv2ide.artificial.exceptions.UnsupportedEndpointException
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.secrets.EndpointSecurityValidator
import com.tom.rv2ide.artificial.secrets.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class TransportCancellationToken {
    private val cancelled = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    fun isCancelled(): Boolean = cancelled.get()

    fun attachCall(call: Call) {
        activeCall.set(call)
        if (cancelled.get()) {
            call.cancel()
        }
    }

    fun cancel() {
        if (cancelled.compareAndSet(false, true)) {
            activeCall.getAndSet(null)?.cancel()
        }
    }
}

open class UnifiedTransportClient(
    private val baseHttpClient: OkHttpClient = defaultHttpClient(),
    private val callerTag: String = "CURSED"
) {

    private val adapters: List<ProtocolAdapter> = listOf(
        OpenAICompatibleAdapter(),
        AnthropicMessagesAdapter(),
        OllamaNativeAdapter(),
        GeminiNativeAdapter()
    )

    fun adapterFor(protocol: ApiProtocol): ProtocolAdapter {
        return adapters.firstOrNull { protocol in it.supportedProtocols }
            ?: adapters.first()
    }

    open suspend fun executeChat(
        request: UnifiedChatRequest,
        apiKey: String?,
        cancellationToken: TransportCancellationToken = TransportCancellationToken(),
        maxRetries: Int = 2,
        allowAntigravity429Fallback: Boolean = true,
        onEvent: (StreamEvent) -> Unit = {}
    ): UnifiedChatResponse = withContext(Dispatchers.IO) {
        val isAntigravity = request.profile.id.equals("antigravity", ignoreCase = true) ||
                request.profile.id.equals("agy", ignoreCase = true) ||
                request.profile.baseUrl.contains("cloudcode-pa")

        if (isAntigravity) {
            return@withContext antigravityCallMutex.withLock {
                val nowMs = System.currentTimeMillis()
                val elapsed = nowMs - lastAntigravityCallEndMs
                if (lastAntigravityCallEndMs > 0L && elapsed in 0L until 350L) {
                    delay(350L - elapsed)
                }
                try {
                    executeChatInternal(request, apiKey, cancellationToken, maxRetries, allowAntigravity429Fallback, onEvent)
                } finally {
                    lastAntigravityCallEndMs = System.currentTimeMillis()
                }
            }
        }
        return@withContext executeChatInternal(request, apiKey, cancellationToken, maxRetries, allowAntigravity429Fallback, onEvent)
    }

    private suspend fun executeChatInternal(
        request: UnifiedChatRequest,
        apiKey: String?,
        cancellationToken: TransportCancellationToken,
        maxRetries: Int,
        allowAntigravity429Fallback: Boolean = true,
        onEvent: (StreamEvent) -> Unit
    ): UnifiedChatResponse = withContext(Dispatchers.IO) {
        val adapter = adapterFor(request.profile.protocol)
        val isAntigravity = request.profile.id.equals("antigravity", ignoreCase = true) ||
                request.profile.id.equals("agy", ignoreCase = true) ||
                request.profile.baseUrl.contains("cloudcode-pa")

        val normalizedRequest = if (isAntigravity) {
            com.tom.rv2ide.artificial.auth.AntigravityManager.normalizeAntigravityChatRequest(request, appContext)
        } else {
            request
        }

        var effectiveApiKey = apiKey
        if (isAntigravity) {
            try {
                val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance()
                val acc = (if (!effectiveApiKey.isNullOrBlank()) {
                    registry?.getAccounts("antigravity")?.firstOrNull { it.accessToken == effectiveApiKey }
                } else null) ?: registry?.getActiveAccount("antigravity")
                if (acc != null) {
                    if (acc.accessToken.isNotBlank()) {
                        effectiveApiKey = acc.accessToken
                    }
                    if (acc.refreshToken.isNotBlank()) {
                        val now = System.currentTimeMillis()
                        if (acc.expiresAt <= 0L || now >= (acc.expiresAt - 300_000L) || effectiveApiKey.isNullOrBlank()) {
                            val refreshed = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshAntigravityToken(acc.refreshToken)
                            if (refreshed != null) {
                                val newAccess = refreshed.first
                                val expiresIn = refreshed.second
                                val updatedAcc = acc.copy(
                                    accessToken = newAccess,
                                    expiresAt = now + (expiresIn * 1000L),
                                    isQuotaExhausted = false,
                                    quotaExhaustedAt = 0L
                                )
                                registry?.saveAccount(updatedAcc)
                                try {
                                    val ctx = com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, "antigravity", newAccess)
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, "google", newAccess)
                                } catch (_: Throwable) {}
                                effectiveApiKey = newAccess
                            }
                        }
                    }
                }
                if (!effectiveApiKey.isNullOrBlank()) {
                    val existingProj = com.tom.rv2ide.artificial.auth.AntigravityManager.getOrResolveProjectIdSync(effectiveApiKey)
                    if (existingProj == com.tom.rv2ide.artificial.auth.AntigravityManager.FALLBACK_PROJECT &&
                        !com.tom.rv2ide.artificial.auth.AntigravityManager.hasCachedProject(effectiveApiKey)
                    ) {
                        com.tom.rv2ide.artificial.auth.AntigravityManager.loadCodeAssist(effectiveApiKey)
                    }
                }
            } catch (_: Exception) {}
        } else {
            try {
                val ctx = com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(ctx)
                val acc = registry.getActiveAccount(request.profile.id)
                if (acc != null && (effectiveApiKey.isNullOrBlank() || effectiveApiKey == acc.accessToken)) {
                    val refreshed = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshOAuthTokenIfNeeded(ctx, acc)
                    if (refreshed != null && refreshed.accessToken.isNotBlank()) {
                        effectiveApiKey = refreshed.accessToken
                    }
                }
            } catch (_: Throwable) {}
        }

        val (redactedRequest, _) = com.tom.rv2ide.artificial.secrets.LocalSecretRedactor.redactOutboundRequest(
            request = normalizedRequest,
            context = appContext,
            notifyUi = true
        )

        var built = adapter.buildHttpRequest(redactedRequest, effectiveApiKey)
        var secrets = listOfNotNull(effectiveApiKey?.takeIf { it.isNotBlank() })

        EndpointSecurityValidator.validateEndpointUrl(
            urlString = built.url,
            allowCleartextHttp = normalizedRequest.profile.allowCleartextHttp
        )

        val timeoutSec = normalizedRequest.profile.timeoutSec.coerceIn(5, 600).toLong()
        val client = baseHttpClient.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        var attempt = 0
        var lastException: Throwable? = null

        while (attempt <= maxRetries) {
            coroutineContext.ensureActive()
            if (cancellationToken.isCancelled()) {
                throw CancellationException("AI request cancelled")
            }

            try {
                return@withContext executeSingleAttempt(
                    client = client,
                    adapter = adapter,
                    built = built,
                    request = normalizedRequest,
                    secrets = secrets,
                    allowAntigravity429Fallback = allowAntigravity429Fallback,
                    cancellationToken = cancellationToken,
                    onEvent = onEvent
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: RateLimitException) {
                lastException = e
                val waitSec = e.retryAfterSeconds
                val isOpenCodeReq = request.profile.id.equals("opencode", ignoreCase = true) ||
                    request.profile.baseUrl.contains("opencode.ai", ignoreCase = true)
                val isUpstreamCongestion = isUpstreamCongestion429(e)
                if (isUpstreamCongestion) {
                    if (attempt == 0 && maxRetries > 0) {
                        onEvent(StreamEvent.StatusUpdate("Upstream provider congested (HTTP 429) — retrying once in 1.5s..."))
                        delay(1_500L)
                        attempt++
                    } else {
                        throw RateLimitException(
                            "Upstream provider for ${request.modelId} is temporarily congested (HTTP 429). Your API keys are still healthy and NOT in cooldown — retry in a moment or switch to another model.",
                            retryAfterSeconds = null
                        )
                    }
                } else {
                    val effective429Max = if (isAntigravity) minOf(maxRetries, 1) else if (isOpenCodeReq) 0 else maxRetries
                    if (attempt < effective429Max && isAntigravity) {
                        // Cap same-account 429 retry to 1 short retry (<= 2s); do not waste seconds refreshing OAuth/loadCodeAssist on 429
                        val shortDelayMs = ((waitSec ?: 1L).coerceIn(1L, 2L)) * 1000L
                        onEvent(StreamEvent.StatusUpdate("Rate limit (HTTP 429) — retrying in ${shortDelayMs / 1000L}s..."))
                        delay(shortDelayMs)
                        attempt++
                    } else if (attempt < effective429Max && waitSec != null && waitSec in 1..4) {
                        onEvent(StreamEvent.StatusUpdate("Rate limit (HTTP 429) — retrying in ${waitSec}s..."))
                        delay(waitSec * 1000L)
                        attempt++
                    } else {
                        throw e
                    }
                }
            } catch (e: InvalidApiKeyException) {
                lastException = e
                if (attempt < maxRetries && isAntigravity) {
                    try {
                        val registry = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance()
                        val acc = (if (!effectiveApiKey.isNullOrBlank()) {
                            registry?.getAccounts("antigravity")?.firstOrNull { it.accessToken == effectiveApiKey }
                        } else null) ?: registry?.getActiveAccount("antigravity")

                        // 1. First attempt: Refresh OAuth access token if refresh token is available
                        val rf = acc?.refreshToken
                        if (!rf.isNullOrBlank()) {
                            val refreshed = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshAntigravityToken(rf)
                            if (refreshed != null) {
                                val newAccess = refreshed.first
                                val expiresIn = refreshed.second
                                val discovered = com.tom.rv2ide.artificial.auth.AntigravityManager.loadCodeAssist(newAccess)
                                val updatedAcc = acc.copy(
                                    accessToken = newAccess,
                                    expiresAt = System.currentTimeMillis() + (expiresIn * 1000L),
                                    projectId = discovered.first
                                )
                                registry?.saveAccount(updatedAcc)
                                try {
                                    val ctx = com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, "antigravity", newAccess)
                                    com.tom.rv2ide.artificial.secrets.SecureKeyStore.putProviderApiKey(ctx, "google", newAccess)
                                } catch (_: Throwable) {}
                                effectiveApiKey = newAccess
                                secrets = listOf(newAccess)
                                built = adapter.buildHttpRequest(normalizedRequest, newAccess)
                                attempt++
                                delay(1000L)
                                continue
                            }
                        }

                        // 2. Second attempt: Re-discover companion project with clean loadCodeAssist
                        val currentKey = acc?.accessToken?.takeIf { it.isNotBlank() } ?: effectiveApiKey
                        if (!currentKey.isNullOrBlank()) {
                            val discovered = com.tom.rv2ide.artificial.auth.AntigravityManager.loadCodeAssist(currentKey)
                            com.tom.rv2ide.artificial.auth.AntigravityManager.activeProjectId = discovered.first
                            acc?.let {
                                registry?.saveAccount(it.copy(projectId = discovered.first))
                            }
                            effectiveApiKey = currentKey
                            secrets = listOf(currentKey)
                            built = adapter.buildHttpRequest(normalizedRequest, currentKey)
                            attempt++
                            delay(1000L)
                            continue
                        }
                    } catch (_: Throwable) {}
                }
                throw e
            } catch (e: ProviderRequestException) {
                lastException = e
                // Never retry deterministic HTTP 400 / invalid-schema errors
                if (e.statusCode == 400 || isDeterministicInvalidSchemaError(e)) {
                    throw e
                }
                if (attempt < maxRetries && e.statusCode in listOf(502, 503, 504)) {
                    delay(500L * (attempt + 1))
                    attempt++
                } else {
                    throw e
                }
            } catch (e: NetworkErrorException) {
                lastException = e
                if (cancellationToken.isCancelled()) {
                    throw CancellationException("AI request cancelled")
                }
                if (attempt < maxRetries) {
                    delay(500L * (attempt + 1))
                    attempt++
                } else {
                    throw e
                }
            }
        }

        throw (lastException ?: NetworkErrorException("Request failed after retries"))
    }

    private fun executeSingleAttempt(
        client: OkHttpClient,
        adapter: ProtocolAdapter,
        built: BuiltHttpRequest,
        request: UnifiedChatRequest,
        secrets: List<String>,
        allowAntigravity429Fallback: Boolean = true,
        cancellationToken: TransportCancellationToken,
        onEvent: (StreamEvent) -> Unit
    ): UnifiedChatResponse {
        val startTime = System.currentTimeMillis()
        val jsonMediaType = "application/json; charset=utf-8".toMediaType()

        val isAntigravity = request.profile.id.equals("antigravity", ignoreCase = true) ||
                request.profile.id.equals("agy", ignoreCase = true) ||
                request.profile.baseUrl.contains("cloudcode-pa") ||
                built.url.contains("cloudcode-pa.googleapis.com")

        val targetUrls = if (isAntigravity) {
            listOf(
                "https://daily-cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse",
                "https://cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse"
            )
        } else {
            listOf(built.url)
        }

        var response: Response? = null
        var lastErrCode = 0
        var lastRetryAfter: String? = null
        var lastRateLimitRemaining: Long? = null
        var lastRateLimitReset: String? = null
        var lastRawErr = ""
        var lastTraceId: String? = null
        var lastTargetUrl = targetUrls.first()

        if (isAntigravity && com.tom.rv2ide.BuildConfig.DEBUG) {
            try {
                val hdrList = built.headers.entries
                    .filter { !it.key.equals("Authorization", ignoreCase = true) }
                    .joinToString(", ") { "${it.key}=${it.value}" }
                android.util.Log.d("AG_WIRE_DEBUG", "WIRE_HDR[$callerTag] tools=${request.tools.size} stream=${request.stream} hdrs=[$hdrList]")
                val bodyStr = built.bodyJson
                val chunkSize = 3200
                var offset = 0
                var part = 1
                while (offset < bodyStr.length) {
                    val end = minOf(offset + chunkSize, bodyStr.length)
                    android.util.Log.d("AG_WIRE_DEBUG", "WIRE_BODY[$callerTag] len=${bodyStr.length} p$part=${bodyStr.substring(offset, end)}")
                    offset = end
                    part++
                }
            } catch (_: Throwable) {}
        }

        for (targetUrl in targetUrls) {
            lastTargetUrl = targetUrl
            val reqBuilder = Request.Builder()
                .url(targetUrl)
                .headers(ProtocolAdapterHelper.toOkHttpHeaders(built.headers))
                .post(built.bodyJson.toRequestBody(jsonMediaType))
            val currentOkRequest = reqBuilder.build()

            val resp = executeFollowingSafeRedirects(
                client = client,
                initialRequest = currentOkRequest,
                allowCleartextHttp = request.profile.allowCleartextHttp,
                cancellationToken = cancellationToken
            )

            if (resp.isSuccessful) {
                captureRateLimitHeaders(request.profile.id, resp, secrets.firstOrNull { it.isNotBlank() })
                if (isAntigravity) {
                    if (com.tom.rv2ide.BuildConfig.DEBUG) {
                        try {
                            val respTrace = resp.header("x-cloudaicompanion-trace-id") ?: resp.header("x-request-id") ?: ""
                            android.util.Log.d("AG_WIRE_DEBUG", "WIRE_RESP[$callerTag] host=${targetUrl.substringAfter("://").substringBefore("/")} code=${resp.code} traceId=$respTrace OK")
                        } catch (_: Throwable) {}
                    }
                    recordAntigravitySnapshot(targetUrl, built, request, resp.code, "", secrets)
                }
                response = resp
                break
            } else {
                captureRateLimitHeaders(request.profile.id, resp, secrets.firstOrNull { it.isNotBlank() })
                lastErrCode = resp.code
                lastRetryAfter = resp.header("Retry-After")
                lastRateLimitRemaining = (resp.header("X-RateLimit-Remaining")
                    ?: resp.header("x-ratelimit-remaining-requests"))
                    ?.trim()?.toLongOrNull()
                lastRateLimitReset = resp.header("X-RateLimit-Reset")
                    ?: resp.header("x-ratelimit-reset-requests")
                lastTraceId = resp.header("x-cloudaicompanion-trace-id")?.takeIf { it.isNotBlank() }
                    ?: resp.header("x-request-id")?.takeIf { it.isNotBlank() }
                lastRawErr = try { resp.body?.string().orEmpty() } catch (_: Exception) { "" }
                resp.close()
                if (isAntigravity) {
                    if (com.tom.rv2ide.BuildConfig.DEBUG) {
                        try {
                            android.util.Log.d("AG_WIRE_DEBUG", "WIRE_RESP[$callerTag] host=${targetUrl.substringAfter("://").substringBefore("/")} code=$lastErrCode traceId=$lastTraceId retryAfter=$lastRetryAfter raw=${SecretRedactor.redact(lastRawErr, secrets).take(600)}")
                        } catch (_: Throwable) {}
                    }
                    recordAntigravitySnapshot(targetUrl, built, request, lastErrCode, lastRawErr, secrets)
                }
                if (com.tom.rv2ide.BuildConfig.DEBUG) {
                    try {
                        val authLog = built.headers["Authorization"]?.take(20) ?: "NONE"
                        android.util.Log.e("UnifiedTransportClient", "[DEBUG_AGY] URL=$targetUrl, Code=$lastErrCode, TraceId=$lastTraceId, PayloadChars=${built.bodyJson.length}, Tools=${request.tools.size}, Auth=${authLog}..., Body=$lastRawErr")
                    } catch (_: Throwable) {}
                }
                val canFallbackHost = isAntigravity && targetUrl != targetUrls.last() && (
                    lastErrCode == 404 ||
                        lastErrCode in 500..599 ||
                        (lastErrCode == 429 && allowAntigravity429Fallback)
                    )
                if (canFallbackHost) {
                    try {
                        android.util.Log.w("UnifiedTransportClient", "Antigravity call failed on $targetUrl ($lastErrCode: $lastRawErr). Falling back to next endpoint...")
                    } catch (_: Throwable) {
                        // Safe ignore in JVM test environment where android.util.Log is unmocked
                    }
                    if (lastErrCode == 429) {
                        try { Thread.sleep(350L) } catch (_: InterruptedException) {}
                    }
                    continue
                }
                break
            }
        }

        if (response == null || !response.isSuccessful) {
            // Antigravity 404 / 503 Model Fallback (skip on 429 so multi-account rotation / fast fail works immediately)
            if (isAntigravity && (lastErrCode == 404 || lastErrCode == 503) && !built.bodyJson.contains("\"model\":\"gemini-2.5-flash\"")) {
                try {
                    val fallbackReq = request.copy(
                        modelId = "gemini-2.5-flash",
                        reasoningEffort = com.tom.rv2ide.artificial.models.ReasoningEffort.OFF
                    )
                    val fallbackKey = secrets.firstOrNull() ?: built.headers["Authorization"]?.removePrefix("Bearer ")?.trim()
                    val fallbackBuilt = adapter.buildHttpRequest(fallbackReq, fallbackKey)
                    val fallbackRequest = Request.Builder()
                        .url(targetUrls.first())
                        .headers(ProtocolAdapterHelper.toOkHttpHeaders(fallbackBuilt.headers))
                        .post(fallbackBuilt.bodyJson.toRequestBody(jsonMediaType))
                        .build()
                    val fallbackResp = executeFollowingSafeRedirects(
                        client = client,
                        initialRequest = fallbackRequest,
                        allowCleartextHttp = request.profile.allowCleartextHttp,
                        cancellationToken = cancellationToken
                    )
                    if (fallbackResp.isSuccessful) {
                        captureRateLimitHeaders(request.profile.id, fallbackResp, secrets.firstOrNull { it.isNotBlank() })
                        response = fallbackResp
                    } else {
                        captureRateLimitHeaders(request.profile.id, fallbackResp, secrets.firstOrNull { it.isNotBlank() })
                        fallbackResp.close()
                    }
                } catch (_: Throwable) {}
            }
        }

        if (response == null || !response.isSuccessful) {
            val endpointHost = runCatching { java.net.URI(lastTargetUrl).host }.getOrNull()
                ?.substringBefore(".googleapis.com")
            val parsedInfo = extractErrorDetail(lastRawErr)
            val wireDiffText = if (isAntigravity) {
                com.tom.rv2ide.artificial.auth.AntigravityManager.buildWireDiff(callerTag, parsedInfo.detailsSummary)
            } else null
            throw mapHttpError(
                statusCode = lastErrCode,
                retryAfterHeader = lastRetryAfter,
                rateLimitRemainingHeader = lastRateLimitRemaining,
                rateLimitResetHeader = lastRateLimitReset,
                rawErrorBody = lastRawErr,
                secrets = secrets,
                modelId = request.modelId,
                payloadChars = built.bodyJson.length,
                toolCount = request.tools.size,
                traceId = lastTraceId,
                endpointHost = endpointHost,
                streamMode = request.stream,
                hasAgPrefix = isAntigravity && built.bodyJson.contains("You are Antigravity", ignoreCase = true),
                wireDiff = wireDiffText,
                rawSnippet = if (isAntigravity && lastRawErr.isNotBlank()) {
                    SecretRedactor.redact(lastRawErr, secrets).replace(Regex("\\s+"), " ").take(350)
                } else null
            )
        }

        val rawResult: UnifiedChatResponse = response.use { resp ->

            val body = resp.body ?: throw NetworkErrorException("Empty response body from provider")
            val contentType = resp.header("Content-Type").orEmpty().lowercase()

            val isChatGptOAuth = built.url.contains("backend-api/codex/responses") ||
                ((request.profile.id.equals("openai", ignoreCase = true) ||
                    request.profile.id.equals("chatgpt", ignoreCase = true) ||
                    request.profile.baseUrl.contains("openai.com") ||
                    request.profile.baseUrl.contains("chatgpt.com")) &&
                    (request.modelId.contains("terra", ignoreCase = true) ||
                        request.modelId.contains("codex", ignoreCase = true) ||
                        request.modelId.startsWith("gpt-5", ignoreCase = true) ||
                        secrets.any { it.startsWith("ey") || it.length > 150 }))

            val shouldParseStream = (request.stream || isChatGptOAuth) && (
                contentType.contains("text/event-stream") ||
                    contentType.contains("application/x-ndjson") ||
                    request.profile.protocol == ApiProtocol.OLLAMA_NATIVE ||
                    isChatGptOAuth
                )

            if (shouldParseStream) {
                val reader = BufferedReader(InputStreamReader(body.byteStream(), StandardCharsets.UTF_8))
                adapter.parseStreamingResponse(
                    reader = reader,
                    modelId = request.modelId,
                    isCancelled = { cancellationToken.isCancelled() },
                    onEvent = onEvent
                )
            } else {
                val rawBody = body.string()
                val trimmed = rawBody.trimStart()
                // Check if server returned SSE lines (data:, event:, or keep-alive comment) without text/event-stream header
                if (trimmed.startsWith("data:") || trimmed.startsWith("event:") || trimmed.startsWith(":")) {
                    val reader = BufferedReader( rawBody.reader() )
                    adapter.parseStreamingResponse(
                        reader = reader,
                        modelId = request.modelId,
                        isCancelled = { cancellationToken.isCancelled() },
                        onEvent = onEvent
                    )
                } else {
                    val parsed = adapter.parseNonStreamingResponse(rawBody, request.modelId)
                    if (request.stream || isChatGptOAuth) {
                        if (!parsed.reasoningText.isNullOrBlank()) {
                            onEvent(StreamEvent.ThinkingDelta(parsed.reasoningText))
                        }
                        if (parsed.text.isNotEmpty()) {
                            onEvent(StreamEvent.TextDelta(parsed.text))
                        }
                        for (c in parsed.citations) {
                            onEvent(StreamEvent.CitationAdded(c))
                        }
                        for (tc in parsed.toolCalls) {
                            onEvent(StreamEvent.ToolCallCompleted(tc))
                        }
                        onEvent(StreamEvent.Completed(parsed))
                    }
                    parsed
                }
            }
        }

        if (rawResult.text.isBlank() && rawResult.toolCalls.isEmpty()) {
            try {
                android.util.Log.w(
                    "UnifiedTransportClient",
                    "Empty parsed response: provider=${request.profile.id}, model=${request.modelId}, finishReason=${rawResult.finishReason}, hasReasoning=${!rawResult.reasoningText.isNullOrBlank()}, stream=${request.stream}"
                )
            } catch (_: Throwable) {}
        }

        val durationMs = System.currentTimeMillis() - startTime
        val finalUsage = if (rawResult.usage != null) {
            rawResult.usage.copy(latencyMs = durationMs)
        } else {
            val estPrompt = ConversationCompactor.estimateRequestTokens(request.systemPrompt, request.tools, request.messages)
            val estCompletion = ConversationCompactor.estimateTextTokens(rawResult.text)
            TokenUsage(
                promptTokens = estPrompt,
                completionTokens = estCompletion,
                totalTokens = estPrompt + estCompletion,
                latencyMs = durationMs,
                isEstimated = true
            )
        }
        val activeKey = secrets.firstOrNull()
        if (isAntigravity && !activeKey.isNullOrBlank()) {
            com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance()?.let { reg ->
                reg.getActiveAccount("antigravity")?.let { acc ->
                    if (acc.accessToken == activeKey && acc.isQuotaExhausted) {
                        reg.unmarkQuotaExhausted(acc.id)
                    }
                }
            }
        }

        return rawResult.copy(usage = finalUsage)
    }

    private fun executeFollowingSafeRedirects(
        client: OkHttpClient,
        initialRequest: Request,
        allowCleartextHttp: Boolean,
        cancellationToken: TransportCancellationToken
    ): Response {
        var currentRequest = initialRequest
        var redirectCount = 0
        val maxRedirects = 4

        while (true) {
            if (cancellationToken.isCancelled()) {
                throw CancellationException("AI request cancelled")
            }
            val call = client.newCall(currentRequest)
            cancellationToken.attachCall(call)

            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (cancellationToken.isCancelled() || call.isCanceled()) {
                    throw CancellationException("AI request cancelled")
                }
                throw NetworkErrorException(
                    "Network error connecting to provider: ${SecretRedactor.redact(e.message)}",
                    e
                )
            }

            if (response.code !in listOf(301, 302, 303, 307, 308)) {
                return response
            }

            val location = response.header("Location")
            if (location.isNullOrBlank() || redirectCount >= maxRedirects) {
                return response
            }

            val resolvedUrl = currentRequest.url.resolve(location) ?: return response
            response.close()

            EndpointSecurityValidator.validateEndpointUrl(
                urlString = resolvedUrl.toString(),
                allowCleartextHttp = allowCleartextHttp
            )

            val stripCreds = EndpointSecurityValidator.shouldStripCredentialsOnRedirect(
                fromUrl = currentRequest.url.toString(),
                toUrl = resolvedUrl.toString()
            )

            val newBuilder = currentRequest.newBuilder().url(resolvedUrl)
            if (stripCreds) {
                newBuilder.removeHeader("Authorization")
                newBuilder.removeHeader("x-api-key")
                newBuilder.removeHeader("x-goog-api-key")
            }
            if (response.code == 303) {
                newBuilder.get()
            }
            currentRequest = newBuilder.build()
            redirectCount++
        }
    }

    private fun recordAntigravitySnapshot(
        targetUrl: String,
        built: BuiltHttpRequest,
        request: UnifiedChatRequest,
        httpStatus: Int,
        rawErrorBody: String,
        secrets: List<String>
    ) {
        try {
            val uri = runCatching { java.net.URI(targetUrl) }.getOrNull()
            val urlHostPath = if (uri != null) {
                "${uri.host.orEmpty()}${uri.rawPath.orEmpty()}${uri.rawQuery?.let { "?$it" }.orEmpty()}"
            } else targetUrl
            val root = runCatching { JSONObject(built.bodyJson) }.getOrDefault(JSONObject())
            val reqObj = root.optJSONObject("request") ?: JSONObject()
            val genCfg = reqObj.optJSONObject("generationConfig") ?: JSONObject()
            val sysText = reqObj.optJSONObject("systemInstruction")?.optJSONArray("parts")
                ?.optJSONObject(0)?.optString("text", "").orEmpty()
            val contentsArr = reqObj.optJSONArray("contents")
            val rolesSummary = if (contentsArr != null) {
                (0 until contentsArr.length()).mapNotNull { idx ->
                    contentsArr.optJSONObject(idx)?.optString("role", "")?.takeIf { it.isNotBlank() }
                }.joinToString(",")
            } else ""
            val proj = root.optString("project", "")
            val projMasked = if (proj.length > 6) "***${proj.takeLast(6)}" else proj
            val topKeys = root.keys().asSequence().toList().sorted().joinToString(",")
            val hdrKeys = built.headers.keys.sorted().joinToString(",")

            val firstToolSample = request.tools.firstOrNull()?.let { t ->
                val pKeys = runCatching {
                    t.toGeminiSchemaObject().optJSONObject("properties")?.keys()?.asSequence()?.toList()?.take(4)?.joinToString(",")
                }.getOrNull().orEmpty()
                if (pKeys.isNotBlank()) "${t.name}($pKeys)" else t.name
            } ?: "none"

            com.tom.rv2ide.artificial.auth.AntigravityManager.recordWireSnapshot(
                callerTag = callerTag,
                snapshot = com.tom.rv2ide.artificial.auth.AntigravityManager.AntigravityWireSnapshot(
                    callerTag = callerTag,
                    urlHostPath = urlHostPath,
                    headerKeys = hdrKeys,
                    userAgent = built.headers["User-Agent"].orEmpty(),
                    xGoogApiClient = built.headers["X-Goog-Api-Client"].orEmpty(),
                    projectMasked = projMasked,
                    topLevelKeys = topKeys,
                    model = root.optString("model", ""),
                    requestType = root.optString("requestType", ""),
                    bodyUserAgent = root.optString("userAgent", ""),
                    thinkingConfig = genCfg.optJSONObject("thinkingConfig")?.toString() ?: "none",
                    temperature = if (genCfg.has("temperature")) genCfg.opt("temperature")?.toString().orEmpty() else "unset",
                    maxOutputTokens = if (genCfg.has("maxOutputTokens")) genCfg.opt("maxOutputTokens")?.toString().orEmpty() else "unset",
                    systemInstructionLen = sysText.length,
                    contentsSummary = "count=${contentsArr?.length() ?: 0}[$rolesSummary]",
                    toolsCount = request.tools.size,
                    firstToolSample = firstToolSample,
                    rawHttpStatus = httpStatus,
                    rawErrorBodySnippet = SecretRedactor.redact(rawErrorBody, secrets).replace(Regex("\\s+"), " ").take(350)
                )
            )
        } catch (_: Throwable) {}
    }

    private data class ParsedErrorInfo(
        val message: String,
        val code: String? = null,
        val type: String? = null,
        val detailsSummary: String? = null,
        val retryDelaySeconds: Long? = null
    )

    private fun mapHttpError(
        statusCode: Int,
        retryAfterHeader: String?,
        rateLimitRemainingHeader: Long? = null,
        rateLimitResetHeader: String? = null,
        rawErrorBody: String,
        secrets: List<String>,
        modelId: String? = null,
        payloadChars: Int? = null,
        toolCount: Int? = null,
        traceId: String? = null,
        endpointHost: String? = null,
        streamMode: Boolean? = null,
        hasAgPrefix: Boolean? = null,
        wireDiff: String? = null,
        rawSnippet: String? = null
    ): Exception {
        val errInfo = extractErrorDetail(rawErrorBody)
        val safeDetail = SecretRedactor.redact(errInfo.message, secrets)
        val diagParts = buildList {
            if (!wireDiff.isNullOrBlank()) add(wireDiff) else errInfo.detailsSummary?.takeIf { it.isNotBlank() }?.let { add(SecretRedactor.redact(it, secrets)) }
            if (!endpointHost.isNullOrBlank()) add("host=$endpointHost")
            if (streamMode != null) add("stream=$streamMode")
            if (hasAgPrefix != null) add("hasAgPrefix=$hasAgPrefix")
            if (payloadChars != null) add("payloadChars=$payloadChars")
            if (toolCount != null) add("toolCount=$toolCount")
            if (!traceId.isNullOrBlank()) add("traceId=$traceId")
            if (!rawSnippet.isNullOrBlank()) add("raw=$rawSnippet")
        }
        val joinedDiag = diagParts.joinToString(", ")
        val diagSuffix = if (joinedDiag.isNotEmpty()) {
            " [${if (joinedDiag.length > 620) joinedDiag.take(617) + "..." else joinedDiag}]"
        } else ""

        return when (statusCode) {
            401, 403 -> InvalidApiKeyException(
                "Authentication failed (HTTP $statusCode): ${safeDetail.ifBlank { "Invalid or unauthorized API key" }}$diagSuffix"
            )
            404 -> UnsupportedEndpointException(
                "Endpoint or model not found (HTTP 404): ${safeDetail.ifBlank { "Verify Base URL, protocol, and Model ID" }}$diagSuffix"
            )
            429 -> {
                val isUpstream = classify429IsUpstreamCongestion(
                    rawErrorBody = "$rawErrorBody ${errInfo.message} ${errInfo.detailsSummary.orEmpty()}",
                    remainingRequestsHeader = rateLimitRemainingHeader
                )
                if (isUpstream) {
                    val modelLabel = modelId?.takeIf { it.isNotBlank() } ?: "this model"
                    RateLimitException(
                        message = "Upstream provider for $modelLabel is temporarily congested (HTTP 429). Your API keys are still healthy and NOT in cooldown — retry in a moment or switch to another model.$diagSuffix",
                        retryAfterSeconds = null
                    )
                } else {
                    val parsedResetSec = parseResetHeaderToSeconds(rateLimitResetHeader)
                    val rawRetrySec = retryAfterHeader?.trim()?.toLongOrNull()
                        ?: parsedResetSec
                        ?: errInfo.retryDelaySeconds
                    val clampedRetrySec = rawRetrySec?.coerceIn(15L, 300L)
                    RateLimitException(
                        message = "Rate limit exceeded (HTTP 429): ${safeDetail.ifBlank { "Too many requests or quota exhausted" }}$diagSuffix",
                        retryAfterSeconds = clampedRetrySec
                    )
                }
            }
            else -> ProviderRequestException(
                statusCode = statusCode,
                message = "Provider error (HTTP $statusCode): ${safeDetail.ifBlank { "Request failed" }}$diagSuffix",
                errorCode = errInfo.code,
                errorType = errInfo.type
            )
        }
    }

    private fun isDeterministicInvalidSchemaError(e: ProviderRequestException): Boolean {
        val msg = e.message.orEmpty()
        val errType = e.errorType.orEmpty()
        val errCode = e.errorCode.orEmpty()
        return e.statusCode == 400 ||
            errType.equals("invalid_request_error", ignoreCase = true) ||
            errCode.equals("invalid_value", ignoreCase = true) ||
            errCode.equals("unsupported_value", ignoreCase = true) ||
            msg.contains("Invalid value:", ignoreCase = true) ||
            msg.contains("Supported values are:", ignoreCase = true)
    }

    private fun parseResetHeaderToSeconds(raw: String?): Long? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val numeric = trimmed.toLongOrNull() ?: return parseRetryDelaySeconds(trimmed)
        val nowMs = System.currentTimeMillis()
        val deltaSec = when {
            numeric > 1_000_000_000_000L -> (numeric - nowMs) / 1000L
            numeric > 1_000_000_000L -> numeric - (nowMs / 1000L)
            else -> numeric
        }
        return deltaSec.takeIf { it > 0L }
    }

    private fun parseRetryDelaySeconds(raw: String?): Long? {
        val trimmed = raw?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
        if (trimmed.isEmpty()) return null
        return if (trimmed.endsWith("ms")) {
            val ms = trimmed.removeSuffix("ms").toDoubleOrNull() ?: return null
            kotlin.math.ceil(ms / 1000.0).toLong().coerceAtLeast(1L)
        } else if (trimmed.endsWith("s")) {
            val sec = trimmed.removeSuffix("s").toDoubleOrNull() ?: return null
            kotlin.math.ceil(sec).toLong().coerceAtLeast(1L)
        } else {
            trimmed.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong().coerceAtLeast(1L) }
        }
    }

    private fun extractErrorDetail(rawErrorBody: String): ParsedErrorInfo {
        val trimmed = rawErrorBody.trim()
        if (trimmed.isEmpty()) return ParsedErrorInfo("")
        return try {
            val obj = JSONObject(trimmed)
            val errAny = obj.opt("error")
            val errObj = errAny as? JSONObject
            val detailsArr = errObj?.optJSONArray("details") ?: obj.optJSONArray("details")
            val detailTokens = mutableListOf<String>()
            var parsedRetrySec: Long? = null
            val metaObj = errObj?.optJSONObject("metadata") ?: obj.optJSONObject("metadata")
            if (metaObj != null) {
                val providerName = metaObj.optString("provider_name", "").trim()
                if (providerName.isNotEmpty()) detailTokens.add("provider=$providerName")
                val rawMeta = metaObj.optString("raw", "").trim()
                if (rawMeta.isNotEmpty()) detailTokens.add("raw=${rawMeta.take(200)}")
            }
            if (detailsArr != null) {
                for (i in 0 until detailsArr.length()) {
                    val d = detailsArr.optJSONObject(i) ?: continue
                    val reason = d.optString("reason", "").trim()
                    if (reason.isNotEmpty()) detailTokens.add("reason=$reason")
                    val retryDelay = d.optString("retryDelay", "").trim()
                    if (retryDelay.isNotEmpty()) {
                        detailTokens.add("retryDelay=$retryDelay")
                        if (parsedRetrySec == null) parsedRetrySec = parseRetryDelaySeconds(retryDelay)
                    }
                    val meta = d.optJSONObject("metadata")
                    if (meta != null) {
                        val keys = meta.keys()
                        while (keys.hasNext()) {
                            val mk = keys.next()
                            val mv = meta.optString(mk, "").trim()
                            if (mv.isNotEmpty()) detailTokens.add("$mk=$mv")
                        }
                    }
                }
            }
            val detailsSummary = detailTokens.distinct().take(6).joinToString(", ").takeIf { it.isNotBlank() }

            when (errAny) {
                is JSONObject -> {
                    val msg = errAny.optString("message", "")
                    val code = errAny.optString("code", "").takeIf { it.isNotBlank() }
                        ?: errAny.optString("status", "").takeIf { it.isNotBlank() }
                        ?: obj.optString("code", "").takeIf { it.isNotBlank() }
                        ?: obj.optString("status", "").takeIf { it.isNotBlank() }
                    val type = errAny.optString("type", "").takeIf { it.isNotBlank() }
                        ?: obj.optString("type", "").takeIf { it.isNotBlank() }
                    ParsedErrorInfo(
                        message = if (msg.isNotBlank()) msg else errAny.toString(),
                        code = code,
                        type = type,
                        detailsSummary = detailsSummary,
                        retryDelaySeconds = parsedRetrySec
                    )
                }
                is String -> {
                    ParsedErrorInfo(
                        message = errAny,
                        code = obj.optString("code", "").takeIf { it.isNotBlank() }
                            ?: obj.optString("status", "").takeIf { it.isNotBlank() },
                        type = obj.optString("type", "").takeIf { it.isNotBlank() },
                        detailsSummary = detailsSummary,
                        retryDelaySeconds = parsedRetrySec
                    )
                }
                else -> {
                    val msg = obj.optString("message", trimmed.take(240))
                    val code = obj.optString("code", "").takeIf { it.isNotBlank() }
                        ?: obj.optString("status", "").takeIf { it.isNotBlank() }
                    val type = obj.optString("type", "").takeIf { it.isNotBlank() }
                    ParsedErrorInfo(
                        message = msg,
                        code = code,
                        type = type,
                        detailsSummary = detailsSummary,
                        retryDelaySeconds = parsedRetrySec
                    )
                }
            }
        } catch (_: Exception) {
            ParsedErrorInfo(trimmed.take(240))
        }
    }

    data class RateLimitHeaderTelemetry(
        val providerId: String,
        val remainingRequests: Long? = null,
        val limitRequests: Long? = null,
        val resetRequestsRaw: String? = null,
        val remainingTokens: Long? = null,
        val limitTokens: Long? = null,
        val resetTokensRaw: String? = null,
        val retryAfterSeconds: Long? = null,
        val capturedAtMs: Long = System.currentTimeMillis()
    ) {
        fun formatSummary(): String {
            val parts = mutableListOf<String>()
            if (remainingRequests != null && limitRequests != null && limitRequests > 0) {
                parts.add("Req: $remainingRequests/$limitRequests")
            } else if (remainingRequests != null) {
                parts.add("Req rem: $remainingRequests")
            }
            if (remainingTokens != null && limitTokens != null && limitTokens > 0) {
                parts.add("Tok: ${formatCompactNum(remainingTokens)}/${formatCompactNum(limitTokens)}")
            } else if (remainingTokens != null) {
                parts.add("Tok rem: ${formatCompactNum(remainingTokens)}")
            }
            val resetInfo = resetRequestsRaw?.takeIf { it.isNotBlank() }
                ?: resetTokensRaw?.takeIf { it.isNotBlank() }
                ?: retryAfterSeconds?.let { "${it}s" }
            val base = parts.joinToString(" · ")
            return if (!resetInfo.isNullOrBlank() && base.isNotBlank()) {
                "$base (resets $resetInfo)"
            } else {
                base
            }
        }

        fun computeRemainingPercent(): Int? {
            val tokPct = if (remainingTokens != null && limitTokens != null && limitTokens > 0) {
                ((remainingTokens.toDouble() / limitTokens.toDouble()) * 100.0).toInt().coerceIn(0, 100)
            } else null
            val reqPct = if (remainingRequests != null && limitRequests != null && limitRequests > 0) {
                ((remainingRequests.toDouble() / limitRequests.toDouble()) * 100.0).toInt().coerceIn(0, 100)
            } else null
            return when {
                tokPct != null && reqPct != null -> minOf(tokPct, reqPct)
                tokPct != null -> tokPct
                reqPct != null -> reqPct
                else -> null
            }
        }

        private fun formatCompactNum(v: Long): String = when {
            v >= 1_000_000L -> String.format(java.util.Locale.US, "%.1fM", v / 1_000_000.0)
            v >= 1_000L -> String.format(java.util.Locale.US, "%.1fk", v / 1000.0).replace(".0k", "k")
            else -> v.toString()
        }
    }

    companion object {
        @Volatile
        private var appContext: android.content.Context? = null

        private val antigravityCallMutex = Mutex()
        @Volatile
        private var lastAntigravityCallEndMs: Long = 0L

        private val rateLimitCache = java.util.concurrent.ConcurrentHashMap<String, RateLimitHeaderTelemetry>()

        fun classify429IsUpstreamCongestion(
            rawErrorBody: String?,
            remainingRequestsHeader: Long? = null
        ): Boolean {
            val lower = rawErrorBody.orEmpty().lowercase(java.util.Locale.ROOT)
            val hasKeyQuotaMarker = lower.contains("free-models-per-day") ||
                lower.contains("free-models-per-min") ||
                lower.contains("insufficient_quota") ||
                lower.contains("credits") ||
                lower.contains("billing") ||
                (lower.contains("account") && !lower.contains("upstream"))
            if (hasKeyQuotaMarker) return false
            if (remainingRequestsHeader != null && remainingRequestsHeader > 0L) return true
            return lower.contains("provider returned error") ||
                lower.contains("temporarily rate-limited upstream") ||
                lower.contains("upstream") ||
                lower.contains("overloaded") ||
                lower.contains("no capacity") ||
                lower.contains("model is busy")
        }

        fun isUpstreamCongestion429(e: Throwable?): Boolean {
            if (e !is RateLimitException) return false
            val msg = e.message.orEmpty().lowercase(java.util.Locale.ROOT)
            return msg.contains("temporarily congested (http 429)") ||
                msg.contains("keys are still healthy and not in cooldown") ||
                classify429IsUpstreamCongestion(msg, null)
        }

        fun attachAppContext(context: android.content.Context) {
            if (appContext == null) {
                appContext = context.applicationContext
            }
        }

        fun canonicalProviderKey(providerId: String): String {
            return when (providerId.trim().lowercase(java.util.Locale.ROOT)) {
                "anthropic" -> "claude"
                "agy" -> "antigravity"
                "xkrio" -> "xkiro"
                else -> providerId.trim().lowercase(java.util.Locale.ROOT)
            }
        }

        fun getRateLimitTelemetry(providerId: String, credentialKey: String? = null): RateLimitHeaderTelemetry? {
            val canonical = canonicalProviderKey(providerId)
            if (!credentialKey.isNullOrBlank()) {
                // Strictly isolate per-key / per-account telemetry: never bleed Key #1's 429 headers onto Key #2.
                return rateLimitCache["$canonical:${credentialKey.hashCode()}"]
            }
            return rateLimitCache[canonical]
        }

        fun captureRateLimitHeaders(
            providerId: String,
            response: Response,
            credentialKey: String? = null,
            context: android.content.Context? = null
        ) {
            val key = canonicalProviderKey(providerId)
            val headers = response.headers

            fun firstLong(vararg names: String): Long? {
                for (name in names) {
                    val v = headers[name]?.trim() ?: continue
                    v.toLongOrNull()?.let { return it }
                    v.toDoubleOrNull()?.toLong()?.let { return it }
                }
                return null
            }

            fun firstStr(vararg names: String): String? {
                for (name in names) {
                    val v = headers[name]?.trim()
                    if (!v.isNullOrBlank()) return v
                }
                return null
            }

            val remReq = firstLong(
                "x-ratelimit-remaining-requests",
                "anthropic-ratelimit-requests-remaining",
                "x-goog-ratelimit-remaining",
                "x-ratelimit-remaining"
            )
            val limReq = firstLong(
                "x-ratelimit-limit-requests",
                "anthropic-ratelimit-requests-limit",
                "x-goog-ratelimit-limit",
                "x-ratelimit-limit"
            )
            val resetReq = firstStr(
                "x-ratelimit-reset-requests",
                "anthropic-ratelimit-requests-reset",
                "x-ratelimit-reset"
            )
            val remTok = firstLong(
                "x-ratelimit-remaining-tokens",
                "anthropic-ratelimit-tokens-remaining",
                "anthropic-ratelimit-input-tokens-remaining"
            )
            val limTok = firstLong(
                "x-ratelimit-limit-tokens",
                "anthropic-ratelimit-tokens-limit",
                "anthropic-ratelimit-input-tokens-limit"
            )
            val resetTok = firstStr(
                "x-ratelimit-reset-tokens",
                "anthropic-ratelimit-tokens-reset",
                "anthropic-ratelimit-input-tokens-reset"
            )
            val retryAfter = firstLong("retry-after")

            if (remReq != null || limReq != null || remTok != null || limTok != null || retryAfter != null) {
                val telemetry = RateLimitHeaderTelemetry(
                    providerId = key,
                    remainingRequests = remReq,
                    limitRequests = limReq,
                    resetRequestsRaw = resetReq,
                    remainingTokens = remTok,
                    limitTokens = limTok,
                    resetTokensRaw = resetTok,
                    retryAfterSeconds = retryAfter
                )
                rateLimitCache[key] = telemetry
                if (!credentialKey.isNullOrBlank()) {
                    rateLimitCache["$key:${credentialKey.hashCode()}"] = telemetry
                }
                com.tom.rv2ide.artificial.quota.ProviderQuotaEngine.onRateLimitHeadersCaptured(
                    context = context ?: appContext,
                    providerId = key,
                    credentialKey = credentialKey,
                    telemetry = telemetry
                )
            }
        }

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(90, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }
}
