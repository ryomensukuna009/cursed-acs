package com.tom.rv2ide.artificial.tools

import com.tom.rv2ide.artificial.transport.ChatRole
import com.tom.rv2ide.artificial.transport.CitationItem
import com.tom.rv2ide.artificial.transport.OpenAICompatibleAdapter
import com.tom.rv2ide.artificial.transport.ToolResultMessage
import com.tom.rv2ide.artificial.transport.UnifiedChatMessage

/**
 * Deterministic tool-history compaction, handoff state formatting, output capping, citation
 * merging, and thought/markup extraction helpers extracted from [ToolOrchestrator].
 */
internal object ToolHistoryCompactor {

    fun pruneOlderToolOutputsInLoop(
        messages: MutableList<UnifiedChatMessage>,
        keepRecentCount: Int = 1,
        maxChars: Int = 360
    ) {
        val toolIndices = messages.indices.filter { messages[it].role == ChatRole.TOOL }
        if (toolIndices.size <= keepRecentCount) return
        val protected = toolIndices.takeLast(keepRecentCount).toSet()
        val targetByCallId = HashMap<String, String>()
        for (m in messages) {
            if (m.role == ChatRole.ASSISTANT && m.toolCalls.isNotEmpty()) {
                for (tc in m.toolCalls) {
                    val obj = runCatching { tc.parseArgumentsObject() }.getOrNull() ?: continue
                    val target = obj.optString("filePath").ifBlank {
                        obj.optString("path").ifBlank {
                            obj.optString("query").ifBlank {
                                obj.optString("subDirectory").ifBlank {
                                    obj.optString("command").take(36)
                                }
                            }
                        }
                    }.trim()
                    if (target.isNotEmpty()) {
                        targetByCallId[tc.id] = target.substringAfterLast('/').take(48)
                    }
                }
            }
        }
        for (idx in toolIndices) {
            if (idx in protected) continue
            val msg = messages[idx]
            val content = msg.content
            if (content.length <= maxChars) continue
            if (content.startsWith("[Compacted tool output:") ||
                content.startsWith("[Compacted earlier") ||
                content.startsWith("[Historical ")
            ) continue
            if (content.contains("error:", ignoreCase = true) && content.contains("BUILD FAILED", ignoreCase = true)) continue
            val toolName = msg.toolResult?.toolName ?: "tool"
            val callId = msg.toolResult?.toolCallId ?: "call"
            val targetHint = targetByCallId[callId] ?: callId
            val lineCount = content.count { it == '\n' } + 1
            val stub = "[Compacted tool output: $toolName on $targetHint ($lineCount lines) — re-read if needed]"
            val updatedTr = msg.toolResult?.copy(content = stub)
                ?: ToolResultMessage(toolCallId = callId, toolName = toolName, content = stub)
            messages[idx] = msg.copy(content = stub, toolResult = updatedTr)
        }
    }

    fun buildInLoopHandoffState(
        originalGoal: String,
        modifiedFiles: Set<String>,
        inspectedFiles: Set<String>,
        unrecoveredErrors: List<String>
    ): String {
        if (originalGoal.isBlank() && modifiedFiles.isEmpty() && inspectedFiles.isEmpty() && unrecoveredErrors.isEmpty()) {
            return ""
        }
        return buildString {
            appendLine("=== STRUCTURED TASK HANDOFF STATE ===")
            if (originalGoal.isNotBlank()) appendLine("Original Goal: ${originalGoal.take(360)}")
            if (modifiedFiles.isNotEmpty()) appendLine("Modified Files: ${modifiedFiles.joinToString(", ")}")
            if (inspectedFiles.isNotEmpty()) appendLine("Inspected Files: ${inspectedFiles.take(12).joinToString(", ")}")
            if (unrecoveredErrors.isNotEmpty()) appendLine("Latest Diagnostics: ${unrecoveredErrors.takeLast(4).joinToString(" | ")}")
        }.trim()
    }

    fun normalizeProseForLoop(text: String): String =
        text.lowercase().replace(Regex("""\s+"""), " ").trim()

    fun computeProseOverlap(a: String, b: String): Double {
        if (a == b) return 1.0
        val tokensA = a.split(' ').filter { it.length >= 2 }.toSet()
        val tokensB = b.split(' ').filter { it.length >= 2 }.toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val intersection = tokensA.count { it in tokensB }
        return (2.0 * intersection) / (tokensA.size + tokensB.size).toDouble()
    }

