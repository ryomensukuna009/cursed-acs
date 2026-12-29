/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.artificial.completion

import android.content.Context
import android.os.SystemClock
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class TestConnectionResult(
    val success: Boolean,
    val latencyMs: Long,
    val message: String,
)

data class FetchedPredictionModel(
    val id: String,
    val displayName: String,
    val contextWindow: Int? = null,
)

data class FetchModelsResult(
    val success: Boolean,
    val models: List<FetchedPredictionModel>,
    val message: String,
)

data class PredictionQuotaResult(
    val success: Boolean,
    val summary: String,
    val detail: String,
)

/**
 * Lightweight, cancellable HTTP client for Personal AI Code Prediction providers:
 * OpenAI-compatible Chat/Completions, OpenRouter, Groq, DeepSeek FIM, Ollama, and Google Gemini.
 */
object AICodePredictionClient {

  private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
  private val modelsRejectingEffortNone = ConcurrentHashMap.newKeySet<String>()
  private val modelsRejectingThinkingConfig = ConcurrentHashMap.newKeySet<String>()

  private data class ExtractedPrediction(
      val text: String?,
      val hasReasoningOnly: Boolean = false,
  )

  private data class HttpResponseSnapshot(
      val code: Int,
      val message: String,
      val isSuccessful: Boolean,
      val headers: Headers,
      val body: String,
  )

  private data class RequestAttemptState(
      val forceExcludeOnlyReasoning: Boolean = false,
      val omitGeminiThinkingConfig: Boolean = false,
  )

  private enum class CallPhase {
    INIT,
    DNS,
    CONNECTING,
    SENDING_REQUEST,
    WAITING_FOR_READ,
  }

  private class CallPhaseTracker {
    @Volatile var phase: CallPhase = CallPhase.INIT
    @Volatile var connected: Boolean = false
  }

