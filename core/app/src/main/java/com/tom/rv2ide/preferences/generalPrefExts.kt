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

package com.tom.rv2ide.preferences

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.preference.Preference
import com.tom.rv2ide.R as MainR
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.resources.localization.LocaleProvider
import com.tom.rv2ide.ui.themes.IDETheme
import com.tom.rv2ide.ui.themes.IThemeManager
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import com.tom.rv2ide.utils.AppRestartDialog
import com.tom.rv2ide.utils.AppLogoManager
import com.tom.rv2ide.utils.AppLogoVariant
import com.tom.rv2ide.utils.SidePanelWidthDialog
import android.os.Handler
import android.os.Looper

@Parcelize
class GeneralPreferencesScreen(
    override val key: String = "idepref_general",
    override val title: Int = string.title_general,
    override val summary: Int? = string.idepref_general_summary,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(InterfaceConfig())
    addPreference(ProjectConfig())
    addPreference(TerminalConfig())
  }
}

@Parcelize
class InterfaceConfig(
    override val key: String = "idepref_general_interface",
    override val title: Int = string.title_interface,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(UiMode())
    addPreference(ThemeSelector())
    addPreference(AppLogoPreference())
    addPreference(SidePanelWidthPreference())
    addPreference(SukunaLaunchAnimationPreference())
    // addPreference(Snowfall())
    addPreference(LocaleSelector())
  }
}

@Parcelize
class ProjectConfig(
    override val key: String = "idepref_general_project",
    override val title: Int = R.string.idepref_general_projectConfig,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(OpenLastProject())
    addPreference(ConfirmProjectOpen())
    addPreference(BackgroundProjectCloning())
    addPreference(EnableAssetStudioPref())
    addPreference(EnableSubModuleMakerPref())
  }
}

@Parcelize
class TerminalConfig(
    override val key: String = "idepref_general_terminal",
    override val title: Int = R.string.title_terminal,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(UseSytemShell())
  }
}

@Parcelize
class UiMode(
    override val key: String = GeneralPreferences.UI_MODE,
    override val title: Int = R.string.idepref_general_uiMode,
    override val summary: Int? = R.string.idepref_general_uiMode_summary,
    override val icon: Int? = R.drawable.ic_ui_mode,
) : SingleChoicePreference() {

  @IgnoredOnParcel override val dialogCancellable = true

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val context = preference.context
    val currentUiMode = GeneralPreferences.uiMode

    return Array(3) { index ->
      val (label, mode) =
          when (index) {
            0 -> context.getString(R.string.uiMode_light) to AppCompatDelegate.MODE_NIGHT_NO
            1 -> context.getString(R.string.uiMode_dark) to AppCompatDelegate.MODE_NIGHT_YES
            2 ->
                context.getString(R.string.uiMode_system) to
                    AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> throw IllegalStateException("Invalid index")
          }

      PreferenceChoices.Entry(label, currentUiMode == mode, mode)
    }
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    val newMode = (entry?.data as? Int?) ?: AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    val currentMode = GeneralPreferences.uiMode
    if (newMode == currentMode) return

    AppRestartDialog.show(preference.context) { restart ->
        if (restart) { 
            GeneralPreferences.uiMode = newMode
            android.widget.Toast.makeText(preference.context, "Restarting...", android.widget.Toast.LENGTH_SHORT).show()
            Handler(Looper.getMainLooper()).postDelayed({ AppRestartDialog.restartApp(preference.context) }, 400)
        }
    }
  }
}

