/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Persistent state manager for File Tree folder expansion across app restarts.
 */

package com.tom.rv2ide.utils

import android.content.Context
import java.io.File
import java.security.MessageDigest

object FolderExpansionStateManager {

    private const val PREFS_NAME = "acs_file_tree_state"
    private const val KEY_PREFIX = "expanded_rel_paths_"

    private fun getStorageKey(projectDirPath: String): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(projectDirPath.toByteArray(Charsets.UTF_8))
            KEY_PREFIX + digest.take(12).joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            KEY_PREFIX + projectDirPath.hashCode()
        }
    }

    /**
     * Retrieves the set of expanded absolute directory paths for the project,
     * resolving relative paths against projectDirPath and pruning non-existent directories.
     */
    fun getExpandedPaths(context: Context, projectDirPath: String): MutableSet<String> {
        val projectDir = File(projectDirPath)
        if (!projectDir.exists() || !projectDir.isDirectory) return mutableSetOf()

        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val key = getStorageKey(projectDirPath)
            val legacyKey = "expanded_paths_" + projectDirPath.hashCode()

            val rawSet = prefs.getStringSet(key, null)
                ?: prefs.getStringSet(legacyKey, emptySet())
                ?: emptySet()

            val resolved = mutableSetOf<String>()
            val validStoredRel = mutableSetOf<String>()

            for (p in rawSet) {
                val f = if (File(p).isAbsolute) File(p) else File(projectDir, p)
                if (f.exists() && f.isDirectory) {
                    resolved.add(f.absolutePath)
                    val rel = f.relativeToOrNull(projectDir)?.path ?: f.name
                    validStoredRel.add(rel)
                }
            }

            // Prune stale paths in prefs if any were removed
            if (rawSet.isNotEmpty() && validStoredRel.size != rawSet.size) {
                prefs.edit().putStringSet(key, validStoredRel).apply()
            }

            resolved
        } catch (_: Throwable) {
            mutableSetOf()
        }
    }

    /**
     * Persists expanded paths as project-relative paths, automatically pruning non-existent folders.
     */
    fun saveExpandedPaths(context: Context, projectDirPath: String, absolutePaths: Set<String>) {
        val projectDir = File(projectDirPath)
        if (!projectDir.exists() || !projectDir.isDirectory) return

        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val key = getStorageKey(projectDirPath)

            val relPaths = HashSet<String>()
            for (abs in absolutePaths) {
                val f = File(abs)
                if (f.exists() && f.isDirectory) {
                    val rel = f.relativeToOrNull(projectDir)?.path ?: f.name
                    relPaths.add(rel)
                }
            }
            prefs.edit().putStringSet(key, relPaths).apply()
        } catch (_: Throwable) {}
    }
}
