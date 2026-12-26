package com.tom.rv2ide.actions.filetree

import android.content.Context
import com.blankj.utilcode.util.ClipboardUtils
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.utils.flashSuccess
import java.io.File

/**
 * Copies the project-relative path of the selected file or folder.
 */
class CopyRelativePathAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, iconRes = R.drawable.ic_content_copy) {

  override val id: String = "ide.editor.fileTree.copyRelativePath"

  init {
    label = "Copy Relative Path"
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    label = "Copy Relative Path"
  }

  override suspend fun execAction(data: ActionData) {
    val file = data.requireFile()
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
    ClipboardUtils.copyText("Relative Path", relPath)
    flashSuccess("Copied: $relPath")
  }
}
