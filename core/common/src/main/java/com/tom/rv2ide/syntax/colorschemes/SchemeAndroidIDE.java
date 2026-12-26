/*
 * This file is part of AndroidIDE.
 *
 * AndroidIDE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidIDE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 *
 */
package com.tom.rv2ide.syntax.colorschemes;

import android.content.Context;
import android.graphics.Color;
import io.github.rosemoe.sora.lang.styling.TextStyle;
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme;

/**
 * Base class for editor color schemes in AndroidIDE. If you're implementing a color scheme for the
 * IDE, this should be the base class instead of {@link EditorColorScheme}.
 *
 * @author Akash Yadav
 */
public class SchemeAndroidIDE extends EditorColorScheme {

  protected SchemeAndroidIDE() {}

  protected static int endColorId = EditorColorScheme.END_COLOR_ID;
  
  public static final int COMPLETION_WND_BG_CURRENT_ITEM = ++endColorId;
  public static final int COMPLETION_WND_TEXT_LABEL = ++endColorId;
  public static final int COMPLETION_WND_TEXT_TYPE = ++endColorId;
  public static final int COMPLETION_WND_TEXT_API = ++endColorId;
  public static final int COMPLETION_WND_TEXT_DETAIL = ++endColorId;
  
  public static final int LOG_TEXT_INFO = ++endColorId;
  public static final int LOG_TEXT_DEBUG = ++endColorId;
  public static final int LOG_TEXT_VERBOSE = ++endColorId;
  public static final int LOG_TEXT_ERROR = ++endColorId;
  public static final int LOG_TEXT_WARNING = ++endColorId;
  public static final int LOG_PRIORITY_FG_INFO = ++endColorId;
  public static final int LOG_PRIORITY_FG_DEBUG = ++endColorId;
  public static final int LOG_PRIORITY_FG_VERBOSE = ++endColorId;
  public static final int LOG_PRIORITY_FG_ERROR = ++endColorId;
  public static final int LOG_PRIORITY_FG_WARNING = ++endColorId;
  public static final int LOG_PRIORITY_BG_INFO = ++endColorId;
  public static final int LOG_PRIORITY_BG_DEBUG = ++endColorId;
  public static final int LOG_PRIORITY_BG_VERBOSE = ++endColorId;
  public static final int LOG_PRIORITY_BG_ERROR = ++endColorId;
  public static final int LOG_PRIORITY_BG_WARNING = ++endColorId;
  public static final int XML_TAG = ++endColorId;
  public static final int FIELD = ++endColorId;
  public static final int TYPE_NAME = ++endColorId;
  public static final int TODO_COMMENT = ++endColorId;
  public static final int FIXME_COMMENT = ++endColorId;

  /**
   * Delegates to {@link TextStyle#makeStyle(int)}
   *
   * @param id The color id.
   * @return The style flags.
   */
  public static long get(int id) {
    return TextStyle.makeStyle(id);
  }

  /**
   * Create style for keywords. Convenient method to avoid calling {@link TextStyle#makeStyle(int,
   * int, boolean, boolean, boolean)}
   *
   * @return The default style for keywords.
   */
  public static long forKeyword() {
    return TextStyle.makeStyle(KEYWORD, 0, true, false, false);
  }

  /**
   * Create style for string literals. The returned style sets the {@link
   * TextStyle#NO_COMPLETION_BIT}.
   *
   * @return The style for string literals.
   */
  public static long forString() {
    return TextStyle.makeStyle(LITERAL, true);
  }

  /**
   * Create color style for default comments.
   *
   * @return The style for {@link #COMMENT}.
   */
  public static long forComment() {
    return TextStyle.makeStyle(COMMENT, 0, false, true, false, true);
  }

  /**
   * Create style for the given id without completions.
   *
   * @param id The id to create style for.
   * @return The style for the id.
   */
  public static long withoutCompletion(int id) {
    return TextStyle.makeStyle(id, true);
  }

  public static SchemeAndroidIDE newInstance(Context context) {
    if (context == null) {
      return new SchemeAndroidIDE();
    }
    final var scheme = new DynamicColorScheme();
    scheme.apply(context);
    return scheme;
  }

