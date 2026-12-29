/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.utils

import android.content.Context
import com.tom.rv2ide.artificial.chat.ConversationSessionManager
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.problems.ProjectProblemRegistry
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.templates.preferences.WizardPreferences
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Path & name safety helper for projects containing spaces, brackets, symbols, or emojis.
 *
 * Layer 1 (Native support first): Creates transparent clean ASCII symlinks in
 * `~/.acs/safe_links/<sha256_prefix>` -> `<real_project_dir>` for `ndk-build` / GNU `make` / CMake
 * without altering the user's real directory name.
 *
 * Layer 2 (Fallback sanitizer): Only when external Gradle/OS tooling explicitly rejects
 * `rootProject.name` or the physical directory path, safely sanitizes `rootProject.name` in
 * `settings.gradle(.kts)` or renames the folder + migrates chats & editor tabs on [Dispatchers.IO].
 */
object ProjectPathSanitizer {

  private const val SAFE_LINKS_REL = ".acs/safe_links"

  data class FolderRenameMigrationResult(
      val success: Boolean,
      val oldDir: File,
      val newDir: File,
      val message: String,
  )

  fun shellSingleQuote(raw: String): String = "'" + raw.replace("'", "'\"'\"'") + "'"

  /**
   * Returns true when [path] contains spaces, shell/make metacharacters, or non-ASCII / emoji
   * characters that commonly break `ndk-build`, GNU `make`, or CMake command lines.
   */
  fun needsNativeSafeSymlink(file: File): Boolean = needsNativeSafeSymlink(file.absolutePath)

  fun needsNativeSafeSymlink(path: String): Boolean {
    return path.any { ch ->
      ch.isWhitespace() ||
          ch in "()@[]{}'\"$;*?&|<>`!\\:#" ||
          ch.code < 0x20 ||
          ch.code > 0x7E
    }
  }

  fun getSafeLinksBaseDir(): File {
    val home =
        runCatching { Environment.HOME }.getOrNull()
            ?: File("/data/user/0/com.tom.rv2ide/files/home")
    return File(home, SAFE_LINKS_REL)
  }

  /**
   * Returns a clean ASCII symlink path pointing to [realProjectDir] inside `~/.acs/safe_links/`,
   * creating/updating it atomically on internal ext4/f2fs storage.
   * Must be invoked on [Dispatchers.IO].
   */
  fun getOrCreateSafeSymlink(realProjectDir: File): File {
    if (!needsNativeSafeSymlink(realProjectDir.absolutePath)) {
      return realProjectDir
    }
    return runCatching {
      val canonicalTarget = runCatching { realProjectDir.canonicalFile }.getOrDefault(realProjectDir)
      val baseDir = getSafeLinksBaseDir()
      if (!baseDir.exists()) baseDir.mkdirs()

      val hashPrefix = sha256Prefix16(canonicalTarget.absolutePath)
      val linkFile = File(baseDir, "p_$hashPrefix")
      val linkPath = linkFile.toPath()
      val targetPath = canonicalTarget.toPath()

      if (Files.isSymbolicLink(linkPath)) {
        val currentTarget = runCatching { Files.readSymbolicLink(linkPath) }.getOrNull()
        if (currentTarget == targetPath) {
          return@runCatching linkFile
        }
        Files.deleteIfExists(linkPath)
      } else if (linkFile.exists()) {
        linkFile.deleteRecursively()
      }

      try {
        Files.createSymbolicLink(linkPath, targetPath)
        if (linkFile.exists()) return@runCatching linkFile
      } catch (_: Throwable) {
        // Fallback: `ln -sfn` on Android/Termux
        val lnProc =
            ProcessBuilder("ln", "-sfn", canonicalTarget.absolutePath, linkFile.absolutePath)
                .redirectErrorStream(true)
                .start()
        lnProc.waitFor()
        if (linkFile.exists()) return@runCatching linkFile
      }
      realProjectDir
    }.getOrDefault(realProjectDir)
  }

  /**
   * Returns true if Gradle Tooling API or build tasks explicitly rejected `rootProject.name` or
   * the project folder path because of special characters / emojis / spaces.
   */
  fun hasPathOrRootNameRejectionError(errorOutput: String): Boolean {
    if (errorOutput.isBlank()) return false
    val lower = errorOutput.lowercase(Locale.ROOT)
    val explicitNameRejection =
        (lower.contains("rootproject.name") ||
            lower.contains("project name") ||
            lower.contains("the project name") ||
            lower.contains("path '") ||
            lower.contains("directory '")) &&
            (lower.contains("must not contain") ||
                lower.contains("cannot contain") ||
                lower.contains("illegal character") ||
                lower.contains("invalid character") ||
                lower.contains("prohibited") ||
                lower.contains("unsupported character"))
    val makeOrShellPathRejection =
        (lower.contains("ndk_project_path") ||
            lower.contains("app_build_script") ||
            lower.contains("cmake")) &&
            (lower.contains("unterminated quoted string") ||
                lower.contains("syntax error:") ||
                lower.contains("no rule to make target") ||
                lower.contains("unexpected '('") ||
                lower.contains("non-ascii"))
    return explicitNameRejection || makeOrShellPathRejection
  }

