/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.discovery

import com.tom.rv2ide.artificial.exceptions.InsecureEndpointException
import com.tom.rv2ide.artificial.exceptions.InvalidApiKeyException
import com.tom.rv2ide.artificial.exceptions.MalformedApiResponseException
import com.tom.rv2ide.artificial.exceptions.RateLimitException
import com.tom.rv2ide.artificial.exceptions.UnsafeUrlException
import com.tom.rv2ide.artificial.exceptions.UnsupportedEndpointException
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.ConnectionTestResult
import com.tom.rv2ide.artificial.providers.DiscoveredModel
import com.tom.rv2ide.artificial.providers.DiscoveryStatus
import com.tom.rv2ide.artificial.providers.ModelCapabilities
import com.tom.rv2ide.artificial.providers.ModelDiscoveryResult
import com.tom.rv2ide.artificial.providers.ProviderProfile
import com.tom.rv2ide.artificial.providers.TriStateCapability
import com.tom.rv2ide.artificial.providers.UrlNormalizer
import com.tom.rv2ide.artificial.secrets.EndpointSecurityValidator
import com.tom.rv2ide.artificial.secrets.SecretRedactor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Discovers available models from live provider endpoints based on the configured protocol,
 * parses returned metadata without fabricating capabilities, supports cursor/token pagination,
 * and validates endpoint security and redirect rules.
 */
