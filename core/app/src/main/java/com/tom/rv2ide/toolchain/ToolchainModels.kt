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

package com.tom.rv2ide.toolchain

import java.io.File
import java.util.Locale

enum class ToolchainKind(val displayName: String, val supportsActiveSelection: Boolean) {
  GRADLE("Gradle", true),
  JDK("JDK", true),
  ONLINE_NDK("Online NDK", true),
  SDK_PLATFORM("SDK Platform", false),
  SDK_BUILD_TOOLS("Build-Tools", false),
  CMAKE("CMake", false),
}

data class InstalledToolchainVersion(
    val kind: ToolchainKind,
    val version: String,
    val installDir: File,
    val sizeBytes: Long,
    val isActive: Boolean,
    val detail: String? = null,
    val isValid: Boolean = true,
)

data class ToolchainCatalogEntry(
    val version: String,
    val label: String,
    val isInstalled: Boolean,
    val isRecommended: Boolean = false,
)

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val percentage: Int,
    val phase: String,
)

data class ToolchainActionResult(
    val success: Boolean,
    val version: String,
    val installDir: File? = null,
    val message: String,
    val cancelled: Boolean = false,
)

object ToolchainFormatters {
  fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val group = (Math.log10(bytes.toDouble()) / Math.log10(1024.0))
        .toInt()
        .coerceIn(0, units.lastIndex)
    val value = bytes / Math.pow(1024.0, group.toDouble())
    return if (group >= 2) {
      String.format(Locale.US, "%.1f %s", value, units[group])
    } else {
      String.format(Locale.US, "%.0f %s", value, units[group])
    }
  }

  fun formatProgressLine(progress: DownloadProgress): String {
    val downloaded = formatBytes(progress.bytesDownloaded)
    return if (progress.totalBytes > 0L) {
      val total = formatBytes(progress.totalBytes)
      "${progress.phase}: $downloaded / $total (${progress.percentage}%)"
    } else {
      "${progress.phase}: $downloaded"
    }
  }

  fun compareVersions(v1: String, v2: String): Int {
    val p1 = v1.replace(Regex("[^0-9.]"), ".").split('.').filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: 0 }
    val p2 = v2.replace(Regex("[^0-9.]"), ".").split('.').filter { it.isNotEmpty() }.map { it.toIntOrNull() ?: 0 }
    val maxLen = maxOf(p1.size, p2.size)
    for (i in 0 until maxLen) {
      val a = p1.getOrElse(i) { 0 }
      val b = p2.getOrElse(i) { 0 }
      if (a != b) return a.compareTo(b)
    }
    return v1.compareTo(v2)
  }
}
