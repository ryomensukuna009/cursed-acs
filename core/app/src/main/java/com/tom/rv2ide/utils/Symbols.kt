/*
 * This file is part of AndroidIDE (CURSED-ACS).
 * Pro symbol accessory bar: Tab, Undo/Redo, delimiters, operators, cursor nudges, and line actions.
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

      "js",
      "jsx",
      "mjs",
      "ts",
      "tsx" -> jsTsSymbols

      else -> plainTextSymbols
    }
  }

  private fun createProCoreSymbols(): List<Symbol> {
    return listOf(
        Symbol("⇥", "\t"),
        ActionSymbol("↶") { if (it.canUndo()) it.undo() },
        ActionSymbol("↷") { if (it.canRedo()) it.redo() },
        ActionSymbol("←") { moveLeft(it) },
        ActionSymbol("→") { moveRight(it) },
        Symbol("{", "{}"),
        Symbol("}"),
        Symbol("(", "()"),
        Symbol(")"),
        Symbol("[", "[]"),
        Symbol("]"),
        Symbol(";"),
        Symbol(":"),
        Symbol("="),
        Symbol("\"", "\"\""),
        Symbol("'", "''"),
        Symbol("<", "<>"),
        Symbol(">"),
        Symbol("/"),
        Symbol("_"),
    )
  }

  private fun createTrailingActionSymbols(): List<Symbol> {
    return listOf(
        ActionSymbol("⇤") { outdent(it) },
        ActionSymbol("//") {
          try {
            val transformer = TextTransformers(it)
            val file = (it as? IDEEditor)?.file
            transformer.setFileName(file?.name)
            transformer.commentLine()
          } catch (_: Throwable) {
            try {
              it.commitText("//")
            } catch (_: Throwable) {}
          }
        },
        ActionSymbol("Dup") { TextTransformers(it).duplicateLine() },
        ActionSymbol("DelLn") { TextTransformers(it).deleteLine() },
        ActionSymbol("Ln↑") { TextTransformers(it).moveLineUp() },
        ActionSymbol("Ln↓") { TextTransformers(it).moveLineDown() },
        ActionSymbol("GoTo") { GoToLineDialog.show(it) },
        ActionSymbol("Snip") { SnippetPickerDialog.show(it) },
        ActionSymbol("↑") { moveUp(it) },
        ActionSymbol("↓") { moveDown(it) },
    )
  }

  private val cppSymbols by lazy {
    buildList {
      addAll(createProCoreSymbols())
      add(Symbol("->"))
      add(Symbol("=>"))
      add(Symbol("::"))
      add(Symbol("#"))
      add(Symbol("&"))
      add(Symbol("*"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("!"))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("|"))
      addAll(createTrailingActionSymbols())
    }
  }

  private val jsonSymbols by lazy {
    buildList {
      add(Symbol("⇥", "\t"))
      add(ActionSymbol("↶") { if (it.canUndo()) it.undo() })
      add(ActionSymbol("↷") { if (it.canRedo()) it.redo() })
      add(ActionSymbol("←") { moveLeft(it) })
      add(ActionSymbol("→") { moveRight(it) })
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
      add(ActionSymbol("Dup") { TextTransformers(it).duplicateLine() })
      add(ActionSymbol("GoTo") { GoToLineDialog.show(it) })
    }
  }

  private val javaSymbols by lazy {
    buildList {
      addAll(createProCoreSymbols())
      add(Symbol("->"))
      add(Symbol("=>"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("@"))
      add(Symbol("?"))
      add(Symbol("!"))
      add(Symbol("&"))
      add(Symbol("|"))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("*"))
      addAll(createTrailingActionSymbols())
    }
  }

  private val jsTsSymbols by lazy {
    buildList {
      addAll(createProCoreSymbols())
      add(Symbol("=>"))
      add(Symbol("->"))
      add(Symbol("`", "``"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("?"))
      add(Symbol("!"))
      add(Symbol("&"))
      add(Symbol("|"))
      add(Symbol("$"))
      addAll(createTrailingActionSymbols())
    }
  }

  private val xmlSymbols by lazy {
    buildList {
      add(Symbol("⇥", "\t"))
      add(ActionSymbol("↶") { if (it.canUndo()) it.undo() })
      add(ActionSymbol("↷") { if (it.canRedo()) it.redo() })
      add(ActionSymbol("←") { moveLeft(it) })
      add(ActionSymbol("→") { moveRight(it) })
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
      add(Symbol("_"))
      add(Symbol("<!--", "<!--  -->", 5))
      add(Symbol("{", "{}"))
      add(Symbol("}"))
      add(Symbol("(", "()"))
      add(Symbol(")"))
      add(Symbol("[", "[]"))
      add(Symbol("]"))
      add(Symbol(";"))
      addAll(createTrailingActionSymbols())
    }
  }

  val plainTextSymbols by lazy {
    buildList {
      addAll(createProCoreSymbols())
      add(Symbol("->"))
      add(Symbol("=>"))
      add(Symbol("`", "``"))
      add(Symbol("."))
      add(Symbol(","))
      add(Symbol("?"))
      add(Symbol("!"))
      add(Symbol("+"))
      add(Symbol("-"))
      add(Symbol("*"))
      addAll(createTrailingActionSymbols())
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
