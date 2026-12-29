package com.tom.rv2ide.syntax.colorschemes

import android.content.Context
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import com.tom.rv2ide.ui.design.DesignTokens

/**
 * Dual-theme [SchemeAndroidIDE] implementation aligned cleanly with the CURSED ACS design system
 * and every selectable Dark/Light theme.
 */
open class DynamicColorScheme : SchemeAndroidIDE() {

  private var isInDarkMode: Boolean = true

  fun apply(context: Context) {
    val dark = DesignTokens.isDarkTheme(context)
    this.isInDarkMode = dark

    val bg = DesignTokens.bg(context)
    val surface = DesignTokens.surface(context)
    val surfaceRaised = DesignTokens.surfaceRaised(context)
    val border = DesignTokens.border(context)
    val textPrimary = DesignTokens.textPrimary(context)
    val textSecondary = DesignTokens.textSecondary(context)
    val accent = DesignTokens.accent(context)
    val accentTint = DesignTokens.accentTint(context)

    if (dark) {
      setColor(WHOLE_BACKGROUND, bg)
      setColor(LINE_NUMBER_BACKGROUND, bg)
      setColor(LINE_DIVIDER, border)
      setColor(LINE_NUMBER, ColorUtils.blendARGB(bg, textSecondary, 0.58f))
      setColor(LINE_NUMBER_CURRENT, textPrimary)
      setColor(LINE_NUMBER_PANEL, surfaceRaised)
      setColor(LINE_NUMBER_PANEL_TEXT, textPrimary)
      setColor(CURRENT_LINE, ColorUtils.blendARGB(bg, surfaceRaised, 0.55f))
      setColor(TEXT_NORMAL, textPrimary)
      setColor(TEXT_SELECTED, Color.parseColor("#FFFFFF"))
      setColor(SELECTED_TEXT_BACKGROUND, ColorUtils.blendARGB(bg, accent, 0.28f))
      setColor(MATCHED_TEXT_BACKGROUND, ColorUtils.blendARGB(bg, DesignTokens.warning(context), 0.30f))
      setColor(SELECTION_INSERT, accent)
      setColor(SELECTION_HANDLE, accent)
      setColor(BLOCK_LINE, ColorUtils.blendARGB(bg, border, 0.72f))
      setColor(BLOCK_LINE_CURRENT, ColorUtils.blendARGB(border, accent, 0.58f))
      setColor(SIDE_BLOCK_LINE, ColorUtils.blendARGB(border, accent, 0.38f))
      setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, ColorUtils.blendARGB(bg, accent, 0.28f))
      setColor(HIGHLIGHTED_DELIMITERS_UNDERLINE, accent)
      setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, Color.parseColor("#FFFFFF"))
      setColor(SCROLL_BAR_THUMB, ColorUtils.blendARGB(border, textSecondary, 0.22f))
      setColor(SCROLL_BAR_THUMB_PRESSED, accent)
      setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT)
      setColor(UNDERLINE, border)
      setColor(NON_PRINTABLE_CHAR, ColorUtils.blendARGB(bg, border, 0.85f))
      setColor(COMMENT, textSecondary)

      // Balanced high-contrast Dark syntax tokens
      setColor(KEYWORD, Color.parseColor("#FF7B89"))
      setColor(OPERATOR, Color.parseColor("#5AB0FF"))
      setColor(LITERAL, Color.parseColor("#34D399"))
      setColor(TYPE_NAME, Color.parseColor("#FFB454"))
      setColor(ANNOTATION, ColorUtils.blendARGB(accent, Color.WHITE, 0.25f))
      setColor(FIELD, Color.parseColor("#7CE8B4"))
      setColor(FUNCTION_NAME, Color.parseColor("#5AB0FF"))
      setColor(IDENTIFIER_NAME, textPrimary)
      setColor(IDENTIFIER_VAR, textPrimary)
      setColor(XML_TAG, Color.parseColor("#34D399"))
      setColor(ATTRIBUTE_NAME, Color.parseColor("#5AB0FF"))
      setColor(ATTRIBUTE_VALUE, Color.parseColor("#FFB454"))
      setColor(HTML_TAG, Color.parseColor("#34D399"))

      setColor(COMPLETION_WND_BACKGROUND, surfaceRaised)
      setColor(COMPLETION_WND_BG_CURRENT_ITEM, ColorUtils.blendARGB(surfaceRaised, accent, 0.24f))
      setColor(COMPLETION_WND_CORNER, border)
      setColor(COMPLETION_WND_TEXT_LABEL, textPrimary)
      setColor(COMPLETION_WND_TEXT_DETAIL, textSecondary)
      setColor(COMPLETION_WND_TEXT_API, textSecondary)
      setColor(COMPLETION_WND_TEXT_TYPE, accent)

      setColor(LOG_TEXT_ERROR, DesignTokens.error(context))
      setColor(LOG_TEXT_WARNING, DesignTokens.warning(context))
      setColor(LOG_TEXT_INFO, DesignTokens.success(context))
      setColor(LOG_TEXT_DEBUG, DesignTokens.info(context))
      setColor(LOG_TEXT_VERBOSE, textSecondary)
      setColor(TODO_COMMENT, DesignTokens.warning(context))
      setColor(FIXME_COMMENT, DesignTokens.error(context))
    } else {
      val editorBg = surface
      val gutterBg = bg
      setColor(WHOLE_BACKGROUND, editorBg)
      setColor(LINE_NUMBER_BACKGROUND, gutterBg)
      setColor(LINE_DIVIDER, border)
      setColor(LINE_NUMBER, ColorUtils.blendARGB(gutterBg, textSecondary, 0.60f))
      setColor(LINE_NUMBER_CURRENT, textPrimary)
      setColor(LINE_NUMBER_PANEL, surfaceRaised)
      setColor(LINE_NUMBER_PANEL_TEXT, textPrimary)
      setColor(CURRENT_LINE, ColorUtils.blendARGB(editorBg, surfaceRaised, 0.78f))
      setColor(TEXT_NORMAL, textPrimary)
      setColor(TEXT_SELECTED, textPrimary)
      setColor(SELECTED_TEXT_BACKGROUND, ColorUtils.blendARGB(editorBg, accent, 0.20f))
      setColor(MATCHED_TEXT_BACKGROUND, ColorUtils.blendARGB(editorBg, DesignTokens.warning(context), 0.22f))
      setColor(SELECTION_INSERT, accent)
      setColor(SELECTION_HANDLE, accent)
      setColor(BLOCK_LINE, ColorUtils.blendARGB(editorBg, border, 0.68f))
      setColor(BLOCK_LINE_CURRENT, ColorUtils.blendARGB(border, accent, 0.48f))
      setColor(SIDE_BLOCK_LINE, accentTint)
      setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, accentTint)
      setColor(HIGHLIGHTED_DELIMITERS_UNDERLINE, accent)
      setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, textPrimary)
      setColor(SCROLL_BAR_THUMB, ColorUtils.blendARGB(border, textSecondary, 0.25f))
      setColor(SCROLL_BAR_THUMB_PRESSED, accent)
      setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT)
      setColor(UNDERLINE, border)
      setColor(NON_PRINTABLE_CHAR, ColorUtils.blendARGB(editorBg, border, 0.80f))
      setColor(COMMENT, textSecondary)

      // Balanced crisp Light syntax tokens (>= 4.5:1 on light surfaces)
      setColor(KEYWORD, Color.parseColor("#C81E3A"))
      setColor(OPERATOR, Color.parseColor("#1D6FD6"))
      setColor(LITERAL, Color.parseColor("#0B7A4B"))
      setColor(TYPE_NAME, Color.parseColor("#B86E00"))
      setColor(ANNOTATION, accent)
      setColor(FIELD, Color.parseColor("#0E7490"))
      setColor(FUNCTION_NAME, Color.parseColor("#1D6FD6"))
      setColor(IDENTIFIER_NAME, textPrimary)
      setColor(IDENTIFIER_VAR, textPrimary)
      setColor(XML_TAG, Color.parseColor("#0E7490"))
      setColor(ATTRIBUTE_NAME, Color.parseColor("#1D6FD6"))
      setColor(ATTRIBUTE_VALUE, Color.parseColor("#B86E00"))
      setColor(HTML_TAG, Color.parseColor("#0E7490"))

      setColor(COMPLETION_WND_BACKGROUND, surface)
      setColor(COMPLETION_WND_BG_CURRENT_ITEM, ColorUtils.blendARGB(surfaceRaised, accent, 0.14f))
      setColor(COMPLETION_WND_CORNER, border)
      setColor(COMPLETION_WND_TEXT_LABEL, textPrimary)
      setColor(COMPLETION_WND_TEXT_DETAIL, textSecondary)
      setColor(COMPLETION_WND_TEXT_API, textSecondary)
      setColor(COMPLETION_WND_TEXT_TYPE, accent)

      setColor(LOG_TEXT_ERROR, DesignTokens.error(context))
      setColor(LOG_TEXT_WARNING, DesignTokens.warning(context))
      setColor(LOG_TEXT_INFO, DesignTokens.success(context))
      setColor(LOG_TEXT_DEBUG, textPrimary)
      setColor(LOG_TEXT_VERBOSE, DesignTokens.info(context))
      setColor(TODO_COMMENT, DesignTokens.warning(context))
      setColor(FIXME_COMMENT, DesignTokens.error(context))
    }
  }

  override fun isDark(): Boolean = this.isInDarkMode
}
