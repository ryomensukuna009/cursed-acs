/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 */

package com.tom.rv2ide.actions.editor

import android.content.Context
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.BaseEditorAction
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.fragments.ChatFragment
import com.tom.rv2ide.problems.ProjectProblemRegistry
import java.io.File

/**
 * Base action for AI shortcuts shown in the editor text selection popup.
 */
abstract class BaseSelectionAiAction(context: Context) : BaseEditorAction() {

  init {
    icon = ContextCompat.getDrawable(context, R.drawable.ic_ai_agent)?.mutate()?.let {
      tintDrawable(context, it)
    }
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    if (!visible) return
    val editor = getEditor(data)
    val hasSelection = editor?.cursor?.isSelected == true
    visible = hasSelection
    enabled = hasSelection
  }

  protected data class SelectionSnippet(
      val relativePath: String,
      val rangeTag: String,
      val ext: String,
      val code: String
  )

  protected fun extractSelectionSnippet(data: ActionData): SelectionSnippet? {
    val editor = getEditor(data) ?: return null
    val cursor = editor.cursor
    if (!cursor.isSelected) return null
    val rawSelected = editor.text.subSequence(cursor.left, cursor.right).toString()
    if (rawSelected.isBlank()) return null

    val startLine = cursor.leftLine + 1
    val endLine = (cursor.rightLine + 1).coerceAtLeast(startLine)
    val rangeTag = if (startLine == endLine) "#L$startLine" else "#L$startLine-$endLine"

    val file = editor.file
    val projectRoot: File? = try {
      ProjectProblemRegistry.getInstance().getProjectRoot()
          ?: SharedBuildOrchestrator.getActiveProjectDir()
    } catch (_: Throwable) {
      null
    }
    val relPath = when {
      file != null && projectRoot != null -> {
        try {
          file.relativeTo(projectRoot).path.replace('\\', '/')
        } catch (_: Throwable) {
          file.name
        }
      }
      file != null -> file.name
      else -> "current_file"
    }
    val ext = file?.extension?.ifBlank { "txt" } ?: "txt"
    val bounded = if (rawSelected.length > 4000) {
      rawSelected.take(4000) + "\n...[truncated]"
    } else {
      rawSelected
    }
    return SelectionSnippet(
        relativePath = relPath,
        rangeTag = rangeTag,
        ext = ext,
        code = bounded
    )
  }
}

class AskAiSelectionAction(context: Context, override val order: Int) :
    BaseSelectionAiAction(context) {

  override val id: String = "ide.editor.code.text.askAi"

  init {
    label = "Ask AI"
  }

  override suspend fun execAction(data: ActionData): Boolean {
    val snippet = extractSelectionSnippet(data) ?: return false
    val prefill = "Regarding `${snippet.relativePath}${snippet.rangeTag}`:\n```${snippet.ext}\n${snippet.code}\n```\n\n"
    ChatFragment.prefillComposer(prefill)
    return true
  }
}

class ExplainSelectionAction(context: Context, override val order: Int) :
    BaseSelectionAiAction(context) {

  override val id: String = "ide.editor.code.text.explainAi"

  init {
    label = "Explain"
  }

  override suspend fun execAction(data: ActionData): Boolean {
    val snippet = extractSelectionSnippet(data) ?: return false
    val prompt = "Explain `${snippet.relativePath}${snippet.rangeTag}` concisely without modifying any files:\n```${snippet.ext}\n${snippet.code}\n```"
    ChatFragment.requestAiFix(prompt)
    return true
  }
}

class FixWithAiSelectionAction(context: Context, override val order: Int) :
    BaseSelectionAiAction(context) {

  override val id: String = "ide.editor.code.text.fixAi"

  init {
    label = "Fix with AI"
  }

  override suspend fun execAction(data: ActionData): Boolean {
    val snippet = extractSelectionSnippet(data) ?: return false
    val prompt = "Inspect and fix any bugs or errors in `${snippet.relativePath}${snippet.rangeTag}`:\n```${snippet.ext}\n${snippet.code}\n```"
    ChatFragment.requestAiFix(prompt)
    return true
  }
}
