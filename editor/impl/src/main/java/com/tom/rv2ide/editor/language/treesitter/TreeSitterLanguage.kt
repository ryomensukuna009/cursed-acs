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

package com.tom.rv2ide.editor.language.treesitter

import android.content.Context
import com.tom.rv2ide.editor.language.IDELanguage
import com.tom.rv2ide.editor.language.newline.TSBracketsHandler
import com.tom.rv2ide.editor.language.newline.TSCStyleBracketsHandler
import com.tom.rv2ide.editor.language.utils.CommonSymbolPairs
import com.tom.rv2ide.editor.schemes.IDEColorScheme
import com.tom.rv2ide.editor.schemes.LanguageScheme
import com.tom.rv2ide.editor.schemes.LanguageSpecProvider.getLanguageSpec
import com.tom.rv2ide.editor.schemes.LocalCaptureSpecProvider.newLocalCaptureSpec
import com.tom.rv2ide.editor.utils.isNonBlankLine
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import com.tom.rv2ide.treesitter.TSLanguage
import com.tom.rv2ide.treesitter.TSTree
import com.tom.rv2ide.utils.IntPair
import io.github.rosemoe.sora.editor.ts.TsTheme
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_STRONG
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.SymbolPairMatch
import org.slf4j.LoggerFactory

/**
 * Tree Sitter language implementation.
 *
 * @author Akash Yadav
 */
