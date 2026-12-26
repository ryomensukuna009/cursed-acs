package com.tom.rv2ide.syntax.colorschemes

import android.content.Context
import android.graphics.Color
import com.tom.rv2ide.ui.design.DesignTokens

/**
 * Dual-theme [SchemeAndroidIDE] implementation aligned cleanly with the CURSED ACS design system
 * Dark (#0E1013) and Light (#F7F8FA / #FFFFFF) palettes.
 */
open class DynamicColorScheme : SchemeAndroidIDE() {

  private var isInDarkMode: Boolean = true

  fun apply(context: Context) {
    val dark = DesignTokens.isDarkTheme(context)
    this.isInDarkMode = dark

    val surface = DesignTokens.surface(context)
    val surfaceRaised = DesignTokens.surfaceRaised(context)
    val border = DesignTokens.border(context)
    val textPrimary = DesignTokens.textPrimary(context)
    val textSecondary = DesignTokens.textSecondary(context)
    val accent = DesignTokens.accent(context)

    if (dark) {
      val editorBg = DesignTokens.bg(context) // #0E1013
      setColor(WHOLE_BACKGROUND, editorBg)
      setColor(LINE_NUMBER_BACKGROUND, editorBg)
      setColor(LINE_DIVIDER, border) // #2A2F38
      setColor(LINE_NUMBER, Color.parseColor("#555E6E"))
      setColor(LINE_NUMBER_CURRENT, textPrimary) // #ECEEF2
      setColor(LINE_NUMBER_PANEL, surfaceRaised) // #1E2229
      setColor(LINE_NUMBER_PANEL_TEXT, textPrimary)
      setColor(CURRENT_LINE, Color.parseColor("#161B22"))
      setColor(TEXT_NORMAL, textPrimary) // #ECEEF2
      setColor(TEXT_SELECTED, Color.parseColor("#FFFFFF"))
      setColor(SELECTED_TEXT_BACKGROUND, Color.parseColor("#2B1F4D"))
      setColor(MATCHED_TEXT_BACKGROUND, Color.parseColor("#4D3816"))
      setColor(SELECTION_INSERT, accent) // #8B5CF6
      setColor(SELECTION_HANDLE, accent)
      setColor(BLOCK_LINE, Color.parseColor("#252A33"))
      setColor(BLOCK_LINE_CURRENT, Color.parseColor("#4C3A7A"))
      setColor(SIDE_BLOCK_LINE, Color.parseColor("#362959"))
      setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, Color.parseColor("#2B1F4D"))
      setColor(HIGHLIGHTED_DELIMITERS_UNDERLINE, accent)
      setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, Color.parseColor("#FFFFFF"))
      setColor(SCROLL_BAR_THUMB, Color.parseColor("#323844"))
      setColor(SCROLL_BAR_THUMB_PRESSED, accent)
      setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT)
      setColor(UNDERLINE, border)
      setColor(NON_PRINTABLE_CHAR, Color.parseColor("#3A4250"))
      setColor(COMMENT, Color.parseColor("#7D8796"))

      // Balanced high-contrast Dark syntax tokens
      setColor(KEYWORD, Color.parseColor("#FF7B89"))
      setColor(OPERATOR, Color.parseColor("#5AB0FF"))
      setColor(LITERAL, Color.parseColor("#34D399"))
      setColor(TYPE_NAME, Color.parseColor("#FFB454"))
      setColor(ANNOTATION, Color.parseColor("#C792EA"))
      setColor(FIELD, Color.parseColor("#7CE8B4"))
      setColor(FUNCTION_NAME, Color.parseColor("#5AB0FF"))
      setColor(IDENTIFIER_NAME, textPrimary)
      setColor(IDENTIFIER_VAR, textPrimary)
      setColor(XML_TAG, Color.parseColor("#34D399"))
      setColor(ATTRIBUTE_NAME, Color.parseColor("#5AB0FF"))
      setColor(ATTRIBUTE_VALUE, Color.parseColor("#FFB454"))
      setColor(HTML_TAG, Color.parseColor("#34D399"))

      setColor(COMPLETION_WND_BACKGROUND, surfaceRaised)
      setColor(COMPLETION_WND_BG_CURRENT_ITEM, Color.parseColor("#261F3B"))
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
      setColor(TODO_COMMENT, Color.parseColor("#FFB454"))
      setColor(FIXME_COMMENT, Color.parseColor("#FF5C6C"))
    } else {
      val editorBg = Color.parseColor("#FFFFFF")
      val gutterBg = Color.parseColor("#F7F8FA")
      setColor(WHOLE_BACKGROUND, editorBg)
      setColor(LINE_NUMBER_BACKGROUND, gutterBg)
      setColor(LINE_DIVIDER, border) // #DDE2EA
      setColor(LINE_NUMBER, Color.parseColor("#8A94A6"))
      setColor(LINE_NUMBER_CURRENT, textPrimary) // #14171C
      setColor(LINE_NUMBER_PANEL, surfaceRaised) // #EEF1F5
      setColor(LINE_NUMBER_PANEL_TEXT, textPrimary)
      setColor(CURRENT_LINE, Color.parseColor("#EEF1F5"))
      setColor(TEXT_NORMAL, textPrimary) // #14171C
      setColor(TEXT_SELECTED, Color.parseColor("#14171C"))
      setColor(SELECTED_TEXT_BACKGROUND, Color.parseColor("#E0D4FC"))
      setColor(MATCHED_TEXT_BACKGROUND, Color.parseColor("#FCE5B8"))
      setColor(SELECTION_INSERT, accent) // #7C3AED
      setColor(SELECTION_HANDLE, accent)
      setColor(BLOCK_LINE, Color.parseColor("#E4E8EF"))
      setColor(BLOCK_LINE_CURRENT, Color.parseColor("#C4B5FD"))
      setColor(SIDE_BLOCK_LINE, Color.parseColor("#DDD6FE"))
      setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, Color.parseColor("#EDE9FE"))
      setColor(HIGHLIGHTED_DELIMITERS_UNDERLINE, accent)
      setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, textPrimary)
      setColor(SCROLL_BAR_THUMB, Color.parseColor("#C7D0DC"))
      setColor(SCROLL_BAR_THUMB_PRESSED, accent)
      setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT)
      setColor(UNDERLINE, border)
      setColor(NON_PRINTABLE_CHAR, Color.parseColor("#CBD3DF"))
      setColor(COMMENT, Color.parseColor("#6B7485"))

      // Balanced crisp Light syntax tokens (>= 4.5:1 on white)
      setColor(KEYWORD, Color.parseColor("#C81E3A"))
      setColor(OPERATOR, Color.parseColor("#1D6FD6"))
      setColor(LITERAL, Color.parseColor("#0B7A4B"))
      setColor(TYPE_NAME, Color.parseColor("#B86E00"))
      setColor(ANNOTATION, Color.parseColor("#7C3AED"))
      setColor(FIELD, Color.parseColor("#0E7490"))
      setColor(FUNCTION_NAME, Color.parseColor("#1D6FD6"))
      setColor(IDENTIFIER_NAME, textPrimary)
      setColor(IDENTIFIER_VAR, textPrimary)
      setColor(XML_TAG, Color.parseColor("#0E7490"))
      setColor(ATTRIBUTE_NAME, Color.parseColor("#1D6FD6"))
      setColor(ATTRIBUTE_VALUE, Color.parseColor("#B86E00"))
      setColor(HTML_TAG, Color.parseColor("#0E7490"))

      setColor(COMPLETION_WND_BACKGROUND, surface)
      setColor(COMPLETION_WND_BG_CURRENT_ITEM, surfaceRaised)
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
      setColor(TODO_COMMENT, Color.parseColor("#B86E00"))
      setColor(FIXME_COMMENT, Color.parseColor("#D92D43"))
    }
  }

  override fun isDark(): Boolean = this.isInDarkMode
}