  fun sanitizeAsciiIdentifier(raw: String, fallback: String = "AndroidProject"): String {
    val sb = StringBuilder()
    for (ch in raw) {
      when {
        ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '_' || ch == '-' -> sb.append(ch)
        ch.isWhitespace() -> sb.append('_')
        else -> sb.append('_')
      }
    }
    val collapsed =
        sb.toString()
            .replace(Regex("""_+"""), "_")
            .trim('_', '-')
    return if (collapsed.isBlank()) fallback else collapsed.take(64)
  }

  fun isRootProjectNameUnsafe(name: String): Boolean {
    return name.any { ch ->
      ch.code < 0x20 || ch.code > 0x7E || ch in "/\\:\"?*|<>$`[]{}"
    }
  }

  /**
   * Sanitizes `rootProject.name` inside `settings.gradle` / `settings.gradle.kts` when Gradle
   * explicitly rejects special characters or emojis in it.
   */
  fun sanitizeRootProjectNameInSettings(
      projectRoot: File,
      backupCallback: ((File) -> Unit)? = null,
  ): Boolean {
    for (name in listOf("settings.gradle.kts", "settings.gradle")) {
      val file = File(projectRoot, name)
      if (!file.isFile) continue
      val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
      val rx = Regex("""(rootProject\.name\s*=\s*["'])([^"'\r\n]+)(["'])""")
      val match = rx.find(text) ?: continue
      val currentName = match.groupValues[2]
      val safeName = sanitizeAsciiIdentifier(currentName)
      if (safeName == currentName) continue
      backupCallback?.invoke(file)
      val updated = rx.replaceFirst(text, "${match.groupValues[1]}$safeName${match.groupValues[3]}")
      if (updated != text) {
        file.writeText(updated, Charsets.UTF_8)
        return true
      }
    }
    return false
  }

  /**
   * Safely renames [projectDir] on disk to a clean ASCII folder name, migrating `.acs/chats/`,
   * open editor tabs cache, recent projects, and active project pointers on [Dispatchers.IO].
   */
  suspend fun sanitizeAndRenameProjectFolder(
      context: Context,
      projectDir: File,
  ): FolderRenameMigrationResult =
      withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext ?: context
        if (!projectDir.exists() || !projectDir.isDirectory) {
          return@withContext FolderRenameMigrationResult(
              false,
              projectDir,
              projectDir,
              "Project directory does not exist.",
          )
        }
        val parent =
            projectDir.parentFile
                ?: return@withContext FolderRenameMigrationResult(
                    false,
                    projectDir,
                    projectDir,
                    "Cannot resolve parent directory.",
                )

        val baseSanitized = sanitizeAsciiIdentifier(projectDir.name)
        if (baseSanitized == projectDir.name) {
          return@withContext FolderRenameMigrationResult(
              false,
              projectDir,
              projectDir,
              "Project folder name '${projectDir.name}' is already clean ASCII.",
          )
        }

        var targetDir = File(parent, baseSanitized)
        var suffix = 2
        while (targetDir.exists()) {
          targetDir = File(parent, "${baseSanitized}_$suffix")
          suffix++
        }

        val oldAbsPath = projectDir.absolutePath
        val oldCanonPath = runCatching { projectDir.canonicalPath }.getOrDefault(oldAbsPath)

        // Stop OpenCode daemon that may hold cwd open inside projectDir
        runCatching { OpenCodeEngineManager.getInstance(appCtx).stopDaemon() }

        val moved =
            try {
              Files.move(projectDir.toPath(), targetDir.toPath())
              true
            } catch (_: Throwable) {
              projectDir.renameTo(targetDir) ||
                  runCatching {
                    projectDir.copyRecursively(targetDir, overwrite = true)
                    projectDir.deleteRecursively()
                    true
                  }.getOrDefault(false)
            }

        if (!moved || !targetDir.isDirectory) {
          return@withContext FolderRenameMigrationResult(
              false,
              projectDir,
              projectDir,
              "Failed to rename '${projectDir.name}' to '${targetDir.name}'.",
          )
        }

        val newAbsPath = targetDir.absolutePath
        val newCanonPath = runCatching { targetDir.canonicalPath }.getOrDefault(newAbsPath)

