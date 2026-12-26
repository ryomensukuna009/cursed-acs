package com.tom.rv2ide.fragments.sheets

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.blankj.utilcode.util.ClipboardUtils
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.materialswitch.MaterialSwitch
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.ActionItem.Location.EDITOR_TOOLBAR
import com.tom.rv2ide.actions.ActionsRegistry
import com.tom.rv2ide.actions.internal.DefaultActionsRegistry
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.editor.schemes.IDEColorSchemeProvider
import com.tom.rv2ide.editor.ui.IDEEditor
import com.tom.rv2ide.git.GitManager
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R as ResR
import com.tom.rv2ide.tasks.launchAsyncWithProgress
import com.tom.rv2ide.ui.CodeEditorView
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.FileIconManager
import com.tom.rv2ide.utils.GoToLineDialog
import com.tom.rv2ide.utils.IntentUtils
import com.tom.rv2ide.utils.TextTransformers
import io.github.rosemoe.sora.text.LineSeparator
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Complete, categorized Pro Editor 3-Dots (⋮) Overflow Bottom Sheet:
 * Edit & Navigate, View, File & Git, and Workspace Tools.
 */
class EditorOverflowBottomSheet : BottomSheetDialogFragment() {

  companion object {
    const val TAG = "editor_overflow_bottom_sheet"
  }

