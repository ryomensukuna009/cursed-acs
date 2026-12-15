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

package com.tom.rv2ide.artificial.chat

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan
import android.view.View

sealed class MarkdownBlock {
    data class TextBlock(val text: String) : MarkdownBlock()
    data class CodeBlock(
        val language: String,
        val code: String,
        val isComplete: Boolean = true
    ) : MarkdownBlock()
    data class TableBlock(
        val headers: List<String>,
        val rows: List<List<String>>
    ) : MarkdownBlock()
    object HorizontalRuleBlock : MarkdownBlock()
}

object ChatMarkdownRenderer {

    /**
     * Splits a markdown string into alternating [MarkdownBlock] segments:
     * Text, Code blocks, Tables, and Horizontal rules.
     * Gracefully handles unclosed fenced code blocks and tables during live token streaming.
     */
    fun parseBlocks(markdown: String): List<MarkdownBlock> {
        if (markdown.isEmpty()) return emptyList()

        val lines = markdown.replace("\r\n", "\n").lines()
        val blocks = mutableListOf<MarkdownBlock>()
        val currentText = StringBuilder()
        val currentCode = StringBuilder()
        var inCodeBlock = false
        var codeLang = ""

        fun flushText() {
            val t = currentText.toString().trim('\n')
            if (t.isNotBlank()) {
                blocks.add(MarkdownBlock.TextBlock(t))
            }
            currentText.clear()
        }

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trimStart()

            // 1. Code fence boundary
            if (trimmed.startsWith("```")) {
                if (!inCodeBlock) {
                    flushText()
                    inCodeBlock = true
                    codeLang = trimmed.removePrefix("```").trim().lowercase()
                    currentCode.clear()
                } else {
                    blocks.add(
                        MarkdownBlock.CodeBlock(
                            language = codeLang.ifEmpty { "code" },
                            code = currentCode.toString().trimEnd('\n'),
                            isComplete = true
                        )
                    )
                    inCodeBlock = false
                    codeLang = ""
                    currentCode.clear()
                }
                i++
                continue
            }

            if (inCodeBlock) {
                if (currentCode.isNotEmpty()) currentCode.append('\n')
                currentCode.append(line)
                i++
                continue
            }

            // 2. Horizontal rule: --- or *** or ___
            val trimLine = line.trim()
            if (trimLine.matches(Regex("^(---|\\*\\*\\*|___)$"))) {
                flushText()
                blocks.add(MarkdownBlock.HorizontalRuleBlock)
                i++
                continue
            }

            // 3. Markdown Table: Check if this and next line form a valid table header
            if (isTableRow(trimLine) && i + 1 < lines.size && isTableDivider(lines[i + 1].trim())) {
                flushText()
                val headers = parseTableRowCells(trimLine)
                i += 2 // skip header and divider lines
                val tableRows = mutableListOf<List<String>>()
                while (i < lines.size && isTableRow(lines[i].trim())) {
                    val cells = parseTableRowCells(lines[i].trim())
                    if (cells.isNotEmpty()) {
                        tableRows.add(cells)
                    }
                    i++
                }
                blocks.add(MarkdownBlock.TableBlock(headers = headers, rows = tableRows))
                continue
            }

            // 4. Normal text accumulator
            if (currentText.isNotEmpty()) currentText.append('\n')
            currentText.append(line)
            i++
        }

        if (inCodeBlock) {
            blocks.add(
                MarkdownBlock.CodeBlock(
                    language = codeLang.ifEmpty { "code" },
                    code = currentCode.toString().trimEnd('\n'),
                    isComplete = false
                )
            )
        } else {
            flushText()
        }

