/*
 * This file is part of AndroidIDE (CURSED-ACS).
 * Human coding experience toolbar symbols, brackets, tokens, line operations, and navigation.
 */
package com.tom.rv2ide.utils

import com.tom.rv2ide.editor.ui.IDEEditor
import com.tom.rv2ide.models.ActionSymbol
import com.tom.rv2ide.models.Symbol
import java.io.File

object Symbols {

  @JvmStatic
  fun forFile(file: File?): List<Symbol> {
    if (file == null || (file.exists() && file.isDirectory)) {
      return emptyList()
    }

    return when (file.extension.lowercase()) {
      "java",
      "gradle",
      "kt",
      "kts" -> javaSymbols

      "c",
      "cpp",
      "cc",
      "cxx",
      "h",
      "hpp" -> cppSymbols

      "xml",
      "html" -> xmlSymbols

      "json" -> jsonSymbols

      else -> plainTextSymbols
    }
  }

  private fun createCoreActionSymbols(): List<Symbol> {
    return listOf(
        ActionSymbol("↶") { if (it.canUndo()) it.undo() },
        ActionSymbol("↷") { if (it.canRedo()) it.redo() },
        ActionSymbol("⇥") { it.indentOrCommitTab() },
        ActionSymbol("⇤") { outdent(it) },
        ActionSymbol("//") {
            try {
                val transformer = TextTransformers(it)
                val file = (it as? IDEEditor)?.file
                transformer.setFileName(file?.name)
                transformer.commentLine()
            } catch (_: Throwable) {
                try { it.commitText("//") } catch (_: Throwable) {}
            }
        },
        ActionSymbol("/*") {
            try {
                val file = (it as? IDEEditor)?.file
                val isXml = file?.name?.let { name -> name.endsWith(".xml", ignoreCase = true) || name.endsWith(".html", ignoreCase = true) } ?: false
                val prefix = if (isXml) "<!-- " else "/* "
                val suffix = if (isXml) " -->" else " */"
                val emptyComment = if (isXml) "<!--  -->" else "/*  */"
                val cursor = it.cursor
                if (cursor != null && cursor.isSelected) {
                    val startLine = cursor.leftLine
                    val startCol = cursor.leftColumn
                    val endLine = cursor.rightLine
                    val endCol = cursor.rightColumn
                    val sel = it.text.subContent(startLine, startCol, endLine, endCol).toString()
                    it.text.replace(startLine, startCol, endLine, endCol, "$prefix$sel$suffix")
                    it.notifyIMEExternalCursorChange()
                    val addedEndCol = if (startLine == endLine) endCol + prefix.length else endCol
                    val safeStartLine = startLine.coerceIn(0, (it.text.lineCount - 1).coerceAtLeast(0))
                    val safeEndLine = endLine.coerceIn(0, (it.text.lineCount - 1).coerceAtLeast(0))
                    val maxStartCol = it.text.getColumnCount(safeStartLine)
                    val maxEndCol = it.text.getColumnCount(safeEndLine)
                    it.setSelectionRegion(
                        safeStartLine, (startCol + prefix.length).coerceIn(0, maxStartCol),
                        safeEndLine, addedEndCol.coerceIn(0, maxEndCol)
                    )
                } else if (cursor != null) {
                    val line = cursor.leftLine
                    val col = cursor.leftColumn
                    it.commitText(emptyComment)
                    val safeLine = line.coerceIn(0, (it.text.lineCount - 1).coerceAtLeast(0))
                    val maxCol = it.text.getColumnCount(safeLine)
                    it.setSelection(safeLine, (col + prefix.length).coerceIn(0, maxCol))
                } else {
                    it.commitText(emptyComment)
                }
            } catch (_: Throwable) {
                try { it.commitText("/*  */") } catch (_: Throwable) {}
            }
        },
        ActionSymbol("⎘") { TextTransformers(it).duplicateLine() },
        ActionSymbol("⌫L") { TextTransformers(it).deleteLine() },
        ActionSymbol("▲L") { TextTransformers(it).moveLineUp() },
        ActionSymbol("▼L") { TextTransformers(it).moveLineDown() },
        ActionSymbol("⌕#") { GoToLineDialog.show(it) },
        ActionSymbol("✂") { SnippetPickerDialog.show(it) },
        ActionSymbol("←") { moveLeft(it) },
        ActionSymbol("→") { moveRight(it) },
        ActionSymbol("↑") { moveUp(it) },
        ActionSymbol("↓") { moveDown(it) },
    )
  }

  private val cppSymbols by lazy {
    buildList {
      addAll(createCoreActionSymbols())
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("(", "()"))
      add(Symbol(")"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol("<", "<>"))
      add(Symbol(">"))
      add(Symbol("\"", "\"\""))
      add(Symbol("'", "''"))
      add(Symbol(";"))
      add(Symbol("::"))
      add(Symbol("->"))
      add(Symbol("=="))
      add(Symbol("!="))
      add(Symbol("<="))
      add(Symbol(">="))
      add(Symbol("&&"))
      add(Symbol("||"))
      add(Symbol("+="))
      add(Symbol("-="))
      add(Symbol("="))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("*"))
      add(Symbol("/"))
      add(Symbol("#"))
      add(Symbol("&"))
      add(Symbol("!"))
      add(Symbol("|"))
      add(Symbol(":"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("_"))
    }
  }