  // Prefer IPv4 addresses first to avoid 10-12s IPv6 blackhole stalls on Indian 4G networks.
  private val ipv4FirstDns =
      object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
          val addresses = Dns.SYSTEM.lookup(hostname)
          if (addresses.size <= 1) {
            return addresses
          }
          val ipv4 = ArrayList<InetAddress>(addresses.size)
          val other = ArrayList<InetAddress>(addresses.size)
          for (address in addresses) {
            if (address is Inet4Address) ipv4.add(address) else other.add(address)
          }
          if (ipv4.isEmpty() || other.isEmpty()) {
            return addresses
          }
          ipv4.addAll(other)
          return ipv4
        }
      }

  private val phaseEventListener =
      object : EventListener() {
        override fun dnsStart(call: Call, domainName: String) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.connected = false
            it.phase = CallPhase.DNS
          }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.connected = false
            it.phase = CallPhase.CONNECTING
          }
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.connected = true
            if (it.phase == CallPhase.INIT ||
                it.phase == CallPhase.DNS ||
                it.phase == CallPhase.CONNECTING) {
              it.phase = CallPhase.SENDING_REQUEST
            }
          }
        }

        override fun requestHeadersStart(call: Call) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.connected = true
            it.phase = CallPhase.SENDING_REQUEST
          }
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.phase = CallPhase.WAITING_FOR_READ
          }
        }

        override fun responseHeadersStart(call: Call) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.phase = CallPhase.WAITING_FOR_READ
          }
        }

        override fun responseBodyStart(call: Call) {
          call.request().tag(CallPhaseTracker::class.java)?.let {
            it.phase = CallPhase.WAITING_FOR_READ
          }
        }
      }

  private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .eventListener(phaseEventListener)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()
  }

  private val testHttpClient: OkHttpClient by lazy {
    httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()
  }

  private fun isOpenRouterEndpoint(config: AICodePredictionConfig): Boolean {
    return config.preset == PredictionProviderPreset.OPENROUTER ||
        config.baseUrl.contains("openrouter.ai", ignoreCase = true)
  }

  private fun isGeminiEndpoint(config: AICodePredictionConfig): Boolean {
    return config.preset == PredictionProviderPreset.GOOGLE_GEMINI ||
        config.baseUrl.contains("generativelanguage.googleapis.com", ignoreCase = true)
  }

  private fun normalizeGeminiModelKey(modelId: String): String {
    return modelId.trim().removePrefix("models/").lowercase(Locale.US)
  }

  private fun isTimeoutException(e: Throwable): Boolean {
    var cur: Throwable? = e
    while (cur != null) {
      if (cur is SocketTimeoutException) return true
      val msg = cur.message.orEmpty()
      if (cur is InterruptedIOException &&
          (msg.isBlank() ||
              msg.contains("timeout", ignoreCase = true) ||
              msg.contains("timed out", ignoreCase = true))) {
        return true
      }
      if (msg.contains("timeout", ignoreCase = true) || msg.contains("timed out", ignoreCase = true)) {
        return true
      }
      cur = cur.cause
    }
    return false
  }

  private fun isConnectTimeout(e: IOException, tracker: CallPhaseTracker?): Boolean {
    val msg = e.message.orEmpty()
    if (msg.contains("connect timed out", ignoreCase = true) ||
        msg.contains("failed to connect", ignoreCase = true)) {
      return true
    }
    if (msg.contains("read timed out", ignoreCase = true)) {
      return false
    }
    return tracker != null &&
        (!tracker.connected || tracker.phase == CallPhase.DNS || tracker.phase == CallPhase.CONNECTING)
  }

  private fun formatTestConnectionIoError(
      e: IOException,
      tracker: CallPhaseTracker?,
      elapsed: Long,
  ): String {
    if (isTimeoutException(e)) {
      return if (isConnectTimeout(e, tracker)) {
        if (tracker?.phase == CallPhase.DNS) {
          "Connect timeout (${elapsed} ms): DNS/network unreachable"
        } else {
          "Connect timeout (${elapsed} ms): network/TLS unreachable before response"
        }
      } else {
        "Read timeout (${elapsed} ms): connected, waiting on model latency"
      }
    }
    return when (e) {
      is UnknownHostException ->
          "DNS error (${elapsed} ms): ${e.message ?: "unknown host"}"
      is ConnectException ->
          "Connect error (${elapsed} ms): ${e.message ?: "connection refused"}"
      is SSLException ->
          "TLS error (${elapsed} ms): ${e.message ?: "handshake failed"}"
      else ->
          "Network error (${elapsed} ms): ${e.message ?: "unreachable"}"
    }
  }

  private fun formatDiagnosticIoError(
      e: IOException,
      tracker: CallPhaseTracker?,
      elapsed: Long,
  ): String {
    if (isTimeoutException(e)) {
      return if (isConnectTimeout(e, tracker)) {
        "Last: connect timeout (${elapsed}ms)"
      } else {
        "Last: read timeout (${elapsed}ms)"
      }
    }
    val msg = e.message?.take(42)?.ifBlank { "network error" } ?: "network error"
    return "Last: $msg"
  }

  private fun isLikelyReasoningModel(modelId: String): Boolean {
    val m = modelId.lowercase(Locale.US)
    return m.contains("qwen3") ||
        m.contains("r1") ||
        m.contains("qwq") ||
        m.contains("thinking") ||
        m.contains("reason") ||
        m.contains("gpt-oss") ||
        m.startsWith("o1") ||
        m.startsWith("o3") ||
        m.startsWith("o4") ||
        m.contains("nemotron") ||
        m.contains("step-") ||
        m.contains("trinity") ||
        m.contains("mimo") ||
        m.contains("deepseek")
  }

  /**
   * Executes a synchronous cancellable prediction call (always invoke on [kotlinx.coroutines.Dispatchers.IO]).
   * [onCallCreated] lets callers cancel an in-flight HTTP call immediately if the user continues typing.
   */
  fun requestPrediction(
      config: AICodePredictionConfig,
      apiKey: String,
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
      onCallCreated: (Call) -> Unit,
      context: Context? = null,
  ): String? {
    return requestPredictions(
        config = config,
        apiKey = apiKey,
        language = language,
        fileName = fileName,
        prefix = prefix,
        suffix = suffix,
        maxSuggestions = 1,
        onCallCreated = onCallCreated,
        context = context,
    ).firstOrNull()
  }

  /**
   * Streams inline AI completions one suggestion line at a time over SSE (`"stream": true`),
   * invoking [onSuggestionReady] live on each completed suggestion line (~300–500 ms for #1).
   * Cleanly falls back to non-streaming [requestPredictions] if the endpoint rejects `stream: true`.
   */
  fun requestPredictionsStreaming(
      config: AICodePredictionConfig,
      apiKey: String,
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
      maxSuggestions: Int = 10,
      onCallCreated: (Call) -> Unit,
      onSuggestionReady: (List<String>) -> Unit,
      context: Context? = null,
  ): List<String> {
    val boundedMax = maxSuggestions.coerceIn(1, 50)
    if (boundedMax == 1) {
      val single =
          requestPredictions(
              config = config,
              apiKey = apiKey,
              language = language,
              fileName = fileName,
              prefix = prefix,
              suffix = suffix,
              maxSuggestions = 1,
              onCallCreated = onCallCreated,
              context = context,
          )
      if (single.isNotEmpty()) {
        onSuggestionReady(single)
      }
      return single
    }

    val startMs = SystemClock.elapsedRealtime()
    val openRouter = isOpenRouterEndpoint(config)
    val gemini = isGeminiEndpoint(config)
    val geminiModelKey = normalizeGeminiModelKey(config.modelId)
    val state =
        RequestAttemptState(
            forceExcludeOnlyReasoning = openRouter && modelsRejectingEffortNone.contains(config.modelId),
            omitGeminiThinkingConfig = gemini && modelsRejectingThinkingConfig.contains(geminiModelKey),
        )
    var activeCall: Call? = null
    var activeTracker: CallPhaseTracker? = null

    try {
      val tracker = CallPhaseTracker()
      activeTracker = tracker
      val request =
          buildPredictionRequest(
              config = config,
              apiKey = apiKey,
              language = language,
              fileName = fileName,
              prefix = prefix,
              suffix = suffix,
              maxSuggestions = boundedMax,
              forceExcludeOnlyReasoning = state.forceExcludeOnlyReasoning,
              omitGeminiThinkingConfig = state.omitGeminiThinkingConfig,
              phaseTracker = tracker,
              stream = true,
          ) ?: return emptyList()

      val call = httpClient.newCall(request)
      activeCall = call
      onCallCreated(call)

      call.execute().use { response ->
        val headerQuota = extractRateLimitSummary(response.headers)
        val contentType = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
        if (!response.isSuccessful) {
          if ((response.code == 400 || response.code == 404 || response.code == 422 || response.code == 501) &&
              !call.isCanceled()) {
            // Custom endpoint rejected stream=true or :streamGenerateContent; cleanly fall back
            response.close()
            val fallback =
                requestPredictions(
                    config = config,
                    apiKey = apiKey,
                    language = language,
                    fileName = fileName,
                    prefix = prefix,
                    suffix = suffix,
                    maxSuggestions = boundedMax,
                    onCallCreated = onCallCreated,
                    context = context,
                )
            if (fallback.isNotEmpty()) {
              onSuggestionReady(fallback)
            }
            return fallback
          }
          val errBody = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
          val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
          if (response.code == 429 && context != null) {
            AICodePredictionStore.recordRateLimit429(
                context,
                parseRetryAfterSeconds(response.headers),
                headerQuota,
            )
          }
          if (context != null) {
            val errSummary = parseErrorMessage(errBody).take(36)
            val diag =
                if (errSummary.isNotBlank()) "Last: HTTP ${response.code} ($errSummary)"
                else "Last: HTTP ${response.code} in ${elapsed}ms"
            AICodePredictionStore.saveLastDiagnostic(context, diag, ok = false)
          }
          return emptyList()
        }

        val isSse = contentType.contains("text/event-stream")
        val isNdjson = contentType.contains("ndjson") || contentType.contains("stream+json")
        if (!isSse && !isNdjson && contentType.contains("json")) {
          // Server ignored stream=true and returned a regular JSON response
          val bodyStr = response.body?.string().orEmpty()
          val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
          val parsed =
              parsePredictionSnapshotList(
                  snapshot =
                      HttpResponseSnapshot(
                          code = response.code,
                          message = response.message,
                          isSuccessful = true,
                          headers = response.headers,
                          body = bodyStr,
                      ),
                  prefix = prefix,
                  suffix = suffix,
                  elapsed = elapsed,
                  maxSuggestions = boundedMax,
                  context = context,
              )
          if (parsed.isNotEmpty()) {
            onSuggestionReady(parsed)
          }
          return parsed
        }

        val collected = LinkedHashSet<String>()
        val rawFullText = StringBuilder()
        val lineBuf = StringBuilder()
        var streamTotalTokens: Long? = null
        val source = response.body?.source() ?: return emptyList()

        fun processCompletedCandidateLine(rawLine: String) {
          if (collected.size >= boundedMax) return
          var cand = rawLine.trim()
          if (cand.isEmpty() || cand == "[" || cand == "]" || cand.startsWith("```")) return
          if (cand.startsWith("\"") && (cand.endsWith("\",") || cand.endsWith("\""))) {
            val trimmedQ = cand.trimEnd(',').trim()
            if (trimmedQ.length >= 2) {
              cand = trimmedQ.substring(1, trimmedQ.length - 1)
                  .replace("\\n", "\n")
                  .replace("\\t", "\t")
                  .replace("\\\"", "\"")
                  .replace("\\\\", "\\")
            }
          }
          val listMatch = Regex("""^(?:\d+[.)]|[-*•])\s+(.+)$""").find(cand)
          if (listMatch != null) {
            cand = listMatch.groupValues[1].trim()
          }
          val cleaned = cleanPredictionOutput(cand, prefix, suffix)
          if (!cleaned.isNullOrBlank() && collected.add(cleaned)) {
            onSuggestionReady(collected.toList())
          }
        }

        fun appendDeltaText(delta: String) {
          if (delta.isEmpty()) return
          rawFullText.append(delta)
          val normalized = delta.replace("\r\n", "\n")
          for (ch in normalized) {
            if (ch == '\n') {
              val completed = lineBuf.toString()
              lineBuf.setLength(0)
              processCompletedCandidateLine(completed)
            } else {
              lineBuf.append(ch)
            }
          }
        }

        while (!call.isCanceled()) {
          val line = source.readUtf8Line() ?: break
          val trimmed = line.trim()
          if (trimmed.isEmpty() || trimmed.startsWith(":")) continue

          val payload =
              when {
                trimmed.startsWith("data:") -> trimmed.removePrefix("data:").trim()
                trimmed.startsWith("{") -> trimmed
                else -> continue
              }
          if (payload == "[DONE]") break
          if (!payload.startsWith("{")) continue

          val obj =
              runCatching { JsonParser.parseString(payload).asJsonObject }.getOrNull() ?: continue
          extractTotalTokensObj(obj)?.let { streamTotalTokens = it }
          val deltaText = extractStreamDeltaText(obj)
          if (!deltaText.isNullOrEmpty()) {
            appendDeltaText(deltaText)
          }
        }

        if (lineBuf.isNotEmpty() && collected.size < boundedMax) {
          val tail = lineBuf.toString()
          lineBuf.setLength(0)
          processCompletedCandidateLine(tail)
        }

        if (collected.isEmpty() && rawFullText.isNotBlank()) {
          val parsedFallback =
              parseMultipleSuggestions(rawFullText.toString(), prefix, suffix, boundedMax)
          for (item in parsedFallback) {
            if (collected.size < boundedMax && collected.add(item)) {
              onSuggestionReady(collected.toList())
            }
          }
        }

        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        if (context != null) {
          AICodePredictionStore.recordPredictionCall(context, (streamTotalTokens ?: 0L).toInt(), headerQuota)
          if (collected.isNotEmpty()) {
            AICodePredictionStore.saveLastDiagnostic(
                context,
                "Last: HTTP 200 stream (${collected.size} items in ${elapsed}ms)",
                ok = true,
            )
          } else {
            AICodePredictionStore.saveLastDiagnostic(
                context,
                "Last: empty stream in ${elapsed}ms",
                ok = false,
            )
          }
        }
        return collected.toList()
      }
    } catch (e: IOException) {
      if (context != null && activeCall?.isCanceled() != true) {
        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        AICodePredictionStore.saveLastDiagnostic(
            context,
            formatDiagnosticIoError(e, activeTracker, elapsed),
            ok = false,
        )
      }
      throw e
    } catch (t: Throwable) {
      if (context != null && activeCall?.isCanceled() != true) {
        val msg = t.message?.take(42)?.ifBlank { "error" } ?: "error"
        AICodePredictionStore.saveLastDiagnostic(context, "Last: $msg", ok = false)
      }
      throw t
    }
  }

  private fun extractTotalTokensObj(root: JsonObject): Long? {
    val usage = root.getAsJsonObject("usage")
    if (usage != null) {
      val total = usage.get("total_tokens")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong
      if (total != null && total > 0L) return total
      val p = usage.get("prompt_tokens")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong ?: 0L
      val c = usage.get("completion_tokens")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong ?: 0L
      if (p + c > 0L) return p + c
    }
    val gm = root.getAsJsonObject("usageMetadata")
    if (gm != null) {
      val total = gm.get("totalTokenCount")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asLong
      if (total != null && total > 0L) return total
    }
    return null
  }

  private fun extractStreamDeltaText(root: JsonObject): String? {
    // 1. OpenAI / OpenRouter Chat delta or Native FIM choices[0].text
    val choice = root.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
    if (choice != null) {
      val delta = choice.getAsJsonObject("delta")
      if (delta != null) {
        val content = extractJsonTextValue(delta.get("content"))
        if (!content.isNullOrEmpty()) return content
      }
      val txt = extractJsonTextValue(choice.get("text"))
      if (!txt.isNullOrEmpty()) return txt
    }
    // 2. Gemini streamGenerateContent
    val parts =
        root.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
            ?.getAsJsonObject("content")?.getAsJsonArray("parts")
    if (parts != null && parts.size() > 0) {
      val sb = StringBuilder()
      for (partEl in parts) {
        if (!partEl.isJsonObject) continue
        val partObj = partEl.asJsonObject
        val isThought = partObj.get("thought")?.takeIf { !it.isJsonNull }?.asBoolean == true
        val txt = partObj.get("text")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
        if (!isThought && txt.isNotEmpty()) {
          sb.append(txt)
        }
      }
      if (sb.isNotEmpty()) return sb.toString()
    }
    // 3. Ollama NDJSON /api/generate
    root.get("response")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        ?.takeIf { it.isNotEmpty() }
        ?.let { return it }
    return null
  }

  /**
   * Executes a synchronous cancellable prediction call returning up to [maxSuggestions] distinct,
   * ranked code completions (always invoke on [kotlinx.coroutines.Dispatchers.IO]).
   */
  fun requestPredictions(
      config: AICodePredictionConfig,
      apiKey: String,
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
      maxSuggestions: Int = 10,
      onCallCreated: (Call) -> Unit,
      context: Context? = null,
  ): List<String> {
    val startMs = SystemClock.elapsedRealtime()
    var activeCall: Call? = null
    var activeTracker: CallPhaseTracker? = null
    val boundedMax = maxSuggestions.coerceIn(1, 50)

    try {
      val snapshot =
          executePredictionWithFallback(
              client = httpClient,
              config = config,
              apiKey = apiKey,
              language = language,
              fileName = fileName,
              prefix = prefix,
              suffix = suffix,
              maxSuggestions = boundedMax,
              onCallPrepared = { call ->
                activeCall = call
                onCallCreated(call)
              },
              onTrackerPrepared = { tracker -> activeTracker = tracker },
          ) ?: return emptyList()

      val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
      return parsePredictionSnapshotList(
          snapshot = snapshot,
          prefix = prefix,
          suffix = suffix,
          elapsed = elapsed,
          maxSuggestions = boundedMax,
          context = context,
      )
    } catch (e: IOException) {
      if (context != null && activeCall?.isCanceled() != true) {
        val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        AICodePredictionStore.saveLastDiagnostic(
            context,
            formatDiagnosticIoError(e, activeTracker, elapsed),
            ok = false,
        )
      }
      throw e
    } catch (t: Throwable) {
      if (context != null && activeCall?.isCanceled() != true) {
        val msg = t.message?.take(42)?.ifBlank { "error" } ?: "error"
        AICodePredictionStore.saveLastDiagnostic(context, "Last: $msg", ok = false)
      }
      throw t
    }
  }

  private fun executePredictionWithFallback(
      client: OkHttpClient,
      config: AICodePredictionConfig,
      apiKey: String,
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
      maxSuggestions: Int = 1,
      onCallPrepared: (Call) -> Unit = {},
      onTrackerPrepared: (CallPhaseTracker) -> Unit = {},
  ): HttpResponseSnapshot? {
    val openRouter = isOpenRouterEndpoint(config)
    val gemini = isGeminiEndpoint(config)
    val geminiModelKey = normalizeGeminiModelKey(config.modelId)

    var state =
        RequestAttemptState(
            forceExcludeOnlyReasoning = openRouter && modelsRejectingEffortNone.contains(config.modelId),
            omitGeminiThinkingConfig = gemini && modelsRejectingThinkingConfig.contains(geminiModelKey),
        )
    var pendingThinkingCacheVerification = false

    while (true) {
      val tracker = CallPhaseTracker()
      onTrackerPrepared(tracker)
      val request =
          buildPredictionRequest(
              config = config,
              apiKey = apiKey,
              language = language,
              fileName = fileName,
              prefix = prefix,
              suffix = suffix,
              maxSuggestions = maxSuggestions,
              forceExcludeOnlyReasoning = state.forceExcludeOnlyReasoning,
              omitGeminiThinkingConfig = state.omitGeminiThinkingConfig,
              phaseTracker = tracker,
          ) ?: return null

      val call = client.newCall(request)
      onCallPrepared(call)

      val snapshot =
          call.execute().use { response ->
            HttpResponseSnapshot(
                code = response.code,
                message = response.message,
                isSuccessful = response.isSuccessful,
                headers = response.headers,
                body = response.body?.string().orEmpty(),
            )
          }

      if (pendingThinkingCacheVerification && (snapshot.isSuccessful || snapshot.code != 400)) {
        modelsRejectingThinkingConfig.add(geminiModelKey)
      }

      if (snapshot.code == 400 && !call.isCanceled()) {
        if (openRouter && !state.forceExcludeOnlyReasoning) {
          modelsRejectingEffortNone.add(config.modelId)
          state = state.copy(forceExcludeOnlyReasoning = true)
          continue
        }
        if (gemini && !state.omitGeminiThinkingConfig) {
          if (snapshot.body.contains("thinking", ignoreCase = true)) {
            modelsRejectingThinkingConfig.add(geminiModelKey)
          } else {
            pendingThinkingCacheVerification = true
          }
          state = state.copy(omitGeminiThinkingConfig = true)
          continue
        }
      }

      return snapshot
    }
  }

  private fun parsePredictionSnapshotList(
      snapshot: HttpResponseSnapshot,
      prefix: String,
      suffix: String,
      elapsed: Long,
      maxSuggestions: Int,
      context: Context?,
  ): List<String> {
    val headerQuota = extractRateLimitSummary(snapshot.headers)
    if (!snapshot.isSuccessful) {
      if (snapshot.code == 429 && context != null) {
        val retrySec = parseRetryAfterSeconds(snapshot.headers)
        AICodePredictionStore.recordRateLimit429(context, retrySec, headerQuota)
      }
      if (context != null) {
        val errSummary = parseErrorMessage(snapshot.body).take(36)
        val diag =
            if (errSummary.isNotBlank()) "Last: HTTP ${snapshot.code} ($errSummary)"
            else "Last: HTTP ${snapshot.code} in ${elapsed}ms"
        AICodePredictionStore.saveLastDiagnostic(context, diag, ok = false)
      }
      return emptyList()
    }

    if (snapshot.body.isBlank()) {
      if (context != null) {
        AICodePredictionStore.saveLastDiagnostic(
            context,
            "Last: empty body (HTTP ${snapshot.code})",
            ok = false,
        )
      }
      return emptyList()
    }
    if (context != null) {
      val tok = extractTotalTokens(snapshot.body)
      AICodePredictionStore.recordPredictionCall(context, tok, headerQuota)
    }

    val extracted = extractCompletionDetailed(snapshot.body)
    val rawText = extracted.text
    val results =
        if (!rawText.isNullOrBlank()) {
          if (maxSuggestions <= 1) {
            listOfNotNull(cleanPredictionOutput(rawText, prefix, suffix))
          } else {
            parseMultipleSuggestions(rawText, prefix, suffix, maxSuggestions)
          }
        } else {
          emptyList()
        }

    if (context != null) {
      if (results.isNotEmpty()) {
        val diagMsg =
            if (maxSuggestions > 1) "Last: ${results.size} suggestion(s) in ${elapsed}ms"
            else "Last: ${results[0].length} chars in ${elapsed}ms"
        AICodePredictionStore.saveLastDiagnostic(context, diagMsg, ok = true)
      } else if (extracted.hasReasoningOnly || hasReasoningTagsOnly(rawText)) {
        AICodePredictionStore.saveLastDiagnostic(
            context,
            "Last: empty content — reasoning used tokens (HTTP ${snapshot.code})",
            ok = false,
        )
      } else if (!rawText.isNullOrBlank()) {
        AICodePredictionStore.saveLastDiagnostic(
            context,
            "Last: empty after cleanup (HTTP ${snapshot.code})",
            ok = false,
        )
      } else {
        AICodePredictionStore.saveLastDiagnostic(
            context,
            "Last: empty content (HTTP ${snapshot.code})",
            ok = false,
        )
      }
    }

    return results
  }

  /**
   * Tests configured endpoint, credentials, and model roundtrip latency.
   */
  fun testConnection(
      config: AICodePredictionConfig,
      apiKey: String,
      context: Context? = null,
  ): TestConnectionResult {
    val base = config.baseUrl.trim().trimEnd('/')
    if (base.isEmpty() || !base.startsWith("http")) {
      return TestConnectionResult(false, 0L, "Invalid Base URL (must start with http/https)")
    }
    if (config.modelId.isBlank()) {
      return TestConnectionResult(false, 0L, "Model ID cannot be empty")
    }
    if (!AICodePredictionStore.hasCredentials(config, apiKey)) {
      return TestConnectionResult(false, 0L, "API Key is required for ${config.preset.displayName}")
    }

    val startMs = SystemClock.elapsedRealtime()
    val testConfig = config.copy(maxTokens = maxOf(config.maxTokens, 32).coerceAtMost(128))
    val samplePrefix = "fun greet(name: String): String {\n    return "
    val sampleSuffix = "\n}"
    var activeTracker: CallPhaseTracker? = null

    return try {
      val snapshot =
          executePredictionWithFallback(
              client = testHttpClient,
              config = testConfig,
              apiKey = apiKey,
              language = "kotlin",
              fileName = "Sample.kt",
              prefix = samplePrefix,
              suffix = sampleSuffix,
              onTrackerPrepared = { tracker -> activeTracker = tracker },
          ) ?: return TestConnectionResult(false, 0L, "Failed to build HTTP request")

      val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
      val rl = extractRateLimitSummary(snapshot.headers)
      if (snapshot.isSuccessful) {
        if (context != null) {
          AICodePredictionStore.recordPredictionCall(context, extractTotalTokens(snapshot.body), rl)
        }
        val extracted = extractCompletionDetailed(snapshot.body)
        val cleaned =
            extracted.text?.let {
              cleanPredictionOutput(it, samplePrefix, sampleSuffix)
            }
        if (!cleaned.isNullOrBlank()) {
          if (context != null) {
            AICodePredictionStore.saveLastDiagnostic(
                context,
                "Last: ${cleaned.length} chars in ${elapsed}ms (test)",
                ok = true,
            )
          }
          TestConnectionResult(true, elapsed, "Connected (${elapsed} ms) • Model returned ${cleaned.length} chars")
        } else {
          val reason =
              if (extracted.hasReasoningOnly || hasReasoningTagsOnly(extracted.text)) {
                "empty content — reasoning used tokens"
              } else {
                "empty content"
              }
          if (context != null) {
            AICodePredictionStore.saveLastDiagnostic(
                context,
                "Last: $reason (HTTP ${snapshot.code})",
                ok = false,
            )
          }
          TestConnectionResult(true, elapsed, "HTTP ${snapshot.code} (${elapsed} ms) • $reason")
        }
      } else {
        if (snapshot.code == 429 && context != null) {
          AICodePredictionStore.recordRateLimit429(context, parseRetryAfterSeconds(snapshot.headers), rl)
        }
        val errDetail = parseErrorMessage(snapshot.body).ifBlank { "HTTP ${snapshot.code} ${snapshot.message}" }
        if (context != null) {
          AICodePredictionStore.saveLastDiagnostic(
              context,
              "Last: HTTP ${snapshot.code} (${errDetail.take(36)})",
              ok = false,
          )
        }
        TestConnectionResult(false, elapsed, "Failed (${elapsed} ms): $errDetail")
      }
    } catch (e: IOException) {
      val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
      if (context != null) {
        AICodePredictionStore.saveLastDiagnostic(
            context,
            formatDiagnosticIoError(e, activeTracker, elapsed),
            ok = false,
        )
      }
      TestConnectionResult(false, elapsed, formatTestConnectionIoError(e, activeTracker, elapsed))
    } catch (t: Throwable) {
      val elapsed = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
      TestConnectionResult(false, elapsed, "Error (${elapsed} ms): ${t.message ?: "unknown"}")
    }
  }

  /**
   * Dynamically fetches available models from OpenAI-compatible (/models), Gemini (/v1beta/models),
   * or Ollama (/api/tags) endpoints using the active URL & API key.
   */
  fun fetchModels(config: AICodePredictionConfig, apiKey: String): FetchModelsResult {
    val base = normalizeRootBase(config.baseUrl)
    if (base.isEmpty() || !base.startsWith("http")) {
      return FetchModelsResult(false, emptyList(), "Invalid Base URL")
    }
    val isGemini = isGeminiEndpoint(config)
    val isOllama =
        config.preset == PredictionProviderPreset.OLLAMA ||
            base.contains(":11434")

    if (config.preset.requiresApiKey && apiKey.isBlank() &&
        !base.contains("127.0.0.1") && !base.contains("localhost") && !base.contains("10.0.2.2") &&
        config.preset != PredictionProviderPreset.OPENROUTER) {
      return FetchModelsResult(false, emptyList(), "API Key is required to fetch models")
    }

    return try {
      when {
        isGemini -> fetchGeminiModels(base, apiKey)
        isOllama && !base.endsWith("/v1") -> fetchOllamaModels(base, apiKey)
        else -> fetchOpenAiModels(config, base, apiKey)
      }
    } catch (e: IOException) {
      FetchModelsResult(false, emptyList(), "Network error: ${e.message ?: "unreachable"}")
    } catch (t: Throwable) {
      FetchModelsResult(false, emptyList(), "Fetch error: ${t.message ?: "unknown"}")
    }
  }

  /**
   * Queries provider balance / credits / rate-limit headers & merges with live local session/UTC-day usage.
   */
  fun fetchPredictionQuota(
      context: Context,
      config: AICodePredictionConfig,
      apiKey: String,
  ): PredictionQuotaResult {
    val base = normalizeRootBase(config.baseUrl)
    val snapshot = AICodePredictionStore.getUsageSnapshot(context)
    val localLine = buildLocalUsageString(snapshot)

    if (base.isEmpty() || !base.startsWith("http")) {
      return PredictionQuotaResult(false, localLine, "Configure a valid Base URL")
    }

    val isOpenRouter =
        config.preset == PredictionProviderPreset.OPENROUTER ||
            base.contains("openrouter.ai", ignoreCase = true)
    val isDeepSeek =
        config.preset == PredictionProviderPreset.DEEPSEEK_FIM ||
            base.contains("api.deepseek.com", ignoreCase = true)

    return try {
      val upstreamParts = ArrayList<String>()

      if (isOpenRouter && apiKey.isNotBlank()) {
        queryOpenRouterQuota(apiKey)?.let { upstreamParts.add(it) }
      } else if (isDeepSeek && apiKey.isNotBlank()) {
        queryDeepSeekBalance(apiKey)?.let { upstreamParts.add(it) }
      } else {
        probeEndpointRateLimitHeaders(config, base, apiKey)?.let { headerSummary ->
          AICodePredictionStore.saveQuotaSummary(context, headerSummary)
          upstreamParts.add(headerSummary)
        }
      }

      if (upstreamParts.isEmpty() && snapshot.rateLimitSummary.isNotBlank()) {
        upstreamParts.add(snapshot.rateLimitSummary)
      }

      val combined =
          if (upstreamParts.isNotEmpty()) {
            "${upstreamParts.joinToString(" • ")} | $localLine"
          } else {
            localLine
          }
      PredictionQuotaResult(true, combined, localLine)
    } catch (e: Throwable) {
      val fallback =
          if (snapshot.rateLimitSummary.isNotBlank()) {
            "${snapshot.rateLimitSummary} | $localLine"
          } else {
            localLine
          }
      PredictionQuotaResult(false, fallback, e.message ?: "offline")
    }
  }

  private fun buildLocalUsageString(s: PredictionUsageSnapshot): String {
    val tokStr = AICodePredictionStore.formatCompactCount(s.tokensToday)
    val base = "Session: ${s.sessionRequests} req | Today: ${s.requestsToday} req (${tokStr} tok)"
    return if (s.cooldownRemainingSec > 0L) {
      "Rate-limited (${s.cooldownRemainingSec}s cooldown) • $base"
    } else {
      base
    }
  }

  private fun normalizeRootBase(rawUrl: String): String {
    return rawUrl.trim().trimEnd('/')
        .removeSuffix("/chat/completions")
        .removeSuffix("/completions")
        .removeSuffix("/api/generate")
        .removeSuffix("/models")
        .trimEnd('/')
  }

  private fun fetchOpenAiModels(
      config: AICodePredictionConfig,
      base: String,
      apiKey: String,
  ): FetchModelsResult {
    val modelsBase =
        if (base.contains("api.deepseek.com", ignoreCase = true) && base.endsWith("/beta")) {
          base.removeSuffix("/beta")
        } else {
          base
        }
    val reqBuilder =
        Request.Builder()
            .url("$modelsBase/models")
            .get()
            .header("Accept", "application/json")
    if (apiKey.isNotBlank()) {
      reqBuilder.header("Authorization", "Bearer $apiKey")
    }
    if (config.preset == PredictionProviderPreset.OPENROUTER) {
      reqBuilder.header("X-Title", "CURSED ACS IDE")
    }

    httpClient.newCall(reqBuilder.build()).execute().use { res ->
      val body = res.body?.string().orEmpty()
      if (!res.isSuccessful) {
        val err = parseErrorMessage(body).ifBlank { "HTTP ${res.code}" }
        return FetchModelsResult(false, emptyList(), "Failed: $err")
      }
      val parsed = JsonParser.parseString(body)
      val arr =
          when {
            parsed.isJsonObject -> parsed.asJsonObject.getAsJsonArray("data")
                ?: parsed.asJsonObject.getAsJsonArray("models")
            parsed.isJsonArray -> parsed.asJsonArray
            else -> null
          } ?: return FetchModelsResult(false, emptyList(), "No models array in response")

      val list = ArrayList<FetchedPredictionModel>(arr.size())
      val seen = HashSet<String>()
      for (el in arr) {
        if (!el.isJsonObject) continue
        val o = el.asJsonObject
        val id = o.get("id")?.asString?.trim().orEmpty()
        if (id.isEmpty() || !seen.add(id)) continue
        val name = o.get("name")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val ctxLen =
            o.get("context_length")?.takeIf { !it.isJsonNull }?.asInt
                ?: o.get("max_context_length")?.takeIf { !it.isJsonNull }?.asInt
        list.add(
            FetchedPredictionModel(
                id = id,
                displayName = if (name.isNotBlank() && name != id) "$id ($name)" else id,
                contextWindow = ctxLen,
            )
        )
      }
      list.sortBy { it.id.lowercase(Locale.US) }
      return FetchModelsResult(true, list, "Fetched ${list.size} models")
    }
  }

  private fun fetchGeminiModels(base: String, apiKey: String): FetchModelsResult {
    if (apiKey.isBlank()) {
      return FetchModelsResult(false, emptyList(), "Gemini API Key required")
    }
    val url = "$base/models"
    val req =
        Request.Builder()
            .url(url)
            .get()
            .header("x-goog-api-key", apiKey)
            .header("Accept", "application/json")
            .build()
    httpClient.newCall(req).execute().use { res ->
      val body = res.body?.string().orEmpty()
      if (!res.isSuccessful) {
        val err = parseErrorMessage(body).ifBlank { "HTTP ${res.code}" }
        return FetchModelsResult(false, emptyList(), "Gemini error: $err")
      }
      val arr = JsonParser.parseString(body).asJsonObject.getAsJsonArray("models")
          ?: return FetchModelsResult(false, emptyList(), "No models returned")
      val list = ArrayList<FetchedPredictionModel>()
      for (el in arr) {
        if (!el.isJsonObject) continue
        val o = el.asJsonObject
        val methods = o.getAsJsonArray("supportedGenerationMethods")
        if (methods != null && methods.none { it.asString == "generateContent" }) continue
        val rawName = o.get("name")?.asString?.trim().orEmpty()
        val id = rawName.removePrefix("models/")
        if (id.isEmpty()) continue
        val title = o.get("displayName")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val ctx = o.get("inputTokenLimit")?.takeIf { !it.isJsonNull }?.asInt
        list.add(
            FetchedPredictionModel(
                id = id,
                displayName = if (title.isNotBlank()) "$id ($title)" else id,
                contextWindow = ctx,
            )
        )
      }
      return FetchModelsResult(true, list, "Fetched ${list.size} Gemini models")
    }
  }

  private fun fetchOllamaModels(base: String, apiKey: String): FetchModelsResult {
    val root = base.removeSuffix("/v1").trimEnd('/')
    val reqBuilder =
        Request.Builder()
            .url("$root/api/tags")
            .get()
            .header("Accept", "application/json")
    if (apiKey.isNotBlank()) {
      reqBuilder.header("Authorization", "Bearer $apiKey")
    }
    httpClient.newCall(reqBuilder.build()).execute().use { res ->
      val body = res.body?.string().orEmpty()
      if (!res.isSuccessful) {
        val err = parseErrorMessage(body).ifBlank { "HTTP ${res.code}" }
        return FetchModelsResult(false, emptyList(), "Ollama error: $err")
      }
      val arr = JsonParser.parseString(body).asJsonObject.getAsJsonArray("models")
          ?: return FetchModelsResult(false, emptyList(), "No Ollama models found")
      val list = ArrayList<FetchedPredictionModel>()
      for (el in arr) {
        if (!el.isJsonObject) continue
        val o = el.asJsonObject
        val name = o.get("name")?.asString?.trim() ?: o.get("model")?.asString?.trim().orEmpty()
        if (name.isEmpty()) continue
        list.add(FetchedPredictionModel(id = name, displayName = name))
      }
      return FetchModelsResult(true, list, "Fetched ${list.size} Ollama models")
    }
  }

  private fun queryOpenRouterQuota(apiKey: String): String? {
    val parts = ArrayList<String>()
    try {
      val creditsReq =
          Request.Builder()
              .url("https://openrouter.ai/api/v1/credits")
              .get()
              .header("Authorization", "Bearer $apiKey")
              .header("X-Title", "CURSED ACS IDE")
              .build()
      httpClient.newCall(creditsReq).execute().use { res ->
        if (res.isSuccessful) {
          val data = JsonParser.parseString(res.body?.string().orEmpty())
              .asJsonObject.getAsJsonObject("data")
          if (data != null) {
            val total = data.get("total_credits")?.takeIf { !it.isJsonNull }?.asDouble
            val used = data.get("total_usage")?.takeIf { !it.isJsonNull }?.asDouble
            if (total != null && used != null) {
              val remaining = (total - used).coerceAtLeast(0.0)
              parts.add(String.format(Locale.US, "Credits left: $%.3f", remaining))
            }
          }
        }
      }
    } catch (_: Throwable) {}

    try {
      val keyReq =
          Request.Builder()
              .url("https://openrouter.ai/api/v1/auth/key")
              .get()
              .header("Authorization", "Bearer $apiKey")
              .header("X-Title", "CURSED ACS IDE")
              .build()
      httpClient.newCall(keyReq).execute().use { res ->
        if (res.isSuccessful) {
          val data = JsonParser.parseString(res.body?.string().orEmpty())
              .asJsonObject.getAsJsonObject("data")
          if (data != null) {
            val rem = data.get("limit_remaining")?.takeIf { !it.isJsonNull }?.asDouble
            val isFree = data.get("is_free_tier")?.takeIf { !it.isJsonNull }?.asBoolean == true
            if (rem != null && parts.isEmpty()) {
              parts.add(String.format(Locale.US, "Key limit left: $%.3f", rem))
            } else if (isFree && parts.isEmpty()) {
              parts.add("OpenRouter Free Tier")
            }
          }
        }
      }
    } catch (_: Throwable) {}

    return if (parts.isNotEmpty()) parts.joinToString(" • ") else null
  }

  private fun queryDeepSeekBalance(apiKey: String): String? {
    val req =
        Request.Builder()
            .url("https://api.deepseek.com/user/balance")
            .get()
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .build()
    httpClient.newCall(req).execute().use { res ->
      if (!res.isSuccessful) return null
      val obj = JsonParser.parseString(res.body?.string().orEmpty()).asJsonObject
      val available = obj.get("is_available")?.takeIf { !it.isJsonNull }?.asBoolean == true
      val infos = obj.getAsJsonArray("balance_infos")
      val first = infos?.firstOrNull()?.asJsonObject
      val total = first?.get("total_balance")?.asString.orEmpty()
      val currency = first?.get("currency")?.asString.orEmpty()
      return if (total.isNotEmpty()) {
        "Balance: $total $currency" + if (!available) " (Depleted)" else ""
      } else null
    }
  }

  private fun probeEndpointRateLimitHeaders(
      config: AICodePredictionConfig,
      base: String,
      apiKey: String,
  ): String? {
    if (isGeminiEndpoint(config)) return null
    val modelsBase =
        if (base.contains("api.deepseek.com", ignoreCase = true) && base.endsWith("/beta")) {
          base.removeSuffix("/beta")
        } else {
          base
        }
    val reqBuilder = Request.Builder().url("$modelsBase/models").get()
    if (apiKey.isNotBlank()) {
      reqBuilder.header("Authorization", "Bearer $apiKey")
    }
    return httpClient.newCall(reqBuilder.build()).execute().use { res ->
      res.body?.close()
      extractRateLimitSummary(res.headers)
    }
  }

  private fun extractRateLimitSummary(headers: Headers): String? {
    val remReq = headers["x-ratelimit-remaining-requests"]
    val limReq = headers["x-ratelimit-limit-requests"]
    val remTok = headers["x-ratelimit-remaining-tokens"]
    val limTok = headers["x-ratelimit-limit-tokens"]
    val resetReq = headers["x-ratelimit-reset-requests"]

    val parts = ArrayList<String>()
    if (!remReq.isNullOrBlank()) {
      parts.add(if (!limReq.isNullOrBlank()) "Req left: $remReq/$limReq" else "Req left: $remReq")
    }
    if (!remTok.isNullOrBlank()) {
      parts.add(if (!limTok.isNullOrBlank()) "Tok left: $remTok/$limTok" else "Tok left: $remTok")
    }
    if (!resetReq.isNullOrBlank() && remReq == "0") {
      parts.add("Resets in $resetReq")
    }
    return if (parts.isNotEmpty()) parts.joinToString(" • ") else null
  }

  private fun parseRetryAfterSeconds(headers: Headers): Long? {
    headers["retry-after"]?.trim()?.toLongOrNull()?.let { return it }
    val reset = headers["x-ratelimit-reset-requests"]?.trim() ?: return null
    return Regex("""(\d+)s""").find(reset)?.groupValues?.get(1)?.toLongOrNull()
  }

  private fun extractTotalTokens(rawJson: String): Int {
    return try {
      val root = JsonParser.parseString(rawJson).asJsonObject
      val usage = root.getAsJsonObject("usage")
      if (usage != null) {
        usage.get("total_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let { return it }
        val p = usage.get("prompt_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
        val c = usage.get("completion_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
        if (p + c > 0) return p + c
      }
      val meta = root.getAsJsonObject("usageMetadata")
      if (meta != null) {
        meta.get("totalTokenCount")?.takeIf { !it.isJsonNull }?.asInt?.let { return it }
      }
      val evalCount = root.get("eval_count")?.takeIf { !it.isJsonNull }?.asInt ?: 0
      val promptEval = root.get("prompt_eval_count")?.takeIf { !it.isJsonNull }?.asInt ?: 0
      (evalCount + promptEval).coerceAtLeast(0)
    } catch (_: Throwable) {
      0
    }
  }

  private fun buildPredictionRequest(
      config: AICodePredictionConfig,
      apiKey: String,
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
      maxSuggestions: Int = 1,
      forceExcludeOnlyReasoning: Boolean = false,
      omitGeminiThinkingConfig: Boolean = false,
      phaseTracker: CallPhaseTracker? = null,
      stream: Boolean = false,
  ): Request? {
    val base = config.baseUrl.trim().trimEnd('/')
    if (base.isEmpty() || config.modelId.isBlank()) return null

    val openRouter = isOpenRouterEndpoint(config)
    val isGemini = isGeminiEndpoint(config)

    val isOllamaNative =
        config.preset == PredictionProviderPreset.OLLAMA &&
            config.requestMode == PredictionRequestMode.NATIVE_FIM &&
            !base.endsWith("/v1")

    val useMultiPrompt = maxSuggestions > 1
    val systemPromptText =
        if (useMultiPrompt) buildMultiSuggestionSystemPrompt(maxSuggestions)
        else CHAT_FIM_SYSTEM_PROMPT
    val multiTokenFloor = if (useMultiPrompt) (maxSuggestions * 28).coerceIn(96, 1536) else 0

    val url: String
    val payloadJson: String

    if (isGemini) {
      val modelPath =
          if (config.modelId.startsWith("models/")) config.modelId else "models/${config.modelId}"
      url =
          if (stream) "$base/$modelPath:streamGenerateContent?alt=sse"
          else "$base/$modelPath:generateContent"
      val promptText = buildChatFimUserPrompt(language, fileName, prefix, suffix)
      val geminiMaxTokens =
          if (config.modelId.contains("2.5") || config.modelId.contains("thinking", ignoreCase = true)) {
            maxOf(config.maxTokens, multiTokenFloor, 256)
          } else {
            maxOf(config.maxTokens, multiTokenFloor)
          }
      val body = JsonObject().apply {
        add("systemInstruction", JsonObject().apply {
          add("parts", JsonArray().apply {
            add(JsonObject().apply { addProperty("text", systemPromptText) })
          })
        })
        add("contents", JsonArray().apply {
          add(JsonObject().apply {
            add("parts", JsonArray().apply {
              add(JsonObject().apply { addProperty("text", promptText) })
            })
          })
        })
        add("generationConfig", JsonObject().apply {
          addProperty("maxOutputTokens", geminiMaxTokens)
          addProperty("temperature", if (useMultiPrompt) 0.2 else 0.15)
          if (!omitGeminiThinkingConfig) {
            add("thinkingConfig", JsonObject().apply {
              addProperty("thinkingBudget", 0)
            })
          }
        })
      }
      payloadJson = body.toString()
    } else if (isOllamaNative) {
      url = if (base.endsWith("/api/generate")) base else "$base/api/generate"
      val body = JsonObject().apply {
        addProperty("model", config.modelId)
        addProperty("prompt", prefix)
        if (suffix.isNotEmpty()) addProperty("suffix", suffix)
        addProperty("stream", stream)
        add("options", JsonObject().apply {
          addProperty("num_predict", maxOf(config.maxTokens, multiTokenFloor))
          addProperty("temperature", 0.1)
        })
      }
      payloadJson = body.toString()
    } else if (config.requestMode == PredictionRequestMode.NATIVE_FIM) {
      url = if (base.endsWith("/completions") && !base.endsWith("/chat/completions")) base else "$base/completions"
      val body = JsonObject().apply {
        addProperty("model", config.modelId)
        addProperty("prompt", prefix)
        if (suffix.isNotEmpty()) addProperty("suffix", suffix)
        addProperty("max_tokens", maxOf(config.maxTokens, multiTokenFloor))
        addProperty("temperature", 0.1)
        addProperty("stream", stream)
        add("stop", JsonArray().apply {
          add("\n\n\n")
          add("```")
        })
      }
      payloadJson = body.toString()
    } else {
      url = if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
      val effectiveMaxTokens =
          when {
            forceExcludeOnlyReasoning -> maxOf(config.maxTokens, multiTokenFloor, 512)
            openRouter || isLikelyReasoningModel(config.modelId) -> maxOf(config.maxTokens, multiTokenFloor, 192)
            else -> maxOf(config.maxTokens, multiTokenFloor)
          }
      val body = JsonObject().apply {
        addProperty("model", config.modelId)
        addProperty("max_tokens", effectiveMaxTokens)
        addProperty("temperature", if (useMultiPrompt) 0.2 else 0.1)
        addProperty("stream", stream)
        if (openRouter) {
          add("reasoning", JsonObject().apply {
            if (!forceExcludeOnlyReasoning && !modelsRejectingEffortNone.contains(config.modelId)) {
              addProperty("effort", "none")
            }
            addProperty("exclude", true)
          })
        }
        add("messages", JsonArray().apply {
          add(JsonObject().apply {
            addProperty("role", "system")
            addProperty("content", systemPromptText)
          })
          add(JsonObject().apply {
            addProperty("role", "user")
            addProperty("content", buildChatFimUserPrompt(language, fileName, prefix, suffix))
          })
        })
      }
      payloadJson = body.toString()
    }

    val builder =
        Request.Builder()
            .url(url)
            .post(payloadJson.toRequestBody(JSON_MEDIA))
            .header("Content-Type", "application/json")

    if (stream) {
      builder.header("Accept", "text/event-stream")
    }

    if (apiKey.isNotBlank()) {
      if (isGemini) {
        builder.header("x-goog-api-key", apiKey)
      } else {
        builder.header("Authorization", "Bearer $apiKey")
      }
    }
    if (openRouter) {
      builder.header("X-Title", "CURSED ACS IDE")
    }
    if (phaseTracker != null) {
      builder.tag(CallPhaseTracker::class.java, phaseTracker)
    }
    return builder.build()
  }

  private fun extractCompletionDetailed(rawJson: String): ExtractedPrediction {
    return try {
      val root = JsonParser.parseString(rawJson).asJsonObject
      // 1. Gemini response (concatenate non-thought text parts)
      val parts =
          root.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
              ?.getAsJsonObject("content")?.getAsJsonArray("parts")
      if (parts != null && parts.size() > 0) {
        val sb = StringBuilder()
        var sawThought = false
        for (partEl in parts) {
          if (!partEl.isJsonObject) continue
          val partObj = partEl.asJsonObject
          val isThought = partObj.get("thought")?.takeIf { !it.isJsonNull }?.asBoolean == true
          val txt = partObj.get("text")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
          if (isThought) {
            if (txt.isNotBlank()) sawThought = true
          } else if (txt.isNotEmpty()) {
            sb.append(txt)
          }
        }
        val out = sb.toString()
        if (out.isNotEmpty()) return ExtractedPrediction(out)
        if (sawThought) return ExtractedPrediction(null, hasReasoningOnly = true)
      }

      // 2. Ollama /api/generate response
      root.get("response")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
          ?.takeIf { it.isNotEmpty() }
          ?.let { return ExtractedPrediction(it) }

      // 3. OpenAI / OpenRouter Chat or Native FIM response
      val firstChoice = root.getAsJsonArray("choices")?.firstOrNull()?.asJsonObject
      if (firstChoice != null) {
        val msg = firstChoice.getAsJsonObject("message")
        if (msg != null) {
          val contentStr = extractJsonTextValue(msg.get("content"))
          if (!contentStr.isNullOrBlank()) {
            return ExtractedPrediction(contentStr)
          }
          val choiceText = extractJsonTextValue(firstChoice.get("text"))
          if (!choiceText.isNullOrBlank()) {
            return ExtractedPrediction(choiceText)
          }
          val hasReasoning =
              !extractJsonTextValue(msg.get("reasoning")).isNullOrBlank() ||
                  !extractJsonTextValue(msg.get("reasoning_content")).isNullOrBlank() ||
                  (msg.get("reasoning_details")?.let { !it.isJsonNull && (!it.isJsonArray || it.asJsonArray.size() > 0) } == true)
          if (hasReasoning) {
            return ExtractedPrediction(contentStr, hasReasoningOnly = true)
          }
          if (contentStr != null) {
            return ExtractedPrediction(contentStr)
          }
        }
        extractJsonTextValue(firstChoice.get("text"))?.let { return ExtractedPrediction(it) }
      }
      ExtractedPrediction(null)
    } catch (_: Throwable) {
      ExtractedPrediction(null)
    }
  }

  private fun extractJsonTextValue(el: JsonElement?): String? {
    if (el == null || el.isJsonNull) return null
    if (el.isJsonPrimitive) {
      return el.asString
    }
    if (el.isJsonArray) {
      val sb = StringBuilder()
      for (part in el.asJsonArray) {
        if (part.isJsonPrimitive) {
          sb.append(part.asString)
        } else if (part.isJsonObject) {
          val o = part.asJsonObject
          val partType = o.get("type")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString.orEmpty()
          if (partType == "reasoning" || partType == "thinking") continue
          val txt =
              o.get("text")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
                  ?: o.get("content")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
                  ?: ""
          sb.append(txt)
        }
      }
      return sb.toString()
    }
    return null
  }

  private fun hasReasoningTagsOnly(raw: String?): Boolean {
    if (raw.isNullOrBlank()) return false
    val stripped = stripReasoningBlocks(raw)
    return stripped.isBlank() && raw.contains("<think", ignoreCase = true)
  }

  private fun stripReasoningBlocks(input: String): String {
    var s =
        input.replace(
            Regex("""(?is)<(?:think|thought|thinking|reasoning|analysis)>.*?(?:</(?:think|thought|thinking|reasoning|analysis)>|$)"""),
            "",
        )
    s = s.replace(Regex("""(?i)</?(?:think|thought|thinking|reasoning|analysis)>"""), "")
    return s
  }

  private fun cleanPredictionOutput(raw: String, prefix: String, suffix: String): String? {
    var s = stripReasoningBlocks(raw.replace("\r\n", "\n"))

    // Extract code from markdown code fences without wiping valid single-line/multi-line code
    val fencedMatch =
        Regex("""```[A-Za-z0-9_+.-]*[ \t]*\n?([\s\S]*?)```""").find(s)
    if (fencedMatch != null) {
      s = fencedMatch.groupValues[1]
    } else {
      val trimmedStart = s.trimStart()
      if (trimmedStart.startsWith("```")) {
        s = Regex("""^```[A-Za-z0-9_+.-]*[ \t]*\n?""").replace(trimmedStart, "")
      }
      val strayEndFence = s.lastIndexOf("```")
      if (strayEndFence >= 0) {
        s = s.substring(0, strayEndFence)
      }
    }

    // Remove accidental FIM/model sentinel tokens
    s =
        s.replace("<CURSOR>", "")
            .replace("<|fim_middle|>", "")
            .replace("<|fim_prefix|>", "")
            .replace("<|fim_suffix|>", "")
            .replace("<|fim_begin|>", "")
            .replace("<|fim_hole|>", "")
            .replace("<|fim_end|>", "")
            .replace("<MID>", "")
            .replace("<PRE>", "")
            .replace("<SUF>", "")
            .replace("<|endoftext|>", "")
            .replace("<|eot_id|>", "")
            .replace("<|im_end|>", "")

    // Trim overlapping trailing prefix characters if echoed at start
    val prefixTail = prefix.takeLast(96)
    var trimmedPrefix = false
    if (prefixTail.isNotEmpty() && s.isNotEmpty()) {
      for (len in minOf(prefixTail.length, s.length) downTo 2) {
        if (s.startsWith(prefixTail.takeLast(len))) {
          val candidate = s.substring(len)
          if (candidate.isNotBlank()) {
            s = candidate
            trimmedPrefix = true
          }
          break
        }
      }
      if (!trimmedPrefix) {
        val currentLineBefore = prefix.substringAfterLast('\n').trim()
        val firstLineTrimmed = s.trimStart('\n', ' ', '\t')
        if (currentLineBefore.length >= 2 && firstLineTrimmed.startsWith(currentLineBefore)) {
          val idx = s.indexOf(currentLineBefore)
          if (idx >= 0) {
            val candidate = s.substring(idx + currentLineBefore.length)
            if (candidate.isNotBlank()) {
              s = candidate
            }
          }
        }
      }
    }

    // Trim overlapping leading suffix characters if echoed at end
    val suffixHead = suffix.take(48).trimEnd()
    if (suffixHead.length >= 2 && s.endsWith(suffixHead)) {
      s = s.dropLast(suffixHead.length)
    }

    // Collapse multiple leading blank lines while keeping a single leading newline if present
    while (s.startsWith("\n\n")) {
      s = s.substring(1)
    }

    // Cap overly verbose multi-line completions to stay snappy as inline ghost text
    val lines = s.lines()
    if (lines.size > 6) {
      s = lines.take(6).joinToString("\n")
    }

    if (s.isBlank()) return null
    return s
  }

  private fun parseErrorMessage(bodyStr: String): String {
    return try {
      val obj = JsonParser.parseString(bodyStr).asJsonObject
      val errObj = obj.getAsJsonObject("error")
      errObj?.get("message")?.asString ?: obj.get("message")?.asString.orEmpty()
    } catch (_: Throwable) {
      bodyStr.take(120)
    }
  }

  private fun buildChatFimUserPrompt(
      language: String,
      fileName: String,
      prefix: String,
      suffix: String,
  ): String {
    return "File: $fileName ($language)\n" +
        "<PRE>\n$prefix\n<SUF>\n$suffix\n<MID>"
  }

  private fun parseMultipleSuggestions(
      raw: String,
      prefix: String,
      suffix: String,
      maxCount: Int,
  ): List<String> {
    var stripped = stripReasoningBlocks(raw.replace("\r\n", "\n")).trim()
    val fenced = Regex("""```[A-Za-z0-9_+.-]*[ \t]*\n?([\s\S]*?)```""").find(stripped)
    if (fenced != null) {
      stripped = fenced.groupValues[1].trim()
    } else if (stripped.startsWith("```")) {
      stripped = Regex("""^```[A-Za-z0-9_+.-]*[ \t]*\n?""").replace(stripped, "").trim()
    }

    val results = LinkedHashSet<String>()
    fun addCandidate(rawItem: String) {
      if (results.size >= maxCount) return
      val cleaned = cleanPredictionOutput(rawItem, prefix, suffix)
      if (!cleaned.isNullOrBlank()) {
        results.add(cleaned)
      }
    }

    // 1. Strict JSON string array extraction
    val firstBracket = stripped.indexOf('[')
    if (firstBracket >= 0) {
      val lastBracket = stripped.lastIndexOf(']')
      val jsonSlice =
          if (lastBracket > firstBracket) stripped.substring(firstBracket, lastBracket + 1)
          else stripped.substring(firstBracket)
      val parsedArray =
          runCatching {
            val el = JsonParser.parseString(jsonSlice)
            if (el.isJsonArray) el.asJsonArray else null
          }.getOrNull()
      if (parsedArray != null && parsedArray.size() > 0) {
        for (itemEl in parsedArray) {
          if (itemEl.isJsonPrimitive) {
            addCandidate(itemEl.asString)
          } else if (itemEl.isJsonObject) {
            val obj = itemEl.asJsonObject
            val txt =
                obj.get("code")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: obj.get("text")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: obj.get("insertText")?.takeIf { it.isJsonPrimitive }?.asString
                    ?: obj.get("label")?.takeIf { it.isJsonPrimitive }?.asString
            if (!txt.isNullOrBlank()) addCandidate(txt)
          }
          if (results.size >= maxCount) break
        }
        if (results.isNotEmpty()) return results.toList()
      }

      // Tolerant fallback if JSON array was cut off before closing ']'
      val quotedRegex = Regex(""""((?:[^"\\]|\\.)*)"""")
      for (m in quotedRegex.findAll(jsonSlice)) {
        val unescaped =
            m.groupValues[1]
                .replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        addCandidate(unescaped)
        if (results.size >= maxCount) break
      }
      if (results.isNotEmpty()) return results.toList()
    }

    // 2. Plain text one-per-line / numbered / bulleted multi-suggestion streaming output
    val listLines = stripped.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val numberedRegex = Regex("""^(?:\d+[.)]|[-*•])\s+(.+)$""")
    val matchedList = listLines.map { line -> numberedRegex.find(line)?.groupValues?.get(1)?.trim() ?: line }
    if (matchedList.size >= 2) {
      for (entry in matchedList) {
        val unquoted =
            if ((entry.startsWith("`") && entry.endsWith("`") && entry.length > 2) ||
                (entry.startsWith("\"") && entry.endsWith("\"") && entry.length > 2)) {
              entry.substring(1, entry.length - 1)
            } else {
              entry
            }
        addCandidate(unquoted)
        if (results.size >= maxCount) break
      }
      if (results.isNotEmpty()) return results.toList()
    }

    // 3. Single / raw FIM fallback
    addCandidate(stripped)
    return results.toList()
  }

  private fun buildMultiSuggestionSystemPrompt(maxCount: Int): String =
      "You are an inline code autocomplete engine (Fill-In-The-Middle). " +
          "Output up to $maxCount distinct, ranked code continuations, identifiers, or single-line completions " +
          "that belong at <MID> between <PRE> and <SUF>, ordered best-first. " +
          "Output EXACTLY ONE concise completion per line in plain text. " +
          "No JSON arrays, no numbering, no markdown code blocks, no explanations, no repeating <PRE> or <SUF>."

  private const val CHAT_FIM_SYSTEM_PROMPT =
      "You are an inline code autocomplete engine (Fill-In-The-Middle). " +
          "Output ONLY the exact code that belongs at <MID> between <PRE> and <SUF>. " +
          "No explanations, no markdown code blocks, no repeating <PRE> or <SUF>."
}
