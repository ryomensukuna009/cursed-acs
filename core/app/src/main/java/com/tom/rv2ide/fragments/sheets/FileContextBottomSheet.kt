package com.tom.rv2ide.fragments.sheets

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.ActionItem.Location.EDITOR_FILE_TREE
import com.tom.rv2ide.actions.ActionsRegistry
import com.tom.rv2ide.actions.filetree.FileClipboardManager
import com.tom.rv2ide.actions.filetree.FilePropertiesAction
import com.tom.rv2ide.actions.internal.DefaultActionsRegistry
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.eventbus.events.filetree.FileClickEvent
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R as ResR
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.FileIconManager
import com.unnamed.b.atv.model.TreeNode
import java.io.File
import org.greenrobot.eventbus.EventBus

/**
 * Unified Dual-Theme Bottom Sheet (28dp top corners, drag handle, Lucide icons)
 * for File Manager item actions.
 */
class FileContextBottomSheet : BottomSheetDialogFragment() {

  private var targetFile: File? = null
  private var targetNode: TreeNode? = null
  private var onToggleFolder: ((TreeNode, File) -> Unit)? = null

  fun configure(
      file: File,
      node: TreeNode?,
      onToggleFolder: ((TreeNode, File) -> Unit)? = null,
  ) {
    this.targetFile = file
    this.targetNode = node
    this.onToggleFolder = onToggleFolder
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
    val file =
        targetFile
            ?: run {
              dismissAllowingStateLoss()
              return View(ctx)
            }

    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    val root =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(0, px(8), 0, px(16))
          background = DesignTokens.topRoundedSheet(ctx)
        }

    root.addView(CursedDialogHelper.createDragHandle(ctx))

