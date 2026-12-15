/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Strictly Read-Only Antigravity Quota API Client.
 */

package com.tom.rv2ide.artificial.quota

import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class QuotaApiResponse {
    data class Success(
        val json: JSONObject,
        val durationMs: Long,
        val endpointUsed: String,
        val diagnosticHint: String = ""
    ) : QuotaApiResponse()
    data class Failure(
        val httpStatus: Int?,
        val message: String,
        val exception: Throwable?,
        val durationMs: Long,
        val endpointUsed: String = ""
    ) : QuotaApiResponse()
}

/**
 * Dedicated READ-ONLY client for fetching Antigravity quota telemetry.
 * Does not mutate OAuth tokens, scopes, redirect URIs, or active sessions.
 */
class AntigravityQuotaApiClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
) {
    companion object {
        private const val TAG = "AntigravityQuotaApi"
        const val ENDPOINT_PROD = "https://cloudcode-pa.googleapis.com"
        const val ENDPOINT_DAILY = "https://daily-cloudcode-pa.googleapis.com"
        const val ENDPOINT_SANDBOX = "https://daily-cloudcode-pa.sandbox.googleapis.com"

        val USER_AGENT: String
            get() = com.tom.rv2ide.artificial.auth.AntigravityManager.getUserAgent()
    }

    private fun getSanitizedHeaders(token: String): Map<String, String> {
        return mapOf(
            "Authorization" to "Bearer $token",
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "X-Goog-Api-Client" to "gl-node/22.17.0",
            "Client-Metadata" to """{"ideType":"ANTIGRAVITY","ideName":"antigravity","ideVersion":"${com.tom.rv2ide.artificial.auth.AntigravityManager.getClientVersion()}","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}"""
        )
    }

    /**
     * Issues an optimized authenticated read-only request for user quota summary.
     * Logs request lifecycle safely without exposing bearer tokens.
     */
    suspend fun fetchQuotaSummary(token: String, projectId: String? = null): QuotaApiResponse = withContext(Dispatchers.IO) {
        val initialResolved = com.tom.rv2ide.artificial.auth.AntigravityManager.resolveValidTokenSync(token)
        var tokenToUse = if (initialResolved.isNotBlank()) initialResolved else token.trim()
        if (tokenToUse.isBlank()) {
            return@withContext QuotaApiResponse.Failure(
                httpStatus = 401,
                message = "Missing access token for Antigravity quota",
                exception = null,
                durationMs = 0L
            )
        }

        val resolvedProj = if (projectId.isNullOrBlank() || projectId == com.tom.rv2ide.artificial.auth.AntigravityManager.FALLBACK_PROJECT) {
            try {
                com.tom.rv2ide.artificial.auth.AntigravityManager.loadCodeAssist(tokenToUse).first
            } catch (_: Throwable) {
                projectId
            }
        } else {
            projectId
        }

        val endpoints = listOf(ENDPOINT_PROD, ENDPOINT_DAILY, ENDPOINT_SANDBOX)
        val payloadBodies = buildList {
            if (!resolvedProj.isNullOrBlank()) {
                add("""{"project":"$resolvedProj"}""")
                add("""{"project":"$resolvedProj","metadata":{"ideType":"ANTIGRAVITY","ideName":"antigravity","extensionName":"antigravity","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
            }
            add("{}")
            add("""{"metadata":{"ideType":"ANTIGRAVITY","ideName":"antigravity","extensionName":"antigravity","platform":"PLATFORM_UNSPECIFIED","pluginType":"GEMINI"}}""")
        }

        var tokenRefreshedOnAuthError = false
        val overallStart = System.currentTimeMillis()
        val attemptDiagnostics = mutableListOf<String>()

        fun shortHost(url: String): String {
            return url.removePrefix("https://").substringBefore("/").substringBefore(".googleapis.com")
        }

        fun hasValidModelsPayload(json: JSONObject): Boolean {
            val resp = json.optJSONObject("response") ?: json
            val modelsObj = json.optJSONObject("models") ?: resp.optJSONObject("models")
            if (modelsObj != null && modelsObj.length() > 0) return true
            val modelsArr = json.optJSONArray("models") ?: resp.optJSONArray("models")
            if (modelsArr != null && modelsArr.length() > 0) return true
            val groups = resp.optJSONArray("groups")
            if (groups != null && groups.length() > 0) return true
            val buckets = resp.optJSONArray("buckets")
            return buckets != null && buckets.length() > 0
        }

        fun hasValidBucketsPayload(json: JSONObject): Boolean {
            val resp = json.optJSONObject("response")
                ?: json.optJSONObject("userQuota")
                ?: json.optJSONObject("quotaSummary")
                ?: json
            val groups = resp.optJSONArray("groups")
            if (groups != null && groups.length() > 0) return true
            val buckets = resp.optJSONArray("buckets")
            if (buckets != null && buckets.length() > 0) return true
            return json.has("accountQuota") || json.has("quotaInfo")
        }

        data class MethodFetchResult(
            val json: JSONObject?,
            val url: String?,
            val lastHttpStatus: Int?,
            val lastErrorMessage: String,
            val lastException: Throwable?,
            val lastEndpointAttempted: String
        )

        fun executePost(url: String, bodyContent: String, bearer: String): Triple<Int, String, String> {
            val body = bodyContent.toRequestBody("application/json".toMediaType())
            val requestBuilder = Request.Builder()
                .url(url)
                .post(body)
            getSanitizedHeaders(bearer).forEach { (k, v) -> requestBuilder.header(k, v) }
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val code = response.code
                val respBody = response.body?.string().orEmpty()
                return Triple(code, respBody, response.message)
            }
        }

        suspend fun fetchMethodFirstSuccess(
            methods: List<String>,
            validator: (JSONObject) -> Boolean
        ): MethodFetchResult {
            var localStatus: Int? = null
            var localMsg = "No quota telemetry returned"
            var localEx: Throwable? = null
            var localEndpoint = ""
            var fallbackEmptyJson: Pair<JSONObject, String>? = null

            for (method in methods) {
                for (endpoint in endpoints) {
                    var authRejectedThisEndpoint = false
                    for (bodyContent in payloadBodies) {
                        if (authRejectedThisEndpoint) break
                        val reqStart = System.currentTimeMillis()
                        val url = "$endpoint/$method"
                        localEndpoint = url
                        try {
                            var (statusCode, responseBody, statusText) = executePost(url, bodyContent, tokenToUse)
                            if ((statusCode == 401 || statusCode == 403) && !tokenRefreshedOnAuthError) {
                                val refreshed = com.tom.rv2ide.artificial.auth.AntigravityManager.forceRefreshTokenSync(tokenToUse)
                                tokenRefreshedOnAuthError = true
                                if (!refreshed.isNullOrBlank()) {
                                    tokenToUse = refreshed
                                    val retry = executePost(url, bodyContent, tokenToUse)
                                    statusCode = retry.first
                                    responseBody = retry.second
                                    statusText = retry.third
                                }
                            }
                            val reqDuration = System.currentTimeMillis() - reqStart
                            Log.d(TAG, "[QUOTA_RESP] HTTP $statusCode from $url in ${reqDuration}ms")

                            if (statusCode in 200..299 && responseBody.isNotBlank()) {
                                val parsed = JSONObject(responseBody)
                                if (validator(parsed)) {
                                    return MethodFetchResult(
                                        json = parsed,
                                        url = url,
                                        lastHttpStatus = statusCode,
                                        lastErrorMessage = "",
                                        lastException = null,
                                        lastEndpointAttempted = url
                                    )
                                } else {
                                    if (fallbackEmptyJson == null) {
                                        fallbackEmptyJson = parsed to url
                                    }
                                    localStatus = statusCode
                                    localMsg = "HTTP 200 @ ${shortHost(endpoint)} (empty payload)"
                                    attemptDiagnostics.add("${shortHost(endpoint)}/$method: 200 empty")
                                }
                            } else {
                                localStatus = statusCode
                                localMsg = when (statusCode) {
                                    401 -> "HTTP 401 Unauthorized @ ${shortHost(endpoint)}"
                                    403 -> "HTTP 403 Forbidden @ ${shortHost(endpoint)}"
                                    404 -> "HTTP 404 Not Found @ ${shortHost(endpoint)}"
                                    429 -> "HTTP 429 Rate limited @ ${shortHost(endpoint)}"
                                    else -> "HTTP $statusCode @ ${shortHost(endpoint)}: $statusText"
                                }
                                attemptDiagnostics.add("${shortHost(endpoint)}/$method: $statusCode")
                                if (statusCode == 401 || statusCode == 403 || statusCode == 404) {
                                    // Try next endpoint rather than hammering same endpoint with different payloads
                                    authRejectedThisEndpoint = true
                                }
                            }
                        } catch (e: IOException) {
                            localEx = e
                            localMsg = "${e.message ?: "Network I/O error"} @ ${shortHost(endpoint)}"
                            attemptDiagnostics.add("${shortHost(endpoint)}: IO")
                            Log.w(TAG, "[QUOTA_IO_ERROR] $url: ${e.message}")
                            break
                        } catch (e: Exception) {
                            localEx = e
                            localMsg = "${e.message ?: "Response parsing error"} @ ${shortHost(endpoint)}"
                            attemptDiagnostics.add("${shortHost(endpoint)}: parseErr")
                            Log.e(TAG, "[QUOTA_PARSE_ERROR] $url: ${e.message}")
                        }
                    }
                }
            }

            if (fallbackEmptyJson != null) {
                return MethodFetchResult(
                    json = fallbackEmptyJson.first,
                    url = fallbackEmptyJson.second,
                    lastHttpStatus = 200,
                    lastErrorMessage = localMsg,
                    lastException = null,
                    lastEndpointAttempted = fallbackEmptyJson.second
                )
            }
            return MethodFetchResult(
                json = null,
                url = null,
                lastHttpStatus = localStatus,
                lastErrorMessage = localMsg,
                lastException = localEx,
                lastEndpointAttempted = localEndpoint
            )
        }

        // 1. Fetch per-model quota telemetry (remainingFraction + resetTime)
        val modelsRes = fetchMethodFirstSuccess(listOf("v1internal:fetchAvailableModels"), ::hasValidModelsPayload)
        // 2. Fetch bucket/group quota summary independently (never poisoned by an earlier fallback attempt status)
        val allAuthFailedOnModels = modelsRes.json == null && (modelsRes.lastHttpStatus == 401 || modelsRes.lastHttpStatus == 403)
        val bucketsRes = if (allAuthFailedOnModels) {
            null
        } else {
            fetchMethodFirstSuccess(
                listOf("v1internal:retrieveUserQuota", "v1internal:retrieveUserQuotaSummary"),
                ::hasValidBucketsPayload
            )
        }

        val totalDuration = System.currentTimeMillis() - overallStart
        if (modelsRes.json == null && bucketsRes?.json == null) {
            val diagEndpoint = bucketsRes?.lastEndpointAttempted?.takeIf { it.isNotBlank() } ?: modelsRes.lastEndpointAttempted
            val diagMsg = bucketsRes?.lastErrorMessage?.takeIf { it.isNotBlank() } ?: modelsRes.lastErrorMessage
            val diagStatus = bucketsRes?.lastHttpStatus ?: modelsRes.lastHttpStatus
            return@withContext QuotaApiResponse.Failure(
                httpStatus = diagStatus,
                message = diagMsg,
                exception = bucketsRes?.lastException ?: modelsRes.lastException,
                durationMs = totalDuration,
                endpointUsed = diagEndpoint
            )
        }

        val merged = JSONObject()
        if (modelsRes.json != null) {
            val mJson = modelsRes.json
            mJson.keys().forEach { key -> merged.put(key, mJson.opt(key)) }
        }
        if (bucketsRes?.json != null) {
            val bJson = bucketsRes.json
            bJson.keys().forEach { key ->
                // Preserve models from fetchAvailableModels if buckets response doesn't include models
                if (key != "models" || !merged.has("models")) {
                    merged.put(key, bJson.opt(key))
                }
            }
        }

        val usedEndpoints = listOfNotNull(modelsRes.url, bucketsRes?.url).joinToString(" + ")
        val diagHint = buildString {
            val hostSummary = listOfNotNull(
                modelsRes.url?.let { "${shortHost(it)}:models" },
                bucketsRes?.url?.let { "${shortHost(it)}:buckets" }
            ).joinToString(", ")
            if (hostSummary.isNotBlank()) append(hostSummary)
            if (bucketsRes?.json == null && bucketsRes != null && bucketsRes.lastErrorMessage.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(bucketsRes.lastErrorMessage)
            }
        }

        QuotaApiResponse.Success(
            json = merged,
            durationMs = totalDuration,
            endpointUsed = usedEndpoints,
            diagnosticHint = diagHint
        )
    }
}
