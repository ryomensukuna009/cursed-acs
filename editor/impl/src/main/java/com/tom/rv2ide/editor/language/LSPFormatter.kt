/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.editor.language

import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.models.CodeFormatResult
import com.tom.rv2ide.lsp.models.FormatCodeParams
import com.tom.rv2ide.lsp.models.TextEdit
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.preferences.internal.EditorPreferences
import io.github.rosemoe.sora.lang.format.AsyncFormatter
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.TextRange
import org.slf4j.LoggerFactory

/**
 * An [AsyncFormatter] implementation which uses the LSP implementation to format code,
 * with a resilient indentation & whitespace fallback when LSP formatting is unavailable.
 *
 * @author Akash Yadav
 */
class LSPFormatter(
    private val serverProvider: (() -> ILanguageServer?)? = null,
) : AsyncFormatter() {

  @Suppress("unused")
  constructor(server: ILanguageServer?) : this(serverProvider = { server })

  val server: ILanguageServer?
    get() = serverProvider?.invoke()

  override fun formatAsync(text: Content, cursorRange: TextRange): TextRange {
    return doFormat(text, cursorRange)
  }

  override fun formatRegionAsync(
      text: Content,
      rangeToFormat: TextRange,
      cursorRange: TextRange,
  ): TextRange {
    return doFormat(text, cursorRange, rangeToFormat)
  }

  private fun doFormat(
      text: Content,
      cursorRange: TextRange,
      rangeToFormat: TextRange? = null,
  ): TextRange {
    val currentServer = server
    var appliedChanges = false

    if (currentServer != null) {
      try {
        val range = rangeToFormat?.let { r ->
          r.asRange().apply {
            start.apply {
              index = (if (line == 0 && column == 0) 0 else text.getCharIndex(line, column))
            }
            end.apply {
              index = (if (line == 0 && column == 0) 0 else text.getCharIndex(line, column))
            }
          }
        } ?: Range.NONE

        val result = currentServer.formatCode(FormatCodeParams(text, range))
        if (result.hasEdits()) {
          appliedChanges = applyEdits(text, result)
        }
      } catch (t: Throwable) {
        log.warn("LSP formatting encountered error; delegating to smart fallback", t)
      }
    }

    if (!appliedChanges) {
      // Fallback: smart indentation and whitespace cleanup
      fallbackSmartFormat(text, rangeToFormat)
    }

    // Deselect the selected content
    return TextRange(cursorRange.start, cursorRange.start)
  }

  private fun applyEdits(text: Content, result: CodeFormatResult): Boolean {
    var modified = false
    try {
      if (result.isIndexed) {
        val sortedEdits = result.indexedTextEdits.sortedByDescending { it.start }
        for (edit in sortedEdits) {
          text.replace(edit.start, edit.end, edit.newText)
          modified = true
        }
      } else {
        val sortedEdits = result.edits.sortedWith(
            compareByDescending<TextEdit> { it.range.start.line }
                .thenByDescending { it.range.start.column }
        )
        for (edit in sortedEdits) {
          text.replace(
              edit.range.start.line,
              edit.range.start.column,
              edit.range.end.line,
              edit.range.end.column,
              edit.newText,
          )
          modified = true
        }
      }
    } catch (t: Throwable) {
      log.error("Failed to apply formatted text edits", t)
    }
    return modified
  }

  private fun fallbackSmartFormat(text: Content, rangeToFormat: TextRange?) {
    val tabSize = try { EditorPreferences.tabSize.coerceIn(1, 8) } catch (_: Throwable) { 4 }
    val useSoftTab = try { EditorPreferences.useSoftTab } catch (_: Throwable) { true }
    val indentUnit = if (!useSoftTab) "\t" else " ".repeat(tabSize)

    val startLine = rangeToFormat?.start?.line?.coerceAtLeast(0) ?: 0
    val endLine = (rangeToFormat?.end?.line ?: (text.lineCount - 1)).coerceAtMost(text.lineCount - 1)

    // Calculate initial depth up to startLine
    var depth = 0
    var inBlockComment = false

    for (l in 0 until startLine) {
      val lineStr = text.getLineString(l).trim()
      if (lineStr.isEmpty()) continue
      val (dDelta, commentState) = analyzeLineBraces(lineStr, inBlockComment)
      depth = (depth + dDelta).coerceAtLeast(0)
      inBlockComment = commentState
    }

    for (l in startLine..endLine) {
      val rawLine = text.getLineString(l)
      val trimmed = rawLine.trim()

      if (trimmed.isEmpty()) {
        if (rawLine.isNotEmpty()) {
          text.replace(l, 0, l, rawLine.length, "")
        }
        continue
      }

      val startsWithClosing = startsWithClosingBracket(trimmed)
      val effectiveDepth = if (startsWithClosing) (depth - 1).coerceAtLeast(0) else depth

      val newIndent = if (inBlockComment && trimmed.startsWith("*")) {
        indentUnit.repeat(depth) + " "
      } else {
        indentUnit.repeat(effectiveDepth)
      }

      val newLine = newIndent + trimmed
      if (newLine != rawLine) {
        text.replace(l, 0, l, rawLine.length, newLine)
      }

      val (dDelta, commentState) = analyzeLineBraces(trimmed, inBlockComment)
      depth = (depth + dDelta).coerceAtLeast(0)
      inBlockComment = commentState
    }
  }

  private fun startsWithClosingBracket(trimmed: String): Boolean {
    return trimmed.startsWith("}") || trimmed.startsWith(")") ||
        trimmed.startsWith("]") || trimmed.startsWith("</")
  }

  private fun analyzeLineBraces(line: String, wasInComment: Boolean): Pair<Int, Boolean> {
    var inComment = wasInComment
    var inString = false
    var stringChar = ' '
    var delta = 0
    var i = 0

    while (i < line.length) {
      val c = line[i]
      val next = if (i + 1 < line.length) line[i + 1] else ' '

      if (inComment) {
        if (c == '*' && next == '/') {
          inComment = false
          i += 2
          continue
        }
        i++
        continue
      }

      if (inString) {
        if (c == '\\') {
          i += 2
          continue
        }
        if (c == stringChar) {
          inString = false
        }
        i++
        continue
      }

      if (c == '/' && next == '/') {
        break
      }
      if (c == '/' && next == '*') {
        inComment = true
        i += 2
        continue
      }

      if (c == '"' || c == '\'') {
        inString = true
        stringChar = c
        i++
        continue
      }

      // XML tags handling
      if (c == '<') {
        if (next == '/') {
          delta--
          i += 2
          continue
        } else if (next != '!' && next != '?') {
          val closeIdx = line.indexOf('>', i)
          if (closeIdx != -1 && closeIdx > 0 && line[closeIdx - 1] == '/') {
            // Self-closing: no depth delta
            i = closeIdx + 1
            continue
          } else if (closeIdx != -1) {
            delta++
            i = closeIdx + 1
            continue
          }
        }
      }

      when (c) {
        '{', '(', '[' -> delta++
        '}', ')', ']' -> delta--
      }
      i++
    }

    return Pair(delta, inComment)
  }

  companion object {
    private val log = LoggerFactory.getLogger(LSPFormatter::class.java)
  }
}

private fun CodeFormatResult.hasEdits() =
    this.indexedTextEdits.isNotEmpty() || this.edits.isNotEmpty()

private fun TextRange.asRange(): Range {
  return Range().also {
    it.start = this.start.asPosition()
    it.end = this.end.asPosition()
  }
}

private fun CharPosition.asPosition(): Position {
  return Position(this.line, this.column, this.index)
}
