/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 */

package com.tom.rv2ide.artificial.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.policy.AgentExecutionMode
import com.tom.rv2ide.artificial.preferences.AIAgentPreferences
import com.tom.rv2ide.artificial.stats.TokenTelemetryTracker
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.problems.ProjectProblemRegistry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Generates and exports a strictly secret-redacted diagnostic bundle for troubleshooting
 * AI runs, tool execution, and build errors.
 */
object DebugBundleExporter {

    data class ExportResult(
        val file: File,
        val redactedContent: String
    )

    private val REDACTION_PATTERNS: List<Pair<Regex, String>> = listOf(
        Regex("""sk-(?:proj-|ant-|or-)?[A-Za-z0-9_\-]{12,}""") to "[REDACTED]",
        Regex("""AIza[0-9A-Za-z\-_]{20,}""") to "[REDACTED]",
        Regex("""gh[pousr]_[A-Za-z0-9_]{20,}""") to "[REDACTED]",
        Regex("""ya29\.[0-9A-Za-z\-_]{15,}""") to "[REDACTED]",
        Regex("""1//[0-9A-Za-z\-_]{15,}""") to "[REDACTED]",
        Regex("""(?i)(Authorization\s*:\s*(?:Bearer|Basic|Token)\s+)[^\s\r\n"']+""") to "$1[REDACTED]",
        Regex("""(?i)(Bearer\s+)[A-Za-z0-9\-._~+/=]{12,}""") to "$1[REDACTED]",
        Regex("""(?i)((?:x-api-key|x-goog-api-key|api[-_]?key|access[-_]?token|refresh[-_]?token|id[-_]?token|client[-_]?secret|cookie|set-cookie)\s*[:=]\s*["']?)[^\s\r\n"',;]+""") to "$1[REDACTED]"
    )

    fun redactSecrets(raw: String): String {
        var out = raw
        for ((regex, replacement) in REDACTION_PATTERNS) {
            out = regex.replace(out, replacement)
        }
        return out
    }

    fun buildRedactedBundle(
        context: Context,
        conversation: ChatConversation,
        projectRoot: File?
    ): String {
        val appCtx = context.applicationContext ?: context
        val pkgInfo = try {
            @Suppress("DEPRECATION")
            appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
        } catch (_: Throwable) {
            null
        }
        val versionName = pkgInfo?.versionName ?: "unknown"
        @Suppress("DEPRECATION")
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo?.longVersionCode ?: 0L
        } else {
            pkgInfo?.versionCode?.toLong() ?: 0L
        }

        val agents = Agents(appCtx)
        val providerId = agents.getProvider()
        val modelId = agents.getAgent()
        val backup = AIAgentPreferences.getBackupModel(appCtx)
        val execMode = AgentExecutionMode.getSavedMode(appCtx).name
        val buildMode = try {
            SharedBuildOrchestrator.getCurrentBuildMode().name
        } catch (_: Throwable) {
            "UNKNOWN"
        }

