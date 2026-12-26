package com.tom.rv2ide.actions.etc

import android.content.Context
import android.view.MenuItem
import androidx.core.content.ContextCompat
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.EditorActivityAction
import com.tom.rv2ide.fragments.sheets.EditorOverflowBottomSheet

/**
 * Toolbar 3-Dots (⋮) action that opens the categorized Pro Editor Overflow Bottom Sheet.
 */
class EditorOverflowMenuAction(context: Context, override val order: Int) : EditorActivityAction() {

  override val id: String = "ide.editor.proOverflowMenu"
  override var requiresUIThread: Boolean = true

  init {
    label = "Editor Menu"
    icon = ContextCompat.getDrawable(context, com.tom.rv2ide.resources.R.drawable.ic_more_vert)
  }

  override fun getShowAsActionFlags(data: ActionData): Int {
    return MenuItem.SHOW_AS_ACTION_ALWAYS
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    visible = true
    enabled = true
  }

  override suspend fun execAction(data: ActionData): Boolean {
    val activity = data.getActivity() ?: return false
    val existing = activity.supportFragmentManager.findFragmentByTag(EditorOverflowBottomSheet.TAG)
    if (existing == null) {
      EditorOverflowBottomSheet().show(activity.supportFragmentManager, EditorOverflowBottomSheet.TAG)
    }
    return true
  }
}
