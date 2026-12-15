/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Action to attach a file or directory to AI Agent context.
 */

package com.tom.rv2ide.actions.filetree

import android.content.Context
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.requireContext
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.fragments.ChatFragment

class AttachToAgentAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context) {

  override val id: String = "ide.editor.fileTree.attachToAgent"

  init {
    label = "Attach to Agent"
    icon = ContextCompat.getDrawable(context, R.drawable.ic_ai_agent)
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    label = "Attach to Agent"
    if (icon == null) {
      icon = ContextCompat.getDrawable(data.requireContext(), R.drawable.ic_ai_agent)
    }
  }

  override suspend fun execAction(data: ActionData) {
    val file = data.requireFile()
    ChatFragment.attachFileToAgent(file)
  }
}