        return blocks
    }

    private fun isTableRow(line: String): Boolean {
        return line.startsWith("|") && line.endsWith("|") && line.length >= 2
    }

    private fun isTableDivider(line: String): Boolean {
        if (!line.startsWith("|") || !line.endsWith("|")) return false
        val inner = line.substring(1, line.length - 1).trim()
        val parts = inner.split("|")
        return parts.isNotEmpty() && parts.all { it.trim().matches(Regex("^:?-+:?$")) }
    }

    private fun parseTableRowCells(line: String): List<String> {
        val trimmed = line.trim()
        val content = if (trimmed.startsWith("|") && trimmed.endsWith("|")) {
            trimmed.substring(1, trimmed.length - 1)
        } else trimmed
        return content.split("|").map { it.trim() }
    }

    private val PLAIN_FILE_TOKEN_REGEX = Regex(
        """(?<![A-Za-z0-9_@:/])((?:[A-Za-z0-9_.-]+/)*[A-Za-z_][A-Za-z0-9_.-]*\.(?:kt|kts|java|cpp|cc|cxx|c|h|hpp|hh|hxx|xml|gradle|json|yaml|yml|toml|md|txt|sh|pro|properties|html|htm|svg|py|rs|go|js|ts|css|mk|cmake)|CMakeLists\.txt|Android\.mk|Application\.mk)((?:#L\d+(?:-(?:L)?\d+)?|:\d+(?:-\d+)?)?)(?![A-Za-z0-9_])""",
        RegexOption.IGNORE_CASE
    )

    private data class InlineStyleConfig(
        val inlineCodeBgColor: Int,
        val inlineCodeFgColor: Int?,
        val linkColor: Int,
        val fileLinkColor: Int,
        val lineSuffixColor: Int,
        val context: Context?,
        val onFileClick: ((String) -> Unit)?,
        val isKnownProjectFile: ((String) -> Boolean)?
    )

    /**
     * Converts a [MarkdownBlock.TextBlock] into an Android [SpannableStringBuilder] with headings,
     * lists (ordered, unordered, task lists), inline code chips, bold/italic/strikethrough,
     * clickable web URLs, and clickable language-badged file links.
     */
    fun renderTextSpannable(
        rawText: String,
        inlineCodeBgColor: Int = 0xFF1D212A.toInt(),
        inlineCodeFgColor: Int? = 0xFFE2E8F0.toInt(),
        linkColor: Int = 0xFF6E8BFF.toInt(),
        fileLinkColor: Int = 0xFF79C0FF.toInt(),
        lineSuffixColor: Int = 0xFF8B949E.toInt(),
        context: Context? = null,
        onFileClick: ((String) -> Unit)? = null,
        isKnownProjectFile: ((String) -> Boolean)? = null
    ): SpannableStringBuilder {
        val builder = SpannableStringBuilder()
        val lines = rawText.lines()
        val cfg = InlineStyleConfig(
            inlineCodeBgColor = inlineCodeBgColor,
            inlineCodeFgColor = inlineCodeFgColor,
            linkColor = linkColor,
            fileLinkColor = fileLinkColor,
            lineSuffixColor = lineSuffixColor,
            context = context,
            onFileClick = onFileClick,
            isKnownProjectFile = isKnownProjectFile
        )

        lines.forEachIndexed { index, rawLine ->
            val trimmedStart = rawLine.trimStart()
            val leadingSpaces = rawLine.length - trimmedStart.length
            val indent = "  ".repeat(leadingSpaces / 2)

            when {
                // H1 - H6
                trimmedStart.startsWith("###### ") -> {
                    val heading = trimmedStart.removePrefix("###### ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.02f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmedStart.startsWith("##### ") -> {
                    val heading = trimmedStart.removePrefix("##### ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.05f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmedStart.startsWith("#### ") -> {
                    val heading = trimmedStart.removePrefix("#### ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.08f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmedStart.startsWith("### ") -> {
                    val heading = trimmedStart.removePrefix("### ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.12f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmedStart.startsWith("## ") -> {
                    val heading = trimmedStart.removePrefix("## ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.18f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                trimmedStart.startsWith("# ") -> {
                    val heading = trimmedStart.removePrefix("# ").trim()
                    val start = builder.length
                    appendInlineFormatted(builder, heading, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(RelativeSizeSpan(1.25f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                // Blockquote
                trimmedStart.startsWith("> ") -> {
                    builder.append("┃ ")
                    val start = builder.length
                    appendInlineFormatted(builder, trimmedStart.removePrefix("> "), cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                // Task list: - [ ] or - [x] or * [ ] or * [x]
                trimmedStart.startsWith("- [ ] ") || trimmedStart.startsWith("* [ ] ") -> {
                    builder.append(indent).append("☐ ")
                    appendInlineFormatted(builder, trimmedStart.substring(6), cfg)
                }
                trimmedStart.startsWith("- [x] ", ignoreCase = true) || trimmedStart.startsWith("* [x] ", ignoreCase = true) -> {
                    builder.append(indent).append("☑ ")
                    val start = builder.length
                    appendInlineFormatted(builder, trimmedStart.substring(6), cfg)
                    val end = builder.length
                    builder.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }

                // Unordered bullet list: - or * or +
                (trimmedStart.startsWith("- ") || trimmedStart.startsWith("* ") || trimmedStart.startsWith("+ ")) -> {
                    builder.append(indent).append("• ")
                    appendInlineFormatted(builder, trimmedStart.substring(2), cfg)
                }

                // Ordered numbered list: 1. , 2. , 10. , etc.
                trimmedStart.matches(Regex("^\\d+\\.\\s+.*$")) -> {
                    val dotIdx = trimmedStart.indexOf('.')
                    val numPrefix = trimmedStart.substring(0, dotIdx + 2) // "1. "
                    val rest = trimmedStart.substring(dotIdx + 2)
                    builder.append(indent)
                    val numStart = builder.length
                    builder.append(numPrefix)
                    val numEnd = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), numStart, numEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    appendInlineFormatted(builder, rest, cfg)
                }

                // Standard paragraph text
                else -> {
                    appendInlineFormatted(builder, rawLine, cfg)
                }
            }

            if (index < lines.lastIndex) {
                builder.append('\n')
            }
        }

        return builder
    }

    private fun appendInlineFormatted(
        builder: SpannableStringBuilder,
        line: String,
        cfg: InlineStyleConfig
    ) {
        var i = 0
        val n = line.length
        val plainStart = StringBuilder()

        fun flushPlain() {
            if (plainStart.isEmpty()) return
            val segment = plainStart.toString()
            plainStart.clear()
            appendPlainSegmentWithFileLinks(builder, segment, cfg)
        }

        while (i < n) {
            // 1. Inline code: `...`
            if (line[i] == '`') {
                val closeIdx = line.indexOf('`', i + 1)
                if (closeIdx > i + 1) {
                    flushPlain()
                    val codeContent = line.substring(i + 1, closeIdx)
                    val trimmedCode = codeContent.trim()
                    if (cfg.onFileClick != null &&
                        !trimmedCode.contains(' ') &&
                        !trimmedCode.contains('\n') &&
                        isPlausibleFileToken(trimmedCode, cfg.isKnownProjectFile, requireStrict = false)
                    ) {
                        appendFileLinkSpan(builder, trimmedCode, displayOverride = null, cfg = cfg)
                    } else {
                        val start = builder.length
                        builder.append('\u00A0').append(codeContent).append('\u00A0')
                        val end = builder.length
                        builder.setSpan(TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        builder.setSpan(BackgroundColorSpan(cfg.inlineCodeBgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (cfg.inlineCodeFgColor != null) {
                            builder.setSpan(ForegroundColorSpan(cfg.inlineCodeFgColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                    i = closeIdx + 1
                    continue
                }
            }

            // 2. Bold Italic: ***...*** or ___...___
            if (i + 2 < n && ((line[i] == '*' && line[i + 1] == '*' && line[i + 2] == '*') ||
                             (line[i] == '_' && line[i + 1] == '_' && line[i + 2] == '_'))) {
                val delim = line.substring(i, i + 3)
                val closeIdx = line.indexOf(delim, i + 3)
                if (closeIdx > i + 3) {
                    flushPlain()
                    val content = line.substring(i + 3, closeIdx)
                    val start = builder.length
                    appendInlineFormatted(builder, content, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD_ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = closeIdx + 3
                    continue
                }
            }

            // 3. Bold: **...** or __...__
            if (i + 1 < n && ((line[i] == '*' && line[i + 1] == '*') || (line[i] == '_' && line[i + 1] == '_'))) {
                val delim = line.substring(i, i + 2)
                val closeIdx = line.indexOf(delim, i + 2)
                if (closeIdx > i + 2) {
                    flushPlain()
                    val boldContent = line.substring(i + 2, closeIdx)
                    val start = builder.length
                    appendInlineFormatted(builder, boldContent, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = closeIdx + 2
                    continue
                }
            }

            // 4. Strikethrough: ~~...~~
            if (i + 1 < n && line[i] == '~' && line[i + 1] == '~') {
                val closeIdx = line.indexOf("~~", i + 2)
                if (closeIdx > i + 2) {
                    flushPlain()
                    val strikeContent = line.substring(i + 2, closeIdx)
                    val start = builder.length
                    appendInlineFormatted(builder, strikeContent, cfg)
                    val end = builder.length
                    builder.setSpan(StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = closeIdx + 2
                    continue
                }
            }

            // 5. Italic: *...* or _..._
            if ((line[i] == '*' || line[i] == '_') && i + 1 < n && line[i + 1] != ' ') {
                val delim = line[i]
                val closeIdx = line.indexOf(delim, i + 1)
                if (closeIdx > i + 1 && line[closeIdx - 1] != ' ') {
                    flushPlain()
                    val italicContent = line.substring(i + 1, closeIdx)
                    val start = builder.length
                    appendInlineFormatted(builder, italicContent, cfg)
                    val end = builder.length
                    builder.setSpan(StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    i = closeIdx + 1
                    continue
                }
            }

            // 6. Markdown Link: [label](url)
            if (line[i] == '[') {
                val closeBracket = line.indexOf(']', i + 1)
                if (closeBracket > i + 1 && closeBracket + 1 < n && line[closeBracket + 1] == '(') {
                    val closeParen = line.indexOf(')', closeBracket + 2)
                    if (closeParen > closeBracket + 2) {
                        flushPlain()
                        val label = line.substring(i + 1, closeBracket)
                        val url = line.substring(closeBracket + 2, closeParen).trim()
                        if (url.startsWith("http://") || url.startsWith("https://")) {
                            val start = builder.length
                            builder.append(label)
                            val end = builder.length
                            builder.setSpan(URLSpan(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            builder.setSpan(ForegroundColorSpan(cfg.linkColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        } else if (cfg.onFileClick != null &&
                            (url.startsWith("file://", ignoreCase = true) ||
                                FileTypeIconHelper.isSupportedFileExtension(url) ||
                                FileTypeIconHelper.isSupportedFileExtension(label))
                        ) {
                            val cleanLabel = label.removePrefix("`").removeSuffix("`").trim()
                            val parsedUrl = FileTypeIconHelper.parseFileReference(url)
                            val parsedLabel = FileTypeIconHelper.parseFileReference(cleanLabel)
                            val effectiveRef = if (parsedUrl.startLine == null && parsedLabel.startLine != null) {
                                "$url${parsedLabel.lineSuffix ?: ""}"
                            } else {
                                url
                            }
                            val displayOverride = if (
                                cleanLabel.isNotBlank() &&
                                !cleanLabel.equals(parsedUrl.fileName, ignoreCase = true) &&
                                !cleanLabel.equals(url, ignoreCase = true) &&
                                !FileTypeIconHelper.isSupportedFileExtension(cleanLabel)
                            ) {
                                cleanLabel
                            } else {
                                null
                            }
                            appendFileLinkSpan(builder, effectiveRef, displayOverride = displayOverride, cfg = cfg)
                        } else {
                            builder.append(label)
                        }
                        i = closeParen + 1
                        continue
                    }
                }
            }

            plainStart.append(line[i])
            i++
        }
        flushPlain()
    }

    private fun sanitizeInlineLatex(segment: String): String {
        if (!segment.contains('$') && !segment.contains("\\(")) return segment
        return segment
            .replace(Regex("""\$\s*\\(?:rightarrow|to)\s*\$"""), "→")
            .replace(Regex("""\\\(\s*\\(?:rightarrow|to)\s*\\\)"""), "→")
            .replace(Regex("""\$\s*\\leftarrow\s*\$"""), "←")
            .replace(Regex("""\\\(\s*\\leftarrow\s*\\\)"""), "←")
            .replace(Regex("""\$\s*\\leftrightarrow\s*\$"""), "↔")
            .replace(Regex("""\\\(\s*\\leftrightarrow\s*\\\)"""), "↔")
            .replace(Regex("""\$\s*\\Rightarrow\s*\$"""), "⇒")
            .replace(Regex("""\$\s*\\Leftarrow\s*\$"""), "⇐")
            .replace(Regex("""\$\s*\\Leftrightarrow\s*\$"""), "⇔")
            .replace(Regex("""\$\s*\\geq?\s*\$"""), "≥")
            .replace(Regex("""\$\s*\\leq?\s*\$"""), "≤")
            .replace(Regex("""\$\s*\\neq?\s*\$"""), "≠")
            .replace(Regex("""\$\s*\\times\s*\$"""), "×")
            .replace(Regex("""\$\s*\\approx\s*\$"""), "≈")
            .replace(Regex("""\$\s*\\pm\s*\$"""), "±")
            .replace(Regex("""\$\s*\\cdot\s*\$"""), "·")
    }

    private fun appendPlainSegmentWithFileLinks(
        builder: SpannableStringBuilder,
        rawSegment: String,
        cfg: InlineStyleConfig
    ) {
        val segment = sanitizeInlineLatex(rawSegment)
        if (cfg.onFileClick == null || !segment.contains('.')) {
            builder.append(segment)
            return
        }
        var lastEnd = 0
        for (m in PLAIN_FILE_TOKEN_REGEX.findAll(segment)) {
            val fullToken = m.value
            if (!isPlausibleFileToken(fullToken, cfg.isKnownProjectFile, requireStrict = true)) {
                continue
            }
            if (m.range.first > lastEnd) {
                builder.append(segment, lastEnd, m.range.first)
            }
            appendFileLinkSpan(builder, fullToken, displayOverride = null, cfg = cfg)
            lastEnd = m.range.last + 1
        }
        if (lastEnd < segment.length) {
            builder.append(segment, lastEnd, segment.length)
        }
    }

    private fun isPlausibleFileToken(
        token: String,
        isKnownProjectFile: ((String) -> Boolean)?,
        requireStrict: Boolean
    ): Boolean {
        if (token.isBlank()) return false
        if (token.startsWith("http://", ignoreCase = true) ||
            token.startsWith("https://", ignoreCase = true) ||
            token.contains("@") ||
            token.contains("..")
        ) {
            return false
        }
        val parsed = FileTypeIconHelper.parseFileReference(token)
        if (!FileTypeIconHelper.isSupportedFileExtension(parsed.cleanPath)) return false
        if (isKnownProjectFile != null && isKnownProjectFile(parsed.cleanPath)) {
            return true
        }
        if (!requireStrict) return true
        // For unbackticked prose, require path separator, explicit line suffix, or distinct source filename
        val hasPathOrLine = parsed.cleanPath.contains('/') || parsed.lineSuffix != null
        if (hasPathOrLine) return true
        val fileName = parsed.fileName
        return fileName.length >= 4 && !fileName.startsWith('.')
    }

    private fun appendFileLinkSpan(
        builder: SpannableStringBuilder,
        rawRef: String,
        displayOverride: String?,
        cfg: InlineStyleConfig
    ) {
        val parsed = FileTypeIconHelper.parseFileReference(rawRef)
        val ctx = cfg.context
        val clickTarget = parsed.openTarget
        val onClick = cfg.onFileClick

        val linkStart = builder.length
        if (ctx != null) {
            val iconDrawable = FileTypeIconHelper.getCachedSpanDrawable(ctx, parsed.cleanPath, sizeDp = 14)
            if (iconDrawable != null) {
                val iconStart = builder.length
                builder.append("\uFFFC")
                builder.setSpan(CenteredImageSpan(iconDrawable), iconStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.append("\u200A")
            }
        }

        val nameStart = builder.length
        val displayLabel = displayOverride ?: parsed.fileName
        builder.append(displayLabel)
        val nameEnd = builder.length
        builder.setSpan(ForegroundColorSpan(cfg.fileLinkColor), nameStart, nameEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

        val suffix = parsed.lineSuffix
        if (!suffix.isNullOrBlank()) {
            builder.append(' ')
            val sufStart = builder.length
            builder.append(suffix)
            builder.setSpan(ForegroundColorSpan(cfg.lineSuffixColor), sufStart, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        if (onClick != null) {
            val totalEnd = builder.length
            val clickable = object : ClickableSpan() {
                override fun onClick(widget: View) {
                    onClick(clickTarget)
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.isUnderlineText = false
                }
            }
            builder.setSpan(clickable, linkStart, totalEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
