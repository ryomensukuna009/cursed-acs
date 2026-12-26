/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.editor.language.treesitter

import android.os.Bundle
import com.tom.rv2ide.editor.language.IDELanguage
import com.tom.rv2ide.editor.language.newline.BracketsNewlineHandler
import com.tom.rv2ide.editor.language.utils.CommonSymbolPairs
import com.tom.rv2ide.editor.language.utils.LanguageIntelliSenseBooster
import com.tom.rv2ide.editor.ui.IDECompletionPublisher
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_SLIGHT
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager.LineTokenizeResult
import io.github.rosemoe.sora.lang.completion.CompletionCancelledException
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.lang.styling.CodeBlock
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.util.MyCharacter
import io.github.rosemoe.sora.widget.SymbolPairMatch

/**
 * Lightweight dark-mode syntax highlighter & IntelliSense language for JavaScript / TypeScript (.js, .jsx, .mjs, .ts, .tsx).
 */
class JsTsLanguage : IDELanguage() {

  private val analyzer = JsTsAnalyzeManager()
  private val symbolPairs = CommonSymbolPairs().apply {
    putPair('`', SymbolPairMatch.SymbolPair("`", "`"))
  }
  private val newlineHandlers: Array<NewlineHandler> = arrayOf(
      BracketsNewlineHandler({ getIndentAdvanceFromLine(it) }, { useTab() })
  )

  override fun getAnalyzeManager(): AnalyzeManager = analyzer

  override fun getInterruptionLevel(): Int = INTERRUPTION_LEVEL_SLIGHT

  override fun checkIsCompletionChar(c: Char): Boolean {
    return MyCharacter.isJavaIdentifierPart(c) || c == '.' || c == '$'
  }

  @Throws(CompletionCancelledException::class)
  override fun requireAutoComplete(
      content: ContentReference,
      position: CharPosition,
      publisher: CompletionPublisher,
      extraArguments: Bundle,
  ) {
    val items = LanguageIntelliSenseBooster.completeJsTs(content, position)
    if (items.isNotEmpty()) {
      publisher.setUpdateThreshold(0)
      (publisher as? IDECompletionPublisher)?.addLSPItems(items) ?: publisher.addItems(items)
    }
  }

  override fun getSymbolPairs(): SymbolPairMatch = symbolPairs

  override fun getNewlineHandlers(): Array<NewlineHandler> = newlineHandlers

  private fun getIndentAdvanceFromLine(beforeText: String?): Int {
    val trimmed = beforeText?.trimEnd().orEmpty()
    var balance = 0
    for (ch in trimmed) {
      when (ch) {
        '{', '(', '[' -> balance++
        '}', ')', ']' -> balance--
      }
    }
    return if (balance > 0) getTabSize() else 0
  }

  override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int {
    val l = line.coerceIn(0, (content.reference.lineCount - 1).coerceAtLeast(0))
    val lineText = content.getLine(l).subSequence(0, column.coerceAtMost(content.getLine(l).length)).toString().trimEnd()
    return if (lineText.endsWith("{") || lineText.endsWith("(") || lineText.endsWith("[")) getTabSize() else 0
  }

  override fun destroy() {
    analyzer.destroy()
  }

  enum class JsTokenKind {
    NORMAL,
    KEYWORD,
    TYPE,
    STRING,
    COMMENT,
    NUMBER,
    OPERATOR,
    LBRACE,
    RBRACE,
  }

  data class JsToken(val offset: Int, val kind: JsTokenKind)

  private class JsTsAnalyzeManager : AsyncIncrementalAnalyzeManager<Int, JsToken>() {

    private val keywords = hashSetOf(
        "async", "await", "break", "case", "catch", "class", "const", "continue",
        "debugger", "default", "delete", "do", "else", "enum", "export", "extends",
        "false", "finally", "for", "from", "function", "if", "implements", "import",
        "in", "instanceof", "interface", "let", "new", "null", "of", "package",
        "private", "protected", "public", "readonly", "return", "static", "super",
        "switch", "this", "throw", "true", "try", "type", "typeof", "undefined",
        "var", "void", "while", "with", "yield", "as", "declare", "namespace",
    )

    private val types = hashSetOf(
        "string", "number", "boolean", "any", "unknown", "never", "object", "symbol",
        "bigint", "Promise", "Array", "Record", "Map", "Set", "Error", "Response",
    )

    override fun getInitialState(): Int = 0

    override fun stateEquals(state: Int?, state2: Int?): Boolean = state == state2

