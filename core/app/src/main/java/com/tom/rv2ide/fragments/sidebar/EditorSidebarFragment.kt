/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.fragments.sidebar

import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.MarginLayoutParams
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.marginBottom
import androidx.core.view.marginTop
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMarginsRelative
import androidx.core.view.updatePadding
import com.tom.rv2ide.databinding.FragmentEditorSidebarBinding
import com.tom.rv2ide.fragments.FragmentWithBinding
import com.tom.rv2ide.utils.EditorSidebarActions

/**
 * Fragment for showing the default items in the editor activity's sidebar.
 *
 * @author Akash Yadav
 */
class EditorSidebarFragment :
    FragmentWithBinding<FragmentEditorSidebarBinding>(FragmentEditorSidebarBinding::inflate) {

  private var initialTitleTopMargin = 0
  private var initialSidebarPaddingTop = 0
  private var initialSidebarPaddingLeft = 0
  private var initialCaptured = false

  internal fun onApplyWindowInsets(insets: Insets) {
    _binding?.apply {
      if (!initialCaptured) {
        initialTitleTopMargin = title.marginTop
        initialSidebarPaddingTop = sidebarContainer.paddingTop
        initialSidebarPaddingLeft = sidebarContainer.paddingLeft
        initialCaptured = true
      }
      title.updateLayoutParams<MarginLayoutParams> {
        updateMarginsRelative(
            top = initialTitleTopMargin + insets.top,
        )
      }
      sidebarContainer.setPadding(
          initialSidebarPaddingLeft + insets.left,
          initialSidebarPaddingTop + insets.top,
          sidebarContainer.paddingRight,
          0,
      )
      navigation.updatePadding(bottom = insets.bottom)
    }
  }

  companion object {
    private const val PREFS_SIDEBAR = "editor_sidebar_state"
    private const val KEY_ACTIVE_TAB = "active_sidebar_tab_id"
  }

  private fun getActiveSidebarTabTag(): String? {
    if (!isAdded) return null
    return childFragmentManager.fragments
        .firstOrNull { it.isAdded && !it.isHidden && !it.tag.isNullOrBlank() }
        ?.tag
  }

  private fun persistActiveSidebarTab() {
    val ctx = context ?: return
    val tag = getActiveSidebarTabTag() ?: return
    ctx.getSharedPreferences(PREFS_SIDEBAR, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_ACTIVE_TAB, tag)
        .apply()
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
      val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
      val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
      val sysBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
      val isKeyboardOpen = imeVisible || (imeBottom > sysBottom + 80)
      binding.navigation.visibility = if (isKeyboardOpen) View.GONE else View.VISIBLE
      insets
    }

    ViewCompat.setOnApplyWindowInsetsListener(binding.navigation) { v, insets ->
      val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
      v.updatePadding(bottom = systemBars.bottom)
      insets
    }

    EditorSidebarActions.setup(this)

    val savedTabId =
        savedInstanceState?.getString(KEY_ACTIVE_TAB)
            ?: requireContext()
                .getSharedPreferences(PREFS_SIDEBAR, Context.MODE_PRIVATE)
                .getString(KEY_ACTIVE_TAB, null)
    if (!savedTabId.isNullOrBlank() &&
        savedTabId != com.tom.rv2ide.actions.sidebar.FileTreeSidebarAction.ID
    ) {
      view.post {
        if (isAdded && !childFragmentManager.isStateSaved) {
          EditorSidebarActions.switchToSecondaryAction(savedTabId)
        }
      }
    }
  }

  override fun onPause() {
    persistActiveSidebarTab()
    super.onPause()
  }

  override fun onStop() {
    persistActiveSidebarTab()
    super.onStop()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    getActiveSidebarTabTag()?.let { tag ->
      outState.putString(KEY_ACTIVE_TAB, tag)
    }
    persistActiveSidebarTab()
    super.onSaveInstanceState(outState)
  }

  override fun onDestroyView() {
    persistActiveSidebarTab()
    super.onDestroyView()
  }

  fun setKeyboardActive(active: Boolean) {
    _binding?.navigation?.visibility = if (active) View.GONE else View.VISIBLE
  }

  /** Get the (nullable) binding object for this fragment. */
  internal fun getBinding() = _binding
}