@Parcelize
class ThemeSelector(
    override val key: String = GeneralPreferences.SELECTED_THEME,
    override val title: Int = R.string.idepref_general_themeSelector_title,
    override val summary: Int? = R.string.idepref_general_themeSelector_summary,
    override val icon: Int? = R.drawable.ic_color_scheme,
) : SingleChoicePreference() {

  @IgnoredOnParcel private val themes = IDETheme.entries

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val context = preference.context
    val currentTheme = IThemeManager.getInstance().getCurrentTheme()
    return Array(themes.size) { index ->
      val ideTheme = themes[index]
      PreferenceChoices.Entry(
          label = ContextCompat.getString(context, ideTheme.title),
          _isChecked = currentTheme.name == ideTheme.name,
          data = ideTheme,
      )
    }
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    val newTheme = (entry?.data as? IDETheme?)?.name ?: IDETheme.DEFAULT.name
    val currentTheme = GeneralPreferences.selectedTheme
    if (newTheme == currentTheme) return

    AppRestartDialog.show(preference.context) { restart ->
        if (restart) { 
            GeneralPreferences.selectedTheme = newTheme
            android.widget.Toast.makeText(preference.context, "Restarting...", android.widget.Toast.LENGTH_SHORT).show()
            Handler(Looper.getMainLooper()).postDelayed({ AppRestartDialog.restartApp(preference.context) }, 400)
        }
    }
  }
}

@Parcelize
class AppLogoPreference(
    override val key: String = AppLogoVariant.PREF_KEY,
    override val title: Int = string.idepref_general_appLogo_title,
    override val summary: Int? = string.idepref_general_appLogo_summary,
    override val icon: Int? = drawable.ic_color_scheme,
) : SimplePreference() {

  override val tintIcon: Boolean = false

  override fun onPreferenceClick(preference: Preference): Boolean {
    AppLogoManager.showLogoSelectionDialog(preference.context)
    return true
  }
}

@Parcelize
class SidePanelWidthPreference(
    override val key: String = GeneralPreferences.SIDE_PANEL_WIDTH_PERCENT,
    override val title: Int = string.idepref_general_side_panel_width_title,
    override val summary: Int? = string.idepref_general_side_panel_width_summary,
    override val icon: Int? = drawable.ic_side_panel_width,
) : SimplePreference() {

  override val tintIcon: Boolean = true

  override fun onPreferenceClick(preference: Preference): Boolean {
    SidePanelWidthDialog.show(preference.context)
    return true
  }
}

@Parcelize
class Snowfall(
    override val key: String = GeneralPreferences.SNOWFALL_OVERLAY,
    override val title: Int = string.title_snowfall_overlay,
    override val summary: Int? = string.msg_snowfall_overlay,
    override val icon: Int? = MainR.drawable.snowflake,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.snowfallOverlay
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    val newSnowfallValue = newValue as Boolean? ?: GeneralPreferences.snowfallOverlay
    
    AppRestartDialog.show(preference.context) { restart ->
      if (restart) {
        GeneralPreferences.snowfallOverlay = newSnowfallValue
        android.widget.Toast.makeText(preference.context, "Restarting...", android.widget.Toast.LENGTH_SHORT).show()
        Handler(Looper.getMainLooper()).postDelayed({ 
          AppRestartDialog.restartApp(preference.context) 
        }, 1000)
      }
    }
    
    return false
  }
}

@Parcelize
class SukunaLaunchAnimationPreference(
    override val key: String = GeneralPreferences.SUKUNA_LAUNCH_ANIMATION,
    override val title: Int = MainR.string.title_sukuna_launch_animation,
    override val summary: Int? = MainR.string.msg_sukuna_launch_animation,
    override val icon: Int? = drawable.logo_dual_aura,
) : SwitchPreference() {

  override val tintIcon: Boolean = false

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.sukunaLaunchAnimation
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    val enabled = newValue as Boolean? ?: true
    GeneralPreferences.sukunaLaunchAnimation = enabled
    (preference as androidx.preference.SwitchPreference).isChecked = enabled
    return true
  }
}

