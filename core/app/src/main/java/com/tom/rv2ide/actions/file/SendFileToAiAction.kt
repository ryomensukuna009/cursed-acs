/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 */

package com.tom.rv2ide.actions.file

import android.content.Context
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.fragments.ChatFragment

/**
 * Attaches the currently active editor tab file directly as an @file context chip in AI Chat.
 */
class SendFileToAiAction(context: Context, override val order: Int) : FileTabAction() {

  override val id: String = "ide.editor.fileTab.sendToAi"

  init {
    label = "Send File to AI"
    icon = ContextCompat.getDrawable(context, R.drawable.ic_ai_agent)
  }

  override fun EditorHandlerActivity.doAction(data: ActionData): Boolean {
    val currentFile = getCurrentEditor()?.file ?: return false
    ChatFragment.attachFileToAgent(currentFile)
    return true
  }
}
