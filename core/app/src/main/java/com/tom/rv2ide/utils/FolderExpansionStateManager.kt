/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Persistent state manager for File Tree folder expansion across app restarts.
 */

package com.tom.rv2ide.utils

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

object FolderExpansionStateManager {

    private const val PREFS_NAME = "acs_file_tree_state"
    private const val KEY_PREFIX = "expanded_rel_paths_"
    private const val KEY_SCROLL_PREFIX = "tree_scroll_y_"
    private const val STATE_ROOT_DIR = "project_state"
    private const val TREE_STATE_FILE = "tree_state.json"

    private fun getStorageKey(projectDirPath: String): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val digest = md.digest(projectDirPath.toByteArray(Charsets.UTF_8))
            KEY_PREFIX + digest.take(12).joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            KEY_PREFIX + projectDirPath.hashCode()
        }
    }

    private fun getStateFile(context: Context, projectDirPath: String): File {
        val dir = File(File(context.applicationContext.filesDir, STATE_ROOT_DIR), getStorageKey(projectDirPath))
        if (!dir.exists()) dir.mkdirs()
        return File(dir, TREE_STATE_FILE)
    }

    private fun readJsonState(context: Context, projectDirPath: String): JSONObject? {
        return try {
            val f = getStateFile(context, projectDirPath)
            if (f.isFile && f.length() > 0L) JSONObject(f.readText(Charsets.UTF_8)) else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeJsonStateAtomic(file: File, json: JSONObject) {
        try {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {}
    }

    /**
     * Retrieves the set of expanded absolute directory paths for the project,
     * resolving relative paths against projectDirPath and pruning non-existent directories.
     */
    fun getExpandedPaths(context: Context, projectDirPath: String): MutableSet<String> {
        val projectDir = File(projectDirPath)
        if (!projectDir.exists() || !projectDir.isDirectory) return mutableSetOf()

        return try {
            val rawSet = LinkedHashSet<String>()
            val jsonObj = readJsonState(context, projectDirPath)
            if (jsonObj != null) {
                val arr = jsonObj.optJSONArray("expandedPaths")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "")
                        if (item.isNotBlank()) rawSet.add(item)
                    }
                }
            } else {
                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val key = getStorageKey(projectDirPath)
                val legacyKey = "expanded_paths_" + projectDirPath.hashCode()
                val legacySet = prefs.getStringSet(key, null)
                    ?: prefs.getStringSet(legacyKey, emptySet())
                    ?: emptySet()
                rawSet.addAll(legacySet)
            }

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

            if (jsonObj == null && validStoredRel.isNotEmpty()) {
                saveTreeState(context, projectDirPath, resolved, getScrollY(context, projectDirPath))
            }

            resolved
        } catch (_: Throwable) {
            mutableSetOf()
        }
    }

    fun getScrollY(context: Context, projectDirPath: String): Int {
        return try {
            val jsonObj = readJsonState(context, projectDirPath)
            if (jsonObj != null && jsonObj.has("scrollY")) {
                return jsonObj.optInt("scrollY", 0).coerceAtLeast(0)
            }
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getInt(KEY_SCROLL_PREFIX + getStorageKey(projectDirPath), 0).coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
    }

    fun saveExpandedPaths(context: Context, projectDirPath: String, absolutePaths: Set<String>) {
        val currentScroll = getScrollY(context, projectDirPath)
        saveTreeState(context, projectDirPath, absolutePaths, currentScroll)
    }

    /**
     * Persists expanded paths and tree scroll position per project in [filesDir].
     */
    fun saveTreeState(
        context: Context,
        projectDirPath: String,
        absolutePaths: Set<String>,
        scrollY: Int,
    ) {
        val projectDir = File(projectDirPath)
        if (!projectDir.exists() || !projectDir.isDirectory) return

        try {
            val relPaths = LinkedHashSet<String>()
            for (abs in absolutePaths) {
                val f = File(abs)
                if (f.exists() && f.isDirectory) {
                    val rel = f.relativeToOrNull(projectDir)?.path ?: f.name
                    relPaths.add(rel)
                }
            }
            val json = JSONObject().apply {
                put("version", 1)
                put("scrollY", scrollY.coerceAtLeast(0))
                put("expandedPaths", JSONArray(relPaths.toList()))
            }
            writeJsonStateAtomic(getStateFile(context, projectDirPath), json)

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putStringSet(getStorageKey(projectDirPath), relPaths)
                .putInt(KEY_SCROLL_PREFIX + getStorageKey(projectDirPath), scrollY.coerceAtLeast(0))
                .apply()
        } catch (_: Throwable) {}
    }
}