@Parcelize
class LocaleSelector(
    override val key: String = GeneralPreferences.SELECTED_LOCALE,
    override val title: Int = R.string.idepref_general_localeSelector_title,
    override val summary: Int? = R.string.idepref_general_localeSelector_summary,
    override val icon: Int? = R.drawable.ic_translate,
) : SingleChoicePreference() {

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val context = preference.context
    val currentLocale = GeneralPreferences.selectedLocale
    val supportedLocales = LocaleProvider.SUPPORTED_LOCALES.keys.toList()
    return Array(supportedLocales.size + 1) { index ->
      if (index == 0) {
        PreferenceChoices.Entry(
            label = ContextCompat.getString(context, R.string.locale_system_default),
            _isChecked = GeneralPreferences.selectedLocale == null,
            data = 0,
        )
      } else {
        val localeKey = supportedLocales[index - 1]
        val locale = LocaleProvider.getLocale(localeKey)!!
        PreferenceChoices.Entry(
            label = locale.getDisplayName(locale),
            _isChecked = currentLocale == localeKey,
            data = localeKey,
        )
      }
    }
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    GeneralPreferences.selectedLocale =
        entry?.data?.let { localeKey -> if (localeKey is Int) null else localeKey as String }
  }
}

@Parcelize
class OpenLastProject(
    override val key: String = GeneralPreferences.OPEN_PROJECTS,
    override val title: Int = string.title_open_projects,
    override val summary: Int? = string.msg_open_projects,
    override val icon: Int? = drawable.ic_open_project,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.autoOpenProjects
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.autoOpenProjects =
        newValue as Boolean? ?: GeneralPreferences.autoOpenProjects
    return true
  }
}

@Parcelize
class ConfirmProjectOpen(
    override val key: String = GeneralPreferences.CONFIRM_PROJECT_OPEN,
    override val title: Int = string.title_confirm_project_open,
    override val summary: Int? = string.msg_confirm_project_open,
    override val icon: Int? = drawable.ic_open_project,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.confirmProjectOpen
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.confirmProjectOpen =
        newValue as Boolean? ?: GeneralPreferences.confirmProjectOpen
    return true
  }
}

@Parcelize
class UseSytemShell(
    override val key: String = GeneralPreferences.TERMINAL_USE_SYSTEM_SHELL,
    override val title: Int = string.title_default_shell,
    override val summary: Int? = string.msg_default_shell,
    override val icon: Int? = drawable.ic_bash_commands,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.useSystemShell
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.useSystemShell = newValue as Boolean? ?: GeneralPreferences.useSystemShell
    return true
  }
}

@Parcelize
class BackgroundProjectCloning(
    override val key: String = GeneralPreferences.BACKGROUND_PROJECT_CLONING,
    override val title: Int = string.title_background_project_cloning,
    override val summary: Int? = string.msg_background_project_cloning,
    override val icon: Int? = drawable.ic_open_project,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.backgroundProjectCloning
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.backgroundProjectCloning =
        newValue as Boolean? ?: GeneralPreferences.backgroundProjectCloning
    return true
  }
}

@Parcelize
class EnableAssetStudioPref(
    override val key: String = GeneralPreferences.ENABLE_ASSET_STUDIO,
    override val title: Int = string.title_enable_asset_studio,
    override val summary: Int? = string.msg_enable_asset_studio,
    override val icon: Int? = drawable.ic_open_project,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.enableAssetStudio
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.enableAssetStudio =
        newValue as Boolean? ?: GeneralPreferences.enableAssetStudio
    return true
  }
}

@Parcelize
class EnableSubModuleMakerPref(
    override val key: String = GeneralPreferences.ENABLE_SUB_MODULE_MAKER,
    override val title: Int = string.title_enable_sub_module_maker,
    override val summary: Int? = string.msg_enable_sub_module_maker,
    override val icon: Int? = drawable.ic_open_project,
) : SwitchPreference() {

  override fun onCreatePreference(context: Context): Preference {
    val pref = super.onCreatePreference(context) as androidx.preference.SwitchPreference
    pref.isChecked = GeneralPreferences.enableSubModuleMaker
    return pref
  }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    GeneralPreferences.enableSubModuleMaker =
        newValue as Boolean? ?: GeneralPreferences.enableSubModuleMaker
    return true
  }
}