abstract class TreeSitterLanguage(
    context: Context,
    lang: TSLanguage,
    private val langType: String,
) : IDELanguage() {

  private lateinit var tsTheme: TsTheme
  private lateinit var languageSpec: TreeSitterLanguageSpec
  private lateinit var _indentProvider: TreeSitterIndentProvider
  private val analyzer by lazy { TreeSitterAnalyzeManager(languageSpec.spec, tsTheme) }
  private val newlineHandlersLazy by lazy { createNewlineHandlers() }

  @Volatile
  var outlineSnapshot: List<com.tom.rv2ide.editor.outline.OutlineSymbol> = emptyList()
    private set

  fun getOrExtractOutline(sourceText: CharSequence): List<com.tom.rv2ide.editor.outline.OutlineSymbol> {
    val snapshot = outlineSnapshot
    if (snapshot.isNotEmpty()) return snapshot
    return com.tom.rv2ide.editor.outline.TreeSitterOutlineExtractor.extractRegexFallbackOutline(sourceText)
  }

  val tree: TSTree?
    get() = try { analyzer.analyzeWorker?.document?.tree } catch (_: Throwable) { null }

  private var languageScheme: LanguageScheme? = null

  private val indentProvider: TreeSitterIndentProvider
    get() {
      if (!this::_indentProvider.isInitialized) {
        this._indentProvider =
            TreeSitterIndentProvider(languageSpec, analyzer.analyzeWorker!!, getTabSize())
      }

      return _indentProvider
    }

  companion object {

    private val log = LoggerFactory.getLogger(TreeSitterLanguage::class.java)
    private const val DEF_IDENT_ADV = 0
  }

  init {
    this.languageSpec = getLanguageSpec(context, langType, lang, newLocalCaptureSpec(langType))
    this.tsTheme = TsTheme(languageSpec.spec.tsQuery)
    val defaultCommentStyle = TextStyle.makeStyle(EditorColorScheme.COMMENT, 0, false, true, false, true)
    listOf(
      "comment",
      "comment.line",
      "comment.block",
      "comment.documentation",
      "comment.line.double-slash",
      "comment.block.documentation"
    ).forEach { rule ->
      tsTheme.putStyleRule(rule, defaultCommentStyle)
    }
    this.analyzer.onOutlineReady = { safeTree, sourceText ->
      try {
        outlineSnapshot = com.tom.rv2ide.editor.outline.TreeSitterOutlineExtractor.extractOutlineFromSafeTree(safeTree, sourceText)
      } catch (_: Throwable) {}
    }
  }

  fun setupWith(scheme: SchemeAndroidIDE?) {
    val ideScheme = scheme as? IDEColorScheme
    val langScheme = ideScheme?.let { s ->
      s.languages[langType]
        ?: s.languages.values.firstOrNull { it.files.contains(langType) }
        ?: when (langType) {
          "kt", "kts" -> s.languages["kt"] ?: s.languages["kts"] ?: s.languages["kotlin"]
          "cpp", "c", "h", "hpp" -> s.languages["cpp"] ?: s.languages["c"] ?: s.languages["clang"]
          else -> null
        }
    }
    this.languageScheme = langScheme
    this.analyzer.langScheme = languageScheme

    val commentFg = langScheme?.styles?.get("comment")?.fg ?: EditorColorScheme.COMMENT
    val commentStyle = TextStyle.makeStyle(commentFg, 0, false, true, false, true)
    listOf(
      "comment",
      "comment.line",
      "comment.block",
      "comment.documentation",
      "comment.line.double-slash",
      "comment.block.documentation"
    ).forEach { rule ->
      tsTheme.putStyleRule(rule, commentStyle)
    }

    langScheme?.styles?.forEach { (key, styleDef) ->
      val isComment = key.contains("comment", ignoreCase = true)
      val style = if (isComment) {
        TextStyle.makeStyle(styleDef.fg, styleDef.bg, styleDef.bold, true, styleDef.strikeThrough, true)
      } else {
        styleDef.makeStyle()
      }
      tsTheme.putStyleRule(key, style)
    }

    try {
      this.analyzer.updateTheme(this.tsTheme)
      if (this.analyzer.reference != null) {
        this.analyzer.rerun()
      }
    } catch (_: Throwable) {}
  }

  override fun getAnalyzeManager(): AnalyzeManager {
    return this.analyzer
  }

  override fun getSymbolPairs(): SymbolPairMatch {
    return CommonSymbolPairs()
  }

  open fun createNewlineHandlers(): Array<TSBracketsHandler> {
    return arrayOf(TSCStyleBracketsHandler(this))
  }

  override fun getNewlineHandlers(): Array<TSBracketsHandler> {
    return newlineHandlersLazy
  }

  override fun getInterruptionLevel(): Int {
    return INTERRUPTION_LEVEL_STRONG
  }

  override fun getIndentAdvance(
      content: ContentReference,
      line: Int,
      column: Int,
      spaceCountOnLine: Int,
      tabCountOnLine: Int,
  ): Int {
    return try {
      if (line == content.reference.lineCount - 1) {
        // line + 1 does not exist
        // TODO(itsaky): Update this implementation when this behavior is fixed in sora-editor
        return DEF_IDENT_ADV
      }

      var linesToReq = LongArray(1)
      linesToReq[0] = IntPair.pack(line, column)

      if (content.reference.isNonBlankLine(line + 1)) {
        // consider the indentation of the next line only if it is non-blank
        linesToReq += IntPair.pack(line + 1, 0)
      }

      val indents =
          this.indentProvider.getIndentsForLines(
              content = content.reference,
              positions = linesToReq,
          )

      if (indents.size == 1) {
        val indent = indents[0]
        if (indent == TreeSitterIndentProvider.INDENTATION_ERR) {
          return DEF_IDENT_ADV
        }

        // Fix: Int.MAX_VALUE
        if (indent == TreeSitterIndentProvider.INDENT_AUTO) {
          return DEF_IDENT_ADV
        }

        return indent - (spaceCountOnLine + (tabCountOnLine * getTabSize()))
      }

      val (indentLine, indentNxtLine) = indents

      if (
          indentLine == TreeSitterIndentProvider.INDENTATION_ERR ||
              indentNxtLine == TreeSitterIndentProvider.INDENTATION_ERR
      ) {
        log.debug(
            "expectedIndent[{}]={}, expectedIndentNextLine[{}]={}, returning default indent advance",
            line,
            indentLine,
            line + 1,
            indentNxtLine,
        )
        return DEF_IDENT_ADV
      }

      // Fix: Int.MAX_VALUE
      if (
          indentLine == TreeSitterIndentProvider.INDENT_AUTO ||
              indentNxtLine == TreeSitterIndentProvider.INDENT_AUTO
      ) {
        log.debug(
            "expectedIndent[{}]={}, expectedIndentNextLine[{}]={}, returning default indent advance",
            line,
            indentLine,
            line + 1,
            indentNxtLine,
        )
        return DEF_IDENT_ADV
      }

      return indentNxtLine - indentLine
    } catch (e: Exception) {
      log.error("An error occurred computing indentation at line:column::{}:{}", line, column, e)
      DEF_IDENT_ADV
    }
  }

  override fun destroy() {
    this.languageSpec.close()
    this.languageScheme = null
  }

  /** A [Factory] creates instance of a specific [TreeSitterLanguage] implementation. */
  fun interface Factory<T : TreeSitterLanguage> {

    /**
     * Create the instance of the [TreeSitterLanguage] implementation.
     *
     * @param context The current context.
     */
    fun create(context: Context): T
  }
}
