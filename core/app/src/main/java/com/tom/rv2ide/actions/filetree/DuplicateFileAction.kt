package com.tom.rv2ide.actions.filetree

import android.content.Context
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.eventbus.events.file.FileCreationEvent
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus

/**
 * Duplicates the selected file or folder in the same parent directory with a `_copy` suffix.
 */
class DuplicateFileAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, iconRes = R.drawable.ic_duplicate) {

  override val id: String = "ide.editor.fileTree.duplicate"

  init {
    label = "Duplicate"
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    label = "Duplicate"
  }

  override suspend fun execAction(data: ActionData) {
    val activity = data.requireActivity()
    val source = data.requireFile()
    val parent = source.parentFile ?: return

    actionScope.launch {
      val dest = resolveDuplicateTarget(parent, source)
      val ok =
          withContext(Dispatchers.IO) {
            try {
              source.copyRecursively(dest, overwrite = false)
            } catch (_: Throwable) {
              false
            }
          }
      withContext(Dispatchers.Main) {
        if (ok) {
          if (dest.isFile) {
            EventBus.getDefault().post(FileCreationEvent(dest).putData(activity))
          }
          flashSuccess("Duplicated as '${dest.name}'")
          requestFileListing(parent)
        } else {
          if (dest.exists()) dest.deleteRecursively()
          flashError("Failed to duplicate '${source.name}'")
        }
      }
    }
  }

  private fun resolveDuplicateTarget(parent: File, src: File): File {
    val name = src.name
    val dotIdx = if (src.isDirectory) -1 else name.lastIndexOf('.')
    val stem = if (dotIdx > 0) name.substring(0, dotIdx) else name
    val ext = if (dotIdx > 0) name.substring(dotIdx) else ""
    var counter = 1
    while (true) {
      val suffix = if (counter == 1) "_copy" else "_copy_$counter"
      val candidate = File(parent, "$stem$suffix$ext")
      if (!candidate.exists()) return candidate
      counter++
    }
  }
}