  private val jsonSymbols by lazy {
    buildList {
      add(ActionSymbol("↶") { if (it.canUndo()) it.undo() })
      add(ActionSymbol("↷") { if (it.canRedo()) it.redo() })
      add(ActionSymbol("⇥") { it.indentOrCommitTab() })
      add(ActionSymbol("⇤") { outdent(it) })
      add(ActionSymbol("⎘") { TextTransformers(it).duplicateLine() })
      add(ActionSymbol("⌫L") { TextTransformers(it).deleteLine() })
      add(ActionSymbol("⌕#") { GoToLineDialog.show(it) })
      add(ActionSymbol("←") { moveLeft(it) })
      add(ActionSymbol("→") { moveRight(it) })
      add(ActionSymbol("↑") { moveUp(it) })
      add(ActionSymbol("↓") { moveDown(it) })
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol("\"", "\"\""))
      add(Symbol(":"))
      add(Symbol(","))
      add(Symbol("true"))
      add(Symbol("false"))
      add(Symbol("null"))
    }
  }

  private val javaSymbols by lazy {
    buildList {
      addAll(createCoreActionSymbols())
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("(", "()"))
      add(Symbol(")"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol("<", "<>"))
      add(Symbol(">"))
      add(Symbol("\"", "\"\""))
      add(Symbol("'", "''"))
      add(Symbol(";"))
      add(Symbol("=="))
      add(Symbol("!="))
      add(Symbol("->"))
      add(Symbol("=>"))
      add(Symbol("&&"))
      add(Symbol("||"))
      add(Symbol("<="))
      add(Symbol(">="))
      add(Symbol("+="))
      add(Symbol("-="))
      add(Symbol("="))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("*"))
      add(Symbol("/"))
      add(Symbol("%"))
      add(Symbol("!"))
      add(Symbol("?"))
      add(Symbol(":"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("@"))
      add(Symbol("&"))
      add(Symbol("|"))
      add(Symbol("_"))
    }
  }

  private val xmlSymbols by lazy {
    buildList {
      addAll(createCoreActionSymbols())
      add(Symbol("<", "<>"))
      add(Symbol(">"))
      add(Symbol("</"))
      add(Symbol("/>"))
      add(Symbol("\"", "\"\""))
      add(Symbol("'", "''"))
      add(Symbol("="))
      add(Symbol(":"))
      add(Symbol("@"))
      add(Symbol("/"))
      add(Symbol("?"))
      add(Symbol("<!--", "<!--  -->", 5))
      add(Symbol("(", "()"))
      add(Symbol(")"))
      add(Symbol(";"))
      add(Symbol(","))
      add(Symbol("."))
      add(Symbol("|"))
      add(Symbol("&"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("_"))
      add(Symbol("-"))
    }
  }

  val plainTextSymbols by lazy {
    buildList {
      addAll(createCoreActionSymbols())
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("(", "()"))
      add(Symbol(")"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol("<", "<>"))
      add(Symbol(">"))
      add(Symbol("\"", "\"\""))
      add(Symbol("'", "''"))
      add(Symbol("`", "``"))
      add(Symbol("=="))
      add(Symbol("!="))
      add(Symbol("="))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("*"))
      add(Symbol("/"))
      add(Symbol("!"))
      add(Symbol("?"))
      add(Symbol(":"))
      add(Symbol(";"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("&"))
      add(Symbol("|"))
      add(Symbol("~"))
      add(Symbol("_"))
    }
  }

  private fun outdent(editor: IDEEditor) {
    val cur = editor.text.cursor
    val startLine = cur.leftLine
    val endLine = cur.rightLine
    for (l in startLine..endLine) {
      val lineStr = editor.text.getLineString(l)
      if (lineStr.startsWith("\t")) {
        editor.text.delete(l, 0, l, 1)
      } else if (lineStr.startsWith("    ")) {
        editor.text.delete(l, 0, l, 4)
      } else if (lineStr.startsWith("  ")) {
        editor.text.delete(l, 0, l, 2)
      } else if (lineStr.startsWith(" ")) {
        editor.text.delete(l, 0, l, 1)
      }
    }
  }

  private fun moveLeft(editor: IDEEditor) {
    val cur = editor.cursor
    val line = cur.leftLine
    val col = cur.leftColumn
    if (col > 0) {
      editor.setSelection(line, col - 1)
    } else if (line > 0) {
      editor.setSelection(line - 1, editor.text.getColumnCount(line - 1))
    }
  }

  private fun moveRight(editor: IDEEditor) {
    val cur = editor.cursor
    val line = cur.leftLine
    val col = cur.leftColumn
    val colCount = editor.text.getColumnCount(line)
    if (col < colCount) {
      editor.setSelection(line, col + 1)
    } else if (line + 1 < editor.lineCount) {
      editor.setSelection(line + 1, 0)
    }
  }

  private fun moveUp(editor: IDEEditor) {
    val cur = editor.cursor
    val line = cur.leftLine
    val col = cur.leftColumn
    if (line > 0) {
      val prevColCount = editor.text.getColumnCount(line - 1)
      editor.setSelection(line - 1, col.coerceAtMost(prevColCount))
    }
  }

  private fun moveDown(editor: IDEEditor) {
    val cur = editor.cursor
    val line = cur.leftLine
    val col = cur.leftColumn
    if (line + 1 < editor.lineCount) {
      val nextColCount = editor.text.getColumnCount(line + 1)
      editor.setSelection(line + 1, col.coerceAtMost(nextColCount))
    }
  }
}
