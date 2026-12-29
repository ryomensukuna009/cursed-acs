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

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.databinding.LayoutTextSizeSliderBinding
import com.tom.rv2ide.editor.schemes.IDEColorScheme
import com.tom.rv2ide.editor.schemes.IDEColorSchemeProvider
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.preferences.internal.EditorPreferences.AUTO_SAVE
import com.tom.rv2ide.preferences.internal.EditorPreferences.AUTO_SAVE_TWO
import com.tom.rv2ide.preferences.internal.EditorPreferences.KEYBOARD_SUGGESTIONS
import com.tom.rv2ide.preferences.internal.EditorPreferences.COLOR_SCHEME
import com.tom.rv2ide.preferences.internal.EditorPreferences.COMPLETIONS_MATCH_LOWER
import com.tom.rv2ide.preferences.internal.EditorPreferences.DEFAULT_COLOR_SCHEME
import com.tom.rv2ide.preferences.internal.EditorPreferences.DELETE_EMPTY_LINES
import com.tom.rv2ide.preferences.internal.EditorPreferences.DELETE_TABS_ON_BACKSPACE
import com.tom.rv2ide.preferences.internal.EditorPreferences.ENABLE_INTELLISENSE
import com.tom.rv2ide.preferences.internal.EditorPreferences.FLAG_PASSWORD
import com.tom.rv2ide.preferences.internal.EditorPreferences.FONT_LIGATURES
import com.tom.rv2ide.preferences.internal.EditorPreferences.FONT_SIZE
import com.tom.rv2ide.preferences.internal.EditorPreferences.KEY_STRING_EXT_HELPER
import com.tom.rv2ide.preferences.internal.EditorPreferences.PIN_LINE_NUMBERS
import com.tom.rv2ide.preferences.internal.EditorPreferences.PRINTABLE_CHARS
import com.tom.rv2ide.preferences.internal.EditorPreferences.STICKY_SCROLL_ENABLED
import com.tom.rv2ide.preferences.internal.EditorPreferences.TAB_SIZE
import com.tom.rv2ide.preferences.internal.EditorPreferences.USE_CUSTOM_FONT
import com.tom.rv2ide.preferences.internal.EditorPreferences.USE_ICU
import com.tom.rv2ide.preferences.internal.EditorPreferences.USE_MAGNIFER
import com.tom.rv2ide.preferences.internal.EditorPreferences.USE_SOFT_TAB
import com.tom.rv2ide.preferences.internal.EditorPreferences.WORD_WRAP
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.utils.Environment
import kotlin.reflect.KMutableProperty0
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import java.io.File

@Parcelize
class EditorPreferencesScreen(
    override val key: String = "idepref_editor",
    override val title: Int = string.idepref_editor_title,
    override val summary: Int? = string.idepref_editor_summary,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(LSPPreferencesScreen())
    addPreference(CommonConfigurations())
    addPreference(JavaCodeConfigurations())
    addPreference(XMLPreferencesScreen())
  }
}

@Parcelize
private class CommonConfigurations(
    override val key: String = "idepref_editor_common",
    override val title: Int = string.idepref_editor_category_common,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(EnableIntelliSense())
    addPreference(MaxAiSuggestions())
    addPreference(TextSize())
    addPreference(TabSize())
    addPreference(ColorSchemePreference())
    addPreference(NonPrintablePaintingFlags())
    addPreference(FontLigatures())
    addPreference(AutoSaveTwo())
    addPreference(keyboardSuggestions())
    addPreference(UseCustomFont())
    addPreference(UseSoftTab())
    addPreference(WordWrap())
    addPreference(UseMagnifier())
    addPreference(UseICU())
    addPreference(AutoSave())
    addPreference(VisibiblePasswordFlag())
    addPreference(DeleteEmptyLines())
    addPreference(DeleteTabs())
    addPreference(StickyScrollEnabled())
    addPreference(PinLineNumbersEnabled())
    addPreference(CompletionsMatchLower())
  }
}