    // Header: Icon + Filename + Relative Path
    val header =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding(px(16), px(4), px(16), px(12))
        }

    val iconSpec = FileIconManager.getIconSpec(file, targetNode?.isExpanded == true)
    header.addView(
        ImageView(ctx).apply {
          setImageResource(iconSpec.iconRes)
          imageTintList = ColorStateList.valueOf(iconSpec.tintColor)
          layoutParams = LinearLayout.LayoutParams(px(22), px(22)).apply { marginEnd = px(12) }
        }
    )

    val titleCol =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.VERTICAL
          layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    titleCol.addView(
        TextView(ctx).apply {
          text = file.name.ifBlank { file.absolutePath }
          textSize = 16f
          typeface = DesignTokens.soraMedium(ctx)
          setTextColor(DesignTokens.textPrimary(ctx))
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.MIDDLE
        }
    )
    titleCol.addView(
        TextView(ctx).apply {
          text = computeRelativePath(file)
          textSize = 12f
          typeface = DesignTokens.figtreeRegular(ctx)
          setTextColor(DesignTokens.textSecondary(ctx))
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.START
        }
    )
    header.addView(titleCol)
    root.addView(header)
    root.addView(createDivider(ctx, px(1)))

    val scroll =
        NestedScrollView(ctx).apply {
          layoutParams =
              LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
        }
    val list = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(px(8), px(6), px(8), px(4))
    }

    val projectDir =
        try {
          val pm = IProjectManager.getInstance()
          if (pm.isProjectOpened) File(pm.projectDirPath) else null
        } catch (_: Throwable) {
          null
        }
    val isProjectRoot =
        projectDir != null &&
            runCatching { file.canonicalPath == projectDir.canonicalPath }.getOrDefault(false)

    val accent = DesignTokens.accent(ctx)
    val info = DesignTokens.info(ctx)
    val textPrimary = DesignTokens.textPrimary(ctx)
    val textSecondary = DesignTokens.textSecondary(ctx)
    val error = DesignTokens.error(ctx)

    if (file.isFile) {
      addActionRow(list, ctx, ResR.drawable.ic_lucide_file_code_2, "Open File", accent, textPrimary) {
        dismiss()
        val ev = FileClickEvent(file)
        ev.put(Context::class.java, ctx)
        EventBus.getDefault().post(ev)
      }
    } else if (file.isDirectory && targetNode != null) {
      val expanded = targetNode!!.isExpanded
      addActionRow(
          list,
          ctx,
          if (expanded) ResR.drawable.ic_lucide_folder else ResR.drawable.ic_lucide_folder_open,
          if (expanded) "Collapse Folder" else "Expand Folder",
          textSecondary,
          textPrimary,
      ) {
        dismiss()
        onToggleFolder?.invoke(targetNode!!, file)
      }
    }

    if (file.isDirectory) {
      addActionRow(
          list,
          ctx,
          ResR.drawable.ic_lucide_file_plus,
          "New File Inside",
          accent,
          textPrimary,
      ) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.newFile", file)
      }
      addActionRow(
          list,
          ctx,
          ResR.drawable.ic_lucide_folder_plus,
          "New Folder Inside",
          info,
          textPrimary,
      ) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.newFolder", file)
      }
    }

    list.addView(createDivider(ctx, px(1), marginV = px(4)))

    if (!isProjectRoot) {
      addActionRow(list, ctx, ResR.drawable.ic_lucide_pencil, "Rename", textSecondary, textPrimary) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.rename", file)
      }
      addActionRow(list, ctx, ResR.drawable.ic_lucide_files, "Duplicate", textSecondary, textPrimary) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.duplicate", file)
      }
      addActionRow(list, ctx, ResR.drawable.ic_lucide_scissors, "Cut", textSecondary, textPrimary) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.cutFile", file)
      }
    }

    addActionRow(list, ctx, ResR.drawable.ic_lucide_copy, "Copy", textSecondary, textPrimary) {
      dismiss()
      dispatchRegistryAction("ide.editor.fileTree.copyFile", file)
    }

    val clipEntry = FileClipboardManager.getEntry()
    if (clipEntry != null) {
      addActionRow(
          list,
          ctx,
          ResR.drawable.ic_lucide_files,
          "Paste '${clipEntry.file.name}'",
          accent,
          textPrimary,
      ) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.pasteFile", file)
      }
    }

    list.addView(createDivider(ctx, px(1), marginV = px(4)))

    addActionRow(list, ctx, ResR.drawable.ic_lucide_copy, "Copy Path", textSecondary, textPrimary) {
      dismiss()
      dispatchRegistryAction("ide.editor.fileTree.copyPath", file)
    }
    addActionRow(
        list,
        ctx,
        ResR.drawable.ic_lucide_copy,
        "Copy Relative Path",
        textSecondary,
        textPrimary,
    ) {
      dismiss()
      dispatchRegistryAction("ide.editor.fileTree.copyRelativePath", file)
    }
    addActionRow(
        list,
        ctx,
        ResR.drawable.ic_lucide_sparkles,
        "Attach to AI Agent",
        accent,
        textPrimary,
    ) {
      dismiss()
      dispatchRegistryAction("ide.editor.fileTree.attachToAgent", file)
    }
    if (file.isFile) {
      addActionRow(
          list,
          ctx,
          ResR.drawable.ic_lucide_external_link,
          "Open With...",
          textSecondary,
          textPrimary,
      ) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.openWith", file)
      }
    }
    addActionRow(list, ctx, ResR.drawable.ic_lucide_info, "File Properties", textSecondary, textPrimary) {
      dismiss()
      val host = activity ?: ctx
      FilePropertiesAction.showPropertiesDialog(host, file)
    }

    if (!isProjectRoot) {
      list.addView(createDivider(ctx, px(1), marginV = px(4)))
      addActionRow(list, ctx, ResR.drawable.ic_lucide_trash_2, "Delete", error, error) {
        dismiss()
        dispatchRegistryAction("ide.editor.fileTree.delete", file)
      }
    }

    scroll.addView(list)
    root.addView(scroll)
    return root
  }

  private fun dispatchRegistryAction(actionId: String, file: File) {
    val host = activity as? EditorHandlerActivity ?: return
    val registry = ActionsRegistry.getInstance() as? DefaultActionsRegistry ?: return
    val action = registry.findAction(EDITOR_FILE_TREE, actionId) ?: return
    val data =
        ActionData().apply {
          put(Context::class.java, host)
          put(File::class.java, file)
          put(TreeNode::class.java, targetNode)
        }
    action.prepare(data)
    if (action.enabled && action.visible) {
      registry.executeAction(action, data)
    }
  }

  private fun computeRelativePath(file: File): String {
    val root =
        try {
          val pm = IProjectManager.getInstance()
          if (pm.isProjectOpened) File(pm.projectDirPath) else null
        } catch (_: Throwable) {
          null
        } ?: return file.absolutePath
    return runCatching {
          val rel =
              file.canonicalFile
                  .relativeTo(root.canonicalFile)
                  .path
                  .replace(File.separatorChar, '/')
          if (rel.isBlank()) root.name else rel
        }
        .getOrDefault(file.absolutePath)
  }

  private fun addActionRow(
      parent: LinearLayout,
      ctx: Context,
      @DrawableRes iconRes: Int,
      title: String,
      @ColorInt iconTint: Int,
      @ColorInt textColor: Int,
      onClick: () -> Unit,
  ) {
    val d = ctx.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val row =
        LinearLayout(ctx).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          minimumHeight = px(48)
          setPadding(px(14), px(8), px(14), px(8))
          isClickable = true
          isFocusable = true
          val outVal = android.util.TypedValue()
          if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
            setBackgroundResource(outVal.resourceId)
          }
          setOnClickListener { onClick() }
        }
    MotionHelper.attachPressSpring(row)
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
          textSize = 14.5f
          typeface = DesignTokens.figtreeMedium(ctx)
          setTextColor(textColor)
          layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
    )
    parent.addView(row)
  }

  private fun createDivider(ctx: Context, heightPx: Int, marginV: Int = 0): View {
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
