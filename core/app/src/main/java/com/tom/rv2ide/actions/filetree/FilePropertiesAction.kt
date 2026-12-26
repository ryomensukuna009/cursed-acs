package com.tom.rv2ide.actions.filetree

import android.content.Context
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.projects.IProjectManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Displays size, permissions, relative path, and last-modified info for a file or folder.
 */
class FilePropertiesAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, iconRes = R.drawable.ic_info) {

  override val id: String = "ide.editor.fileTree.properties"

  init {
    label = "Properties"
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    label = "Properties"
  }

  override suspend fun execAction(data: ActionData) {
    val activity = data.requireActivity()
    val file = data.requireFile()
    showPropertiesDialog(activity, file)
  }

  companion object {
    fun showPropertiesDialog(context: Context, file: File) {
      val d = context.resources.displayMetrics.density
      fun px(v: Int) = (v * d).toInt()

      val projectRoot =
          try {
            val pm = IProjectManager.getInstance()
            if (pm.isProjectOpened) File(pm.projectDirPath) else null
          } catch (_: Throwable) {
            null
          }

      val relPath =
          if (projectRoot != null) {
            runCatching {
                  file.canonicalFile
                      .relativeTo(projectRoot.canonicalFile)
                      .path
                      .replace(File.separatorChar, '/')
                }
                .getOrDefault(file.name)
          } else {
            file.name
          }

      val perms = buildString {
        append(if (file.isDirectory) 'd' else '-')
        append(if (file.canRead()) 'r' else '-')
        append(if (file.canWrite()) 'w' else '-')
        append(if (file.canExecute()) 'x' else '-')
      }

      val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
      val modified = dateFmt.format(Date(file.lastModified()))

      val sizeLabel =
          if (file.isDirectory) {
            val children = file.listFiles()
            val count = children?.size ?: 0
            "$count direct item${if (count == 1) "" else "s"}"
          } else {
            val bytes = file.length()
            "${formatHumanSize(bytes)} ($bytes bytes)"
          }

      val lineCountText =
          if (file.isFile && file.length() in 1L..512_000L && isProbablyText(file)) {
            runCatching { file.bufferedReader().useLines { it.count() } }.getOrNull()?.toString()
          } else {
            null
          }

      var dialog: androidx.appcompat.app.AlertDialog? = null
      val shell = ObsidianDialogHelper.createDialogShell(context, 16)
      shell.addView(
          ObsidianDialogHelper.createHeader(
              context,
              file.name,
              if (file.isDirectory) "Directory Properties" else "File Properties",
          ) {
            dialog?.dismiss()
          }
      )

      val card =
          LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background =
                ObsidianDialogHelper.roundedSurface(
                    context,
                    ObsidianDialogHelper.BG_SURFACE,
                    ObsidianDialogHelper.STROKE_HAIRLINE,
                    8,
                    1,
                )
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = px(12) }
          }

      fun addRow(key: String, value: String, mono: Boolean = false) {
        val row =
            LinearLayout(context).apply {
              orientation = LinearLayout.VERTICAL
              setPadding(0, px(4), 0, px(4))
            }
        row.addView(
            TextView(context).apply {
              text = key
              textSize = 11f
              setTextColor(ObsidianDialogHelper.TEXT_MUTED)
            }
        )
        row.addView(
            TextView(context).apply {
              text = value
              textSize = 12.5f
              if (mono) typeface = Typeface.MONOSPACE
              setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
              setTextIsSelectable(true)
            }
        )
        card.addView(row)
      }

      addRow("Relative Path", relPath.ifBlank { "." }, mono = true)
      addRow("Full Path", file.absolutePath, mono = true)
      addRow(if (file.isDirectory) "Contents" else "Size", sizeLabel)
      if (lineCountText != null) {
        addRow("Lines", lineCountText)
      }
      addRow("Permissions", perms, mono = true)
      addRow("Last Modified", modified)

      shell.addView(card)

      val btnRow =
          LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
            layoutParams =
                LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    .apply { topMargin = px(12) }
          }
      btnRow.addView(
          ObsidianDialogHelper.createButton(context, "Close", primary = true) {
            dialog?.dismiss()
          }
      )
      shell.addView(btnRow)
      dialog = ObsidianDialogHelper.showCustomDialog(context, shell, 0.90f)
    }

    private fun formatHumanSize(bytes: Long): String {
      if (bytes < 1024L) return "$bytes B"
      val kb = bytes / 1024.0
      if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
      val mb = kb / 1024.0
      if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
      return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    private fun isProbablyText(file: File): Boolean {
      val ext = file.extension.lowercase(Locale.ROOT)
      return ext in
          setOf(
              "kt",
              "kts",
              "java",
              "xml",
              "json",
              "gradle",
              "cpp",
              "c",
              "h",
              "hpp",
              "cc",
              "js",
              "ts",
              "tsx",
              "jsx",
              "md",
              "txt",
              "properties",
              "sh",
              "py",
              "yaml",
              "yml",
              "toml",
              "pro",
              "mk",
              "cmake",
          )
    }
  }
}