@Parcelize
private class TextSize(
    override val key: String = FONT_SIZE,
    override val title: Int = string.idepref_editor_fontsize_title,
    override val summary: Int? = string.idepref_editor_fontsize_summary,
    override val icon: Int? = drawable.ic_text_size,
    override val dialogTitle: Int = string.title_change_text_size,
    override val dialogMessage: Int? = string.msg_editor_font_size,
) : DialogPreference() {

  override fun onConfigureDialog(preference: Preference, dialog: MaterialAlertDialogBuilder) {
    val binding = LayoutTextSizeSliderBinding.inflate(LayoutInflater.from(preference.context))
    val size = EditorPreferences.fontSize.coerceIn(12f, 18f)
    changeTextSize(binding, size)
    binding.slider.setLabelFormatter { "${it.toInt()}sp" }

    dialog.setView(binding.root)
    dialog.setPositiveButton(android.R.string.ok) { iface, _ ->
      iface.dismiss()
      changeTextSize(binding, binding.slider.value.coerceIn(12f, 18f))
    }
    dialog.setNegativeButton(android.R.string.cancel, null)
    dialog.setNeutralButton(string.reset) { iface, _ ->
      iface.dismiss()
      changeTextSize(binding, 14f)
    }
  }

  private fun changeTextSize(binding: LayoutTextSizeSliderBinding, size: Float) {
    val clamped = size.coerceIn(12f, 18f)
    EditorPreferences.fontSize = clamped
    binding.slider.value = clamped
  }
}

@Parcelize
private class FontLigatures(
    override val key: String = FONT_LIGATURES,
    override val title: Int = string.idepref_editor_ligatures_title,
    override val summary: Int? = string.idepref_editor_ligatures_summary,
    override val icon: Int? = drawable.ic_font_ligatures,
) :
    SwitchPreference(
        setValue = EditorPreferences::fontLigatures::set,
        getValue = EditorPreferences::fontLigatures::get,
    )

@Parcelize
private class AutoSaveTwo(
    override val key: String = AUTO_SAVE_TWO,
    override val title: Int = string.idepref_editor_autosave_title,
    override val summary: Int? = string.idepref_editor_autosave_summary,
    override val icon: Int? = drawable.ic_save,
) :
    SwitchPreference(
        setValue = EditorPreferences::autoSave_two::set,
        getValue = EditorPreferences::autoSave_two::get,
    )

@Parcelize
private class keyboardSuggestions(
    override val key: String = KEYBOARD_SUGGESTIONS,
    override val title: Int = string.idepref_editor_keyboard_sugg_title,
    override val summary: Int? = string.idepref_editor_keyboard_sugg_summary,
    override val icon: Int? = drawable.ic_suggestion,
) :
    SwitchPreference(
        setValue = EditorPreferences::keyboardSuggestions::set,
        getValue = EditorPreferences::keyboardSuggestions::get,
    )

@Parcelize
private class stringExtHelper(
    override val key: String = KEY_STRING_EXT_HELPER,
    override val title: Int = string.idepref_editor_string_ext_helper_title,
    override val summary: Int? = string.idepref_editor_string_ext_helper_summary,
    override val icon: Int? = drawable.ic_move_down,
) :
    SwitchPreference(
        setValue = EditorPreferences::stringExtHelper::set,
        getValue = EditorPreferences::stringExtHelper::get,
    )

@Parcelize
private class UseSoftTab(
    override val key: String = USE_SOFT_TAB,
    override val title: Int = string.idepref_editor_useSoftTabs_title,
    override val summary: Int? = string.idepref_editor_useSoftTabs_summary,
    override val icon: Int? = drawable.ic_space,
) :
    SwitchPreference(
        setValue = EditorPreferences::useSoftTab::set,
        getValue = EditorPreferences::useSoftTab::get,
    )

@Parcelize
private class TabSize(
    override val key: String = TAB_SIZE,
    override val title: Int = string.title_tab_size,
    override val summary: Int? = string.msg_tab_size,
    override val icon: Int? = drawable.ic_tab,
) : SingleChoicePreference() {

  @IgnoredOnParcel override val dialogCancellable = true

  @IgnoredOnParcel private val tabSizes = intArrayOf(2, 4, 6, 8)

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val currentTabSize = EditorPreferences.tabSize
    return Array(tabSizes.size) { index ->
      PreferenceChoices.Entry(
          label = tabSizes[index].toString(),
          _isChecked = currentTabSize == tabSizes[index],
          data = tabSizes[index],
      )
    }
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    EditorPreferences.tabSize = (entry?.data as? Int?) ?: 4
  }
}