  override fun onCreateDialog(savedInstanceState: Bundle?): android.app.Dialog {
    val dialog = super.onCreateDialog(savedInstanceState) as BottomSheetDialog
    CursedDialogHelper.styleBottomSheetDialog(dialog)
    return dialog
  }

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    val ctx = requireContext()
    val host = activity as? EditorHandlerActivity
    val editorView: CodeEditorView? = host?.getCurrentEditor()
    val editor: IDEEditor? = editorView?.editor
    val activeFile: File? = editorView?.file

    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    val root =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(0, px(6), 0, px(16))
          background = DesignTokens.topRoundedSheet(ctx)
        }

    // 28dp Sheet Drag Handle
    root.addView(CursedDialogHelper.createDragHandle(ctx))

    // Header
    val header =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding(px(16), px(4), px(16), px(12))
        }
    if (activeFile != null) {
      val spec = FileIconManager.getIconSpec(activeFile, false)
      header.addView(
          ImageView(ctx).apply {
            setImageResource(spec.iconRes)
            imageTintList = ColorStateList.valueOf(spec.tintColor)
            layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
          }
      )
    }
    val titleCol =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    titleCol.addView(
        TextView(ctx).apply {
          text = activeFile?.name ?: "Editor Menu"
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
          typeface = DesignTokens.soraMedium(ctx)
          setTextColor(DesignTokens.textPrimary(ctx))
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.MIDDLE
        }
    )
    val lineColInfo =
        if (editor != null) {
          val cur = editor.cursor
          val sep = if (editor.lineSeparator == LineSeparator.CRLF) "CRLF" else "LF"
          val ro = if (!editor.isEditable) " • Read-Only" else ""
          "Ln ${cur.leftLine + 1}, Col ${cur.leftColumn + 1} • UTF-8 • $sep$ro"
        } else {
          "No active file"
        }
    titleCol.addView(
        TextView(ctx).apply {
          text = lineColInfo
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          typeface = DesignTokens.jetbrainsMonoRegular(ctx)
          setTextColor(DesignTokens.textSecondary(ctx))
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.END
        }
    )
    header.addView(titleCol)
    root.addView(header)
    root.addView(divider(ctx, px(1)))

    val scroll =
        NestedScrollView(ctx).apply {
          layoutParams =
              LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
        }
    val body =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(px(8), px(4), px(8), px(8))
        }

    // ==================== 1. EDIT & NAVIGATE ====================
    addCategoryHeader(body, ctx, "EDIT & NAVIGATE")

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_search,
        "Find & Replace",
        enabled = editorView != null,
    ) {
      dismiss()
      editorView?.beginSearch(expandReplace = true)
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_code_2,
        "Go to Line (:line)",
        enabled = editor != null,
    ) {
      dismiss()
      editor?.let { GoToLineDialog.show(it) }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_sparkles,
        "Format Document",
        enabled = editor != null && editor.isEditable,
    ) {
      dismiss()
      editor?.let { ed ->
        val cur = ed.text.cursor
        if (cur.isSelected) ed.formatCodeAsync(cur.left(), cur.right()) else ed.formatCodeAsync()
      }
    }

    // Inline Undo / Redo / Select All compact action strip
    if (editor != null) {
      val quickEditRow =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(px(10), px(4), px(10), px(6))
          }
      quickEditRow.addView(
          createMiniChip(ctx, "Undo", enabled = editor.canUndo() && editor.isEditable) {
            editor.undo()
            dismiss()
          }.apply { layoutParams = LinearLayout.LayoutParams(0, px(36), 1f).apply { marginEnd = px(6) } }
      )
      quickEditRow.addView(
          createMiniChip(ctx, "Redo", enabled = editor.canRedo() && editor.isEditable) {
            editor.redo()
            dismiss()
          }.apply { layoutParams = LinearLayout.LayoutParams(0, px(36), 1f).apply { marginEnd = px(6) } }
      )
      quickEditRow.addView(
          createMiniChip(ctx, "Select All", enabled = true) {
            editor.selectAll()
            dismiss()
          }.apply { layoutParams = LinearLayout.LayoutParams(0, px(36), 1f) }
      )
      body.addView(quickEditRow)
    }

    if (editor != null && editor.isEditable) {
      addActionRow(body, ctx, ResR.drawable.ic_lucide_sliders_horizontal, "Line & Text Actions") {
        dismiss()
        showLineActionsDialog(host!!, editor)
      }
    }

    body.addView(divider(ctx, px(1), marginV = px(4)))

    // ==================== 2. VIEW ====================
    addCategoryHeader(body, ctx, "VIEW")

    addToggleRow(
        body,
        ctx,
        "Word Wrap",
        "Wrap long lines to viewport width",
        checked = EditorPreferences.wordwrap,
    ) { checked ->
      EditorPreferences.wordwrap = checked
      editor?.isWordwrap = checked
    }

    addToggleRow(
        body,
        ctx,
        "Show Line Numbers",
        "Display gutter line numbers",
        checked = EditorPreferences.showLineNumbers,
    ) { checked ->
      EditorPreferences.showLineNumbers = checked
      editor?.isLineNumberEnabled = checked
    }

    val wsActive =
        EditorPreferences.drawLeadingWs ||
            EditorPreferences.drawTrailingWs ||
            EditorPreferences.drawInnerWs
    addToggleRow(
        body,
        ctx,
        "Show Whitespace",
        "Render leading, inner, and trailing spaces",
        checked = wsActive,
    ) { checked ->
      EditorPreferences.drawLeadingWs = checked
      EditorPreferences.drawTrailingWs = checked
      EditorPreferences.drawInnerWs = checked
      EditorPreferences.drawEmptyLineWs = checked
      var flags = 0
      if (checked) {
        flags =
            io.github.rosemoe.sora.widget.CodeEditor.FLAG_DRAW_WHITESPACE_LEADING or
                io.github.rosemoe.sora.widget.CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING or
                io.github.rosemoe.sora.widget.CodeEditor.FLAG_DRAW_WHITESPACE_INNER or
                io.github.rosemoe.sora.widget.CodeEditor.FLAG_DRAW_WHITESPACE_FOR_EMPTY_LINE
      }
      if (EditorPreferences.drawLineBreak) {
        flags = flags or io.github.rosemoe.sora.widget.CodeEditor.FLAG_DRAW_LINE_SEPARATOR
      }
      editor?.nonPrintablePaintingFlags = flags
    }

    addToggleRow(
        body,
        ctx,
        "Read-Only Mode",
        "Prevent accidental edits in active buffer",
        checked = editor?.isEditable == false,
        enabled = editor != null,
    ) { checked ->
      editor?.isEditable = !checked
      host?.invalidateOptionsMenu()
    }

    // Code Folding controls (Fold All / Unfold All / Toggle Block)
    if (editor != null) {
      val foldRow =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(6), px(12), px(6))
          }
      foldRow.addView(
          TextView(ctx).apply {
            text = "Code Folding"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = DesignTokens.figtreeMedium(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )
      foldRow.addView(
          createMiniChip(ctx, "Fold All", true) {
            val count = editor.foldAllBlocks()
            CursedToast.info(
                ctx,
                if (count > 0) "Folded $count block(s)" else "No foldable blocks found",
            )
            dismiss()
          }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(32)).apply { marginEnd = px(6) } }
      )
      foldRow.addView(
          createMiniChip(ctx, "Unfold All", true) {
            editor.unfoldAllBlocks()
            dismiss()
          }.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(32)) }
      )
      body.addView(foldRow)
    }

    // Font Size stepper (- / + / Reset)
    run {
      val fontRow =
          LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(6), px(12), px(6))
          }
      val sizeReadout =
          TextView(ctx).apply {
            text = "${EditorPreferences.fontSize.toInt()}sp"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = DesignTokens.jetbrainsMonoMedium(ctx)
            setTextColor(DesignTokens.accent(ctx))
            setPadding(px(8), 0, px(8), 0)
          }
      fontRow.addView(
          TextView(ctx).apply {
            text = "Font Size"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = DesignTokens.figtreeMedium(ctx)
            setTextColor(DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )
      fun updateFont(newSize: Float) {
        val clamped = newSize.coerceIn(12f, 18f)
        EditorPreferences.fontSize = clamped
        editor?.setTextSize(clamped)
        sizeReadout.text = "${clamped.toInt()}sp"
      }
      fontRow.addView(
          createMiniChip(ctx, "−", true) { updateFont(EditorPreferences.fontSize - 1f) }
              .apply { layoutParams = LinearLayout.LayoutParams(px(36), px(32)) }
      )
      fontRow.addView(sizeReadout)
      fontRow.addView(
          createMiniChip(ctx, "+", true) { updateFont(EditorPreferences.fontSize + 1f) }
              .apply { layoutParams = LinearLayout.LayoutParams(px(36), px(32)).apply { marginEnd = px(6) } }
      )
      fontRow.addView(
          createMiniChip(ctx, "Reset", true) { updateFont(14f) }
              .apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(32)) }
      )
      body.addView(fontRow)
    }

    addActionRow(body, ctx, ResR.drawable.ic_lucide_palette, "Color Scheme") {
      dismiss()
      host?.let { showColorSchemePicker(it) }
    }

    body.addView(divider(ctx, px(1), marginV = px(4)))

    // ==================== 3. FILE & GIT ====================
    addCategoryHeader(body, ctx, "FILE & GIT")

    if (host != null) {
      val hasMod = host.areFilesModified()
      addActionRow(
          body,
          ctx,
          ResR.drawable.ic_lucide_save,
          if (hasMod) "Save / Save All (Unsaved changes)" else "Save / Save All",
          if (hasMod) DesignTokens.accent(ctx) else DesignTokens.textPrimary(ctx),
          enabled = host.editorViewModel.getOpenedFiles().isNotEmpty(),
      ) {
        dismiss()
        host.saveAllAsync(notify = true, runAfter = {
          (host as? BaseEditorActivity)?.onManualSave()
        })
      }

      addToggleRow(
          body,
          ctx,
          "Auto-Save",
          "Automatically write edits to disk (off by default)",
          checked = EditorPreferences.autoSave_two,
      ) { checked ->
        EditorPreferences.autoSave_two = checked
        (host as? BaseEditorActivity)?.syncAutoSavePreferenceState()
      }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_copy,
        "Copy File Path",
        enabled = activeFile != null,
    ) {
      dismiss()
      activeFile?.let {
        ClipboardUtils.copyText("File Path", it.absolutePath)
        CursedToast.success(ctx, "Copied: ${it.name}")
      }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_folder_open,
        "Reveal in File Manager",
        enabled = activeFile != null && host != null,
    ) {
      dismiss()
      if (activeFile != null && host != null) {
        host.revealFileInFileManager(activeFile)
      }
    }

    if (editor != null) {
      val isCrlf = editor.lineSeparator == LineSeparator.CRLF
      val leLabel =
          "Line Endings: ${if (isCrlf) "CRLF (\\r\\n)" else "LF (\\n)"} • UTF-8"
      addActionRow(body, ctx, ResR.drawable.ic_lucide_code_2, leLabel) {
        val next = if (editor.lineSeparator == LineSeparator.CRLF) LineSeparator.LF else LineSeparator.CRLF
        editor.lineSeparator = next
        CursedToast.info(ctx, "Line endings switched to ${next.name}")
        dismiss()
      }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_git_branch,
        "View File Diff",
        enabled = activeFile != null && editor != null,
    ) {
      dismiss()
      if (activeFile != null && editor != null && host != null) {
        showFileDiffDialog(host, activeFile, editor.text.toString())
      }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_undo_2,
        "Revert Unsaved Changes",
        DesignTokens.warning(ctx),
        enabled = editorView != null && editorView.isModified,
    ) {
      dismiss()
      if (editorView != null && host != null) {
        val shell = CursedDialogHelper.createDialogShell(host)
        shell.addView(
            CursedDialogHelper.createHeader(
                host,
                title = "Revert Changes",
                subtitle = "Discard unsaved edits in '${activeFile?.name}' and reload from disk?",
            )
        )
        lateinit var revertDlg: androidx.appcompat.app.AlertDialog
        val row =
            LinearLayout(host).apply {
              orientation = LinearLayout.HORIZONTAL
              gravity = Gravity.END
              layoutParams =
                  LinearLayout.LayoutParams(
                          ViewGroup.LayoutParams.MATCH_PARENT,
                          ViewGroup.LayoutParams.WRAP_CONTENT,
                      )
                      .apply { topMargin = DesignTokens.dp(host, 18) }
            }
        row.addView(
            CursedDialogHelper.createPillButton(host, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
              revertDlg.dismiss()
            }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = DesignTokens.dp(host, 8) }
        )
        row.addView(
            CursedDialogHelper.createPillButton(host, "Revert", CursedDialogHelper.ButtonRole.DANGER) {
              revertDlg.dismiss()
              editorView.reloadContentFromDisk(preserveCursor = true)
              CursedToast.info(host, "Reverted to disk version")
            }
        )
        shell.addView(row)
        revertDlg = CursedDialogHelper.showCustomDialog(host, shell)
      }
    }

    addActionRow(
        body,
        ctx,
        ResR.drawable.ic_lucide_share_2,
        "Share / Export File",
        enabled = activeFile != null && activeFile.exists(),
    ) {
      dismiss()
      if (activeFile != null && host != null) {
        IntentUtils.shareFile(host, activeFile, "text/plain")
      }
    }

    body.addView(divider(ctx, px(1), marginV = px(4)))

    // ==================== 4. WORKSPACE & BUILD TOOLS ====================
    addCategoryHeader(body, ctx, "WORKSPACE & TOOLS")

    val overflowToolbarActionIds =
        listOf(
            "ide.editor.find.inProject" to "Find in Project",
            "ide.editor.build.runTasks" to "Run Gradle Tasks",
            "ide.editor.sync" to "Sync Project",
            "ide.editor.previewLayout" to "Preview Layout",
            "ide.editor.ideConfigurations" to "IDE Configurations",
            "ide.editor.logs.disconnect" to "Disconnect LogSenders",
        )
    if (host != null) {
      val registry = ActionsRegistry.getInstance() as? DefaultActionsRegistry
      val actionData =
          ActionData().apply {
            put(Context::class.java, host)
            put(CodeEditorView::class.java, editorView)
            if (editorView != null) {
              put(IDEEditor::class.java, editor)
              put(File::class.java, activeFile)
            }
          }
      for ((actionId, fallbackTitle) in overflowToolbarActionIds) {
        val action =
            registry?.findAction(EDITOR_TOOLBAR, actionId)
                ?: findNestedAction(registry, actionId)
        if (action != null) {
          action.prepare(actionData)
          if (action.visible) {
            addActionRow(
                body,
                ctx,
                ResR.drawable.ic_lucide_wrench,
                action.label.ifBlank { fallbackTitle },
                enabled = action.enabled,
            ) {
              dismiss()
              registry?.executeAction(action, actionData)
            }
          }
        }
      }
    }

    scroll.addView(body)
    root.addView(scroll)
    return root
  }

  private fun findNestedAction(
      registry: DefaultActionsRegistry?,
      actionId: String,
  ): com.tom.rv2ide.actions.ActionItem? {
    val actions = registry?.getActions(EDITOR_TOOLBAR) ?: return null
    for (item in actions.values) {
      if (item is com.tom.rv2ide.actions.ActionMenu) {
        item.children.firstOrNull { it.id == actionId }?.let { return it }
      }
    }
    return null
  }

  private fun showLineActionsDialog(host: EditorHandlerActivity, editor: IDEEditor) {
    val transformer = TextTransformers(editor).apply { setFileName(editor.file?.name) }
    val items =
        listOf(
            "Comment / Uncomment Line",
            "Duplicate Line",
            "Delete Line",
            "Move Line Up",
            "Move Line Down",
            "Select Line",
            "Select Next Occurrence",
            "Trim Trailing Whitespace",
            "Join Lines",
            "Uppercase",
            "Lowercase",
        )
    val shell = CursedDialogHelper.createDialogShell(host)
    lateinit var dlg: androidx.appcompat.app.AlertDialog
    shell.addView(CursedDialogHelper.createHeader(host, "Line & Text Actions") { dlg.dismiss() })
    val scroll = ScrollView(host).apply {
      layoutParams =
          LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  DesignTokens.dp(host, 300),
              )
              .apply { topMargin = DesignTokens.dp(host, 10) }
    }
    val list = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
    items.forEachIndexed { which, label ->
      val row =
          TextView(host).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = DesignTokens.figtreeMedium(host)
            setTextColor(DesignTokens.textPrimary(host))
            setPadding(DesignTokens.dp(host, 12), DesignTokens.dp(host, 10), DesignTokens.dp(host, 12), DesignTokens.dp(host, 10))
            val tv = TypedValue()
            if (host.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            setOnClickListener {
              dlg.dismiss()
              when (which) {
                0 -> transformer.commentLine()
                1 -> transformer.duplicateLine()
                2 -> transformer.deleteLine()
                3 -> transformer.moveLineUp()
                4 -> transformer.moveLineDown()
                5 -> transformer.selectLine()
                6 -> TextTransformers.selectNextOccurrence(editor)
                7 -> transformer.trimTrailingWhitespace()
                8 -> transformer.joinLines()
                9 -> transformer.lineToUppercase()
                10 -> transformer.lineToLowercase()
              }
            }
          }
      list.addView(row)
    }
    scroll.addView(list)
    shell.addView(scroll)
    shell.addView(
        LinearLayout(host).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(host, 12) }
          addView(
              CursedDialogHelper.createPillButton(host, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
                dlg.dismiss()
              }
          )
        }
    )
    dlg = CursedDialogHelper.showCustomDialog(host, shell)
  }

  private fun showColorSchemePicker(host: EditorHandlerActivity) {
    val schemes = IDEColorSchemeProvider.list()
    if (schemes.isEmpty()) {
      CursedToast.info(host, "No color schemes loaded")
      return
    }
    val currentKey = EditorPreferences.colorScheme
    val shell = CursedDialogHelper.createDialogShell(host)
    lateinit var dlg: androidx.appcompat.app.AlertDialog
    shell.addView(CursedDialogHelper.createHeader(host, "Editor Color Scheme") { dlg.dismiss() })
    val list = LinearLayout(host).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams =
          LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
              .apply { topMargin = DesignTokens.dp(host, 10) }
    }
    schemes.forEach { scheme ->
      val selected = scheme.key == currentKey
      val row =
          LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = DesignTokens.dp(host, 44)
            setPadding(DesignTokens.dp(host, 12), DesignTokens.dp(host, 8), DesignTokens.dp(host, 12), DesignTokens.dp(host, 8))
            background =
                DesignTokens.roundedSurface(
                    host,
                    fillColor = if (selected) DesignTokens.accentTint(host) else Color.TRANSPARENT,
                    strokeColor = if (selected) DesignTokens.accent(host) else Color.TRANSPARENT,
                    cornerDp = DesignTokens.RADIUS_ROW_DP,
                    strokeDp = 1,
                )
            setOnClickListener {
              dlg.dismiss()
              EditorPreferences.colorScheme = scheme.key
              host.lifecycleScope.launchAsyncWithProgress(
                  context = Dispatchers.Default,
                  configureFlashbar = { b, _ -> b.message(com.tom.rv2ide.resources.R.string.please_wait) },
              ) { flashbar, _ ->
                IDEColorSchemeProvider.reload()
                withContext(Dispatchers.Main) { flashbar.dismiss() }
              }
            }
          }
      row.addView(
          TextView(host).apply {
            text = scheme.name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = if (selected) DesignTokens.figtreeSemibold(host) else DesignTokens.figtreeMedium(host)
            setTextColor(if (selected) DesignTokens.accent(host) else DesignTokens.textPrimary(host))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )
      if (selected) {
        row.addView(
            ImageView(host).apply {
              setImageResource(ResR.drawable.ic_lucide_check)
              imageTintList = ColorStateList.valueOf(DesignTokens.accent(host))
              layoutParams = LinearLayout.LayoutParams(DesignTokens.dp(host, 16), DesignTokens.dp(host, 16))
            }
        )
      }
      list.addView(row)
    }
    shell.addView(list)
    shell.addView(
        LinearLayout(host).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { topMargin = DesignTokens.dp(host, 12) }
          addView(
              CursedDialogHelper.createPillButton(host, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE) {
                dlg.dismiss()
              }
          )
        }
    )
    dlg = CursedDialogHelper.showCustomDialog(host, shell)
  }

  private fun showFileDiffDialog(
      host: EditorHandlerActivity,
      file: File,
      bufferContent: String,
  ) {
    host.lifecycleScope.launch(Dispatchers.IO) {
      val diskText = runCatching { if (file.exists()) file.readText() else "" }.getOrDefault("")
      val gitDiff =
          try {
            val pm = IProjectManager.getInstance()
            if (pm.isProjectOpened) {
              val root = File(pm.projectDirPath)
              val gm = GitManager(root.absolutePath)
              if (gm.openRepository()) {
                val rel =
                    file.canonicalFile
                        .relativeTo(root.canonicalFile)
                        .path
                        .replace(File.separatorChar, '/')
                gm.getFileDiff(rel)
              } else {
                ""
              }
            } else {
              ""
            }
          } catch (_: Throwable) {
            ""
          }

      val diffText =
          buildString {
            if (bufferContent != diskText) {
              append("=== Unsaved Buffer vs Disk (${file.name}) ===\n")
              append(computeSimpleLineDiff(diskText, bufferContent))
              append("\n")
            }
            if (gitDiff.isNotBlank()) {
              append("=== Git Working Tree Diff ===\n")
              append(gitDiff)
            }
            if (isEmpty()) {
              append("No unsaved or Git diff changes detected for ${file.name}.")
            }
          }

      withContext(Dispatchers.Main) {
        if (host.isFinishing || host.isDestroyed) return@withContext
        val d = host.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val shell = CursedDialogHelper.createDialogShell(host, 20)
        shell.addView(
            CursedDialogHelper.createHeader(host, "File Diff", file.name) { dialog.dismiss() }
        )
        val scroll =
            NestedScrollView(host).apply {
              layoutParams =
                  LinearLayout.LayoutParams(
                          ViewGroup.LayoutParams.MATCH_PARENT,
                          px(340),
                      )
                      .apply { topMargin = px(12) }
              background =
                  DesignTokens.roundedSurface(
                      host,
                      fillColor = DesignTokens.surface(host),
                      strokeColor = DesignTokens.border(host),
                      cornerDp = DesignTokens.RADIUS_CODE_DP,
                      strokeDp = 1,
                  )
              setPadding(px(12), px(10), px(12), px(10))
            }
        scroll.addView(
            TextView(host).apply {
              text = diffText
              typeface = DesignTokens.jetbrainsMonoRegular(host)
              textSize = 12f
              setTextColor(DesignTokens.textPrimary(host))
              setTextIsSelectable(true)
            }
        )
        shell.addView(scroll)
        val btnRow =
            LinearLayout(host).apply {
              orientation = LinearLayout.HORIZONTAL
              gravity = Gravity.END
              layoutParams =
                  LinearLayout.LayoutParams(
                          ViewGroup.LayoutParams.MATCH_PARENT,
                          ViewGroup.LayoutParams.WRAP_CONTENT,
                      )
                      .apply { topMargin = px(14) }
            }
        btnRow.addView(
            CursedDialogHelper.createPillButton(host, "Close", CursedDialogHelper.ButtonRole.PRIMARY) {
              dialog.dismiss()
            }
        )
        shell.addView(btnRow)
        dialog = CursedDialogHelper.showCustomDialog(host, shell, 0.94f)
      }
    }
  }

  private fun computeSimpleLineDiff(oldText: String, newText: String): String {
    val oldLines = oldText.lines()
    val newLines = newText.lines()
    val sb = StringBuilder()
    val max = maxOf(oldLines.size, newLines.size)
    var diffCount = 0
    for (i in 0 until max) {
      val o = oldLines.getOrNull(i)
      val n = newLines.getOrNull(i)
      if (o != n) {
        sb.append("@@ Line ${i + 1} @@\n")
        if (o != null) sb.append("- $o\n")
        if (n != null) sb.append("+ $n\n")
        diffCount++
        if (diffCount >= 80) {
          sb.append("... (truncated additional diff lines)\n")
          break
        }
      }
    }
    return sb.toString().ifBlank { "No line differences." }
  }

  private fun addCategoryHeader(parent: LinearLayout, ctx: Context, title: String) {
    val d = ctx.resources.displayMetrics.density
    parent.addView(
        TextView(ctx).apply {
          text = title
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
          typeface = DesignTokens.soraMedium(ctx)
          letterSpacing = 0.06f
          setTextColor(DesignTokens.accent(ctx))
          setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (4 * d).toInt())
        }
    )
  }

  private fun addActionRow(
      parent: LinearLayout,
      ctx: Context,
      @DrawableRes iconRes: Int,
      title: String,
      @ColorInt iconTint: Int = DesignTokens.textSecondary(ctx),
      enabled: Boolean = true,
      onClick: () -> Unit,
  ) {
    val d = ctx.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          minimumHeight = px(48)
          setPadding(px(14), px(6), px(14), px(6))
          isClickable = enabled
          isFocusable = enabled
          alpha = if (enabled) 1.0f else 0.4f
          if (enabled) {
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
              setBackgroundResource(tv.resourceId)
            }
            MotionHelper.attachPressSpring(this)
            setOnClickListener { onClick() }
          }
        }
    row.addView(
        ImageView(ctx).apply {
          setImageDrawable(ContextCompat.getDrawable(ctx, iconRes))
          imageTintList = ColorStateList.valueOf(iconTint)
          layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(14) }
        }
    )
    row.addView(
        TextView(ctx).apply {
          text = title
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
          typeface = DesignTokens.figtreeMedium(ctx)
          setTextColor(DesignTokens.textPrimary(ctx))
          layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    )
    parent.addView(row)
  }

  private fun addToggleRow(
      parent: LinearLayout,
      ctx: Context,
      title: String,
      subtitle: String,
      checked: Boolean,
      enabled: Boolean = true,
      onToggle: (Boolean) -> Unit,
  ) {
    val d = ctx.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          minimumHeight = px(56)
          setPadding(px(14), px(6), px(14), px(6))
          alpha = if (enabled) 1.0f else 0.4f
        }
    val col =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          layoutParams =
              LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(10)
              }
        }
    col.addView(
        TextView(ctx).apply {
          text = title
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
          typeface = DesignTokens.figtreeMedium(ctx)
          setTextColor(DesignTokens.textPrimary(ctx))
        }
    )
    col.addView(
        TextView(ctx).apply {
          text = subtitle
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          typeface = DesignTokens.figtreeRegular(ctx)
          setTextColor(DesignTokens.textSecondary(ctx))
        }
    )
    val sw =
        MaterialSwitch(ctx).apply {
          isChecked = checked
          isEnabled = enabled
          setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
    row.setOnClickListener {
      if (enabled) {
        sw.isChecked = !sw.isChecked
      }
    }
    row.addView(col)
    row.addView(sw)
    parent.addView(row)
  }

  private fun createMiniChip(
      ctx: Context,
      label: String,
      enabled: Boolean,
      onClick: () -> Unit,
  ): TextView {
    val d = ctx.resources.displayMetrics.density
    return TextView(ctx).apply {
      text = label
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = DesignTokens.figtreeMedium(ctx)
      gravity = Gravity.CENTER
      setPadding((12 * d).toInt(), (4 * d).toInt(), (12 * d).toInt(), (4 * d).toInt())
      setTextColor(
          if (enabled) DesignTokens.textPrimary(ctx) else DesignTokens.textSecondary(ctx)
      )
      alpha = if (enabled) 1f else 0.4f
      background =
          DesignTokens.pillDrawable(
              ctx,
              fillColor = DesignTokens.surfaceRaised(ctx),
              strokeColor = DesignTokens.border(ctx),
              strokeDp = 1,
          )
      isEnabled = enabled
      if (enabled) {
        MotionHelper.attachPressSpring(this)
        setOnClickListener { onClick() }
      }
    }
  }

  private fun divider(ctx: Context, heightPx: Int, marginV: Int = 0): View {
    return View(ctx).apply {
      setBackgroundColor(DesignTokens.border(ctx))
      layoutParams =
          LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx).apply {
            topMargin = marginV
            bottomMargin = marginV
          }
    }
  }
}