class ModelDiscoveryService(
    private val baseHttpClient: OkHttpClient = OkHttpClient()
) {

    companion object {
        private const val MAX_PAGINATION_PAGES = 10
        private const val MAX_REDIRECTS = 5
    }

    /**
     * Tests connectivity and authentication against the configured provider's discovery endpoint.
     */
    suspend fun testConnection(
        profile: ProviderProfile,
        apiKey: String? = null
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey?.trim().orEmpty()
        val startMs = System.currentTimeMillis()
        try {
            val result = discoverModels(profile, cleanKey, maxPages = 1)
            val elapsed = System.currentTimeMillis() - startMs
            when (result.status) {
                DiscoveryStatus.SUCCESS, DiscoveryStatus.EMPTY -> ConnectionTestResult(
                    success = true,
                    httpStatusCode = result.httpStatusCode,
                    latencyMs = elapsed,
                    message = "Connected successfully (${result.models.size} models discovered in ${elapsed}ms).",
                    discoveredModelCount = result.models.size
                )
                DiscoveryStatus.UNSUPPORTED_ENDPOINT -> ConnectionTestResult(
                    success = false,
                    httpStatusCode = result.httpStatusCode,
                    latencyMs = elapsed,
                    message = result.errorMessage ?: "Endpoint does not support model listing (HTTP ${result.httpStatusCode}). You can enter a model ID manually."
                )
                else -> ConnectionTestResult(
                    success = false,
                    httpStatusCode = result.httpStatusCode,
                    latencyMs = elapsed,
                    message = result.errorMessage ?: "Connection test failed (${result.status})."
                )
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startMs
            ConnectionTestResult(
                success = false,
                httpStatusCode = -1,
                latencyMs = elapsed,
                message = SecretRedactor.safeErrorMessage(e, if (cleanKey.isNotEmpty()) listOf(cleanKey) else emptyList())
            )
        }
    }

    /**
     * Fetches the available model list from the provider's configured model-discovery endpoint.
     */
    suspend fun discoverModels(
        profile: ProviderProfile,
        apiKey: String? = null,
        maxPages: Int = MAX_PAGINATION_PAGES
    ): ModelDiscoveryResult = withContext(Dispatchers.IO) {
        val cleanKey = apiKey?.trim().orEmpty()
        val startMs = System.currentTimeMillis()
        val knownSecrets = if (cleanKey.isNotBlank()) listOf(cleanKey) else emptyList()

        try {
            val normalizedBase = UrlNormalizer.normalizeBaseUrl(profile.baseUrl)
            val parsedHost = runCatching { URL(normalizedBase).host.lowercase(java.util.Locale.ROOT) }.getOrDefault("")
            val lowerId = profile.id.trim().lowercase(java.util.Locale.ROOT)

            val builtInIds = setOf("antigravity", "agy", "openai", "grok", "kimi", "opencode", "opencode_zen", "opencode-zen", "qwen", "github", "cerebras", "openrouter", "deepseek", "groq", "gemini", "claude", "ollama")
            // Custom URLs (e.g. *.ngrok-free.app containing "grok") stay strictly isolated;
            // known built-in IDs or exact official hosts still work even if migrated profiles lacked isBuiltInPreset=true.
            val isBuiltInMatch = profile.isBuiltInPreset || lowerId in builtInIds || parsedHost in setOf(
                "daily-cloudcode-pa.googleapis.com", "cloudcode-pa.googleapis.com",
                "api.openai.com", "chatgpt.com",
                "api.x.ai", "cli-chat-proxy.grok.com", "grok.com",
                "api.kimi.ai", "api.moonshot.cn",
                "opencode.ai", "portal.qwen.ai", "dashscope-intl.aliyuncs.com",
                "api.githubcopilot.com", "api.cerebras.ai"
            )
            val isCustomProfile = !isBuiltInMatch

            val isAntigravity = !isCustomProfile && (
                lowerId == "antigravity" ||
                    lowerId == "agy" ||
                    parsedHost == "daily-cloudcode-pa.googleapis.com" ||
                    parsedHost == "cloudcode-pa.googleapis.com"
                )
            val appCtx = try { com.tom.rv2ide.app.IDEApplication.instance.applicationContext } catch (_: Throwable) { null }
            var activeOAuthAcc = if (appCtx != null && !isCustomProfile) {
                runCatching {
                    val reg = com.tom.rv2ide.artificial.auth.OAuthAccountRegistry.getInstance(appCtx)
                    val targetProvider = if (lowerId == "agy") "antigravity" else profile.id
                    val all = reg.getAccounts(targetProvider)
                    if (cleanKey.isNotBlank()) {
                        all.firstOrNull { it.accessToken == cleanKey }
                            ?: if (cleanKey.startsWith("ey") || cleanKey.length > 200) reg.getActiveAccount(targetProvider) else null
                    } else {
                        reg.getActiveAccount(targetProvider)
                    }
                }.getOrNull()
            } else null

            var effectiveKey = when {
                isAntigravity -> com.tom.rv2ide.artificial.auth.AntigravityManager.resolveValidTokenSync(cleanKey, appCtx)
                appCtx != null && activeOAuthAcc != null && (cleanKey.isBlank() || cleanKey == activeOAuthAcc.accessToken || cleanKey.startsWith("ey") || cleanKey.length > 200) -> {
                    val refreshed = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshOAuthTokenIfNeeded(appCtx, activeOAuthAcc)
                    if (refreshed != null && refreshed.accessToken.isNotBlank()) {
                        activeOAuthAcc = refreshed
                        refreshed.accessToken
                    } else {
                        cleanKey
                    }
                }
                else -> cleanKey
            }

            val isOpenCodeProfile = !isCustomProfile && (
                lowerId == "opencode" ||
                    lowerId == "opencode_zen" ||
                    lowerId == "opencode-zen" ||
                    parsedHost == "opencode.ai" ||
                    parsedHost.endsWith(".opencode.ai")
                )
            var resolvedKey = if (isOpenCodeProfile && (effectiveKey.isBlank() || effectiveKey.equals("public", ignoreCase = true))) {
                "public"
            } else {
                effectiveKey
            }

            // Check if auth is required (OpenCode supports wire-only Bearer public; custom tunnels like Ollama/llama.cpp/ngrok may allow empty key)
            if (!isCustomProfile && profile.authStyle != AuthStyle.NONE && resolvedKey.isBlank()) {
                return@withContext ModelDiscoveryResult(
                    status = DiscoveryStatus.AUTH_ERROR,
                    httpStatusCode = 401,
                    latencyMs = System.currentTimeMillis() - startMs,
                    errorMessage = "Authentication is not configured for ${profile.displayName}.",
                    isLive = false
                )
            }

            val isChatGptOAuth = !isCustomProfile &&
                (lowerId == "openai" || parsedHost == "api.openai.com" || parsedHost == "chatgpt.com") &&
                (resolvedKey.startsWith("ey") || resolvedKey.length > 200)
            val isGrok = !isCustomProfile && (
                lowerId == "grok" ||
                    parsedHost == "api.x.ai" ||
                    parsedHost == "cli-chat-proxy.grok.com" ||
                    parsedHost == "grok.com" ||
                    parsedHost.endsWith(".grok.com")
                )
            val isGrokOAuth = isGrok && !resolvedKey.startsWith("xai-")
            val isKimi = !isCustomProfile && (
                lowerId == "kimi" ||
                    parsedHost == "api.kimi.ai" ||
                    parsedHost == "api.moonshot.cn" ||
                    parsedHost.endsWith(".moonshot.cn")
                )
            val isOpenCode = isOpenCodeProfile
            val isQwen = !isCustomProfile && (
                lowerId == "qwen" ||
                    parsedHost == "portal.qwen.ai" ||
                    parsedHost == "dashscope-intl.aliyuncs.com" ||
                    parsedHost.endsWith(".aliyuncs.com")
                )
            val isGitHubCopilot = !isCustomProfile && (
                lowerId == "github" ||
                    parsedHost == "api.githubcopilot.com"
                )
            val isCerebras = !isCustomProfile && (
                lowerId == "cerebras" ||
                    parsedHost == "api.cerebras.ai"
                )

            if (isAntigravity) {
                val agyResult = com.tom.rv2ide.artificial.auth.AntigravityManager.fetchAvailableModelsResult(effectiveKey, appCtx)
                if (agyResult.isLive && agyResult.models.isNotEmpty()) {
                    return@withContext ModelDiscoveryResult(
                        status = DiscoveryStatus.SUCCESS,
                        models = agyResult.models,
                        httpStatusCode = agyResult.httpStatusCode.takeIf { it > 0 } ?: 200,
                        latencyMs = System.currentTimeMillis() - startMs,
                        pagesFetched = 1,
                        isLive = true,
                        usedFallback = false
                    )
                }
                val reason = agyResult.errorReason ?: "Antigravity live model fetch failed"
                return@withContext ModelDiscoveryResult(
                    status = DiscoveryStatus.NETWORK_ERROR,
                    models = agyResult.models.ifEmpty { getAntigravityDefaultModels(System.currentTimeMillis()) },
                    httpStatusCode = agyResult.httpStatusCode,
                    latencyMs = System.currentTimeMillis() - startMs,
                    errorMessage = reason,
                    pagesFetched = 0,
                    isLive = false,
                    usedFallback = true,
                    fallbackReason = reason
                )
            }

            if (isOpenCode && appCtx != null &&
                runCatching { com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager.getInstance(appCtx).isReady() }.getOrDefault(false)
            ) {
                val nativeModels = com.tom.rv2ide.artificial.opencode.OpenCodeAuthClient.getInstance(appCtx)
                    .fetchLiveModels()
                    .getOrNull()
                    .orEmpty()
                if (nativeModels.isNotEmpty()) {
                    return@withContext ModelDiscoveryResult(
                        status = DiscoveryStatus.SUCCESS,
                        models = nativeModels,
                        httpStatusCode = 200,
                        latencyMs = System.currentTimeMillis() - startMs,
                        pagesFetched = 1,
                        isLive = true,
                        usedFallback = false
                    )
                }
            }

            val baseDiscoveryUrl = when {
                isChatGptOAuth -> "https://chatgpt.com/backend-api/codex/models?client_version=0.159.0"
                isGrokOAuth -> "https://cli-chat-proxy.grok.com/v1/models-v2"
                isKimi -> "https://api.kimi.ai/coding/v1/models"
                isOpenCode -> if (normalizedBase.contains("opencode.ai/inference", ignoreCase = true) || normalizedBase.isBlank()) {
                    "https://opencode.ai/inference/v1/models"
                } else {
                    "${normalizedBase.trimEnd('/')}/models"
                }
                isGitHubCopilot -> "https://api.githubcopilot.com/models"
                isQwen && cleanKey.startsWith("sk-") && parsedHost == "portal.qwen.ai" ->
                    "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/models"
                isQwen && !cleanKey.startsWith("sk-") && (parsedHost.contains("dashscope") || normalizedBase.isBlank()) ->
                    "https://portal.qwen.ai/v1/models"
                isCustomProfile && (profile.modelsEndpointPath.isBlank() || profile.modelsEndpointPath.trim() == "/models") -> {
                    UrlNormalizer.resolveModelsEndpoint(normalizedBase, "", profile.protocol)
                }
                else -> UrlNormalizer.resolveEndpoint(normalizedBase, profile.modelsEndpointPath)
            }
            EndpointSecurityValidator.validateEndpointUrl(baseDiscoveryUrl, profile.allowCleartextHttp)

            val connectSec = profile.connectTimeoutSec.coerceAtLeast(20).toLong()
            val readSec = profile.readTimeoutSec.coerceAtLeast(25).toLong()
            val client = baseHttpClient.newBuilder()
                .connectTimeout(connectSec, TimeUnit.SECONDS)
                .readTimeout(readSec, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            val allModels = mutableListOf<DiscoveredModel>()
            val seenIds = mutableSetOf<String>()
            var nextUrl: String? = baseDiscoveryUrl
            var pagesFetched = 0
            var lastStatusCode = 200
            var authRetriedOnce = false
            val nowMs = System.currentTimeMillis()

            while (nextUrl != null && pagesFetched < maxPages) {
                pagesFetched++
                var (statusCode, responseBody) = try {
                    executeSafeGet(client, nextUrl, profile, resolvedKey, activeOAuthAcc?.accountId)
                } catch (e: Exception) {
                    if (allModels.isNotEmpty()) {
                        break
                    }
                    throw e
                }
                if ((statusCode == 401 || statusCode == 403) && pagesFetched == 1 && !authRetriedOnce && appCtx != null && activeOAuthAcc != null) {
                    authRetriedOnce = true
                    val forceRefreshed = com.tom.rv2ide.artificial.auth.ProviderOAuthManager.refreshOAuthTokenIfNeeded(
                        appCtx,
                        activeOAuthAcc!!,
                        forceRefresh = true
                    )
                    if (forceRefreshed != null && forceRefreshed.accessToken.isNotBlank()) {
                        activeOAuthAcc = forceRefreshed
                        resolvedKey = forceRefreshed.accessToken
                        val retried = try {
                            executeSafeGet(client, nextUrl, profile, resolvedKey, activeOAuthAcc?.accountId)
                        } catch (e: Exception) {
                            Pair(statusCode, responseBody)
                        }
                        statusCode = retried.first
                        responseBody = retried.second
                    }
                }
                lastStatusCode = statusCode

                if (statusCode in 200..299) {
                    val pageParseResult = parseDiscoveryPage(
                        protocol = profile.protocol,
                        profile = profile,
                        rawBody = responseBody,
                        baseDiscoveryUrl = baseDiscoveryUrl,
                        discoveredAtMs = nowMs
                    )
                    for (model in pageParseResult.models) {
                        if (seenIds.add(model.id)) {
                            allModels.add(model)
                        }
                    }
                    nextUrl = pageParseResult.nextPageUrl
                } else if (statusCode == 404 && pagesFetched == 1) {
                    // Try alternate common model endpoint path (/v1/models <-> /models)
                    val alternateUrl = when {
                        nextUrl.endsWith("/v1/models") -> nextUrl.replace("/v1/models", "/models")
                        nextUrl.endsWith("/models") -> nextUrl.replace("/models", "/v1/models")
                        else -> null
                    }
                    if (alternateUrl != null && alternateUrl != nextUrl) {
                        val (altCode, altBody) = try {
                            executeSafeGet(client, alternateUrl, profile, resolvedKey)
                        } catch (_: Exception) { Pair(-1, "") }
                        if (altCode in 200..299) {
                            val pageParseResult = parseDiscoveryPage(
                                protocol = profile.protocol,
                                profile = profile,
                                rawBody = altBody,
                                baseDiscoveryUrl = alternateUrl,
                                discoveredAtMs = nowMs
                            )
                            for (model in pageParseResult.models) {
                                if (seenIds.add(model.id)) {
                                    allModels.add(model)
                                }
                            }
                            nextUrl = pageParseResult.nextPageUrl
                            continue
                        }
                    }
                    val redactedError = parseErrorDetail(responseBody, knownSecrets)
                    val fallbackModels = when {
                        isChatGptOAuth -> getCodexDefaultModels(nowMs)
                        isGrok -> getGrokDefaultModels(nowMs)
                        isKimi -> getKimiDefaultModels(nowMs)
                        isAntigravity -> getAntigravityDefaultModels(nowMs)
                        isOpenCode -> getOpenCodeDefaultModels(nowMs)
                        isQwen -> getQwenDefaultModels(nowMs)
                        isGitHubCopilot -> getGitHubCopilotDefaultModels(nowMs)
                        isCerebras -> getCerebrasDefaultModels(nowMs)
                        else -> emptyList()
                    }
                    if (fallbackModels.isNotEmpty()) {
                        return@withContext ModelDiscoveryResult(
                            status = DiscoveryStatus.UNSUPPORTED_ENDPOINT,
                            models = fallbackModels,
                            httpStatusCode = 404,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "HTTP 404 at $nextUrl. $redactedError".trim(),
                            pagesFetched = 0,
                            isLive = false,
                            usedFallback = true,
                            fallbackReason = "HTTP 404"
                        )
                    }
                    return@withContext ModelDiscoveryResult(
                        status = DiscoveryStatus.UNSUPPORTED_ENDPOINT,
                        httpStatusCode = 404,
                        latencyMs = System.currentTimeMillis() - startMs,
                        errorMessage = "Models endpoint not found (HTTP 404 at $nextUrl). $redactedError".trim(),
                        isLive = false
                    )
                } else {
                    val redactedError = parseErrorDetail(responseBody, knownSecrets)
                    val errStatus = when (statusCode) {
                        401, 403 -> DiscoveryStatus.AUTH_ERROR
                        404, 405, 501 -> DiscoveryStatus.UNSUPPORTED_ENDPOINT
                        429 -> DiscoveryStatus.RATE_LIMITED
                        else -> DiscoveryStatus.NETWORK_ERROR
                    }
                    val fallbackModels = when {
                        isChatGptOAuth -> getCodexDefaultModels(nowMs)
                        isGrok -> getGrokDefaultModels(nowMs)
                        isKimi -> getKimiDefaultModels(nowMs)
                        isAntigravity -> getAntigravityDefaultModels(nowMs)
                        isOpenCode -> getOpenCodeDefaultModels(nowMs)
                        isQwen -> getQwenDefaultModels(nowMs)
                        isGitHubCopilot -> getGitHubCopilotDefaultModels(nowMs)
                        isCerebras -> getCerebrasDefaultModels(nowMs)
                        else -> emptyList()
                    }
                    if (fallbackModels.isNotEmpty()) {
                        return@withContext ModelDiscoveryResult(
                            status = errStatus,
                            models = fallbackModels,
                            httpStatusCode = statusCode,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "HTTP $statusCode at $nextUrl: $redactedError",
                            pagesFetched = 0,
                            isLive = false,
                            usedFallback = true,
                            fallbackReason = "HTTP $statusCode"
                        )
                    }
                    return@withContext when (statusCode) {
                        401, 403 -> ModelDiscoveryResult(
                            status = DiscoveryStatus.AUTH_ERROR,
                            httpStatusCode = statusCode,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "Authentication failed (HTTP $statusCode at $nextUrl): $redactedError",
                            isLive = false
                        )
                        404, 405, 501 -> ModelDiscoveryResult(
                            status = DiscoveryStatus.UNSUPPORTED_ENDPOINT,
                            httpStatusCode = statusCode,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "Model discovery endpoint not supported by ${profile.displayName} (HTTP $statusCode at $nextUrl). Enter a model ID manually.",
                            isLive = false
                        )
                        429 -> ModelDiscoveryResult(
                            status = DiscoveryStatus.RATE_LIMITED,
                            httpStatusCode = statusCode,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "Rate limit exceeded while fetching models (HTTP 429 at $nextUrl): $redactedError",
                            isLive = false
                        )
                        else -> ModelDiscoveryResult(
                            status = DiscoveryStatus.NETWORK_ERROR,
                            httpStatusCode = statusCode,
                            latencyMs = System.currentTimeMillis() - startMs,
                            errorMessage = "HTTP $statusCode from $nextUrl: $redactedError",
                            isLive = false
                        )
                    }
                }
            }

            if (allModels.isEmpty()) {
                val fallbacks = when {
                    isChatGptOAuth -> getCodexDefaultModels(nowMs)
                    isGrok -> getGrokDefaultModels(nowMs)
                    isKimi -> getKimiDefaultModels(nowMs)
                    isAntigravity -> getAntigravityDefaultModels(nowMs)
                    isOpenCode -> getOpenCodeDefaultModels(nowMs)
                    isQwen -> getQwenDefaultModels(nowMs)
                    isGitHubCopilot -> getGitHubCopilotDefaultModels(nowMs)
                    isCerebras -> getCerebrasDefaultModels(nowMs)
                    else -> emptyList()
                }
                if (fallbacks.isNotEmpty()) {
                    return@withContext ModelDiscoveryResult(
                        status = DiscoveryStatus.EMPTY,
                        models = fallbacks,
                        httpStatusCode = lastStatusCode,
                        latencyMs = System.currentTimeMillis() - startMs,
                        errorMessage = "Live endpoint returned 0 models",
                        pagesFetched = pagesFetched,
                        isLive = false,
                        usedFallback = true,
                        fallbackReason = "0 live models returned"
                    )
                }
            }
            val finalStatus = if (allModels.isEmpty()) DiscoveryStatus.EMPTY else DiscoveryStatus.SUCCESS
            ModelDiscoveryResult(
                status = finalStatus,
                models = allModels,
                httpStatusCode = lastStatusCode,
                latencyMs = System.currentTimeMillis() - startMs,
                pagesFetched = pagesFetched,
                isLive = allModels.isNotEmpty(),
                usedFallback = false
            )
        } catch (e: InsecureEndpointException) {
            ModelDiscoveryResult(
                status = DiscoveryStatus.NETWORK_ERROR,
                httpStatusCode = -1,
                latencyMs = System.currentTimeMillis() - startMs,
                errorMessage = SecretRedactor.redact(e.message, knownSecrets),
                isLive = false
            )
        } catch (e: UnsafeUrlException) {
            ModelDiscoveryResult(
                status = DiscoveryStatus.NETWORK_ERROR,
                httpStatusCode = -1,
                latencyMs = System.currentTimeMillis() - startMs,
                errorMessage = SecretRedactor.redact(e.message, knownSecrets),
                isLive = false
            )
        } catch (e: MalformedApiResponseException) {
            ModelDiscoveryResult(
                status = DiscoveryStatus.PARSE_ERROR,
                httpStatusCode = 200,
                latencyMs = System.currentTimeMillis() - startMs,
                errorMessage = SecretRedactor.redact(e.message, knownSecrets),
                isLive = false
            )
        } catch (e: SocketTimeoutException) {
            ModelDiscoveryResult(
                status = DiscoveryStatus.NETWORK_ERROR,
                httpStatusCode = 408,
                latencyMs = System.currentTimeMillis() - startMs,
                errorMessage = "Connection timed out while fetching models from ${profile.displayName}.",
                isLive = false
            )
        } catch (e: Exception) {
            val safeErr = SecretRedactor.safeErrorMessage(e, knownSecrets)
            val errHost = runCatching { URL(UrlNormalizer.normalizeBaseUrl(profile.baseUrl)).host.lowercase(java.util.Locale.ROOT) }.getOrDefault("")
            val lowerId = profile.id.trim().lowercase(java.util.Locale.ROOT)
            val isBuiltInMatch = profile.isBuiltInPreset || lowerId in setOf("openai", "grok", "kimi", "antigravity", "agy", "opencode")
            val isChatGptOAuth = isBuiltInMatch && (lowerId == "openai" || errHost == "api.openai.com" || errHost == "chatgpt.com") &&
                    (cleanKey.startsWith("ey") || cleanKey.length > 200 || cleanKey.isBlank())
            val isGrok = isBuiltInMatch && (lowerId == "grok" || errHost == "api.x.ai" || errHost == "cli-chat-proxy.grok.com" || errHost == "grok.com")
            val isKimi = isBuiltInMatch && (lowerId == "kimi" || errHost == "api.kimi.ai" || errHost == "api.moonshot.cn")
            val isAntigravity = isBuiltInMatch && (lowerId == "antigravity" || lowerId == "agy")

            val fallbacks = when {
                isChatGptOAuth -> getCodexDefaultModels(System.currentTimeMillis())
                isGrok -> getGrokDefaultModels(System.currentTimeMillis())
                isKimi -> getKimiDefaultModels(System.currentTimeMillis())
                isAntigravity -> getAntigravityDefaultModels(System.currentTimeMillis())
                else -> emptyList()
            }
            if (fallbacks.isNotEmpty()) {
                ModelDiscoveryResult(
                    status = DiscoveryStatus.NETWORK_ERROR,
                    models = fallbacks,
                    httpStatusCode = -1,
                    latencyMs = System.currentTimeMillis() - startMs,
                    errorMessage = "Discovery failed: $safeErr",
                    pagesFetched = 0,
                    isLive = false,
                    usedFallback = true,
                    fallbackReason = safeErr.take(60)
                )
            } else {
                ModelDiscoveryResult(
                    status = DiscoveryStatus.NETWORK_ERROR,
                    httpStatusCode = -1,
                    latencyMs = System.currentTimeMillis() - startMs,
                    errorMessage = "Discovery failed: $safeErr",
                    isLive = false
                )
            }
        }
    }

    /**
     * Executes a GET request with manual redirect handling so credentials are never leaked
     * to a cross-origin redirect host or downgraded to cleartext HTTP without permission.
     */
    private fun executeSafeGet(
        client: OkHttpClient,
        initialUrlString: String,
        profile: ProviderProfile,
        apiKey: String,
        accountId: String? = null
    ): Pair<Int, String> {
        var currentUrl = EndpointSecurityValidator.validateEndpointUrl(initialUrlString, profile.allowCleartextHttp)
        val originalUrl = currentUrl
        var stripCredentials = false

        for (hop in 0..MAX_REDIRECTS) {
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "application/json")

            // Add non-secret custom headers
            for ((k, v) in profile.customHeaders) {
                if (k.isNotBlank()) {
                    reqBuilder.header(k.trim(), v)
                }
            }

            // Add API version header if configured
            if (!profile.apiVersionHeaderName.isNullOrBlank() && !profile.apiVersionHeaderValue.isNullOrBlank()) {
                reqBuilder.header(profile.apiVersionHeaderName.trim(), profile.apiVersionHeaderValue.trim())
            } else if (profile.protocol == ApiProtocol.ANTHROPIC_MESSAGES) {
                reqBuilder.header("anthropic-version", "2023-06-01")
            }

            val reqHost = currentUrl.host.lowercase(java.util.Locale.ROOT)
            val lowerId = profile.id.trim().lowercase(java.util.Locale.ROOT)
            val isBuiltIn = profile.isBuiltInPreset || lowerId in setOf("openai", "grok", "kimi", "antigravity", "agy", "github")
            if (isBuiltIn && (reqHost == "chatgpt.com" ||
                ((lowerId == "openai" || reqHost == "api.openai.com") && (apiKey.startsWith("ey") || apiKey.length > 200)))) {
                reqBuilder.header("originator", "kelivo")
                reqBuilder.header("version", "0.159.0")
                reqBuilder.header("User-Agent", "Kelivo")
                reqBuilder.header("OpenAI-Beta", "responses=experimental")
                val jwtMeta = extractChatGptJwtMeta(apiKey)
                val acctId = accountId?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") } ?: jwtMeta.first
                if (!acctId.isNullOrBlank()) {
                    reqBuilder.header("chatgpt-account-id", acctId)
                }
                jwtMeta.second?.let { res ->
                    reqBuilder.header("x-openai-internal-codex-residency", res)
                }
            }
            if (isBuiltIn && (lowerId == "grok" || reqHost == "api.x.ai" || reqHost == "cli-chat-proxy.grok.com" || reqHost == "grok.com")) {
                reqBuilder.header("X-XAI-Token-Auth", "xai-grok-cli")
                reqBuilder.header("User-Agent", "GrokCLI/1.0")
            }
            if (isBuiltIn && (lowerId == "kimi" || reqHost == "api.kimi.ai" || reqHost == "api.moonshot.cn")) {
                reqBuilder.header("User-Agent", "KimiCLI/1.0")
                reqBuilder.header("X-Msh-Platform", "kimi_code_cli")
                reqBuilder.header("X-Msh-Version", "1.0.0")
                reqBuilder.header("Accept", "application/json")
            }
            if (isBuiltIn && (lowerId == "antigravity" || lowerId == "agy")) {
                reqBuilder.header("User-Agent", "AntigravityCLI/1.0")
            }
            if (isBuiltIn && (lowerId == "github" || reqHost == "api.githubcopilot.com")) {
                reqBuilder.header("Copilot-Integration-Id", "vscode-chat")
                reqBuilder.header("Editor-Version", "vscode/1.95.0")
                reqBuilder.header("Editor-Plugin-Version", "copilot-chat/0.22.4")
                reqBuilder.header("User-Agent", "GithubCopilot/1.155.0")
            }

            // Attach authentication only if we haven't redirected to a different origin
            if (!stripCredentials && apiKey.isNotBlank()) {
                applyAuthHeader(reqBuilder, profile, apiKey)
            }

            client.newCall(reqBuilder.build()).execute().use { response ->
                val code = response.code
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = response.header("Location")
                        ?: return Pair(code, response.body?.string().orEmpty())
                    val resolvedRedirect = URL(currentUrl, location)
                    EndpointSecurityValidator.validateRedirectTarget(originalUrl, resolvedRedirect, profile.allowCleartextHttp)
                    if (EndpointSecurityValidator.shouldStripCredentialsOnRedirect(originalUrl, resolvedRedirect)) {
                        stripCredentials = true
                    }
                    currentUrl = resolvedRedirect
                } else {
                    return Pair(code, response.body?.string().orEmpty())
                }
            }
        }
        throw UnsafeUrlException("Too many redirects (exceeded $MAX_REDIRECTS) from ${originalUrl.host}.")
    }

    private fun applyAuthHeader(
        builder: Request.Builder,
        profile: ProviderProfile,
        apiKey: String
    ) {
        when (profile.authStyle) {
            AuthStyle.BEARER_HEADER -> builder.header("Authorization", "Bearer $apiKey")
            AuthStyle.X_API_KEY_HEADER -> builder.header("x-api-key", apiKey)
            AuthStyle.X_GOOG_API_KEY_HEADER, AuthStyle.QUERY_PARAM_KEY -> builder.header("x-goog-api-key", apiKey)
            AuthStyle.CUSTOM_HEADER -> {
                val hName = profile.customAuthHeaderName?.ifBlank { "Authorization" } ?: "Authorization"
                builder.header(hName, apiKey)
            }
            AuthStyle.NONE -> {}
        }
    }

    private fun extractChatGptJwtMeta(token: String): Pair<String?, String?> {
        return try {
            val parts = token.trim().split(".")
            if (parts.size < 2) return Pair(null, null)
            val decoded = String(
                android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING),
                Charsets.UTF_8
            )
            val json = JSONObject(decoded)
            val auth = json.optJSONObject("https://api.openai.com/auth")
            val profileObj = json.optJSONObject("https://api.openai.com/profile")
            val accId = auth?.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
                ?: profileObj?.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
                ?: json.optString("chatgpt_account_id")?.takeIf { it.isNotBlank() && !it.startsWith("auth0|") }
            val residency = auth?.optString("chatgpt_data_residency")?.takeIf { it.isNotBlank() }
                ?: auth?.optString("chatgpt_compute_residency")?.takeIf { it.isNotBlank() }
            Pair(accId, residency)
        } catch (_: Throwable) {
            Pair(null, null)
        }
    }

    internal data class PageParseResult(
        val models: List<DiscoveredModel>,
        val nextPageUrl: String? = null
    )

    internal fun parseDiscoveryPage(
        protocol: ApiProtocol,
        profile: ProviderProfile,
        rawBody: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) {
            throw MalformedApiResponseException("Empty JSON response from ${profile.displayName} models endpoint.")
        }

        try {
            return when (protocol) {
                ApiProtocol.OPENROUTER -> parseOpenRouterModels(profile.id, trimmed, baseDiscoveryUrl, discoveredAtMs)
                ApiProtocol.GEMINI_NATIVE -> parseGeminiNativeModels(profile.id, trimmed, baseDiscoveryUrl, discoveredAtMs)
                ApiProtocol.ANTHROPIC_MESSAGES -> parseAnthropicModels(profile.id, trimmed, baseDiscoveryUrl, discoveredAtMs)
                ApiProtocol.OLLAMA_NATIVE -> parseOllamaModels(profile.id, trimmed, discoveredAtMs)
                ApiProtocol.GEMINI_OPENAI, ApiProtocol.OPENAI_COMPATIBLE ->
                    parseOpenAICompatibleModels(profile.id, protocol, trimmed, baseDiscoveryUrl, discoveredAtMs)
                ApiProtocol.CUSTOM_GENERIC ->
                    parseCustomGenericModels(profile, trimmed, baseDiscoveryUrl, discoveredAtMs)
            }
        } catch (e: MalformedApiResponseException) {
            throw e
        } catch (e: Exception) {
            throw MalformedApiResponseException(
                "Malformed JSON in model catalogue from ${profile.displayName}: ${e.message}",
                e
            )
        }
    }

    private fun parseOpenAICompatibleModels(
        providerId: String,
        protocol: ApiProtocol,
        rawJson: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        if (rawJson.startsWith("[")) {
            val arr = JSONArray(rawJson)
            return PageParseResult(parseStandardModelArray(providerId, protocol, arr, "id", discoveredAtMs))
        }

        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("data")
            ?: root.optJSONArray("models")
            ?: throw MalformedApiResponseException("Expected 'data' or 'models' array in response.")

        val models = parseStandardModelArray(providerId, protocol, arr, "id", discoveredAtMs)
        val nextPageUrl = extractNextPageUrl(root, baseDiscoveryUrl)
        return PageParseResult(models, nextPageUrl)
    }

    private fun parseStandardModelArray(
        providerId: String,
        protocol: ApiProtocol,
        arr: JSONArray,
        idField: String,
        discoveredAtMs: Long
    ): List<DiscoveredModel> {
        val result = mutableListOf<DiscoveredModel>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            when (item) {
                is String -> {
                    val id = item.trim()
                    if (id.isNotEmpty()) {
                        result.add(DiscoveredModel(providerId = providerId, id = id, displayName = id, discoveredAtMs = discoveredAtMs))
                    }
                }
                is JSONObject -> {
                    val visibility = item.optString("visibility", "").trim().lowercase()
                    if (visibility == "hide" || visibility == "hidden") continue

                    var rawId = item.optString("slug").ifBlank {
                        item.optString(idField).ifBlank {
                            item.optString("id").ifBlank { item.optString("name") }
                        }
                    }.trim()
                    if (rawId.isEmpty()) continue

                    // Normalize OpenCode / Gemini prefixed IDs consistently
                    if (protocol == ApiProtocol.GEMINI_OPENAI && rawId.startsWith("models/")) {
                        rawId = rawId.removePrefix("models/")
                    } else if (providerId.equals("opencode", ignoreCase = true) && rawId.startsWith("opencode/", ignoreCase = true)) {
                        rawId = rawId.substringAfter('/')
                    }

                    val displayName = item.optString("title")
                        .ifBlank { item.optString("display_name") }
                        .ifBlank { item.optString("displayName") }
                        .ifBlank { item.optString("name") }
                        .ifBlank { rawId }

                    val ownedBy = item.optString("owned_by").takeIf { it.isNotBlank() }
                    val description = item.optString("description").takeIf { it.isNotBlank() }

                    val ctxLen = when {
                        item.has("context_length") -> item.optInt("context_length").takeIf { it > 0 }
                        item.has("context_window") -> item.optInt("context_window").takeIf { it > 0 }
                        item.has("inputTokenLimit") -> item.optInt("inputTokenLimit").takeIf { it > 0 }
                        item.has("max_model_len") -> item.optInt("max_model_len").takeIf { it > 0 }
                        else -> null
                    }
                    val maxOut = when {
                        item.has("max_completion_tokens") -> item.optInt("max_completion_tokens").takeIf { it > 0 }
                        item.has("outputTokenLimit") -> item.optInt("outputTokenLimit").takeIf { it > 0 }
                        else -> null
                    }

                    // Parse real pricing & free tier flags from provider JSON
                    val pricingObj = item.optJSONObject("pricing")
                    val lowerId = rawId.lowercase()
                    val isKnownFreeModel = (providerId.equals("opencode", ignoreCase = true) &&
                        (lowerId == "big-pickle" || lowerId == "gpt-5-nano" || lowerId.endsWith("-free"))) ||
                        (providerId.equals("openai", ignoreCase = true) &&
                            (lowerId == "gpt-4o-mini" || lowerId == "gpt-5-nano" || lowerId == "o4-mini")) ||
                        providerId.equals("sambanova", ignoreCase = true) ||
                        providerId.equals("nvidia", ignoreCase = true)
                    val isFreeFlag = item.optBoolean("is_free", false) ||
                        item.optBoolean("free", false) ||
                        item.optBoolean("free_tier", false) ||
                        isKnownFreeModel
                    val promptPrice = pricingObj?.optString("prompt")?.takeIf { it.isNotBlank() }
                        ?: if (isFreeFlag) "0" else null
                    val completionPrice = pricingObj?.optString("completion")?.takeIf { it.isNotBlank() }
                        ?: if (isFreeFlag) "0" else null

                    val reqSub = when {
                        item.has("requires_subscription") -> item.optBoolean("requires_subscription")
                        item.has("subscription_required") -> item.optBoolean("subscription_required")
                        item.has("is_subscription_only") -> item.optBoolean("is_subscription_only")
                        item.optString("tier").contains("sub", ignoreCase = true) || item.optString("tier").contains("pro", ignoreCase = true) -> true
                        item.optString("access").contains("sub", ignoreCase = true) || item.optString("access").contains("pro", ignoreCase = true) -> true
                        providerId.contains("openrouter", ignoreCase = true) &&
                            (promptPrice == "0" && completionPrice == "0") && !rawId.endsWith(":free") -> true
                        else -> null
                    }

                    // Parse real modality/vision metadata from provider JSON before falling back to catalog
                    val (inMods, outMods) = extractModalitiesFromJson(item)
                    val catalogMgr = runCatching {
                        com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                            com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                        )
                    }.getOrNull()
                    if (inMods != null) {
                        val apiVision = inMods.any { it.equals("image", ignoreCase = true) || it.equals("vision", ignoreCase = true) }
                        catalogMgr?.registerModel(
                            providerId = providerId,
                            modelId = rawId,
                            displayName = displayName,
                            supportsVision = apiVision,
                            contextLength = ctxLen ?: 128000,
                            maxOutputTokens = maxOut
                        )
                    }
                    val inferred = catalogMgr?.inferCapabilities(providerId, rawId)

                    val finalCaps = if (inferred != null) {
                        inferred.copy(
                            contextLength = ctxLen ?: inferred.contextLength,
                            maxOutputTokens = maxOut ?: inferred.maxOutputTokens,
                            inputModalities = inMods ?: inferred.inputModalities,
                            outputModalities = outMods ?: inferred.outputModalities,
                            pricingPromptPerToken = promptPrice ?: inferred.pricingPromptPerToken,
                            pricingCompletionPerToken = completionPrice ?: inferred.pricingCompletionPerToken,
                            requiresSubscription = reqSub ?: inferred.requiresSubscription
                        )
                    } else {
                        ModelCapabilities(
                            contextLength = ctxLen,
                            maxOutputTokens = maxOut,
                            inputModalities = inMods,
                            outputModalities = outMods,
                            supportsStreaming = TriStateCapability.UNKNOWN,
                            supportsToolCalling = TriStateCapability.UNKNOWN,
                            pricingPromptPerToken = promptPrice,
                            pricingCompletionPerToken = completionPrice,
                            requiresSubscription = reqSub
                        )
                    }

                    result.add(
                        DiscoveredModel(
                            providerId = providerId,
                            id = rawId,
                            displayName = displayName,
                            description = description,
                            ownedBy = ownedBy,
                            capabilities = finalCaps,
                            discoveredAtMs = discoveredAtMs
                        )
                    )
                }
            }
        }
        return result
    }

    private fun parseOpenRouterModels(
        providerId: String,
        rawJson: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val root = JSONObject(rawJson)
        val data = root.optJSONArray("data")
            ?: throw MalformedApiResponseException("OpenRouter response missing 'data' array.")

        val models = mutableListOf<DiscoveredModel>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            if (id.isEmpty()) continue

            val name = obj.optString("name", id).ifBlank { id }
            val desc = obj.optString("description").takeIf { it.isNotBlank() }
            val ctxLen = if (obj.has("context_length")) obj.optInt("context_length").takeIf { it > 0 } else null

            val topProvider = obj.optJSONObject("top_provider")
            val maxCompletion = topProvider?.let {
                if (it.has("max_completion_tokens")) it.optInt("max_completion_tokens").takeIf { v -> v > 0 } else null
            }

            val supportedParams = obj.optJSONArray("supported_parameters")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx -> arr.optString(idx).lowercase().takeIf { it.isNotBlank() } }
            }
            val toolSupport = when {
                supportedParams == null -> TriStateCapability.UNKNOWN
                "tools" in supportedParams || "tool_choice" in supportedParams -> TriStateCapability.SUPPORTED
                id.contains("r1", ignoreCase = true) || id.contains("reasoner", ignoreCase = true) -> TriStateCapability.UNSUPPORTED
                else -> TriStateCapability.UNKNOWN
            }

            val (extractedIn, extractedOut) = extractModalitiesFromJson(obj)
            val inMods = extractedIn
            val outMods = extractedOut
            val catalogMgr = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                )
            }.getOrNull()
            if (inMods != null) {
                val apiVision = inMods.any { it.equals("image", ignoreCase = true) || it.equals("vision", ignoreCase = true) }
                catalogMgr?.registerModel(
                    providerId = providerId,
                    modelId = id,
                    displayName = name,
                    supportsVision = apiVision,
                    supportsTools = toolSupport == TriStateCapability.SUPPORTED,
                    contextLength = ctxLen ?: 128000,
                    maxOutputTokens = maxCompletion
                )
            }
            val inferred = catalogMgr?.inferCapabilities(providerId, id)

            val pricing = obj.optJSONObject("pricing")
            val promptPrice = pricing?.optString("prompt")?.takeIf { it.isNotBlank() }
            val completionPrice = pricing?.optString("completion")?.takeIf { it.isNotBlank() }

            models.add(
                DiscoveredModel(
                    providerId = providerId,
                    id = id,
                    displayName = name,
                    description = desc,
                    capabilities = ModelCapabilities(
                        contextLength = ctxLen ?: inferred?.contextLength,
                        maxOutputTokens = maxCompletion ?: inferred?.maxOutputTokens,
                        inputModalities = inMods ?: inferred?.inputModalities,
                        outputModalities = outMods,
                        supportsStreaming = TriStateCapability.UNKNOWN,
                        supportsToolCalling = if (toolSupport != TriStateCapability.UNKNOWN) toolSupport else (inferred?.supportsToolCalling ?: TriStateCapability.UNKNOWN),
                        supportsThinking = inferred?.supportsThinking ?: TriStateCapability.UNKNOWN,
                        pricingPromptPerToken = promptPrice,
                        pricingCompletionPerToken = completionPrice
                    ),
                    discoveredAtMs = discoveredAtMs
                )
            )
        }

        val nextPageUrl = extractNextPageUrl(root, baseDiscoveryUrl)
        return PageParseResult(models, nextPageUrl)
    }

    private fun parseGeminiNativeModels(
        providerId: String,
        rawJson: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("models")
            ?: root.optJSONArray("data")
            ?: throw MalformedApiResponseException("Gemini models response missing 'models' array.")

        val models = mutableListOf<DiscoveredModel>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawName = obj.optString("name").ifBlank { obj.optString("id") }.trim()
            if (rawName.isEmpty()) continue
            val id = rawName.removePrefix("models/")
            val displayName = obj.optString("displayName", id).ifBlank { id }
            val desc = obj.optString("description").takeIf { it.isNotBlank() }

            val inputLimit = if (obj.has("inputTokenLimit")) obj.optInt("inputTokenLimit").takeIf { it > 0 } else null
            val outputLimit = if (obj.has("outputTokenLimit")) obj.optInt("outputTokenLimit").takeIf { it > 0 } else null

            val methods = obj.optJSONArray("supportedGenerationMethods")?.let { mArr ->
                (0 until mArr.length()).mapNotNull { idx -> mArr.optString(idx) }
            }.orEmpty()

            // Filter out embedding-only models that don't support generateContent if methods are specified
            if (methods.isNotEmpty() && "generateContent" !in methods) {
                continue
            }

            val streamSupport = when {
                methods.isEmpty() -> TriStateCapability.UNKNOWN
                "streamGenerateContent" in methods -> TriStateCapability.SUPPORTED
                else -> TriStateCapability.UNKNOWN
            }
            val (apiInMods, apiOutMods) = extractModalitiesFromJson(obj)
            val catalogMgr = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                )
            }.getOrNull()
            if (apiInMods != null) {
                val apiVision = apiInMods.any { it.equals("image", ignoreCase = true) || it.equals("vision", ignoreCase = true) }
                catalogMgr?.registerModel(
                    providerId = providerId,
                    modelId = id,
                    displayName = displayName,
                    supportsVision = apiVision,
                    contextLength = inputLimit ?: 1048576,
                    maxOutputTokens = outputLimit
                )
            }
            val inferred = catalogMgr?.inferCapabilities(providerId, id)

            models.add(
                DiscoveredModel(
                    providerId = providerId,
                    id = id,
                    displayName = displayName,
                    description = desc,
                    capabilities = ModelCapabilities(
                        contextLength = inputLimit ?: inferred?.contextLength,
                        maxOutputTokens = outputLimit ?: inferred?.maxOutputTokens,
                        inputModalities = apiInMods ?: inferred?.inputModalities,
                        outputModalities = apiOutMods,
                        supportsStreaming = streamSupport,
                        supportsToolCalling = inferred?.supportsToolCalling ?: TriStateCapability.UNKNOWN,
                        supportsThinking = inferred?.supportsThinking ?: TriStateCapability.UNKNOWN,
                        supportsSearchGrounding = inferred?.supportsSearchGrounding ?: TriStateCapability.UNKNOWN
                    ),
                    discoveredAtMs = discoveredAtMs
                )
            )
        }

        val nextPageToken = root.optString("nextPageToken").trim()
        val nextUrl = if (nextPageToken.isNotEmpty()) {
            appendQueryParam(baseDiscoveryUrl, "pageToken", nextPageToken)
        } else null

        return PageParseResult(models, nextUrl)
    }

    private fun parseAnthropicModels(
        providerId: String,
        rawJson: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val root = JSONObject(rawJson)
        val data = root.optJSONArray("data")
            ?: throw MalformedApiResponseException("Anthropic response missing 'data' array.")

        val models = mutableListOf<DiscoveredModel>()
        for (i in 0 until data.length()) {
            val obj = data.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            if (id.isEmpty()) continue
            val displayName = obj.optString("display_name", id).ifBlank { id }
            val (apiInMods, apiOutMods) = extractModalitiesFromJson(obj)
            val catalogMgr = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                )
            }.getOrNull()
            if (apiInMods != null) {
                val apiVision = apiInMods.any { it.equals("image", ignoreCase = true) || it.equals("vision", ignoreCase = true) }
                catalogMgr?.registerModel(providerId = providerId, modelId = id, displayName = displayName, supportsVision = apiVision)
            }
            val inferred = catalogMgr?.inferCapabilities(providerId, id)
            models.add(
                DiscoveredModel(
                    providerId = providerId,
                    id = id,
                    displayName = displayName,
                    ownedBy = "anthropic",
                    capabilities = inferred?.copy(
                        inputModalities = apiInMods ?: inferred.inputModalities,
                        outputModalities = apiOutMods ?: inferred.outputModalities
                    ) ?: ModelCapabilities(inputModalities = apiInMods, outputModalities = apiOutMods),
                    discoveredAtMs = discoveredAtMs
                )
            )
        }

        val hasMore = root.optBoolean("has_more", false)
        val lastId = root.optString("last_id").trim()
        val nextUrl = if (hasMore && lastId.isNotEmpty()) {
            appendQueryParam(baseDiscoveryUrl, "after_id", lastId)
        } else null

        return PageParseResult(models, nextUrl)
    }

    private fun parseOllamaModels(
        providerId: String,
        rawJson: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val root = JSONObject(rawJson)
        // Native /api/tags returns { "models": [ { "name": "llama3:latest", "model": "...", "details": {...} } ] }
        // OpenAI-compatible /v1/models on Ollama returns { "data": [ { "id": "..." } ] }
        val arr = root.optJSONArray("models") ?: root.optJSONArray("data")
            ?: throw MalformedApiResponseException("Ollama response missing 'models' or 'data' array.")

        val models = mutableListOf<DiscoveredModel>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("name")
                .ifBlank { obj.optString("model") }
                .ifBlank { obj.optString("id") }
                .trim()
            if (id.isEmpty()) continue

            val details = obj.optJSONObject("details")
            val family = details?.optString("family")?.takeIf { it.isNotBlank() }
            val paramSize = details?.optString("parameter_size")?.takeIf { it.isNotBlank() }
            val quant = details?.optString("quantization_level")?.takeIf { it.isNotBlank() }
            val descParts = listOfNotNull(family, paramSize, quant)
            val desc = if (descParts.isEmpty()) null else descParts.joinToString(" • ")
            val ollamaCaps = obj.optJSONArray("capabilities")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx -> arr.optString(idx).lowercase().takeIf { it.isNotBlank() } }
            }.orEmpty()
            val families = details?.optJSONArray("families")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx -> arr.optString(idx).lowercase().takeIf { it.isNotBlank() } }
            }.orEmpty()
            val (apiInMods, _) = extractModalitiesFromJson(obj)
            val ollamaVisionMods = when {
                apiInMods != null -> apiInMods
                ollamaCaps.any { it == "vision" || it == "image" } -> listOf("text", "image")
                families.any { it.contains("clip") || it.contains("mllama") || it.contains("vl") } -> listOf("text", "image")
                else -> null
            }
            val inferred = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities(providerId, id)
            }.getOrNull()

            models.add(
                DiscoveredModel(
                    providerId = providerId,
                    id = id,
                    displayName = id,
                    description = desc,
                    ownedBy = "ollama",
                    capabilities = inferred?.copy(
                        inputModalities = ollamaVisionMods ?: inferred.inputModalities,
                        supportsToolCalling = if ("tools" in ollamaCaps) TriStateCapability.SUPPORTED else inferred.supportsToolCalling
                    ) ?: ModelCapabilities(inputModalities = ollamaVisionMods),
                    discoveredAtMs = discoveredAtMs
                )
            )
        }
        return PageParseResult(models.sortedBy { it.id }, null)
    }

    private fun parseCustomGenericModels(
        profile: ProviderProfile,
        rawJson: String,
        baseDiscoveryUrl: String,
        discoveredAtMs: Long
    ): PageParseResult {
        val idField = profile.modelIdJsonField.ifBlank { "id" }
        if (rawJson.startsWith("[")) {
            val arr = JSONArray(rawJson)
            return PageParseResult(parseStandardModelArray(profile.id, profile.protocol, arr, idField, discoveredAtMs))
        }

        val root = JSONObject(rawJson)
        val configuredKey = profile.modelsJsonArrayKey.trim()
        val arr = (if (configuredKey.isNotEmpty()) root.optJSONArray(configuredKey) else null)
            ?: root.optJSONArray("data")
            ?: root.optJSONArray("models")
            ?: root.optJSONArray("items")
            ?: root.optJSONArray("results")
            ?: throw MalformedApiResponseException(
                "Custom API response did not contain a JSON array under '${configuredKey.ifEmpty { "data" }}', 'data', or 'models'."
            )

        val models = parseStandardModelArray(profile.id, profile.protocol, arr, idField, discoveredAtMs)
        val nextPageUrl = extractNextPageUrl(root, baseDiscoveryUrl)
        return PageParseResult(models, nextPageUrl)
    }

    private fun extractModalitiesFromJson(item: JSONObject): Pair<List<String>?, List<String>?> {
        val arch = item.optJSONObject("architecture")
        val modObj = item.optJSONObject("modalities")
        val capsObj = item.optJSONObject("capabilities")

        fun readStringArray(arr: JSONArray?): List<String>? {
            if (arr == null) return null
            val list = (0 until arr.length())
                .mapNotNull { idx -> arr.optString(idx).trim().lowercase().takeIf { it.isNotBlank() } }
            return list.takeIf { it.isNotEmpty() }
        }

        var inMods = readStringArray(item.optJSONArray("input_modalities"))
            ?: readStringArray(item.optJSONArray("inputModalities"))
            ?: readStringArray(item.optJSONArray("supportedInputModalities"))
            ?: readStringArray(arch?.optJSONArray("input_modalities"))
            ?: readStringArray(modObj?.optJSONArray("input"))
            ?: readStringArray(capsObj?.optJSONArray("input"))
            ?: readStringArray(capsObj?.optJSONArray("input_modalities"))
            ?: readStringArray(item.optJSONArray("modalities"))

        if (inMods == null) {
            val explicitVision: Boolean? = when {
                item.has("supports_vision") -> item.optBoolean("supports_vision", false)
                item.has("supportsVision") -> item.optBoolean("supportsVision", false)
                item.has("supports_images") -> item.optBoolean("supports_images", false)
                item.has("supportsImages") -> item.optBoolean("supportsImages", false)
                item.has("vision") -> item.optBoolean("vision", false)
                item.has("multimodal") -> item.optBoolean("multimodal", false)
                capsObj?.has("vision") == true -> capsObj.optBoolean("vision", false)
                capsObj?.has("image") == true -> capsObj.optBoolean("image", false)
                modObj?.has("image") == true -> modObj.optBoolean("image", false)
                capsObj?.has("supports_vision") == true -> capsObj.optBoolean("supports_vision", false)
                capsObj?.has("supportsImages") == true -> capsObj.optBoolean("supportsImages", false)
                item.opt("attachment") is Boolean -> item.optBoolean("attachment", false)
                capsObj?.opt("attachment") is Boolean -> capsObj.optBoolean("attachment", false)
                else -> null
            }
            if (explicitVision == true) {
                inMods = listOf("text", "image")
            } else if (explicitVision == false) {
                inMods = listOf("text")
            }
        }

        val outMods = readStringArray(item.optJSONArray("output_modalities"))
            ?: readStringArray(item.optJSONArray("outputModalities"))
            ?: readStringArray(arch?.optJSONArray("output_modalities"))
            ?: readStringArray(modObj?.optJSONArray("output"))
            ?: readStringArray(capsObj?.optJSONArray("output"))

        return inMods to outMods
    }

    private fun extractNextPageUrl(root: JSONObject, baseDiscoveryUrl: String): String? {
        val nextUrl = root.optString("next").ifBlank { root.optString("next_page_url") }.trim()
        if (nextUrl.startsWith("http://") || nextUrl.startsWith("https://")) {
            return nextUrl
        }
        val nextPageToken = root.optString("next_page_token").ifBlank { root.optString("nextPageToken") }.trim()
        if (nextPageToken.isNotEmpty()) {
            return appendQueryParam(baseDiscoveryUrl, "page_token", nextPageToken)
        }
        val hasMore = root.optBoolean("has_more", false)
        val lastId = root.optString("last_id").trim()
        if (hasMore && lastId.isNotEmpty()) {
            return appendQueryParam(baseDiscoveryUrl, "after", lastId)
        }
        return null
    }

    private fun appendQueryParam(url: String, paramName: String, paramValue: String): String {
        val encoded = URLEncoder.encode(paramValue, "UTF-8")
        // Replace existing param if present, otherwise append
        val regex = Regex("""([?&])${Regex.escape(paramName)}=[^&]*""")
        return if (regex.containsMatchIn(url)) {
            regex.replace(url, "$1$paramName=$encoded")
        } else {
            val sep = if (url.contains("?")) "&" else "?"
            "$url$sep$paramName=$encoded"
        }
    }

    private fun parseErrorDetail(rawError: String, knownSecrets: List<String>): String {
        val trimmed = rawError.trim()
        if (trimmed.isEmpty()) return "No error body returned"
        return try {
            val json = JSONObject(trimmed)
            val errObj = json.optJSONObject("error")
            val msg = when {
                errObj != null -> errObj.optString("message").ifBlank { errObj.optString("detail") }
                json.has("error") && json.optString("error").isNotBlank() -> json.optString("error")
                json.has("message") && json.optString("message").isNotBlank() -> json.optString("message")
                json.has("detail") && json.optString("detail").isNotBlank() -> json.optString("detail")
                else -> trimmed.take(250)
            }
            SecretRedactor.redact(msg, knownSecrets)
        } catch (_: Exception) {
            SecretRedactor.redact(trimmed.take(250), knownSecrets)
        }
    }

    private fun getCodexDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val freeSet = setOf("gpt-4o-mini", "gpt-4o", "o4-mini", "gpt-5-nano")
        val defaults = listOf(
            "gpt-4o-mini" to "GPT-4o Mini (Free / Included)",
            "gpt-4o" to "GPT-4o (Omni Multimodal & Vision)",
            "chatgpt-4o-latest" to "ChatGPT-4o Latest",
            "o4-mini" to "OpenAI o4-mini (Fast Reasoning)",
            "o3-mini" to "OpenAI o3-mini (High-Speed Reasoning)",
            "o1" to "OpenAI o1 (Advanced Reasoning)",
            "gpt-4-turbo" to "GPT-4 Turbo"
        )
        return defaults.map { (id, name) ->
            val inferred = try {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("openai", id)
            } catch (_: Exception) { null }
            val base = inferred ?: ModelCapabilities(
                supportsStreaming = TriStateCapability.SUPPORTED,
                supportsToolCalling = TriStateCapability.SUPPORTED
            )
            val caps = if (id in freeSet) {
                base.copy(pricingPromptPerToken = "0", pricingCompletionPerToken = "0")
            } else base

            DiscoveredModel(
                providerId = "openai",
                id = id,
                displayName = name,
                capabilities = caps,
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getGrokDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "grok-4-1-fast-reasoning" to "Grok 4.1 Fast Reasoning",
            "grok-4-fast-reasoning" to "Grok 4 Fast Reasoning",
            "grok-code-fast-1" to "Grok Code Fast 1",
            "grok-3" to "Grok 3 (Deep Thinking & Multimodal)",
            "grok-3-mini" to "Grok 3 Mini (Fast Reasoning)",
            "grok-beta" to "Grok Beta",
            "grok-2-latest" to "Grok 2 Latest (Vision & Tools)"
        )
        return defaults.map { (id, name) ->
            val inferred = try {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("grok", id)
            } catch (_: Exception) { null }

            DiscoveredModel(
                providerId = "grok",
                id = id,
                displayName = name,
                capabilities = inferred ?: ModelCapabilities(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED
                ),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getKimiDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "kimi-k3.1-pro" to "Kimi 3.1 Pro (Flagship Coding & Reasoning)",
            "kimi-k3.1-pro-highspeed" to "Kimi 3.1 Pro High-Speed",
            "kimi-for-coding" to "Kimi for Coding (Optimized)",
            "kimi-for-coding-highspeed" to "Kimi for Coding Highspeed",
            "k3" to "Kimi K3",
            "k3-256k" to "Kimi K3 256k Long Context",
            "moonshot-v1-8k" to "Moonshot v1 8k",
            "moonshot-v1-32k" to "Moonshot v1 32k",
            "moonshot-v1-128k" to "Moonshot v1 128k"
        )
        return defaults.map { (id, name) ->
            val inferred = try {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("kimi", id)
            } catch (_: Exception) { null }

            DiscoveredModel(
                providerId = "kimi",
                id = id,
                displayName = name,
                capabilities = inferred ?: ModelCapabilities(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED
                ),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getAntigravityDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "gemini-3.8-flash-high" to "Gemini 3.8 Flash (High Reasoning)",
            "gemini-3.8-flash-medium" to "Gemini 3.8 Flash (Medium)",
            "gemini-3.8-flash-low" to "Gemini 3.8 Flash (Low Latency)",
            "claude-sonnet-4-6" to "Claude Sonnet 4.6 (Thinking)",
            "claude-opus-4-6-thinking" to "Claude Opus 4.6 (Deep Thinking)",
            "gpt-oss-120b-medium" to "GPT-OSS 120B (Medium)",
            "gemini-2.5-pro" to "Gemini 2.5 Pro (Antigravity Thinking)",
            "gemini-2.5-flash" to "Gemini 2.5 Flash (Ultra Fast)"
        )
        return defaults.map { (id, name) ->
            val inferred = try {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("antigravity", id)
            } catch (_: Exception) { null }

            val base = inferred ?: ModelCapabilities(
                supportsStreaming = TriStateCapability.SUPPORTED,
                supportsToolCalling = TriStateCapability.SUPPORTED
            )
            DiscoveredModel(
                providerId = "antigravity",
                id = id,
                displayName = name,
                capabilities = base.copy(pricingPromptPerToken = "0", pricingCompletionPerToken = "0"),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getOpenCodeDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            Triple("big-pickle", "OpenCode Big Pickle (Free Coding)", true),
            Triple("gpt-5-nano", "GPT-5 Nano (Free Tier)", true),
            Triple("minimax-m2.5-free", "MiniMax M2.5 Free", true),
            Triple("qwen3-coder", "Qwen 3 Coder (Zen)", false),
            Triple("claude-sonnet-4-5", "Claude Sonnet 4.5 (Zen)", false),
            Triple("gemini-2.5-pro", "Gemini 2.5 Pro (Zen)", false)
        )
        return defaults.map { (id, name, isFree) ->
            val inferred = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("opencode", id)
            }.getOrNull()
            val base = inferred ?: ModelCapabilities(
                supportsStreaming = TriStateCapability.SUPPORTED,
                supportsToolCalling = TriStateCapability.SUPPORTED
            )
            DiscoveredModel(
                providerId = "opencode",
                id = id,
                displayName = name,
                capabilities = base.copy(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED,
                    pricingPromptPerToken = if (isFree) "0" else null,
                    pricingCompletionPerToken = if (isFree) "0" else null
                ),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getQwenDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "qwen3-coder-plus" to "Qwen 3 Coder Plus (Free OAuth)",
            "qwen3-coder-flash" to "Qwen 3 Coder Flash",
            "coder-model" to "Qwen Coder Model (OAuth)",
            "vision-model" to "Qwen Vision Model (OAuth)",
            "qwen-max" to "Qwen Max",
            "qwen-plus" to "Qwen Plus"
        )
        return defaults.map { (id, name) ->
            val inferred = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("qwen", id)
            }.getOrNull()
            DiscoveredModel(
                providerId = "qwen",
                id = id,
                displayName = name,
                capabilities = inferred ?: ModelCapabilities(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED
                ),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getGitHubCopilotDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "gpt-4.1" to "GPT-4.1 (Copilot)",
            "gpt-4o" to "GPT-4o (Copilot)",
            "claude-sonnet-4" to "Claude Sonnet 4 (Copilot)",
            "gemini-2.5-pro" to "Gemini 2.5 Pro (Copilot)",
            "o4-mini" to "o4-mini (Copilot)",
            "o3-mini" to "o3-mini (Copilot)"
        )
        return defaults.map { (id, name) ->
            val inferred = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("github", id)
            }.getOrNull()
            DiscoveredModel(
                providerId = "github",
                id = id,
                displayName = name,
                capabilities = inferred ?: ModelCapabilities(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED
                ),
                discoveredAtMs = nowMs
            )
        }
    }

    private fun getCerebrasDefaultModels(nowMs: Long): List<DiscoveredModel> {
        val defaults = listOf(
            "qwen-3-32b" to "Qwen 3 32B (Cerebras Ultra-Fast)",
            "llama-3.3-70b" to "Llama 3.3 70B (Cerebras)",
            "llama3.1-8b" to "Llama 3.1 8B (Cerebras)",
            "gpt-oss-120b" to "GPT-OSS 120B (Cerebras)"
        )
        return defaults.map { (id, name) ->
            val inferred = runCatching {
                com.tom.rv2ide.artificial.models.ModelCatalogManager.getInstance(
                    com.tom.rv2ide.app.IDEApplication.instance.applicationContext
                ).inferCapabilities("cerebras", id)
            }.getOrNull()
            DiscoveredModel(
                providerId = "cerebras",
                id = id,
                displayName = name,
                capabilities = inferred ?: ModelCapabilities(
                    supportsStreaming = TriStateCapability.SUPPORTED,
                    supportsToolCalling = TriStateCapability.SUPPORTED
                ),
                discoveredAtMs = nowMs
            )
        }
    }
}
