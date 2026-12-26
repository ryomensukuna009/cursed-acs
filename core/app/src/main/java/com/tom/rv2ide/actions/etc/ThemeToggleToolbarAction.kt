package com.tom.rv2ide.actions.etc

import android.content.Context
import android.view.MenuItem
import androidx.core.content.ContextCompat
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.EditorActivityAction
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.ui.design.ThemePreferenceManager

/**
 * Toolbar action providing a live Light <-> Dark theme toggle directly in the Editor Top Bar.
 */
class ThemeToggleToolbarAction(context: Context, override val order: Int) : EditorActivityAction() {

  override val id: String = "ide.editor.theme.toggle"
  override var requiresUIThread: Boolean = true

  private val ctx = context

  init {
    refreshIcon()
  }

  private fun refreshIcon() {
    val isDark = ThemePreferenceManager.isDarkActive(ctx)
    label = if (isDark) "Switch to Light Theme" else "Switch to Dark Theme"
    icon =
        ContextCompat.getDrawable(
            ctx,
            if (isDark) R.drawable.ic_lucide_sun else R.drawable.ic_lucide_moon,
        )
  }

  override fun prepare(data: ActionData) {
    super.prepare(data)
    refreshIcon()
    visible = true
    enabled = true
  }

  override fun getShowAsActionFlags(data: ActionData): Int = MenuItem.SHOW_AS_ACTION_ALWAYS

  override suspend fun execAction(data: ActionData): Any {
    val activity = data.getActivity() ?: return false
    ThemePreferenceManager.toggleDarkLight(activity)
    return true
  }
}