@Parcelize
private class ColorSchemePreference(
    override val key: String = COLOR_SCHEME,
    override val title: Int = R.string.idepref_editor_colorScheme,
    override val summary: Int? = R.string.idepref_editor_colorScheme_summary,
    override val icon: Int? = R.drawable.ic_color_scheme,
) : SingleChoicePreference() {

  @IgnoredOnParcel override val dialogCancellable = true

  @IgnoredOnParcel private val schemes = IDEColorSchemeProvider.list()

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val currentColorScheme = EditorPreferences.colorScheme
    return Array(schemes.size) { index ->
      PreferenceChoices.Entry(
          schemes[index].name,
          currentColorScheme == schemes[index].key,
          schemes[index],
      )
    }
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    EditorPreferences.colorScheme = (entry?.data as? IDEColorScheme?)?.key ?: DEFAULT_COLOR_SCHEME
  }
}

@Parcelize
private class NonPrintablePaintingFlags(
    override val key: String = PRINTABLE_CHARS,
    override val title: Int = string.idepref_editor_paintingflags_title,
    override val summary: Int? = string.idepref_editor_paintingflags_summary,
    override val icon: Int? = drawable.ic_drawing,
) : PropertyBasedMultiChoicePreference() {

  override fun getProperties(): Map<String, KMutableProperty0<Boolean>> {
    return linkedMapOf(
        "Leading" to EditorPreferences::drawLeadingWs,
        "Trailing" to EditorPreferences::drawTrailingWs,
        "Inner" to EditorPreferences::drawInnerWs,
        "Empty lines" to EditorPreferences::drawEmptyLineWs,
        "Line breaks" to EditorPreferences::drawLineBreak,
    )
  }
}

@Parcelize
private class WordWrap(
    override val key: String = WORD_WRAP,
    override val title: Int = string.idepref_editor_word_wrap_title,
    override val summary: Int? = string.idepref_editor_word_wrap_summary,
    override val icon: Int? = drawable.ic_wrap_text,
) :
    SwitchPreference(
        setValue = EditorPreferences::wordwrap::set,
        getValue = EditorPreferences::wordwrap::get,
    )

@Parcelize
private class UseMagnifier(
    override val key: String = USE_MAGNIFER,
    override val title: Int = string.idepref_editor_use_magnifier_title,
    override val summary: Int? = string.idepref_editor_use_magnifier_summary,
    override val icon: Int? = drawable.ic_loupe,
) :
    SwitchPreference(
        setValue = EditorPreferences::useMagnifier::set,
        getValue = EditorPreferences::useMagnifier::get,
    )

@Parcelize
private class AutoSave(
    override val key: String = AUTO_SAVE,
    override val title: Int = string.idepref_editor_autoSave_title,
    override val summary: Int? = string.idepref_editor_autoSave_summary,
    override val icon: Int? = drawable.ic_save,
) :
    SwitchPreference(
        setValue = EditorPreferences::autoSave::set,
        getValue = EditorPreferences::autoSave::get,
    )

@Parcelize
private class CompletionsMatchLower(
    override val key: String = COMPLETIONS_MATCH_LOWER,
    override val title: Int = string.idepref_java_matchLower_title,
    override val summary: Int? = string.idepref_java_matchLower_summary,
    override val icon: Int? = drawable.ic_text_lower,
) :
    SwitchPreference(
        setValue = EditorPreferences::completionsMatchLower::set,
        getValue = EditorPreferences::completionsMatchLower::get,
    )

@Parcelize
private class VisibiblePasswordFlag(
    override val key: String = FLAG_PASSWORD,
    override val title: Int = string.idepref_visiblePassword_title,
    override val summary: Int? = string.idepref_visiblePassword_summary,
    override val icon: Int? = drawable.ic_password_input,
) :
    SwitchPreference(
        setValue = EditorPreferences::visiblePasswordFlag::set,
        getValue = EditorPreferences::visiblePasswordFlag::get,
    )

