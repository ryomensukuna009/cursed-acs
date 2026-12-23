package com.tom.rv2ide.artificial.secrets

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatRequest
import java.util.concurrent.atomic.AtomicLong

/**
 * High-precision, zero-false-positive on-device secret scanner that redacts private keys, API keys,
 * tokens, and signing passwords from outbound LLM text payloads without ever mutating files on disk.
 */
object LocalSecretRedactor {

    data class RedactionResult(
        val text: String,
        val redactedCount: Int,
        val categories: Set<String> = emptySet()
    )

    private val PEM_PRIVATE_KEY_REGEX = Regex(
        """-----BEGIN (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----[\s\S]*?-----END (?:RSA |EC |OPENSSH |DSA |ENCRYPTED )?PRIVATE KEY-----"""
    )
    private val GOOGLE_KEY_REGEX = Regex("""\bAIza[0-9A-Za-z_-]{35}\b""")
    private val OPENAI_PROJ_KEY_REGEX = Regex("""\bsk-proj-[A-Za-z0-9_-]{20,}\b""")
    private val OPENROUTER_KEY_REGEX = Regex("""\bsk-or-v1-[A-Za-z0-9_-]{20,}\b""")
    private val SK_KEY_REGEX = Regex("""\bsk-[A-Za-z0-9_-]{20,}\b""")
    private val GITHUB_TOKEN_REGEX = Regex("""\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})\b""")
    private val SLACK_TOKEN_REGEX = Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}\b""")
    private val BEARER_TOKEN_REGEX = Regex("""(?i)\b(Bearer\s+)([A-Za-z0-9._~+/=-]{24,})""")
    private val GRADLE_SIGNING_PASSWORD_REGEX = Regex(
        """(?im)(\b(?:storePassword|keyPassword|signing\.password|KEYSTORE_PASSWORD|KEY_PASSWORD)\s*[=:]\s*)(["']?)([^\s"'\r\n#,;}]+)(\2)"""
    )

    private val lastToastAtMs = AtomicLong(0L)

    fun redactText(input: String, context: Context? = null): RedactionResult {
        if (input.isEmpty() || !AcsIgnoreManager.isEnabled(context)) {
            return RedactionResult(input, 0)
        }

        var text = input
        var count = 0
        val categories = LinkedHashSet<String>()

        fun applyRegex(regex: Regex, placeholder: String, category: String) {
            if (!regex.containsMatchIn(text)) return
            text = regex.replace(text) {
                count++
                categories.add(category)
                placeholder
            }
        }

        applyRegex(PEM_PRIVATE_KEY_REGEX, "[REDACTED_PRIVATE_KEY]", "private_key")
        applyRegex(GOOGLE_KEY_REGEX, "[REDACTED_API_KEY]", "google_api_key")
        applyRegex(OPENAI_PROJ_KEY_REGEX, "[REDACTED_API_KEY]", "openai_key")
        applyRegex(OPENROUTER_KEY_REGEX, "[REDACTED_API_KEY]", "openrouter_key")
        applyRegex(SK_KEY_REGEX, "[REDACTED_API_KEY]", "api_key")
        applyRegex(GITHUB_TOKEN_REGEX, "[REDACTED_GITHUB_TOKEN]", "github_token")
        applyRegex(SLACK_TOKEN_REGEX, "[REDACTED_SLACK_TOKEN]", "slack_token")

        if (BEARER_TOKEN_REGEX.containsMatchIn(text)) {
            text = BEARER_TOKEN_REGEX.replace(text) { m ->
                count++
                categories.add("bearer_token")
                "${m.groupValues[1]}[REDACTED_BEARER_TOKEN]"
            }
        }

        if (GRADLE_SIGNING_PASSWORD_REGEX.containsMatchIn(text)) {
            text = GRADLE_SIGNING_PASSWORD_REGEX.replace(text) { m ->
                val rawVal = m.groupValues[3]
                if (rawVal.startsWith("[REDACTED") || rawVal.startsWith("\${") || rawVal.startsWith("System.")) {
                    m.value
                } else {
                    count++
                    categories.add("signing_password")
                    "${m.groupValues[1]}${m.groupValues[2]}[REDACTED_PASSWORD]${m.groupValues[2]}"
                }
            }
        }

        return RedactionResult(text, count, categories)
    }

    /**
     * Scans all outbound text fields of [request] (system prompt, message contents, tool calls/results)
     * without touching binary image attachments, and shows a subtle toast when secrets are redacted.
     */
    fun redactOutboundRequest(
        request: UnifiedChatRequest,
        context: Context? = null,
        notifyUi: Boolean = true
    ): Pair<UnifiedChatRequest, Int> {
        if (!AcsIgnoreManager.isEnabled(context)) return request to 0
        var totalRedacted = 0

        val newSys = request.systemPrompt?.let { sys ->
            val r = redactText(sys, context)
            totalRedacted += r.redactedCount
            r.text
        }

        val newMessages = request.messages.map { msg ->
            redactMessage(msg, context).also { totalRedacted += it.second }.first
        }

        if (totalRedacted == 0) return request to 0

        if (notifyUi) {
            notifyRedactedBadge(totalRedacted, context)
        }
        return request.copy(systemPrompt = newSys, messages = newMessages) to totalRedacted
    }

    private fun redactMessage(
        msg: UnifiedChatMessage,
        context: Context?
    ): Pair<UnifiedChatMessage, Int> {
        var count = 0
        val cRes = redactText(msg.content, context)
        count += cRes.redactedCount

        val newToolResult = msg.toolResult?.let { tr ->
            val r = redactText(tr.content, context)
            count += r.redactedCount
            if (r.redactedCount > 0) tr.copy(content = r.text) else tr
        }

        val newToolCalls = if (msg.toolCalls.isEmpty()) msg.toolCalls else msg.toolCalls.map { tc ->
            val r = redactText(tc.argumentsJson, context)
            count += r.redactedCount
            if (r.redactedCount > 0) tc.copy(argumentsJson = r.text) else tc
        }

        if (count == 0) return msg to 0
        return msg.copy(
            content = cRes.text,
            toolResult = newToolResult,
            toolCalls = newToolCalls
        ) to count
    }

    fun notifyRedactedBadge(count: Int, context: Context? = null) {
        if (count <= 0) return
        val now = System.currentTimeMillis()
        val prev = lastToastAtMs.get()
        if (now - prev < 4_000L) return
        if (!lastToastAtMs.compareAndSet(prev, now)) return

        val ctx = context?.applicationContext
            ?: runCatching { com.tom.rv2ide.app.IDEApplication.instance.applicationContext }.getOrNull()
            ?: return
        val msg = "🛡️ Redacted $count secret${if (count == 1) "" else "s"} before send"
        try {
            val looper = Looper.getMainLooper() ?: return
            Handler(looper).post {
                runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
            }
        } catch (_: Throwable) {}
    }
}