    override fun tokenizeLine(
        line: CharSequence,
        state: Int,
        lineIndex: Int,
    ): LineTokenizeResult<Int, JsToken> {
      val tokens = ArrayList<JsToken>()
      val len = line.length
      var i = 0
      var curState = state

      while (i < len) {
        if (curState == 1) {
          tokens.add(JsToken(i, JsTokenKind.COMMENT))
          val close = findSubstring(line, "*/", i)
          if (close >= 0) {
            i = close + 2
            curState = 0
          } else {
            i = len
          }
          continue
        }

        val ch = line[i]
        when {
          ch.isWhitespace() -> i++
          ch == '/' && i + 1 < len && line[i + 1] == '/' -> {
            tokens.add(JsToken(i, JsTokenKind.COMMENT))
            i = len
          }
          ch == '/' && i + 1 < len && line[i + 1] == '*' -> {
            tokens.add(JsToken(i, JsTokenKind.COMMENT))
            val close = findSubstring(line, "*/", i + 2)
            if (close >= 0) {
              i = close + 2
            } else {
              curState = 1
              i = len
            }
          }
          ch == '"' || ch == '\'' || ch == '`' -> {
            tokens.add(JsToken(i, JsTokenKind.STRING))
            i++
            while (i < len) {
              val sc = line[i]
              if (sc == '\\' && i + 1 < len) {
                i += 2
              } else if (sc == ch) {
                i++
                break
              } else {
                i++
              }
            }
          }
          ch.isDigit() -> {
            tokens.add(JsToken(i, JsTokenKind.NUMBER))
            while (i < len && (line[i].isLetterOrDigit() || line[i] == '.' || line[i] == '_')) i++
          }
          ch.isLetter() || ch == '_' || ch == '$' -> {
            val start = i
            while (i < len && (line[i].isLetterOrDigit() || line[i] == '_' || line[i] == '$')) i++
            val word = line.subSequence(start, i).toString()
            val kind = when {
              word in keywords -> JsTokenKind.KEYWORD
              word in types -> JsTokenKind.TYPE
              else -> JsTokenKind.NORMAL
            }
            tokens.add(JsToken(start, kind))
          }
          ch == '{' -> {
            tokens.add(JsToken(i, JsTokenKind.LBRACE))
            i++
          }
          ch == '}' -> {
            tokens.add(JsToken(i, JsTokenKind.RBRACE))
            i++
          }
          ch in "+-*/%=<>!&|^~?:;,.()[]" -> {
            tokens.add(JsToken(i, JsTokenKind.OPERATOR))
            i++
          }
          else -> {
            tokens.add(JsToken(i, JsTokenKind.NORMAL))
            i++
          }
        }
      }

      if (tokens.isEmpty()) {
        tokens.add(JsToken(0, if (curState == 1) JsTokenKind.COMMENT else JsTokenKind.NORMAL))
      }
      return LineTokenizeResult(curState, tokens)
    }

    override fun generateSpansForLine(result: LineTokenizeResult<Int, JsToken>): List<Span> {
      val spans = ArrayList<Span>(result.tokens.size.coerceAtLeast(1))
      for (tok in result.tokens) {
        val style = when (tok.kind) {
          JsTokenKind.KEYWORD -> SchemeAndroidIDE.forKeyword()
          JsTokenKind.TYPE -> TextStyle.makeStyle(SchemeAndroidIDE.TYPE_NAME)
          JsTokenKind.STRING -> SchemeAndroidIDE.forString()
          JsTokenKind.COMMENT -> SchemeAndroidIDE.forComment()
          JsTokenKind.NUMBER -> TextStyle.makeStyle(SchemeAndroidIDE.LITERAL)
          JsTokenKind.OPERATOR, JsTokenKind.LBRACE, JsTokenKind.RBRACE ->
            TextStyle.makeStyle(SchemeAndroidIDE.OPERATOR)
          JsTokenKind.NORMAL -> TextStyle.makeStyle(SchemeAndroidIDE.TEXT_NORMAL)
        }
        spans.add(SpanFactory.obtain(tok.offset, style))
      }
      return spans
    }

    override fun computeBlocks(
        text: Content,
        delegate: CodeBlockAnalyzeDelegate,
    ): List<CodeBlock> {
      val blocks = ArrayList<CodeBlock>()
      val stack = ArrayDeque<Pair<Int, Int>>()
      val lineCount = text.lineCount
      for (lineIdx in 0 until lineCount) {
        if (!delegate.isNotCancelled) break
        val res = getState(lineIdx) ?: continue
        for (tok in res.tokens) {
          if (tok.kind == JsTokenKind.LBRACE) {
            stack.addLast(lineIdx to tok.offset)
          } else if (tok.kind == JsTokenKind.RBRACE && stack.isNotEmpty()) {
            val open = stack.removeLast()
            val block = CodeBlock().apply {
              startLine = open.first
              startColumn = open.second
              endLine = lineIdx
              endColumn = tok.offset
            }
            blocks.add(block)
          }
        }
      }
      return blocks
    }

    private fun findSubstring(haystack: CharSequence, needle: String, startIndex: Int): Int {
      val limit = haystack.length - needle.length
      var i = startIndex
      while (i <= limit) {
        if (haystack[i] == needle[0] && haystack[i + 1] == needle[1]) return i
        i++
      }
      return -1
    }
  }
}
