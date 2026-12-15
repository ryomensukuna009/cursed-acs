/*
 *  This file is part of AndroidCodeStudio (CURSED-ACS).
 *  Dialog for jumping to a specific line in the active code editor.
 */

package com.tom.rv2ide.utils

import android.text.InputType
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.tom.rv2ide.editor.ui.IDEEditor

object GoToLineDialog {

    fun show(editor: IDEEditor) {
        val context = editor.context
        val totalLines = editor.lineCount.coerceAtLeast(1)
        val currentLine = (editor.cursor.leftLine + 1).coerceAtMost(totalLines)

        val input = TextInputEditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Line (1 - $totalLines)"
            setText(currentLine.toString())
            setSelectAllOnFocus(true)
        }

        val layout = TextInputLayout(context).apply {
            addView(input)
            val padH = (20 * context.resources.displayMetrics.density).toInt()
            val padV = (8 * context.resources.displayMetrics.density).toInt()
            setPadding(padH, padV, padH, 0)
        }

        MaterialAlertDialogBuilder(context)
            .setTitle("Go to Line")
            .setView(layout)
            .setPositiveButton("Go") { dialog, _ ->
                val lineStr = input.text?.toString()?.trim()
                val target = lineStr?.toIntOrNull()
                if (target != null && target in 1..totalLines) {
                    val lineIndex = target - 1
                    TextTransformers(editor).goToLine(lineIndex)
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }
}