  @Override
  public void applyDefault() {
    // Apply default colors
    super.applyDefault();

    // Unified Dark fallback palette matching CURSED ACS Design System
    setColor(WHOLE_BACKGROUND, 0xff0E1013);
    setColor(LINE_NUMBER_BACKGROUND, 0xff0E1013);
    setColor(MATCHED_TEXT_BACKGROUND, 0xff4D3816);
    setColor(SELECTED_TEXT_BACKGROUND, 0xff2B1F4D);
    setColor(LINE_DIVIDER, 0xff2A2F38);
    setColor(LINE_NUMBER, 0xff555E6E);
    setColor(LINE_NUMBER_CURRENT, 0xffECEEF2);
    setColor(LINE_NUMBER_PANEL, 0xff1E2229);
    setColor(LINE_NUMBER_PANEL_TEXT, 0xffECEEF2);
    setColor(TEXT_NORMAL, 0xffECEEF2);
    setColor(TEXT_SELECTED, 0xffffffff);
    setColor(SELECTION_INSERT, 0xff8B5CF6);
    setColor(SELECTION_HANDLE, 0xff8B5CF6);
    setColor(CURRENT_LINE, 0xff161B22);
    setColor(UNDERLINE, 0xff8B5CF6);
    setColor(SCROLL_BAR_THUMB, 0xff323844);
    setColor(SCROLL_BAR_THUMB_PRESSED, 0xff8B5CF6);
    setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT);
    setColor(BLOCK_LINE, 0xff252A33);
    setColor(BLOCK_LINE_CURRENT, 0xff4C3A7A);
    setColor(SIDE_BLOCK_LINE, 0xff362959);
    setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, 0xff2B1F4D);
    setColor(HIGHLIGHTED_DELIMITERS_UNDERLINE, 0xff8B5CF6);
    setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, 0xffffffff);
    setColor(COMPLETION_WND_BACKGROUND, 0xff1E2229);
    setColor(COMPLETION_WND_CORNER, 0xff2A2F38);
    setColor(NON_PRINTABLE_CHAR, 0xff3A4250);

    setColor(KEYWORD, 0xffFF7B89);
    setColor(OPERATOR, 0xff5AB0FF);
    setColor(LITERAL, 0xff34D399);
    setColor(TYPE_NAME, 0xffFFB454);
    setColor(ANNOTATION, 0xffC792EA);
    setColor(FIELD, 0xff7CE8B4);
    setColor(FUNCTION_NAME, 0xff5AB0FF);
    setColor(IDENTIFIER_NAME, 0xffECEEF2);
    setColor(IDENTIFIER_VAR, 0xffECEEF2);

    setColor(XML_TAG, 0xff34D399);
    setColor(ATTRIBUTE_NAME, 0xff5AB0FF);
    setColor(ATTRIBUTE_VALUE, 0xffFFB454);
    setColor(HTML_TAG, 0xff34D399);

    setColor(LOG_TEXT_ERROR, 0xffFF5C6C);
    setColor(LOG_TEXT_WARNING, 0xffFFB454);
    setColor(LOG_TEXT_INFO, 0xff34D399);
    setColor(LOG_TEXT_DEBUG, 0xff5AB0FF);
    setColor(LOG_TEXT_VERBOSE, 0xff9AA3B2);
    setColor(LOG_PRIORITY_FG_ERROR, 0xfff8f8f2);
    setColor(LOG_PRIORITY_FG_WARNING, 0xff282a36);
    setColor(LOG_PRIORITY_FG_INFO, 0xff282a36);
    setColor(LOG_PRIORITY_FG_DEBUG, 0xff282a36);
    setColor(LOG_PRIORITY_FG_VERBOSE, 0xff282a36);
    setColor(LOG_PRIORITY_BG_ERROR, 0xffff5555);
    setColor(LOG_PRIORITY_BG_WARNING, 0xfff1fa8c);
    setColor(LOG_PRIORITY_BG_INFO, 0xff50fa7b);
    setColor(LOG_PRIORITY_BG_DEBUG, 0xff8be9fd);
    setColor(LOG_PRIORITY_BG_VERBOSE, 0xffbd93f9);

    setColor(TODO_COMMENT, 0xfff1fa8c);
    setColor(FIXME_COMMENT, 0xffff5555);
    setColor(COMMENT, 0xff94a3b8);
  }

  @Override
  public boolean isDark() {
    return true;
  }
}