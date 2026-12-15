/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Interactive Code Breadcrumbs Coordinator with hierarchical folder path navigation and dropdowns.
 */

package com.tom.rv2ide.ui.breadcrumbs

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage
import com.tom.rv2ide.editor.outline.OutlineSymbol
import com.tom.rv2ide.editor.outline.TreeSitterOutlineExtractor
import com.tom.rv2ide.editor.ui.IDEEditor
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.event.SubscriptionReceipt
import java.io.File

class BreadcrumbCoordinator(
    private val context: Context,
    private val container: LinearLayout
) {

    private data class FolderCrumb(val displayLabel: String, val targetDir: File)

    private var activeEditor: IDEEditor? = null
    private var selectionReceipt: SubscriptionReceipt<*>? = null
    private var cachedOutline: List<OutlineSymbol> = emptyList()
    private var lastDocVersion: Long = -1L

    fun attachEditor(editor: IDEEditor?) {
        try {
            selectionReceipt?.unsubscribe()
        } catch (_: Throwable) {}
        selectionReceipt = null
        this.activeEditor = editor
        container.removeAllViews()
        if (editor == null) return

        updateBreadcrumbs()

        try {
            selectionReceipt = editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
                updateBreadcrumbs()
            }
        } catch (_: Throwable) {}
    }

    fun detach() {
        try {
            selectionReceipt?.unsubscribe()
        } catch (_: Throwable) {}
        selectionReceipt = null
        activeEditor = null
        container.removeAllViews()
    }

    fun updateBreadcrumbs() {
        try {
            val editor = activeEditor ?: return
            var resolvedFile: File? = editor.file
            if (resolvedFile == null) {
                var p: android.view.ViewParent? = editor.parent
                while (p != null) {
                    if (p is com.tom.rv2ide.ui.CodeEditorView) {
                        resolvedFile = p.file ?: p.currentFile
                        break
                    }
                    p = p.parent
                }
            }
            if (resolvedFile == null) {
                val act = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity
                resolvedFile = act?.getEditorAtIndex(act.editorViewModel.displayedFileIndex)?.file
                    ?: act?.editorViewModel?.getCurrentFile()
            }
            val file = resolvedFile ?: return
            val cursor = editor.cursor ?: return
            val currentLine = cursor.leftLine

            // Extract or reuse outline if version matches
            val text = editor.text ?: return
            val docVersion = text.documentVersion
            if (docVersion != lastDocVersion) {
                val tsLang = editor.editorLanguage as? TreeSitterLanguage
                cachedOutline = tsLang?.getOrExtractOutline(text)
                    ?: TreeSitterOutlineExtractor.extractRegexFallbackOutline(text)
                lastDocVersion = docVersion
            }

            val scopeChain = TreeSitterOutlineExtractor.findScopeChainAtLine(cachedOutline, currentLine)

            // Resolve folder hierarchy relative to project root
            val projectRoot = com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getProjectRoot()
                ?: try { com.tom.rv2ide.projects.internal.ProjectManagerImpl.getInstance().projectDir } catch (_: Throwable) { null }

            val folderSegments = mutableListOf<File>()
            val parent = file.parentFile
            val canonicalRoot = try { projectRoot?.canonicalFile } catch (_: Throwable) { projectRoot }
            val canonicalParent = try { parent?.canonicalFile } catch (_: Throwable) { parent }

            if (canonicalRoot != null && canonicalParent != null && canonicalParent.absolutePath.startsWith(canonicalRoot.absolutePath)) {
                var curr: File? = canonicalParent
                while (curr != null && curr.absolutePath != canonicalRoot.absolutePath && curr.absolutePath.startsWith(canonicalRoot.absolutePath)) {
                    folderSegments.add(curr)
                    curr = curr.parentFile
                }
                folderSegments.reverse()
            } else if (parent != null) {
                folderSegments.add(parent)
            }

            val folderCrumbs = buildFolderCrumbs(folderSegments)

            container.removeAllViews()

            // 1. Hierarchical folder crumbs with dropdown popup menus
            for (folderCrumb in folderCrumbs) {
                addCrumbView(folderCrumb.displayLabel, "📁", isLast = false) { view ->
                    showFolderMenu(view, folderCrumb.targetDir)
                }
                addSeparator()
            }

            // 2. Active file crumb with sibling files dropdown
            addCrumbView(file.name, "📄", isLast = scopeChain.isEmpty()) { view ->
                showFileSiblingsMenu(view, file)
            }

            // 3. Code outline scope crumbs (class, method, function) with symbol navigation dropdown
            for (i in scopeChain.indices) {
                val sym = scopeChain[i]
                val isLast = (i == scopeChain.size - 1)
                val siblings = if (i == 0) cachedOutline else scopeChain[i - 1].children
                addSeparator()
                addCrumbView(sym.name, sym.kind.iconEmoji, isLast = isLast) { view ->
                    if (siblings.size > 1) {
                        showScopeMenu(view, sym, siblings, editor)
                    } else {
                        jumpToSymbol(editor, sym)
                    }
                }
            }
        } catch (_: Throwable) {
            // Protect UI thread against any concurrent editor or AST update race conditions
        }
    }

    private fun buildFolderCrumbs(dirs: List<File>): List<FolderCrumb> {
        if (dirs.isEmpty()) return emptyList()
        val result = mutableListOf<FolderCrumb>()
        var i = 0
        while (i < dirs.size) {
            var combinedName = dirs[i].name
            var lastDir = dirs[i]
            while (i + 1 < dirs.size) {
                val nextDir = dirs[i + 1]
                val siblings = lastDir.listFiles()?.filter { !it.name.startsWith(".") } ?: emptyList()
                if (siblings.size == 1 && siblings[0].isDirectory && siblings[0].name == nextDir.name) {
                    combinedName += "." + nextDir.name
                    lastDir = nextDir
                    i++
                } else {
                    break
                }
            }
            result.add(FolderCrumb(combinedName, lastDir))
            i++
        }
        return result
    }

    private fun showFolderMenu(anchor: View, dir: File) {
        val act = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity ?: return
        val items = dir.listFiles()?.filter { !it.name.startsWith(".") }?.sortedWith(
            compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }
        ) ?: emptyList()

        if (items.isEmpty()) return

        val popup = PopupMenu(context, anchor)
        for (idx in items.indices) {
            val item = items[idx]
            val prefix = if (item.isDirectory) "📁 " else "📄 "
            popup.menu.add(0, idx, idx, "$prefix${item.name}")
        }

        popup.setOnMenuItemClickListener { menuItem ->
            val selected = items.getOrNull(menuItem.itemId) ?: return@setOnMenuItemClickListener false
            if (selected.isDirectory) {
                showFolderMenu(anchor, selected)
            } else {
                act.openFile(selected, null)
            }
            true
        }
        popup.show()
    }

    private fun showFileSiblingsMenu(anchor: View, currentFile: File) {
        val act = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity ?: return
        val parent = currentFile.parentFile ?: return
        val siblings = parent.listFiles()?.filter { !it.name.startsWith(".") }?.sortedWith(
            compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }
        ) ?: emptyList()

        if (siblings.isEmpty()) return

        val popup = PopupMenu(context, anchor)
        for (idx in siblings.indices) {
            val item = siblings[idx]
            val isCurrent = item.name == currentFile.name
            val prefix = if (item.isDirectory) "📁 " else if (isCurrent) "✓ 📄 " else "📄 "
            popup.menu.add(0, idx, idx, "$prefix${item.name}")
        }

        popup.setOnMenuItemClickListener { menuItem ->
            val selected = siblings.getOrNull(menuItem.itemId) ?: return@setOnMenuItemClickListener false
            if (selected.isDirectory) {
                showFolderMenu(anchor, selected)
            } else if (selected.name == currentFile.name) {
                try {
                    activeEditor?.setSelection(0, 0)
                } catch (_: Throwable) {}
            } else {
                act.openFile(selected, null)
            }
            true
        }
        popup.show()
    }

    private fun showScopeMenu(anchor: View, currentSym: OutlineSymbol, allSymbols: List<OutlineSymbol>, editor: IDEEditor) {
        val popup = PopupMenu(context, anchor)
        for (idx in allSymbols.indices) {
            val s = allSymbols[idx]
            val isCurrent = s.name == currentSym.name && s.line == currentSym.line
            val prefix = if (isCurrent) "✓ ${s.kind.iconEmoji} " else "${s.kind.iconEmoji} "
            popup.menu.add(0, idx, idx, "$prefix${s.name}")
        }

        popup.setOnMenuItemClickListener { menuItem ->
            val selected = allSymbols.getOrNull(menuItem.itemId) ?: return@setOnMenuItemClickListener false
            jumpToSymbol(editor, selected)
            true
        }
        popup.show()
    }

    private fun jumpToSymbol(editor: IDEEditor, sym: OutlineSymbol) {
        try {
            if (sym.line >= 0 && sym.line < editor.lineCount) {
                val maxCol = editor.text.getColumnCount(sym.line)
                val safeCol = sym.column.coerceIn(0, maxCol)
                editor.setSelection(sym.line, safeCol)
            }
        } catch (_: Throwable) {}
    }

    private fun addSeparator() {
        val sep = TextView(context).apply {
            text = " › "
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(sep)
    }

    private fun addCrumbView(label: String, icon: String, isLast: Boolean, onClick: (View) -> Unit) {
        val crumb = TextView(context).apply {
            text = "$icon $label"
            textSize = 11f
            setTextColor(if (isLast) Color.parseColor("#F1F5F9") else Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6, 2, 6, 2)
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { onClick(it) }
        }
        container.addView(crumb)
    }
}