@Parcelize
private class UseICU(
    override val key: String = USE_ICU,
    override val title: Int = string.idepref_useIcu_title,
    override val summary: Int? = string.idepref_useIcu_summary,
    override val icon: Int? = drawable.ic_expand_selection,
) :
    SwitchPreference(
        setValue = EditorPreferences::useIcu::set,
        getValue = EditorPreferences::useIcu::get,
    )

@Parcelize
private class UseCustomFont(
    override val key: String = USE_CUSTOM_FONT,
    override val title: Int = string.idepref_customFont_title,
    override val summary: Int? = string.idepref_customFont_summary,
    override val icon: Int? = drawable.ic_custom_font,
) : SingleChoicePreference() {

  companion object {
    const val PICK_FONT_REQUEST = 1001
  }

  @IgnoredOnParcel override val dialogCancellable = true

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val fontDir = File("${Environment.HOME}/.androidide/ui")
    val fontFiles = fontDir.listFiles { file ->
      file.extension.lowercase() in listOf("ttf", "otf")
    }?.map { it.name }?.sorted() ?: emptyList()
    
    val currentFont = EditorPreferences.selectedCustomFont
    
    val entries = mutableListOf<PreferenceChoices.Entry>()
    
    entries.add(
      PreferenceChoices.Entry(
        label = "JetBrains Mono (Default)",
        _isChecked = currentFont == null,
        data = ""
      )
    )
    
    fontFiles.forEach { fontName ->
      entries.add(
        PreferenceChoices.Entry(
          label = fontName.substringBeforeLast("."),
          _isChecked = currentFont == fontName,
          data = fontName
        )
      )
    }
    
    entries.add(
      PreferenceChoices.Entry(
        label = "+ Add New Font",
        _isChecked = false,
        data = "ADD_NEW"
      )
    )
    
    return entries.toTypedArray()
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    when (entry?.data) {
      "ADD_NEW" -> {
        openFontPicker(preference)
      }
      null -> {
        EditorPreferences.selectedCustomFont = null
        com.tom.rv2ide.ui.design.CursedToast.info(preference.context, "Using JetBrains Mono")
      }
      else -> {
        EditorPreferences.selectedCustomFont = entry.data as String
        com.tom.rv2ide.ui.design.CursedToast.success(preference.context, "Font selected: ${entry.label}")
      }
    }
  }

  private fun openFontPicker(preference: Preference) {
    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
      type = "*/*"
      addCategory(Intent.CATEGORY_OPENABLE)
      putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/x-font-otf"))
    }

    try {
      val activity = preference.context as? Activity
      activity?.startActivityForResult(
          Intent.createChooser(intent, "Select Font File"),
          PICK_FONT_REQUEST
      )
    } catch (e: Exception) {
      Toast.makeText(preference.context, "Error opening file picker: ${e.message}", Toast.LENGTH_SHORT).show()
    }
  }
}

@Parcelize
private class DeleteEmptyLines(
    override val key: String = DELETE_EMPTY_LINES,
    override val title: Int = R.string.idepref_deleteEmptyLines_title,
    override val summary: Int? = R.string.idepref_deleteEmptyLines_summary,
    override val icon: Int? = drawable.ic_backspace,
) :
    SwitchPreference(
        setValue = EditorPreferences::deleteEmptyLines::set,
        getValue = EditorPreferences::deleteEmptyLines::get,
    )

@Parcelize
private class DeleteTabs(
    override val key: String = DELETE_TABS_ON_BACKSPACE,
    override val title: Int = R.string.idepref_deleteTabs_title,
    override val summary: Int? = R.string.idepref_deleteTabs_summary,
    override val icon: Int? = drawable.ic_backspace,
) :
    SwitchPreference(
        setValue = EditorPreferences::deleteTabsOnBackspace::set,
        getValue = EditorPreferences::deleteTabsOnBackspace::get,
    )

@Parcelize
private class StickyScrollEnabled(
    override val key: String = STICKY_SCROLL_ENABLED,
    override val title: Int = R.string.idepref_editor_stickScroll_title,
    override val summary: Int? = R.string.idepref_editor_stickyScroll_summary,
    override val icon: Int? = drawable.ic_sticky_scroll,
) :
    SwitchPreference(
        setValue = EditorPreferences::stickyScrollEnabled::set,
        getValue = EditorPreferences::stickyScrollEnabled::get,
    )

