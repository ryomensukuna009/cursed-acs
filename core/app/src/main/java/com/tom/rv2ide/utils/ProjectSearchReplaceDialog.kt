/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Dialog for safe project-wide batch search and replacement.
 */

package com.tom.rv2ide.utils

import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.projects.IProjectManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

object ProjectSearchReplaceDialog {

    fun show(activity: EditorHandlerActivity) {
        val projectDir = IProjectManager.getInstance()?.projectDir
        if (projectDir == null || !projectDir.exists()) {
            activity.flashError("No project directory open")
            return
        }

        val dialogView = LayoutInflater.from(activity).inflate(R.layout.dialog_project_replace, null)
        val etSearch = dialogView.findViewById<TextInputEditText>(R.id.etReplaceSearchQuery)
        val etReplace = dialogView.findViewById<TextInputEditText>(R.id.etReplaceTarget)
        val cbCase = dialogView.findViewById<CheckBox>(R.id.cbReplaceMatchCase)
        val cbWord = dialogView.findViewById<CheckBox>(R.id.cbReplaceWholeWord)
        val cbRegex = dialogView.findViewById<CheckBox>(R.id.cbReplaceRegex)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvReplacePreviewStatus)
        val progressBar = dialogView.findViewById<LinearProgressIndicator>(R.id.replaceProgressBar)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(dialogView)
            .setPositiveButton("Preview & Replace", null) // Overridden below
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val query = etSearch.text?.toString()?.trim().orEmpty()
                val replace = etReplace.text?.toString().orEmpty()
                if (query.isBlank()) {
                    activity.flashError("Please enter a search query")
                    return@setOnClickListener
                }

                progressBar.visibility = View.VISIBLE
                tvStatus.text = "Searching across workspace..."

                CoroutineScope(Dispatchers.Main).launch {
                    val searchResult = ProjectSearchReplaceEngine.searchProject(
                        query = query,
                        replacement = replace,
                        targetDirs = listOf(projectDir),
                        isRegex = cbRegex.isChecked,
                        isCaseSensitive = cbCase.isChecked,
                        isWholeWord = cbWord.isChecked
                    )

                    progressBar.visibility = View.GONE
                    if (searchResult.totalMatches == 0) {
                        tvStatus.text = "0 occurrences found in project"
                        activity.flashInfo("No matches found for '$query'")
                        return@launch
                    }

                    tvStatus.text = "Found ${searchResult.totalMatches} matches in ${searchResult.affectedFiles.size} files"

                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Confirm Project Replace")
                        .setMessage("Replace ${searchResult.totalMatches} occurrence(s) across ${searchResult.affectedFiles.size} file(s)?\n\nAll modified files will be backed up; if any file fails, all modifications will be safely rolled back.")
                        .setPositiveButton("Replace All") { _, _ ->
                            dialog.dismiss()
                            progressBar.visibility = View.VISIBLE
                            CoroutineScope(Dispatchers.Main).launch {
                                val txResult = ProjectSearchReplaceEngine.commitSafeBatchReplace(
                                    searchResult = searchResult,
                                    isRegex = cbRegex.isChecked,
                                    isCaseSensitive = cbCase.isChecked,
                                    isWholeWord = cbWord.isChecked
                                )
                                when (txResult) {
                                    is ReplaceTransactionResult.Success -> {
                                        activity.flashSuccess("Replaced ${txResult.totalReplacements} matches in ${txResult.modifiedFileCount} files.")
                                    }
                                    is ReplaceTransactionResult.Failure -> {
                                        activity.flashError("Replacement failed: ${txResult.error.message}. Rolled back ${txResult.rolledBackCount} files safely.")
                                    }
                                }
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
        }

        dialog.show()
    }
}