        // 1. Update .acs/chats/*.json projectPath entries inside the moved folder
        migrateAcsChatsInsideFolder(targetDir, oldAbsPath, oldCanonPath, newCanonPath)

        // 2. Migrate open editor tabs cache from old path hash to new path hash
        migrateOpenedTabsCache(appCtx, oldAbsPath, oldCanonPath, newAbsPath, newCanonPath)

        // 3. Update recent projects, lastOpenedProject, ProblemRegistry, SharedBuildOrchestrator, ProjectManagerImpl
        runCatching {
          WizardPreferences.removeRecentProject(appCtx, oldAbsPath)
          WizardPreferences.removeRecentProject(appCtx, oldCanonPath)
          WizardPreferences.addRecentProject(appCtx, newCanonPath)
        }
        runCatching {
          val last = GeneralPreferences.lastOpenedProject
          if (last == oldAbsPath || last == oldCanonPath) {
            GeneralPreferences.lastOpenedProject = newCanonPath
          }
        }
        runCatching { ProjectProblemRegistry.getInstance().setProjectRoot(targetDir) }
        runCatching { SharedBuildOrchestrator.setActiveProjectDir(targetDir) }
        runCatching { IProjectManager.getInstance().openProject(targetDir) }
        runCatching { ConversationSessionManager.getInstance(appCtx).setActiveProjectPath(newCanonPath) }

        // Also ensure rootProject.name is ASCII-clean inside settings.gradle(.kts)
        sanitizeRootProjectNameInSettings(targetDir)

        FolderRenameMigrationResult(
            success = true,
            oldDir = projectDir,
            newDir = targetDir,
            message = "Renamed '${projectDir.name}' -> '${targetDir.name}' and migrated chats & tabs.",
        )
      }

  private fun migrateAcsChatsInsideFolder(
      newDir: File,
      oldAbsPath: String,
      oldCanonPath: String,
      newCanonPath: String,
  ) {
    val chatsDir = File(newDir, ".acs/chats")
    if (!chatsDir.isDirectory) return
    chatsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != "active_session.json" }
        ?.forEach { chatFile ->
          runCatching {
            val raw = chatFile.readText(Charsets.UTF_8)
            val obj = JSONObject(raw)
            val curProj = obj.optString("projectPath", "")
            if (curProj.isBlank() || curProj == oldAbsPath || curProj == oldCanonPath) {
              obj.put("projectPath", newCanonPath)
              chatFile.writeText(obj.toString(), Charsets.UTF_8)
            }
          }
        }
  }

  private fun migrateOpenedTabsCache(
      context: Context,
      oldAbsPath: String,
      oldCanonPath: String,
      newAbsPath: String,
      newCanonPath: String,
  ) {
    val appFilesDir = context.filesDir ?: return
    val oldPaths = listOf(oldAbsPath, oldCanonPath).distinct()
    val newHash = sha256Prefix24(newCanonPath)
    val newTabsFile = File(appFilesDir, "project_state/tabs_$newHash/openedFiles.json")
    for (oldP in oldPaths) {
      val oldHash = sha256Prefix24(oldP)
      val oldTabsFile = File(appFilesDir, "project_state/tabs_$oldHash/openedFiles.json")
      if (!oldTabsFile.isFile) continue
      runCatching {
        val raw = oldTabsFile.readText(Charsets.UTF_8)
        val obj = JSONObject(raw)
        val filesArr = obj.optJSONArray("files")
        if (filesArr != null) {
          val updatedArr = JSONArray()
          for (i in 0 until filesArr.length()) {
            val item = filesArr.opt(i)
            if (item is JSONObject) {
              val p = item.optString("file", item.optString("path", ""))
              val key = if (item.has("file")) "file" else "path"
              if (p.startsWith(oldP)) {
                item.put(key, newCanonPath + p.removePrefix(oldP))
              }
              updatedArr.put(item)
            } else if (item is String) {
              updatedArr.put(
                  if (item.startsWith(oldP)) newCanonPath + item.removePrefix(oldP) else item
              )
            }
          }
          obj.put("files", updatedArr)
        } else {
          // Plain string replace fallback if structure differs
          val replaced =
              raw.replace(oldAbsPath, newAbsPath).replace(oldCanonPath, newCanonPath)
          newTabsFile.parentFile?.mkdirs()
          newTabsFile.writeText(replaced, Charsets.UTF_8)
          oldTabsFile.delete()
          return
        }
        newTabsFile.parentFile?.mkdirs()
        newTabsFile.writeText(obj.toString(), Charsets.UTF_8)
        oldTabsFile.delete()
      }
      break
    }
  }

  private fun sha256Prefix16(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.take(8).joinToString("") { "%02x".format(it) }
  }

  private fun sha256Prefix24(input: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return digest.take(12).joinToString("") { "%02x".format(it) }
  }
}
