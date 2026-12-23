/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.actions.filetree

import android.content.Context
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.markInvisible
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.eventbus.events.file.FileCreationEvent
import com.tom.rv2ide.eventbus.events.file.FileRenameEvent
import com.tom.rv2ide.projects.FileManager
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.utils.FolderExpansionStateManager
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus

/**
 * File tree action to paste the copied/cut file or directory into the target directory.
 */
class PasteFileAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, iconRes = R.drawable.ic_paste_file) {

  override val id: String = "ide.editor.fileTree.pasteFile"

  init {
    label = "Paste"
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    if (!visible) return
    val entry = FileClipboardManager.getEntry()
    if (entry == null) {
      markInvisible()
      return
    }
    label = "Paste '${entry.file.name}'"
  }

  override suspend fun execAction(data: ActionData) {
    val context = data.requireActivity()
    val clicked = data.requireFile()
    val targetDir = if (clicked.isDirectory) clicked else clicked.parentFile ?: return

    actionScope.launch {
      val res = FileClipboardManager.pasteInto(targetDir)
      withContext(Dispatchers.Main) {
        if (!res.success) {
          flashError(res.message)
          return@withContext
        }

        val dest = res.destFile
        if (dest != null) {
          if (res.wasCut) {
            val renameEvent = FileRenameEvent(res.sourceFile, dest)
            FileManager.onFileRenamed(renameEvent)
            EventBus.getDefault().post(renameEvent.apply { putData(context) })
            val openFrag = context.getEditorForFile(res.sourceFile)
            if (openFrag != null) {
              context.closeFile(context.findIndexOfEditorByFile(openFrag.file))
              if (dest.isFile) {
                context.openFile(dest)
              }
            }
          } else {
            EventBus.getDefault().post(FileCreationEvent(dest).putData(context))
          }
        }

        flashSuccess(res.message)
        requestFileListing(targetDir)
      }
    }
  }
}
