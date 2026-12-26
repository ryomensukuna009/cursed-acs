/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Interactive Code Breadcrumbs Coordinator with language-tinted icons, hierarchical path dropdowns, and cursor position.
 */

package com.tom.rv2ide.ui.breadcrumbs

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage
import com.tom.rv2ide.editor.outline.OutlineSymbol
import com.tom.rv2ide.editor.outline.OutlineSymbolKind
import com.tom.rv2ide.editor.outline.TreeSitterOutlineExtractor
import com.tom.rv2ide.editor.ui.IDEEditor
import com.tom.rv2ide.resources.R as ResR
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.utils.FileIconManager
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.event.SubscriptionReceipt
import java.io.File

class BreadcrumbCoordinator(
    private val context: Context,
    private val container: LinearLayout,
    private val cursorPosView: TextView? = null,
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
    if (editor == null) {
      cursorPosView?.text = ""
      return
    }

    updateBreadcrumbs()

    try {
      selectionReceipt =
          editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ -> updateBreadcrumbs() }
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
        resolvedFile =
            act?.getEditorAtIndex(act.editorViewModel.displayedFileIndex)?.file
                ?: act?.editorViewModel?.getCurrentFile()
      }
      val file = resolvedFile ?: return
      val cursor = editor.cursor ?: return
      val currentLine = cursor.leftLine
      val currentCol = cursor.leftColumn

      cursorPosView?.text = "Ln ${currentLine + 1}, Col ${currentCol + 1}"

      val text = editor.text ?: return
      val docVersion = text.documentVersion
      if (docVersion != lastDocVersion) {
        val tsLang = editor.editorLanguage as? TreeSitterLanguage
        cachedOutline =
            tsLang?.getOrExtractOutline(text)
                ?: TreeSitterOutlineExtractor.extractRegexFallbackOutline(text)
        lastDocVersion = docVersion
      }

      val scopeChain = TreeSitterOutlineExtractor.findScopeChainAtLine(cachedOutline, currentLine)

      val projectRoot =
          com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getProjectRoot()
              ?: try {
                com.tom.rv2ide.projects.internal.ProjectManagerImpl.getInstance().projectDir
              } catch (_: Throwable) {
                null
              }

      val folderSegments = mutableListOf<File>()
      val parent = file.parentFile
      val canonicalRoot =
          try {
            projectRoot?.canonicalFile
          } catch (_: Throwable) {
            projectRoot
          }
      val canonicalParent =
          try {
            parent?.canonicalFile
          } catch (_: Throwable) {
            parent
          }

      if (
          canonicalRoot != null &&
              canonicalParent != null &&
              canonicalParent.absolutePath.startsWith(canonicalRoot.absolutePath)
      ) {
        var curr: File? = canonicalParent
        while (
            curr != null &&
                curr.absolutePath != canonicalRoot.absolutePath &&
                curr.absolutePath.startsWith(canonicalRoot.absolutePath)
        ) {
          folderSegments.add(curr)
          curr = curr.parentFile
        }
        folderSegments.reverse()
      } else if (parent != null) {
        folderSegments.add(parent)
      }

      val folderCrumbs = buildFolderCrumbs(folderSegments)

      container.removeAllViews()

      for (folderCrumb in folderCrumbs) {
        addTextCrumb(folderCrumb.displayLabel, isLast = false, badgeText = null, badgeColor = 0) {
            view ->
          showFolderMenu(view, folderCrumb.targetDir)
        }
        addSeparator()
      }

      val iconSpec = FileIconManager.getIconSpec(file, false)
      addFileCrumb(file.name, iconSpec.iconRes, iconSpec.tintColor, isLast = scopeChain.isEmpty()) {
          view ->
        showFileSiblingsMenu(view, file)
      }

      for (i in scopeChain.indices) {
        val sym = scopeChain[i]
        val isLast = (i == scopeChain.size - 1)
        val siblings = if (i == 0) cachedOutline else scopeChain[i - 1].children
        addSeparator()
        val (badgeChar, badgeColor) = symbolBadgeFor(sym.kind)
        addTextCrumb(sym.name, isLast = isLast, badgeText = badgeChar, badgeColor = badgeColor) {
            view ->
          if (siblings.size > 1) {
            showScopeMenu(view, sym, siblings, editor)
          } else {
            jumpToSymbol(editor, sym)
          }
        }
      }
    } catch (_: Throwable) {}
  }

  private fun symbolBadgeFor(kind: OutlineSymbolKind): Pair<String, Int> {
    return when (kind) {
      OutlineSymbolKind.CLASS,
      OutlineSymbolKind.INTERFACE,
      OutlineSymbolKind.ENUM -> "C" to DesignTokens.accentSecondary(context)
      OutlineSymbolKind.FUNCTION,
      OutlineSymbolKind.METHOD,
      OutlineSymbolKind.CONSTRUCTOR -> "ƒ" to DesignTokens.info(context)
      OutlineSymbolKind.FIELD,
      OutlineSymbolKind.PROPERTY -> "P" to DesignTokens.accent(context)
      OutlineSymbolKind.IMPORT -> "I" to DesignTokens.warning(context)
      OutlineSymbolKind.DECLARATION -> "•" to DesignTokens.textSecondary(context)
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

  private fun showRaisedDropdownMenu(
      anchor: View,
      entries: List<Pair<String, Boolean>>,
      onSelect: (Int) -> Unit,
  ) {
    lateinit var popup: PopupWindow
    val pad = DesignTokens.dp(context, 6)
    val shell =
        LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(pad, pad, pad, pad)
          background =
              DesignTokens.roundedSurface(
                  context,
                  fillColor = DesignTokens.surfaceRaised(context),
                  strokeColor = DesignTokens.border(context),
                  cornerDp = DesignTokens.RADIUS_CARD_DP,
                  strokeDp = 1,
              )
        }
    val scroll = ScrollView(context).apply {
      layoutParams =
          LinearLayout.LayoutParams(
              DesignTokens.dp(context, 224),
              ViewGroup.LayoutParams.WRAP_CONTENT,
          )
    }
    val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val rowLimit = entries.take(60)
    rowLimit.forEachIndexed { idx, (label, isCurrent) ->
      val row =
          LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = DesignTokens.dp(context, 40)
            setPadding(
                DesignTokens.dp(context, 10),
                DesignTokens.dp(context, 6),
                DesignTokens.dp(context, 10),
                DesignTokens.dp(context, 6),
            )
            val tv = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            setOnClickListener {
              popup.dismiss()
              onSelect(idx)
            }
          }
      row.addView(
          TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface =
                if (isCurrent) DesignTokens.figtreeSemibold(context)
                else DesignTokens.figtreeMedium(context)
            setTextColor(
                if (isCurrent) DesignTokens.accent(context) else DesignTokens.textPrimary(context)
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )
      if (isCurrent) {
        row.addView(
            ImageView(context).apply {
              setImageResource(ResR.drawable.ic_lucide_check)
              imageTintList = ColorStateList.valueOf(DesignTokens.accent(context))
              layoutParams =
                  LinearLayout.LayoutParams(DesignTokens.dp(context, 15), DesignTokens.dp(context, 15)).apply {
                    marginStart = DesignTokens.dp(context, 8)
                  }
            }
        )
      }
      list.addView(row)
    }
    scroll.addView(list)
    shell.addView(scroll)

    val maxHeightPx = DesignTokens.dp(context, 280)
    shell.measure(
        View.MeasureSpec.makeMeasureSpec(DesignTokens.dp(context, 236), View.MeasureSpec.AT_MOST),
        View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST),
    )
    popup =
        PopupWindow(
                shell,
                DesignTokens.dp(context, 236),
                minOf(shell.measuredHeight.coerceAtLeast(DesignTokens.dp(context, 48)), maxHeightPx),
                true,
            )
            .apply {
              elevation = DesignTokens.dpF(context, 8f)
              setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
              isOutsideTouchable = true
            }
    popup.showAsDropDown(anchor, 0, DesignTokens.dp(context, 4))
  }

  private fun showFolderMenu(anchor: View, dir: File) {
    val act = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity ?: return
    val items =
        dir.listFiles()
            ?.filter { !it.name.startsWith(".") }
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            ?: emptyList()

    if (items.isEmpty()) return

    showRaisedDropdownMenu(anchor, items.map { it.name to false }) { idx ->
      val selected = items.getOrNull(idx) ?: return@showRaisedDropdownMenu
      if (selected.isDirectory) {
        showFolderMenu(anchor, selected)
      } else {
        act.openFile(selected, null)
      }
    }
  }

  private fun showFileSiblingsMenu(anchor: View, currentFile: File) {
    val act = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity ?: return
    val parent = currentFile.parentFile ?: return
    val siblings =
        parent.listFiles()
            ?.filter { !it.name.startsWith(".") }
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            ?: emptyList()

    if (siblings.isEmpty()) return

    showRaisedDropdownMenu(
        anchor,
        siblings.map { it.name to (it.name == currentFile.name) },
    ) { idx ->
      val selected = siblings.getOrNull(idx) ?: return@showRaisedDropdownMenu
      if (selected.isDirectory) {
        showFolderMenu(anchor, selected)
      } else if (selected.name == currentFile.name) {
        try {
          activeEditor?.setSelection(0, 0)
        } catch (_: Throwable) {}
      } else {
        act.openFile(selected, null)
      }
    }
  }

  private fun showScopeMenu(
      anchor: View,
      currentSym: OutlineSymbol,
      allSymbols: List<OutlineSymbol>,
      editor: IDEEditor,
  ) {
    showRaisedDropdownMenu(
        anchor,
        allSymbols.map { s ->
          val isCurrent = s.name == currentSym.name && s.line == currentSym.line
          s.name to isCurrent
        },
    ) { idx ->
      val selected = allSymbols.getOrNull(idx) ?: return@showRaisedDropdownMenu
      jumpToSymbol(editor, selected)
    }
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
    val sep =
        ImageView(context).apply {
          setImageResource(ResR.drawable.ic_lucide_chevron_right)
          imageTintList = ColorStateList.valueOf(DesignTokens.textSecondary(context))
          val sz = DesignTokens.dp(context, 12)
          layoutParams =
              LinearLayout.LayoutParams(sz, sz).apply {
                marginStart = DesignTokens.dp(context, 2)
                marginEnd = DesignTokens.dp(context, 2)
              }
        }
    container.addView(sep)
  }

  private fun addFileCrumb(
      label: String,
      iconRes: Int,
      tintColor: Int,
      isLast: Boolean,
      onClick: (View) -> Unit,
  ) {
    val d = context.resources.displayMetrics.density
    val row =
        LinearLayout(context).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding((4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
          val tv = TypedValue()
          if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            setBackgroundResource(tv.resourceId)
          }
          setOnClickListener { onClick(it) }
        }
    row.addView(
        ImageView(context).apply {
          setImageResource(iconRes)
          imageTintList = ColorStateList.valueOf(tintColor)
          layoutParams =
              LinearLayout.LayoutParams((14 * d).toInt(), (14 * d).toInt()).apply {
                marginEnd = (4 * d).toInt()
              }
        }
    )
    row.addView(
        TextView(context).apply {
          text = label
          textSize = 11.5f
          setTextColor(
              if (isLast) DesignTokens.textPrimary(context) else DesignTokens.textSecondary(context)
          )
          typeface =
              if (isLast) DesignTokens.figtreeSemibold(context)
              else DesignTokens.figtreeMedium(context)
          gravity = Gravity.CENTER_VERTICAL
        }
    )
    container.addView(row)
  }

  private fun addTextCrumb(
      label: String,
      isLast: Boolean,
      badgeText: String?,
      badgeColor: Int,
      onClick: (View) -> Unit,
  ) {
    val d = context.resources.displayMetrics.density
    val row =
        LinearLayout(context).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding((4 * d).toInt(), (2 * d).toInt(), (4 * d).toInt(), (2 * d).toInt())
          val tv = TypedValue()
          if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            setBackgroundResource(tv.resourceId)
          }
          setOnClickListener { onClick(it) }
        }
    if (badgeText != null) {
      row.addView(
          TextView(context).apply {
            text = badgeText
            textSize = 10.5f
            typeface = DesignTokens.jetbrainsMonoMedium(context)
            setTextColor(badgeColor)
            layoutParams =
                LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { marginEnd = (3 * d).toInt() }
          }
      )
    }
    row.addView(
        TextView(context).apply {
          text = label
          textSize = 11.5f
          setTextColor(
              if (isLast) DesignTokens.textPrimary(context) else DesignTokens.textSecondary(context)
          )
          typeface =
              if (isLast) DesignTokens.figtreeSemibold(context)
              else DesignTokens.figtreeMedium(context)
          gravity = Gravity.CENTER_VERTICAL
        }
    )
    container.addView(row)
  }
}
