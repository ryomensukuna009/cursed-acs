/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Universal Bookmarks Manager with Persistence and Navigation.
 */

package com.tom.rv2ide.utils

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class IdeBookmark(
    val id: String = UUID.randomUUID().toString(),
    val filePath: String,
    val line: Int,                  // 0-indexed line number in editor
    val previewText: String,
    val timestamp: Long = System.currentTimeMillis()
)

object BookmarkManager {

    private const val PREF_NAME = "ide_bookmarks_registry"
    private const val KEY_BOOKMARKS = "bookmarks_data"

    private val bookmarksList = mutableListOf<IdeBookmark>()
    private var isLoaded = false

    private fun loadBookmarks(context: Context) {
        if (isLoaded) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val jsonStr = prefs.getString(KEY_BOOKMARKS, null)
        if (jsonStr == null) {
            isLoaded = true
            return
        }
        try {
            val arr = JSONArray(jsonStr)
            bookmarksList.clear()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                bookmarksList.add(
                    IdeBookmark(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        filePath = obj.getString("filePath"),
                        line = obj.getInt("line"),
                        previewText = obj.optString("previewText", ""),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis())
                    )
                )
            }
            isLoaded = true
        } catch (_: Exception) {
            bookmarksList.clear()
            isLoaded = true
        }
    }

    private fun saveBookmarks(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val arr = JSONArray()
        for (b in bookmarksList) {
            val obj = JSONObject().apply {
                put("id", b.id)
                put("filePath", b.filePath)
                put("line", b.line)
                put("previewText", b.previewText)
                put("timestamp", b.timestamp)
            }
            arr.put(obj)
        }
        prefs.edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    fun toggleBookmark(activity: EditorHandlerActivity) {
        loadBookmarks(activity)
        val editor = activity.getCurrentEditor()?.editor ?: return
        val file = editor.file ?: return
        val cursor = editor.cursor ?: return
        val line = cursor.leftLine
        val lineContent = editor.text.getLine(line).toString().trim().take(80)

        val existingIndex = bookmarksList.indexOfFirst { it.filePath == file.absolutePath && it.line == line }
        if (existingIndex >= 0) {
            bookmarksList.removeAt(existingIndex)
            saveBookmarks(activity)
            activity.flashInfo("Bookmark removed at line ${line + 1}")
        } else {
            bookmarksList.add(
                IdeBookmark(
                    filePath = file.absolutePath,
                    line = line,
                    previewText = if (lineContent.isBlank()) "(Empty line)" else lineContent
                )
            )
            saveBookmarks(activity)
            activity.flashInfo("Bookmark added at line ${line + 1}")
        }
    }

    fun nextBookmark(activity: EditorHandlerActivity) {
        loadBookmarks(activity)
        if (bookmarksList.isEmpty()) {
            activity.flashInfo("No bookmarks set in project")
            return
        }

        val editor = activity.getCurrentEditor()?.editor
        val currentFile = editor?.file?.absolutePath
        val currentLine = editor?.cursor?.leftLine ?: -1

        // Look for next bookmark in current file first
        val currentFileBookmarks = bookmarksList.filter { it.filePath == currentFile }.sortedBy { it.line }
        val nextInFile = currentFileBookmarks.firstOrNull { it.line > currentLine }

        val target = nextInFile ?: bookmarksList.firstOrNull { it.filePath != currentFile } ?: currentFileBookmarks.firstOrNull()

        if (target != null) {
            navigateToBookmark(activity, target)
        }
    }

    fun previousBookmark(activity: EditorHandlerActivity) {
        loadBookmarks(activity)
        if (bookmarksList.isEmpty()) {
            activity.flashInfo("No bookmarks set in project")
            return
        }

        val editor = activity.getCurrentEditor()?.editor
        val currentFile = editor?.file?.absolutePath
        val currentLine = editor?.cursor?.leftLine ?: Int.MAX_VALUE

        val currentFileBookmarks = bookmarksList.filter { it.filePath == currentFile }.sortedBy { it.line }
        val prevInFile = currentFileBookmarks.lastOrNull { it.line < currentLine }

        val target = prevInFile ?: bookmarksList.lastOrNull { it.filePath != currentFile } ?: currentFileBookmarks.lastOrNull()

        if (target != null) {
            navigateToBookmark(activity, target)
        }
    }

    fun showBookmarksDialog(activity: EditorHandlerActivity) {
        loadBookmarks(activity)
        if (bookmarksList.isEmpty()) {
            activity.flashInfo("No bookmarks found in project")
            return
        }

        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_command_palette, null)
        val inputLayout = dialogView.findViewById<View>(R.id.paletteInputLayout)
        val chipGroup = dialogView.findViewById<View>(R.id.paletteChipGroup)
        val recyclerView = dialogView.findViewById<RecyclerView>(R.id.paletteRecyclerView)

        inputLayout.visibility = View.GONE
        chipGroup.visibility = View.GONE
        recyclerView.layoutManager = LinearLayoutManager(activity)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Project Bookmarks (${bookmarksList.size})")
            .setView(dialogView)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("Clear All") { _, _ ->
                bookmarksList.clear()
                saveBookmarks(activity)
                activity.flashInfo("All bookmarks cleared")
            }
            .create()

        recyclerView.adapter = BookmarkAdapter(bookmarksList) { bookmark ->
            dialog.dismiss()
            navigateToBookmark(activity, bookmark)
        }

        dialog.show()
        com.tom.rv2ide.ui.design.CursedDialogHelper.applyDialogWindowEffects(dialog, 0.92f)
    }

    private fun navigateToBookmark(activity: EditorHandlerActivity, bookmark: IdeBookmark) {
        val targetFile = File(bookmark.filePath)
        if (!targetFile.exists()) {
            activity.flashError("File not found: ${targetFile.name}")
            return
        }

        fun applyJump(ed: com.tom.rv2ide.editor.ui.IDEEditor) {
            val totalLines = ed.lineCount
            if (totalLines <= 0) {
                ed.setSelection(0, 0)
                return
            }
            var targetLine = bookmark.line.coerceIn(0, totalLines - 1)
            val preview = bookmark.previewText.trim()
            if (preview.isNotBlank() && preview != "(Empty line)") {
                val currentLineStr = ed.text.getLine(targetLine).toString().trim()
                if (!currentLineStr.contains(preview) && !preview.contains(currentLineStr)) {
                    // Search surrounding lines (+-50) for best match after file edit
                    for (delta in 1..50) {
                        val up = targetLine - delta
                        if (up >= 0) {
                            val upContent = ed.text.getLine(up).toString().trim()
                            if (upContent.contains(preview) || preview.contains(upContent)) {
                                targetLine = up
                                break
                            }
                        }
                        val down = targetLine + delta
                        if (down < totalLines) {
                            val downContent = ed.text.getLine(down).toString().trim()
                            if (downContent.contains(preview) || preview.contains(downContent)) {
                                targetLine = down
                                break
                            }
                        }
                    }
                }
            }

            ed.setSelection(targetLine, 0)
            activity.flashInfo("Jumped to bookmark at line ${targetLine + 1}")

            if (targetLine != bookmark.line) {
                // Update persistent bookmark position
                val idx = bookmarksList.indexOfFirst { it.id == bookmark.id }
                if (idx >= 0) {
                    bookmarksList[idx] = bookmark.copy(line = targetLine)
                    saveBookmarks(activity)
                }
            }
        }

        val currentEditor = activity.getCurrentEditor()?.editor
        if (currentEditor?.file?.absolutePath == targetFile.absolutePath) {
            applyJump(currentEditor)
        } else {
            val opened = activity.openFile(targetFile, null)
            opened?.editor?.let { ed -> applyJump(ed) }
        }
    }

    private class BookmarkAdapter(
        private val items: List<IdeBookmark>,
        private val onClick: (IdeBookmark) -> Unit
    ) : RecyclerView.Adapter<BookmarkAdapter.ViewHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_command_palette, parent, false)
            return ViewHolder(v)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            val fileName = File(item.filePath).name
            holder.title.text = "$fileName : ${item.line + 1}"
            holder.subtitle.text = item.previewText
            holder.icon.text = "BKM"
            holder.shortcut.visibility = View.VISIBLE
            holder.shortcut.text = "Line ${item.line + 1}"
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.paletteItemTitle)
            val subtitle: TextView = view.findViewById(R.id.paletteItemSubtitle)
            val icon: TextView = view.findViewById(R.id.paletteItemIcon)
            val shortcut: TextView = view.findViewById(R.id.paletteItemShortcut)
        }
    }
}
