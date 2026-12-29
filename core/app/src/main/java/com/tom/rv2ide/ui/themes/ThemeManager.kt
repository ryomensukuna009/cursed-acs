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

package com.tom.rv2ide.ui.themes

import android.app.Activity
import com.google.android.material.color.DynamicColors
import com.google.auto.service.AutoService
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.ui.design.ThemePreferenceManager

/**
 * Theme manager for AndroidIDE (CURSED-ACS).
 * Dynamically adjusts application themes according to saved Dark/Light theme choice,
 * system day/night mode, Material You dynamic palettes, and edge-to-edge system bar contrast.
 */
@Suppress("unused")
@AutoService(IThemeManager::class)
class ThemeManager : IThemeManager {

  override fun applyTheme(activity: Activity) {
    val theme = getCurrentTheme()
    val isDarkMode = ThemePreferenceManager.isDarkActive(activity)

    if (theme == IDETheme.MATERIAL_YOU) {
      activity.setTheme(
          if (isDarkMode) com.tom.rv2ide.resources.R.style.Theme_AndroidIDE_Base_Dark
          else com.tom.rv2ide.resources.R.style.Theme_AndroidIDE_Base_Light
      )
      if (DynamicColors.isDynamicColorAvailable()) {
        DynamicColors.applyToActivityIfAvailable(activity)
      }
      ThemePreferenceManager.syncSystemBars(activity, isDarkMode)
      return
    }

    val style = if (isDarkMode) theme.styleDark else theme.styleLight
    activity.setTheme(style)
    ThemePreferenceManager.syncSystemBars(activity, isDarkMode)
  }

  /** Get the currently selected theme. */
  override fun getCurrentTheme(): IDETheme {
    return GeneralPreferences.selectedTheme?.let {
      try {
        IDETheme.valueOf(it)
      } catch (_: Throwable) {
        null
      }
    } ?: IDETheme.DEFAULT
  }
}
