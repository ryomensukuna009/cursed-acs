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

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

enum class FileClipboardMode {
  COPY,
  CUT,
}

data class FileClipboardEntry(
    val file: File,
    val mode: FileClipboardMode,
)

data class FilePasteResult(
    val success: Boolean,
    val sourceFile: File,
    val destFile: File? = null,
    val wasCut: Boolean = false,
    val message: String,
)

/**
 * Shared in-memory clipboard for IDE File Manager Copy / Cut / Paste operations.
 */
object FileClipboardManager {

  private val _clipboardState = MutableStateFlow<FileClipboardEntry?>(null)
  val clipboardState: StateFlow<FileClipboardEntry?> = _clipboardState.asStateFlow()

  fun copy(file: File) {
    _clipboardState.value = FileClipboardEntry(file, FileClipboardMode.COPY)
  }

  fun cut(file: File) {
    _clipboardState.value = FileClipboardEntry(file, FileClipboardMode.CUT)
  }

  fun clear() {
    _clipboardState.value = null
  }

  fun getEntry(): FileClipboardEntry? {
    val entry = _clipboardState.value ?: return null
    if (!entry.file.exists()) {
      _clipboardState.value = null
      return null
    }
    return entry
  }

  fun hasEntry(): Boolean = getEntry() != null

  suspend fun pasteInto(targetDir: File): FilePasteResult =
      withContext(Dispatchers.IO) {
        val entry =
            getEntry()
                ?: return@withContext FilePasteResult(
                    success = false,
                    sourceFile = targetDir,
                    message = "Clipboard is empty",
                )

        val src = entry.file
        if (!src.exists()) {
          clear()
          return@withContext FilePasteResult(
              success = false,
              sourceFile = src,
              message = "Source '${src.name}' no longer exists",
          )
        }

        if (!targetDir.exists() || !targetDir.isDirectory) {
          return@withContext FilePasteResult(
              success = false,
              sourceFile = src,
              message = "Destination is not a valid directory",
          )
        }

        val srcCanon = runCatching { src.canonicalFile }.getOrDefault(src)
        val dirCanon = runCatching { targetDir.canonicalFile }.getOrDefault(targetDir)

        if (src.isDirectory) {
          val srcPrefix = srcCanon.path.trimEnd(File.separatorChar) + File.separator
          if (dirCanon.path == srcCanon.path || dirCanon.path.startsWith(srcPrefix)) {
            return@withContext FilePasteResult(
                success = false,
                sourceFile = src,
                message = "Cannot paste a folder into itself or its subfolder",
            )
          }
        }

        val wasCut = entry.mode == FileClipboardMode.CUT
        if (wasCut && srcCanon.parentFile?.path == dirCanon.path) {
          return@withContext FilePasteResult(
              success = false,
              sourceFile = src,
              wasCut = true,
              message = "'${src.name}' is already in this folder",
          )
        }

        val dest =
            if (wasCut) {
              val candidate = File(targetDir, src.name)
              if (candidate.exists()) {
                return@withContext FilePasteResult(
                    success = false,
                    sourceFile = src,
                    wasCut = true,
                    message = "'${src.name}' already exists in destination",
                )
              }
              candidate
            } else {
              resolveCopyDestination(targetDir, src)
            }

        return@withContext try {
          if (wasCut) {
            val moved =
                src.renameTo(dest) ||
                    run {
                      val copied = src.copyRecursively(dest, overwrite = false)
                      if (copied) src.deleteRecursively() else false
                    }
            if (!moved) {
              if (dest.exists()) dest.deleteRecursively()
              FilePasteResult(false, src, wasCut = true, message = "Failed to move '${src.name}'")
            } else {
              clear()
              FilePasteResult(
                  success = true,
                  sourceFile = src,
                  destFile = dest,
                  wasCut = true,
                  message = "Moved '${src.name}' to '${targetDir.name}'",
              )
            }
          } else {
            val copied = src.copyRecursively(dest, overwrite = false)
            if (!copied) {
              if (dest.exists()) dest.deleteRecursively()
              FilePasteResult(false, src, wasCut = false, message = "Failed to copy '${src.name}'")
            } else {
              FilePasteResult(
                  success = true,
                  sourceFile = src,
                  destFile = dest,
                  wasCut = false,
                  message = "Copied '${dest.name}' to '${targetDir.name}'",
              )
            }
          }
        } catch (t: Throwable) {
          FilePasteResult(
              success = false,
              sourceFile = src,
              wasCut = wasCut,
              message = "Paste failed: ${t.message}",
          )
        }
      }

  private fun resolveCopyDestination(targetDir: File, src: File): File {
    val direct = File(targetDir, src.name)
    if (!direct.exists()) return direct

    val name = src.name
    val dotIdx = if (src.isDirectory) -1 else name.lastIndexOf('.')
    val stem = if (dotIdx > 0) name.substring(0, dotIdx) else name
    val ext = if (dotIdx > 0) name.substring(dotIdx) else ""

    var counter = 1
    while (true) {
      val suffix = if (counter == 1) "_copy" else "_copy_$counter"
      val candidate = File(targetDir, "$stem$suffix$ext")
      if (!candidate.exists()) return candidate
      counter++
    }
  }
}