@Parcelize
private class PinLineNumbersEnabled(
    override val key: String = PIN_LINE_NUMBERS,
    override val title: Int = R.string.idepref_editor_pinLineNumbers_title,
    override val summary: Int? = R.string.idepref_editor_pinLineNumbers_summary,
    override val icon: Int? = drawable.ic_pin,
) :
    SwitchPreference(
        setValue = EditorPreferences::pinLineNumbers::set,
        getValue = EditorPreferences::pinLineNumbers::get,
    )

@Parcelize
private class EnableIntelliSense(
    override val key: String = ENABLE_INTELLISENSE,
    override val title: Int = string.idepref_editor_enableIntelliSense_title,
    override val summary: Int? = string.idepref_editor_enableIntelliSense_summary,
    override val icon: Int? = drawable.ic_text_lower,
) :
    SwitchPreference(
        setValue = EditorPreferences::enableIntelliSense::set,
        getValue = EditorPreferences::enableIntelliSense::get,
    )

@Parcelize
private class MaxAiSuggestions(
    override val key: String = "pred_max_suggestions",
    override val title: Int = string.idepref_editor_enableIntelliSense_title,
    override val summary: Int? = string.idepref_editor_enableIntelliSense_summary,
    override val icon: Int? = drawable.ic_text_lower,
) : DialogPreference() {

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    pref.title = "Max AI Suggestions"
    val current = readMaxAiSuggestions(context)
    pref.summary = "Maximum AI completion suggestions shown ($current, range 1–50)"
    return pref
  }

  override fun onConfigureDialog(preference: Preference, dialog: MaterialAlertDialogBuilder) {
    val ctx = preference.context
    val d = ctx.resources.displayMetrics.density
    val initial = readMaxAiSuggestions(ctx)
    var selected = initial

    val root = LinearLayout(ctx).apply {
      orientation = LinearLayout.VERTICAL
      setPadding((22 * d).toInt(), (14 * d).toInt(), (22 * d).toInt(), (8 * d).toInt())
    }
    val valueTv = TextView(ctx).apply {
      text = "Suggestions: $selected (range 1–50)"
      textSize = 15f
    }
    val seekBar = SeekBar(ctx).apply {
      max = 49
      progress = (selected - 1).coerceIn(0, 49)
      setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
          selected = (progress + 1).coerceIn(1, 50)
          valueTv.text = "Suggestions: $selected (range 1–50)"
        }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
      })
    }
    root.addView(valueTv)
    root.addView(seekBar, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = (12 * d).toInt() })

    dialog.setTitle("Max AI Suggestions")
    dialog.setMessage("Choose how many AI completion suggestions to fetch and display (1 to 50).")
    dialog.setView(root)
    dialog.setPositiveButton(android.R.string.ok) { iface, _ ->
      iface.dismiss()
      val clamped = selected.coerceIn(1, 50)
      saveMaxAiSuggestions(ctx, clamped)
      preference.summary = "Maximum AI completion suggestions shown ($clamped, range 1–50)"
    }
    dialog.setNegativeButton(android.R.string.cancel) { iface, _ -> iface.dismiss() }
  }

  private fun readMaxAiSuggestions(ctx: Context): Int {
    return try {
      ctx.applicationContext
          .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
          .getInt("pred_max_suggestions", 10)
          .coerceIn(1, 50)
    } catch (_: Throwable) {
      10
    }
  }

  private fun saveMaxAiSuggestions(ctx: Context, value: Int) {
    val clamped = value.coerceIn(1, 50)
    try {
      ctx.applicationContext
          .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
          .edit()
          .putInt("pred_max_suggestions", clamped)
          .apply()
      val cur = com.tom.rv2ide.artificial.completion.AICodePredictionStore.loadConfig(ctx)
      if (cur.maxAiSuggestions != clamped) {
        com.tom.rv2ide.artificial.completion.AICodePredictionStore.saveConfig(
            ctx,
            cur.copy(maxAiSuggestions = clamped),
        )
      }
      com.tom.rv2ide.app.BaseApplication.getBaseInstance().prefManager.putInt("pred_max_suggestions", clamped)
    } catch (_: Throwable) {}
  }
}