        val telemetry = TokenTelemetryTracker.getInstance(appCtx).getSessionSummary()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.US).format(Date())

        val lastAssistant = conversation.messages.lastOrNull {
            it.role == com.tom.rv2ide.artificial.transport.ChatRole.ASSISTANT
        }
        val lastBuild = try { SharedBuildOrchestrator.getLastResult() } catch (_: Throwable) { null }
        val diagReport = try {
            ProjectProblemRegistry.getInstance().formatDiagnosticsForAgent()
        } catch (_: Throwable) {
            "Unavailable"
        }

        val raw = buildString {
            appendLine("=== CURSED ACS DEBUG BUNDLE (REDACTED) ===")
            appendLine("Generated: $stamp")
            appendLine("App Version: $versionName ($versionCode)")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Project Root: ${projectRoot?.name ?: "none"}")
            appendLine()
            appendLine("=== AI CONFIGURATION ===")
            appendLine("Primary Provider: $providerId")
            appendLine("Primary Model: $modelId")
            appendLine("Backup Failover: ${backup?.let { "${it.first} / ${it.second}" } ?: "Disabled"}")
            appendLine("Execution Mode: $execMode")
            appendLine("Build Mode: $buildMode")
            appendLine()
            appendLine("=== SESSION TELEMETRY ===")
            appendLine("Requests: ${telemetry.requestCount}")
            appendLine(String.format(Locale.US, "Avg Speed: %.1f tok/s", telemetry.avgTokensPerSecond))
            appendLine(String.format(Locale.US, "Avg TTFT: %.2fs", telemetry.avgTtftSeconds))
            appendLine("Prompt Tokens: ${telemetry.promptTokens}")
            appendLine("Completion Tokens: ${telemetry.completionTokens}")
            appendLine("Cached Tokens: ${telemetry.cachedTokens}")
            appendLine("Failed Tool Calls: ${telemetry.failedToolCount}")
            appendLine()
            appendLine("=== LATEST ASSISTANT TURN ===")
            if (lastAssistant == null) {
                appendLine("No assistant turn in active conversation.")
            } else {
                appendLine("Turn Model: ${lastAssistant.providerId ?: providerId} / ${lastAssistant.modelId ?: modelId}")
                appendLine("Status: isError=${lastAssistant.isError}, isCancelled=${lastAssistant.isCancelled}, isStreaming=${lastAssistant.isStreaming}")
                appendLine(String.format(Locale.US, "Output: %d tok @ %.1f tok/s", lastAssistant.outputTokens, lastAssistant.tokensPerSecond))
                val ttft = if (lastAssistant.requestStartMs > 0L && lastAssistant.firstTokenMs > lastAssistant.requestStartMs) {
                    (lastAssistant.firstTokenMs - lastAssistant.requestStartMs) / 1000.0
                } else 0.0
                appendLine(String.format(Locale.US, "TTFT: %.2fs", ttft))
                if (lastAssistant.activityTimeline.isNotEmpty()) {
                    appendLine("Timeline Steps (${lastAssistant.activityTimeline.size}):")
                    lastAssistant.activityTimeline.takeLast(30).forEach { ev ->
                        appendLine("  - [${ev.status.name}] ${ev.eventType.name}: ${ev.title} (${ev.durationMs}ms)${ev.exitCode?.let { " exit=$it" } ?: ""}")
                    }
                }
                if (lastAssistant.fileModifications.isNotEmpty()) {
                    appendLine("File Modifications:")
                    lastAssistant.fileModifications.forEach { mod ->
                        appendLine("  - ${mod.fileName} (${mod.statusMessage}, +${mod.linesAdded}/-${mod.linesRemoved})")
                    }
                }
                if (lastAssistant.isError && lastAssistant.content.isNotBlank()) {
                    appendLine("Error Snippet:")
                    appendLine(lastAssistant.content.takeLast(1200))
                }
            }
            appendLine()
            appendLine("=== ANTIGRAVITY QUOTA PROBES (REDACTED) ===")
            val probes = try {
                com.tom.rv2ide.artificial.auth.AntigravityManager.getRecentQuotaProbes()
            } catch (_: Throwable) {
                emptyList()
            }
            if (probes.isEmpty()) {
                appendLine("No Antigravity quota probes recorded in this session.")
            } else {
                probes.forEach { p ->
                    val gemStr = p.geminiFraction?.let { String.format(Locale.US, "%.2f", it) } ?: "null"
                    val tpStr = p.thirdPartyFraction?.let { String.format(Locale.US, "%.2f", it) } ?: "null"
                    val headStr = p.headlineFraction?.let { String.format(Locale.US, "%.2f", it) } ?: "null"
                    appendLine(
                        "  - account=${p.accountKey.take(8)} | endpoint=${p.endpoint} | http=${p.httpStatus ?: "N/A"} | " +
                            "buckets=${p.bucketsParsed} | gemini=$gemStr | 3p=$tpStr | headline=$headStr | " +
                            "summary=${p.summaryText}${p.errorMessage?.let { " | err=$it" } ?: ""}"
                    )
                }
            }
            appendLine()
            appendLine("=== BUILD & DIAGNOSTICS ===")
            if (lastBuild != null) {
                appendLine("Last Build: runId=${lastBuild.runId}, mode=${lastBuild.buildMode.name}, success=${lastBuild.isSuccess}, exit=${lastBuild.exitCode}, stage=${lastBuild.failedStage ?: "NONE"}, duration=${lastBuild.durationMs}ms")
                if (!lastBuild.errorMessage.isNullOrBlank()) {
                    appendLine("Build Error: ${lastBuild.errorMessage.take(800)}")
                }
            } else {
                appendLine("Last Build: none")
            }
            appendLine()
            appendLine(diagReport.take(3000))
        }

        return redactSecrets(raw)
    }

    fun exportToCacheAndClipboard(
        context: Context,
        conversation: ChatConversation,
        projectRoot: File?
    ): ExportResult {
        val redacted = buildRedactedBundle(context, conversation, projectRoot)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseDir = context.getExternalFilesDir("exports")
            ?: File(context.cacheDir, "exports")
        baseDir.mkdirs()
        val outFile = File(baseDir, "cursed_acs_debug_$stamp.txt")
        outFile.writeText(redacted, Charsets.UTF_8)

        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("CURSED ACS Debug Bundle", redacted))
        } catch (_: Throwable) {}

        return ExportResult(file = outFile, redactedContent = redacted)
    }

    fun shareBundle(context: Context, exportFile: File) {
        val authority = if (exportFile.absolutePath.startsWith(context.cacheDir.absolutePath)) {
            "${context.packageName}.providers.fileprovider"
        } else {
            "${context.packageName}.fileprovider"
        }
        val uri = try {
            FileProvider.getUriForFile(context, authority, exportFile)
        } catch (_: Throwable) {
            FileProvider.getUriForFile(context, "${context.packageName}.providers.fileprovider", exportFile)
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "CURSED ACS Debug Bundle (Redacted)")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share Debug Bundle"))
    }
}
