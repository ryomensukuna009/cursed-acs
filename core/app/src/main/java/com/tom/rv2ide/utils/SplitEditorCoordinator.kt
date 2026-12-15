/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Split Editor Coordinator for dual-pane and switchable split groups.
 */

package com.tom.rv2ide.utils

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.ui.CodeEditorView
import java.io.File

object SplitEditorCoordinator {

    private var isSplitActive = false
    private var secondaryEditor: CodeEditorView? = null

    fun isSplit(): Boolean = isSplitActive

    fun toggleSplit(activity: EditorHandlerActivity) {
        if (isSplitActive) {
            closeSplit(activity)
        } else {
            openSplit(activity)
        }
    }

    fun openSplit(activity: EditorHandlerActivity, targetFile: File? = null) {
        val currentEditor = activity.getCurrentEditor()
        val openedFiles = activity.editorViewModel.getOpenedFiles()
        val fileToOpen = targetFile
            ?: openedFiles.firstOrNull { it.absolutePath != currentEditor?.editor?.file?.absolutePath }
            ?: currentEditor?.editor?.file

        if (fileToOpen == null || !fileToOpen.exists()) {
            activity.flashInfo("No available file to display in split pane")
            return
        }

        try {
            val splitLayout = activity.content.splitEditorLayout
            val divider = activity.content.splitDivider
            val secondaryContainer = activity.content.secondaryEditorContainer

            val isTabletOrLandscape = activity.resources.configuration.screenWidthDp >= 600 ||
                    activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

            if (isTabletOrLandscape) {
                splitLayout.orientation = LinearLayout.HORIZONTAL
                divider.layoutParams = LinearLayout.LayoutParams(1, LinearLayout.LayoutParams.MATCH_PARENT)
            } else {
                splitLayout.orientation = LinearLayout.VERTICAL
                divider.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
            }

            secondaryContainer.removeAllViews()
            val secView = CodeEditorView(activity, fileToOpen, com.tom.rv2ide.models.Range.NONE)
            secView.layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
            secondaryContainer.addView(secView)
            secondaryEditor = secView

            divider.visibility = View.VISIBLE
            secondaryContainer.visibility = View.VISIBLE
            isSplitActive = true

            val modeName = if (isTabletOrLandscape) "Side-by-side" else "Stacked"
            activity.flashInfo("Split editor enabled: ${fileToOpen.name} ($modeName)")
        } catch (e: Exception) {
            activity.flashError("Failed to open split editor: ${e.message}")
        }
    }

    fun closeSplit(activity: EditorHandlerActivity) {
        try {
            secondaryEditor?.close()
            secondaryEditor = null
            activity.content.secondaryEditorContainer.removeAllViews()
            activity.content.secondaryEditorContainer.visibility = View.GONE
            activity.content.splitDivider.visibility = View.GONE
            isSplitActive = false
            activity.flashInfo("Split editor closed")
        } catch (_: Exception) {
            isSplitActive = false
        }
    }
}
