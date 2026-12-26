package com.tom.rv2ide.ui.design

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowInsetsControllerCompat
import androidx.preference.PreferenceManager
import com.tom.rv2ide.eventbus.events.editor.ColorSchemeInvalidatedEvent
import com.tom.rv2ide.eventbus.events.preferences.PreferenceChangeEvent
import com.tom.rv2ide.utils.isSystemInDarkMode
import org.greenrobot.eventbus.EventBus

/**
 * Centralized persistent Theme Switch controller for CURSED ACS.
 * Synchronizes Dark / Light / System mode across SharedPreferences, AppCompatDelegate,
 * system bars, Sora Code Editor syntax schemes, and live active activities.
 */
object ThemePreferenceManager {

  private const val KEY_UI_MODE = "idepref_general_uiMode"

  private fun prefs(context: Context): SharedPreferences =
      PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

  @JvmStatic
  fun getUiMode(context: Context): Int =
      prefs(context).getInt(KEY_UI_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)

  @JvmStatic
  fun isDarkActive(context: Context): Boolean {
    return when (getUiMode(context)) {
      AppCompatDelegate.MODE_NIGHT_YES -> true
      AppCompatDelegate.MODE_NIGHT_NO -> false
      else -> context.isSystemInDarkMode()
    }
  }

  @JvmStatic
  fun applySavedNightMode(context: Context) {
    val mode = getUiMode(context)
    if (AppCompatDelegate.getDefaultNightMode() != mode) {
      AppCompatDelegate.setDefaultNightMode(mode)
    }
  }

  @JvmStatic
  fun setThemeMode(activity: Activity, mode: Int) {
    val current = getUiMode(activity)
    prefs(activity).edit().putInt(KEY_UI_MODE, mode).apply()
    if (AppCompatDelegate.getDefaultNightMode() != mode) {
      AppCompatDelegate.setDefaultNightMode(mode)
    }
    val isDark =
        when (mode) {
          AppCompatDelegate.MODE_NIGHT_YES -> true
          AppCompatDelegate.MODE_NIGHT_NO -> false
          else -> activity.isSystemInDarkMode()
        }
    syncSystemBars(activity, isDark)
    EventBus.getDefault().post(PreferenceChangeEvent(KEY_UI_MODE, mode))
    EventBus.getDefault().post(ColorSchemeInvalidatedEvent())
    if (current != mode) {
      activity.recreate()
    }
  }

  @JvmStatic
  fun toggleDarkLight(activity: Activity): Boolean {
    val targetDark = !isDarkActive(activity)
    val newMode =
        if (targetDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
    setThemeMode(activity, newMode)
    return targetDark
  }

  @JvmStatic
  fun syncSystemBars(activity: Activity, isDarkMode: Boolean) {
    try {
      val window = activity.window ?: return
      val surface = DesignTokens.surface(activity)
      window.statusBarColor = surface
      window.navigationBarColor = surface
      val insets = WindowInsetsControllerCompat(window, window.decorView)
      insets.isAppearanceLightStatusBars = !isDarkMode
      insets.isAppearanceLightNavigationBars = !isDarkMode
    } catch (_: Throwable) {}
  }
}
