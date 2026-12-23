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
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.utils.flashInfo

/**
 * File tree action to copy a file or directory to the internal file clipboard.
 */
class CopyFileAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, iconRes = R.drawable.ic_content_copy) {

  override val id: String = "ide.editor.fileTree.copyFile"

  init {
    label = "Copy"
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    label = "Copy"
  }

  override suspend fun execAction(data: ActionData) {
    val file = data.requireFile()
    FileClipboardManager.copy(file)
    flashInfo("Copied '${file.name}' — select destination and tap Paste")
  }
}
