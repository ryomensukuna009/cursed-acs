package com.tom.rv2ide.utils

import android.graphics.Color
import com.tom.rv2ide.git.ChangeType
import com.tom.rv2ide.git.GitManager
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lightweight Git status resolver for File Manager badges (M / A / U / !) without blocking UI.
 */
object FileTreeGitStatusHelper {

  enum class GitFileBadge(
      val code: String,
      val color: Int,
      val priority: Int,
  ) {
    CONFLICTING("!", Color.parseColor("#F85149"), 4),
    MODIFIED("M", Color.parseColor("#E5A93C"), 3),
    ADDED("A", Color.parseColor("#4EC978"), 2),
    UNTRACKED("U", Color.parseColor("#3FB950"), 1),
    DELETED("D", Color.parseColor("#F85149"), 2),
  }

  suspend fun loadStatusMap(projectRootPath: String?): Map<String, GitFileBadge> =
      withContext(Dispatchers.IO) {
        if (projectRootPath.isNullOrBlank()) return@withContext emptyMap()
        val root = File(projectRootPath)
        val gitDir = File(root, ".git")
        if (!root.exists() || !gitDir.exists()) return@withContext emptyMap()

        return@withContext try {
          val manager = GitManager(projectRootPath)
          if (!manager.openRepository()) return@withContext emptyMap()
          val changes = manager.getChangedFiles()
          val map = HashMap<String, GitFileBadge>(changes.size * 2)
          val rootCanon = runCatching { root.canonicalFile }.getOrDefault(root)

          for (change in changes) {
            val badge =
                when (change.changeType) {
                  ChangeType.CONFLICTING -> GitFileBadge.CONFLICTING
                  ChangeType.MODIFIED -> GitFileBadge.MODIFIED
                  ChangeType.ADDED -> GitFileBadge.ADDED
                  ChangeType.UNTRACKED -> GitFileBadge.UNTRACKED
                  ChangeType.DELETED -> GitFileBadge.DELETED
                }
            val targetFile = File(rootCanon, change.path)
            val absPath = runCatching { targetFile.canonicalPath }.getOrDefault(targetFile.absolutePath)
            map[absPath] = badge

            // Propagate subtle highest-priority status up ancestor directories
            var parent = targetFile.parentFile
            while (parent != null && parent.absolutePath.startsWith(rootCanon.absolutePath)) {
              val parentPath = runCatching { parent.canonicalPath }.getOrDefault(parent.absolutePath)
              val existing = map[parentPath]
              if (existing == null || badge.priority > existing.priority) {
                map[parentPath] = badge
              }
              if (parentPath == rootCanon.absolutePath) break
              parent = parent.parentFile
            }
          }
          map
        } catch (_: Throwable) {
          emptyMap()
        }
      }
}