    fun capToolOutput(
        content: String,
        maxBytes: Int = 8192,
        maxLines: Int = 150
    ): String {
        if (content.isEmpty()) return content
        val totalBytes = content.toByteArray(Charsets.UTF_8).size
        val lines = content.lines()
        if (lines.size <= maxLines && totalBytes <= maxBytes) {
            return content
        }

        val lineBounded = if (lines.size > maxLines) {
            val headCount = (maxLines * 55) / 100
            val tailCount = maxLines - headCount
            val headPart = lines.take(headCount).joinToString("\n")
            val tailPart = lines.takeLast(tailCount).joinToString("\n")
            val omittedLines = (lines.size - headCount - tailCount).coerceAtLeast(0)
            val keptBytes = headPart.toByteArray(Charsets.UTF_8).size + tailPart.toByteArray(Charsets.UTF_8).size
            val omittedBytes = (totalBytes - keptBytes).coerceAtLeast(0)
            "$headPart\n[truncated: $omittedLines lines / $omittedBytes bytes omitted]\n$tailPart"
        } else {
            content
        }

        if (lineBounded.toByteArray(Charsets.UTF_8).size <= maxBytes) {
            return lineBounded
        }

        val maxChars = (maxBytes - 160).coerceAtLeast(512)
        val headChars = (maxChars * 55) / 100
        val tailChars = maxChars - headChars
        if (lineBounded.length <= headChars + tailChars) {
            return lineBounded.take(maxChars) + "\n[truncated: oversized output omitted]"
        }
        val headStr = lineBounded.take(headChars)
        val tailStr = lineBounded.takeLast(tailChars)
        val omittedLines = lines.size - (headStr.lines().size + tailStr.lines().size)
        val omittedBytes = (totalBytes - (headStr.toByteArray(Charsets.UTF_8).size + tailStr.toByteArray(Charsets.UTF_8).size)).coerceAtLeast(0)
        val lineNotice = if (omittedLines > 0) "$omittedLines lines / " else ""
        return "$headStr\n[truncated: ${lineNotice}$omittedBytes bytes omitted]\n$tailStr"
    }

    fun mergeCitations(
        first: List<CitationItem>,
        second: List<CitationItem>
    ): List<CitationItem> {
        val merged = mutableListOf<CitationItem>()
        for (c in first + second) {
            if (c.url.isNotBlank() && merged.none { it.url == c.url }) {
                merged.add(c)
            }
        }
        return merged
    }

    fun extractThoughtContent(content: String): Pair<String?, String> {
        var working = content
        val extractedThoughts = mutableListOf<String>()

        val tagPattern = Regex("""(?is)<(thought|think|thinking|reasoning|analysis|reflection|scratchpad|internal_monologue)>(.*?)(?:</\1>|$)""")
        val tagMatches = tagPattern.findAll(working).toList()
        if (tagMatches.isNotEmpty()) {
            tagMatches.mapNotNull { it.groupValues[2].trim().takeIf { s -> s.isNotEmpty() } }
                .forEach { extractedThoughts.add(it) }
            working = tagPattern.replace(working, "")
        }

        val specialThoughtPattern = Regex("""(?is)<\|(?:thought|begin_of_thought)\|>(.*?)(?:<\|/(?:thought|end_of_thought)\|>|<\|end_of_thought\|>|$)""")
        val specialMatches = specialThoughtPattern.findAll(working).toList()
        if (specialMatches.isNotEmpty()) {
            specialMatches.mapNotNull { it.groupValues[1].trim().takeIf { s -> s.isNotEmpty() } }
                .forEach { extractedThoughts.add(it) }
            working = specialThoughtPattern.replace(working, "")
        }

        val orphanCloseRegex = Regex("""(?is)^([\s\S]*?)</(?:thought|think|thinking|reasoning|analysis|scratchpad)>""")
        val orphanMatch = orphanCloseRegex.find(working)
        if (orphanMatch != null) {
            val pre = orphanMatch.groupValues[1].trim()
            if (pre.isNotEmpty()) extractedThoughts.add(pre)
            working = working.substring(orphanMatch.range.last + 1)
        }

        val detailsPattern = Regex("""(?is)<details>\s*<summary>(.*?)</summary>(.*?)</details>""")
        val detailMatches = detailsPattern.findAll(working).toList()
        if (detailMatches.isNotEmpty()) {
            detailMatches.forEach { m ->
                extractedThoughts.add("${m.groupValues[1]}:\n${m.groupValues[2].trim()}")
            }
            working = detailsPattern.replace(working, "")
        }

        val cleanedProse = OpenAICompatibleAdapter.stripToolCallMarkup(working)
            .let { RawToolCallFallbackParser.stripRawToolMarkupForDisplay(it) }
            .replace(Regex("""(?i)</?(?:thought|think|thinking|reasoning|analysis|reflection|scratchpad|internal_monologue)>"""), "")
            .trim()
        val thoughtText = extractedThoughts.joinToString("\n\n")
            .let { OpenAICompatibleAdapter.stripToolCallMarkup(it) }
            .let { RawToolCallFallbackParser.stripRawToolMarkupForDisplay(it) }
            .ifEmpty { null }
        return Pair(thoughtText, cleanedProse)
    }
}
