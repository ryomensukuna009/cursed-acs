/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Sticky Scroll Scope Header Coordinator.
 */

package com.tom.rv2ide.ui.stickyscroll

import android.view.View
import android.widget.TextView
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage
import com.tom.rv2ide.editor.outline.OutlineSymbol
import com.tom.rv2ide.editor.outline.TreeSitterOutlineExtractor
import com.tom.rv2ide.editor.ui.IDEEditor
import io.github.rosemoe.sora.event.ScrollEvent
import io.github.rosemoe.sora.event.SubscriptionReceipt

class StickyScrollCoordinator(
    private val headerContainer: View,
    private val scopeTextView: TextView
) {

    private var activeEditor: IDEEditor? = null
    private var scrollReceipt: SubscriptionReceipt<*>? = null
    private var cachedOutline: List<OutlineSymbol> = emptyList()
    private var lastDocVersion: Long = -1L
    private var lastFirstVisibleLine: Int = -1

    var isEnabled: Boolean = true
        set(value) {
            field = value
            if (!value) headerContainer.visibility = View.GONE
            else updateStickyHeader()
        }

    fun attachEditor(editor: IDEEditor?) {
        try {
            scrollReceipt?.unsubscribe()
        } catch (_: Throwable) {}
        scrollReceipt = null
        this.activeEditor = editor
        this.lastFirstVisibleLine = -1
        this.lastDocVersion = -1L
        headerContainer.visibility = View.GONE
        if (editor == null) return

        updateStickyHeader()

        try {
            scrollReceipt = editor.subscribeEvent(ScrollEvent::class.java) { _, _ ->
                updateStickyHeader()
            }
        } catch (_: Throwable) {}
    }

    fun detach() {
        try {
            scrollReceipt?.unsubscribe()
        } catch (_: Throwable) {}
        scrollReceipt = null
        activeEditor = null
        headerContainer.visibility = View.GONE
    }

    fun updateStickyHeader() {
        try {
            val editor = activeEditor ?: run {
                headerContainer.visibility = View.GONE
                return
            }
            if (!isEnabled) {
                headerContainer.visibility = View.GONE
                return
            }

            val firstVisibleLine = editor.firstVisibleLine
            val text = editor.text ?: run {
                headerContainer.visibility = View.GONE
                return
            }
            val docVersion = text.documentVersion
            if (firstVisibleLine == lastFirstVisibleLine && docVersion == lastDocVersion) {
                return
            }

            if (docVersion != lastDocVersion) {
                val tsLang = editor.editorLanguage as? TreeSitterLanguage
                cachedOutline = tsLang?.getOrExtractOutline(text)
                    ?: TreeSitterOutlineExtractor.extractRegexFallbackOutline(text)
                lastDocVersion = docVersion
            }
            lastFirstVisibleLine = firstVisibleLine

            val scopeChain = TreeSitterOutlineExtractor.findScopeChainAtLine(cachedOutline, firstVisibleLine)
            // Find deepest scope that starts before firstVisibleLine
            val enclosing = scopeChain.lastOrNull { it.line < firstVisibleLine }

            if (enclosing != null && enclosing.line >= 0 && enclosing.line < editor.lineCount) {
                val lineContent = try {
                    editor.text.getLine(enclosing.line).toString().trim()
                } catch (_: Throwable) {
                    enclosing.name
                }
                scopeTextView.text = "${enclosing.kind.iconEmoji} $lineContent"
                headerContainer.visibility = View.VISIBLE
                headerContainer.setOnClickListener {
                    try {
                        val maxCol = editor.text.getColumnCount(enclosing.line)
                        val safeCol = enclosing.column.coerceIn(0, maxCol)
                        editor.setSelection(enclosing.line, safeCol)
                    } catch (_: Throwable) {}
                }
            } else {
                headerContainer.visibility = View.GONE
            }
        } catch (_: Throwable) {
            headerContainer.visibility = View.GONE
        }
    }
}
