/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Custom C/C++ Edit Handler that accurately replaces typed prefixes,
 *  preprocessor directives (# -> #include), and scope operators without duplication.
 */

package com.tom.rv2ide.editor.language.treesitter

import android.os.Looper
import com.blankj.utilcode.util.ThreadUtils
import com.tom.rv2ide.lsp.edits.DefaultEditHandler
import com.tom.rv2ide.lsp.models.CompletionItem
import com.tom.rv2ide.lsp.models.InsertTextFormat.SNIPPET
import com.tom.rv2ide.lsp.util.RewriteHelper
import io.github.rosemoe.sora.lang.completion.snippet.parser.CodeSnippetParser
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor

/**
 * Intelligent C/C++ edit handler that replaces whatever prefix or preprocessor symbol
 * was already typed, completely resolving duplicate insertion bugs (e.g. ##include, ImGui::ImGui::).
 */
class CppEditHandler(
    private val candidateLabel: String,
    private val candidateInsertText: String
) : DefaultEditHandler() {

    override fun performEdits(
        item: CompletionItem,
        editor: CodeEditor,
        text: Content,
        line: Int,
        column: Int,
        index: Int
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ThreadUtils.runOnUiThread { performEditsInternal(item, editor, text, line, column, index) }
            return
        }
        performEditsInternal(item, editor, text, line, column, index)
    }

    override fun performEditsInternal(
        item: CompletionItem,
        editor: CodeEditor,
        text: Content,
        line: Int,
        column: Int,
        index: Int
    ) {
        val currentLine = text.getLine(line)
        val lineToCursor = currentLine.subSequence(0, column).toString()
        val textToInsert = if (item.insertText.isNotEmpty()) item.insertText else item.ideLabel

        var matchedPrefixLen = 0

        // 1. Longest suffix of text typed so far that matches the start of textToInsert or ideLabel
        val maxCheck = minOf(lineToCursor.length, maxOf(textToInsert.length, item.ideLabel.length), 60)
        for (len in maxCheck downTo 1) {
            val suffix = lineToCursor.takeLast(len)
            if (textToInsert.startsWith(suffix, ignoreCase = true) || item.ideLabel.startsWith(suffix, ignoreCase = true)) {
                matchedPrefixLen = len
                break
            }
        }

        // 2. Token-level replacement: whatever word/token the user typed immediately before cursor (e.g. "hook", "dobby", "mem")
        if (matchedPrefixLen == 0) {
            var tokenStart = column
            while (tokenStart > 0) {
                val c = lineToCursor[tokenStart - 1]
                if (c.isLetterOrDigit() || c == '_' || c == '#' || c == '$' || c == '@' || c == '<') {
                    tokenStart--
                } else {
                    break
                }
            }
            val typedToken = lineToCursor.substring(tokenStart, column)
            if (typedToken.isNotEmpty()) {
                val beforeToken = lineToCursor.substring(0, tokenStart)
                if (beforeToken.endsWith("::") && textToInsert.contains("::")) {
                    val scopeName = beforeToken.dropLast(2).takeLastWhile { it.isLetterOrDigit() || it == '_' }
                    if (scopeName.isNotEmpty() && textToInsert.startsWith("$scopeName::", ignoreCase = true)) {
                        matchedPrefixLen = (scopeName.length + 2) + typedToken.length
                    } else {
                        matchedPrefixLen = typedToken.length
                    }
                } else if (beforeToken.endsWith("->") && textToInsert.contains("->")) {
                    val varName = beforeToken.dropLast(2).takeLastWhile { it.isLetterOrDigit() || it == '_' }
                    if (varName.isNotEmpty() && textToInsert.startsWith("$varName->", ignoreCase = true)) {
                        matchedPrefixLen = (varName.length + 2) + typedToken.length
                    } else {
                        matchedPrefixLen = typedToken.length
                    }
                } else if (beforeToken.endsWith("#") && textToInsert.startsWith("#")) {
                    matchedPrefixLen = 1 + typedToken.length
                } else {
                    matchedPrefixLen = typedToken.length
                }
            }
        }

        val afterCursor = currentLine.subSequence(column.coerceIn(0, currentLine.length), currentLine.length).toString()

        // Delete whatever matched prefix or token was already on the line before cursor
        if (matchedPrefixLen > 0) {
            text.delete(line, column - matchedPrefixLen, line, column)
        }

        val finalInsertText = trimDuplicateClosingDelimiters(textToInsert, afterCursor)

        if (item.insertTextFormat == SNIPPET || finalInsertText.contains("\${")) {
            val insertIndex = (index - matchedPrefixLen).coerceAtLeast(0)
            val parsedSnippet = try {
                CodeSnippetParser.parse(finalInsertText)
            } catch (_: Throwable) {
                null
            }
            if (parsedSnippet != null) {
                try {
                    editor.snippetController.startSnippet(insertIndex, parsedSnippet, "")
                    if (!item.additionalTextEdits.isNullOrEmpty()) {
                        try {
                            RewriteHelper.performEdits(item.additionalTextEdits!!, editor)
                        } catch (_: Throwable) {}
                    }
                    executeCommand(editor, item.command)
                    return
                } catch (_: Throwable) {}
            }
            // Safe fallback for snippets: strip snippet placeholders and insert cleanly
            val cleanSnippet = stripSnippetSyntax(finalInsertText)
            editor.commitText(cleanSnippet)
        } else {
            editor.commitText(finalInsertText)
        }

        text.beginBatchEdit()
        if (item.additionalEditHandler != null) {
            item.additionalEditHandler!!.performEdits(item, editor, text, line, column, index)
        } else if (!item.additionalTextEdits.isNullOrEmpty()) {
            RewriteHelper.performEdits(item.additionalTextEdits!!, editor)
        }
        text.endBatchEdit()

        executeCommand(editor, item.command)
    }

    private fun trimDuplicateClosingDelimiters(insert: String, afterCursor: String): String {
        val nextTrimmed = afterCursor.trimStart()
        if (nextTrimmed.isEmpty()) return insert
        var result = insert
        if (nextTrimmed.startsWith(");") && result.endsWith(");")) {
            result = result.dropLast(2)
        } else if (nextTrimmed.startsWith(";") && result.endsWith(";") && !result.contains('\n')) {
            result = result.dropLast(1)
        } else if (nextTrimmed.startsWith(")") && result.endsWith(")") && !result.contains('\n')) {
            result = result.dropLast(1)
        } else if (nextTrimmed.startsWith("}") && result.endsWith("}")) {
            result = result.dropLast(1)
        }
        return result
    }

    private fun stripSnippetSyntax(snippet: String): String {
        return snippet.replace(Regex("""\$\{(\d+):([^}]+)\}"""), "$2")
            .replace(Regex("""\$\d+"""), "")
    }
}
