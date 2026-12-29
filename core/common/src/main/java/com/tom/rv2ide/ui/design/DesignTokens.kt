package com.tom.rv2ide.ui.design

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.TouchDelegate
import android.view.View
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.ui.themes.IDETheme
import com.tom.rv2ide.ui.themes.IThemeManager

/**
 * Centralized native Android Design System tokens for CURSED ACS.
 * Resolves Dark & Light palettes dynamically across EVERY selectable [IDETheme] (plus Material You),
 * Sora/Figtree/JetBrains Mono fonts, corner radius scale, spacing scale, and drawables.
 */
object DesignTokens {

  // Dark palette constants (fallback)
  const val DARK_BG = 0xFF0E1013.toInt()
  const val DARK_SURFACE = 0xFF16191E.toInt()
  const val DARK_SURFACE_RAISED = 0xFF1E2229.toInt()
  const val DARK_BORDER = 0xFF2A2F38.toInt()
  const val DARK_TEXT_PRIMARY = 0xFFECEEF2.toInt()
  const val DARK_TEXT_SECONDARY = 0xFF9AA3B2.toInt()
  const val DARK_ACCENT = 0xFF8B5CF6.toInt()
  const val DARK_ACCENT_SOFT = 0xFFA78BFA.toInt()
  const val DARK_ACCENT_PRESSED = 0xFF7C3AED.toInt()
  const val DARK_ON_ACCENT = 0xFFFFFFFF.toInt()
  const val DARK_ACCENT_TINT = 0xFF21183B.toInt()
  const val DARK_ACCENT_SECONDARY = 0xFFFFB454.toInt()
  const val DARK_SUCCESS = 0xFF34D399.toInt()
  const val DARK_SUCCESS_TINT = 0xFF122920.toInt()
  const val DARK_WARNING = 0xFFFFB454.toInt()
  const val DARK_ERROR = 0xFFFF5C6C.toInt()
  const val DARK_ERROR_TINT = 0xFF2D1519.toInt()
  const val DARK_INFO = 0xFF5AB0FF.toInt()
  const val DARK_INFO_TINT = 0xFF152436.toInt()

  // Light palette constants (fallback)
  const val LIGHT_BG = 0xFFF7F8FA.toInt()
  const val LIGHT_SURFACE = 0xFFFFFFFF.toInt()
  const val LIGHT_SURFACE_RAISED = 0xFFEEF1F5.toInt()
  const val LIGHT_BORDER = 0xFFDDE2EA.toInt()
  const val LIGHT_TEXT_PRIMARY = 0xFF14171C.toInt()
  const val LIGHT_TEXT_SECONDARY = 0xFF5B6472.toInt()
  const val LIGHT_ACCENT = 0xFF7C3AED.toInt()
  const val LIGHT_ACCENT_PRESSED = 0xFF6D28D9.toInt()
  const val LIGHT_ON_ACCENT = 0xFFFFFFFF.toInt()
  const val LIGHT_ACCENT_TINT = 0xFFEDE9FE.toInt()
  const val LIGHT_ACCENT_SECONDARY = 0xFFB86E00.toInt()
  const val LIGHT_SUCCESS = 0xFF22C55E.toInt()
  const val LIGHT_SUCCESS_TINT = 0xFFDCFCE7.toInt()
  const val LIGHT_WARNING = 0xFFB86E00.toInt()
  const val LIGHT_ERROR = 0xFFD92D43.toInt()
  const val LIGHT_ERROR_TINT = 0xFFFDECEE.toInt()
  const val LIGHT_INFO = 0xFF1D6FD6.toInt()
  const val LIGHT_INFO_TINT = 0xFFEBF3FE.toInt()

  // Radii in dp (iPhone / iOS-style tight corners)
  const val RADIUS_TAG_DP = 8
  const val RADIUS_INPUT_DP = 10
  const val RADIUS_ROW_DP = 10
  const val RADIUS_CODE_DP = 10
  const val RADIUS_CARD_DP = 14
  const val RADIUS_DIALOG_DP = 16
  const val RADIUS_SHEET_DP = 20
  const val RADIUS_PILL_DP = 10

  private fun unwrapActivity(context: Context): Activity? {
    var cur: Context? = context
    var hops = 0
    while (cur is ContextWrapper && hops < 12) {
      if (cur is Activity) return cur
      cur = cur.baseContext
      hops++
    }
    return null
  }

  private fun activeTheme(): IDETheme =
      runCatching { IThemeManager.getInstance().getCurrentTheme() }.getOrDefault(IDETheme.DEFAULT)

  private fun resolveThemeAttr(context: Context, attrRes: Int): Int? {
    val tv = TypedValue()
    if (context.theme.resolveAttribute(attrRes, tv, true)) {
      return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
    }
    return null
  }

  @JvmStatic
  fun isDarkTheme(context: Context): Boolean {
    if (unwrapActivity(context) != null) {
      val tv = TypedValue()
      if (context.theme.resolveAttribute(R.attr.dsBg, tv, true)) {
        val bg = if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
        return ColorUtils.calculateLuminance(bg) < 0.45
      }
      if (context.theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, tv, true)) {
        val surf = if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
        return ColorUtils.calculateLuminance(surf) < 0.45
      }
    }
    return runCatching { ThemePreferenceManager.isDarkActive(context) }
        .getOrElse {
          val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
          mode == Configuration.UI_MODE_NIGHT_YES
        }
  }

  private fun resolveMaterialYouAttr(context: Context, attrRes: Int): Int? {
    val mapped =
        when (attrRes) {
          R.attr.dsBg -> android.R.attr.colorBackground
          R.attr.dsSurface -> com.google.android.material.R.attr.colorSurface
          R.attr.dsSurfaceRaised -> com.google.android.material.R.attr.colorSurfaceContainerHigh
          R.attr.dsBorder -> com.google.android.material.R.attr.colorOutlineVariant
          R.attr.dsTextPrimary -> com.google.android.material.R.attr.colorOnSurface
          R.attr.dsTextSecondary -> com.google.android.material.R.attr.colorOnSurfaceVariant
          R.attr.dsAccent -> androidx.appcompat.R.attr.colorPrimary
          R.attr.dsOnAccent -> com.google.android.material.R.attr.colorOnPrimary
          R.attr.dsAccentTint -> com.google.android.material.R.attr.colorPrimaryContainer
          R.attr.dsAccentSecondary -> com.google.android.material.R.attr.colorSecondary
          R.attr.dsError -> androidx.appcompat.R.attr.colorError
          R.attr.dsErrorTint -> com.google.android.material.R.attr.colorErrorContainer
          R.attr.dsInfo -> com.google.android.material.R.attr.colorTertiary
          R.attr.dsInfoTint -> com.google.android.material.R.attr.colorTertiaryContainer
          else -> 0
        }
    if (mapped == 0) return null
    return resolveThemeAttr(context, mapped)
  }

  private fun paletteFallback(theme: IDETheme, isDark: Boolean, attrRes: Int): Int? {
    return when (theme) {
      IDETheme.CYAN_CREAM ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF0B1316.toInt()
              R.attr.dsSurface -> 0xFF0F1A1E.toInt()
              R.attr.dsSurfaceRaised -> 0xFF1E3038.toInt()
              R.attr.dsBorder -> 0xFF263238.toInt()
              R.attr.dsTextPrimary -> 0xFFE0F7FA.toInt()
              R.attr.dsTextSecondary -> 0xFFB0BEC5.toInt()
              R.attr.dsAccent -> 0xFF00BCD4.toInt()
              R.attr.dsOnAccent -> 0xFF002022.toInt()
              R.attr.dsAccentTint -> 0xFF004D40.toInt()
              R.attr.dsAccentSecondary -> 0xFF26C6DA.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFFAF8F5.toInt()
              R.attr.dsSurface -> 0xFFFAF8F5.toInt()
              R.attr.dsSurfaceRaised -> 0xFFEFECE4.toInt()
              R.attr.dsBorder -> 0xFFCBD0D2.toInt()
              R.attr.dsTextPrimary -> 0xFF1A1C1E.toInt()
              R.attr.dsTextSecondary -> 0xFF45494A.toInt()
              R.attr.dsAccent -> 0xFF00838F.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFB2EBF2.toInt()
              R.attr.dsAccentSecondary -> 0xFF0097A7.toInt()
              else -> null
            }
          }
      IDETheme.CRIMSON_BLACK ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF000000.toInt()
              R.attr.dsSurface -> 0xFF0B0B0E.toInt()
              R.attr.dsSurfaceRaised -> 0xFF141419.toInt()
              R.attr.dsBorder -> 0xFF240B0F.toInt()
              R.attr.dsTextPrimary -> 0xFFF1ECEE.toInt()
              R.attr.dsTextSecondary -> 0xFFA8989B.toInt()
              R.attr.dsAccent -> 0xFFFF2A55.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFF2A080E.toInt()
              R.attr.dsAccentSecondary -> 0xFFD83A56.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFFAFAFA.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFEFE4E6.toInt()
              R.attr.dsBorder -> 0xFFCAC4D0.toInt()
              R.attr.dsTextPrimary -> 0xFF1C1B1F.toInt()
              R.attr.dsTextSecondary -> 0xFF49454F.toInt()
              R.attr.dsAccent -> 0xFFC62828.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFFFEBEE.toInt()
              R.attr.dsAccentSecondary -> 0xFFD32F2F.toInt()
              else -> null
            }
          }
      IDETheme.SLATE_GREY ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF121214.toInt()
              R.attr.dsSurface -> 0xFF16171B.toInt()
              R.attr.dsSurfaceRaised -> 0xFF282930.toInt()
              R.attr.dsBorder -> 0xFF44474F.toInt()
              R.attr.dsTextPrimary -> 0xFFE2E2E6.toInt()
              R.attr.dsTextSecondary -> 0xFFC4C6CF.toInt()
              R.attr.dsAccent -> 0xFF9ECAFF.toInt()
              R.attr.dsOnAccent -> 0xFF003258.toInt()
              R.attr.dsAccentTint -> 0xFF00497D.toInt()
              R.attr.dsAccentSecondary -> 0xFFB6C4FF.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFF8FAFC.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFE2E8F0.toInt()
              R.attr.dsBorder -> 0xFFCBD5E1.toInt()
              R.attr.dsTextPrimary -> 0xFF0F172A.toInt()
              R.attr.dsTextSecondary -> 0xFF475569.toInt()
              R.attr.dsAccent -> 0xFF2563EB.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFDBEAFE.toInt()
              R.attr.dsAccentSecondary -> 0xFF475569.toInt()
              else -> null
            }
          }
      IDETheme.KELIVO_SLEEK ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF0D0F12.toInt()
              R.attr.dsSurface -> 0xFF161922.toInt()
              R.attr.dsSurfaceRaised -> 0xFF252A38.toInt()
              R.attr.dsBorder -> 0xFF2E3444.toInt()
              R.attr.dsTextPrimary -> 0xFFF3F4F6.toInt()
              R.attr.dsTextSecondary -> 0xFF94A3B8.toInt()
              R.attr.dsAccent -> 0xFF8B5CF6.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFF2E1E54.toInt()
              R.attr.dsAccentSecondary -> 0xFFA78BFA.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFF8FAFC.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFE2E8F0.toInt()
              R.attr.dsBorder -> 0xFFCBD5E1.toInt()
              R.attr.dsTextPrimary -> 0xFF0F172A.toInt()
              R.attr.dsTextSecondary -> 0xFF475569.toInt()
              R.attr.dsAccent -> 0xFF7C3AED.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFEDE9FE.toInt()
              R.attr.dsAccentSecondary -> 0xFF8B5CF6.toInt()
              else -> null
            }
          }
      IDETheme.BLUE_WAVE ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF1B1B1F.toInt()
              R.attr.dsSurface -> 0xFF1B1B1F.toInt()
              R.attr.dsSurfaceRaised -> 0xFF232631.toInt()
              R.attr.dsBorder -> 0xFF323646.toInt()
              R.attr.dsTextPrimary -> 0xFFE4E2E6.toInt()
              R.attr.dsTextSecondary -> 0xFFC5C6D0.toInt()
              R.attr.dsAccent -> 0xFFB1C5FF.toInt()
              R.attr.dsOnAccent -> 0xFF172E60.toInt()
              R.attr.dsAccentTint -> 0xFF304578.toInt()
              R.attr.dsAccentSecondary -> 0xFFC0C6DD.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFFEFBFF.toInt()
              R.attr.dsSurface -> 0xFFFEFBFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFEDF1FB.toInt()
              R.attr.dsBorder -> 0xFFD0D7E8.toInt()
              R.attr.dsTextPrimary -> 0xFF1B1B1F.toInt()
              R.attr.dsTextSecondary -> 0xFF44464F.toInt()
              R.attr.dsAccent -> 0xFF485D92.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFDAE2FF.toInt()
              R.attr.dsAccentSecondary -> 0xFF585E71.toInt()
              else -> null
            }
          }
      IDETheme.GREENISH ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF1A1C1A.toInt()
              R.attr.dsSurface -> 0xFF151C17.toInt()
              R.attr.dsSurfaceRaised -> 0xFF202B24.toInt()
              R.attr.dsBorder -> 0xFF2E3D33.toInt()
              R.attr.dsTextPrimary -> 0xFFE1F0E6.toInt()
              R.attr.dsTextSecondary -> 0xFFAFC4B6.toInt()
              R.attr.dsAccent -> 0xFF81C784.toInt()
              R.attr.dsOnAccent -> 0xFF1B5E20.toInt()
              R.attr.dsAccentTint -> 0xFF1B5E20.toInt()
              R.attr.dsAccentSecondary -> 0xFF80CBC4.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFF1F8F4.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFE4F0E8.toInt()
              R.attr.dsBorder -> 0xFFC5DBD0.toInt()
              R.attr.dsTextPrimary -> 0xFF1A1C1A.toInt()
              R.attr.dsTextSecondary -> 0xFF3E4940.toInt()
              R.attr.dsAccent -> 0xFF2E7D32.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFC8E6C9.toInt()
              R.attr.dsAccentSecondary -> 0xFF00695C.toInt()
              else -> null
            }
          }
      IDETheme.SUNNY_GLOW ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF1E1B19.toInt()
              R.attr.dsSurface -> 0xFF25201C.toInt()
              R.attr.dsSurfaceRaised -> 0xFF312A25.toInt()
              R.attr.dsBorder -> 0xFF453D37.toInt()
              R.attr.dsTextPrimary -> 0xFFE8E1DD.toInt()
              R.attr.dsTextSecondary -> 0xFFCCC5C2.toInt()
              R.attr.dsAccent -> 0xFFDCC2AE.toInt()
              R.attr.dsOnAccent -> 0xFF3D2D1F.toInt()
              R.attr.dsAccentTint -> 0xFF564334.toInt()
              R.attr.dsAccentSecondary -> 0xFFE2C0A5.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFFFFBFF.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFF4ECE6.toInt()
              R.attr.dsBorder -> 0xFFE0D3CA.toInt()
              R.attr.dsTextPrimary -> 0xFF1E1B19.toInt()
              R.attr.dsTextSecondary -> 0xFF4A4644.toInt()
              R.attr.dsAccent -> 0xFF6F5A4A.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFF9DDC9.toInt()
              R.attr.dsAccentSecondary -> 0xFF735943.toInt()
              else -> null
            }
          }
      IDETheme.VSCODE ->
          if (isDark) {
            when (attrRes) {
              R.attr.dsBg -> 0xFF1E1E1E.toInt()
              R.attr.dsSurface -> 0xFF252526.toInt()
              R.attr.dsSurfaceRaised -> 0xFF2D2D30.toInt()
              R.attr.dsBorder -> 0xFF3E3E42.toInt()
              R.attr.dsTextPrimary -> 0xFFE4E4E4.toInt()
              R.attr.dsTextSecondary -> 0xFFCCCCCC.toInt()
              R.attr.dsAccent -> 0xFF4FC3F7.toInt()
              R.attr.dsOnAccent -> 0xFF003258.toInt()
              R.attr.dsAccentTint -> 0xFF01579B.toInt()
              R.attr.dsAccentSecondary -> 0xFFCE93D8.toInt()
              else -> null
            }
          } else {
            when (attrRes) {
              R.attr.dsBg -> 0xFFF8F9FB.toInt()
              R.attr.dsSurface -> 0xFFFFFFFF.toInt()
              R.attr.dsSurfaceRaised -> 0xFFECEFF4.toInt()
              R.attr.dsBorder -> 0xFFD4D8E0.toInt()
              R.attr.dsTextPrimary -> 0xFF1E1E1E.toInt()
              R.attr.dsTextSecondary -> 0xFF424242.toInt()
              R.attr.dsAccent -> 0xFF007ACC.toInt()
              R.attr.dsOnAccent -> 0xFFFFFFFF.toInt()
              R.attr.dsAccentTint -> 0xFFE3F2FD.toInt()
              R.attr.dsAccentSecondary -> 0xFF6A1B9A.toInt()
              else -> null
            }
          }
      IDETheme.OBSIDIAN, IDETheme.MATERIAL_YOU -> null
    }
  }

  @JvmStatic
  @ColorInt
  fun color(context: Context, attrRes: Int, darkDefault: Int, lightDefault: Int): Int {
    val theme = activeTheme()
    val hasActivityTheme = unwrapActivity(context) != null
    if (theme == IDETheme.MATERIAL_YOU && hasActivityTheme) {
      resolveMaterialYouAttr(context, attrRes)?.let { return it }
    }
    if (hasActivityTheme && theme != IDETheme.MATERIAL_YOU) {
      resolveThemeAttr(context, attrRes)?.let { return it }
    }
    val isDark = isDarkTheme(context)
    paletteFallback(theme, isDark, attrRes)?.let { return it }
    return if (isDark) darkDefault else lightDefault
  }

  @JvmStatic @ColorInt fun bg(c: Context): Int = color(c, R.attr.dsBg, DARK_BG, LIGHT_BG)
  @JvmStatic @ColorInt fun surface(c: Context): Int = color(c, R.attr.dsSurface, DARK_SURFACE, LIGHT_SURFACE)
  @JvmStatic @ColorInt fun surfaceRaised(c: Context): Int = color(c, R.attr.dsSurfaceRaised, DARK_SURFACE_RAISED, LIGHT_SURFACE_RAISED)
  @JvmStatic @ColorInt fun border(c: Context): Int = color(c, R.attr.dsBorder, DARK_BORDER, LIGHT_BORDER)
  @JvmStatic @ColorInt fun textPrimary(c: Context): Int = color(c, R.attr.dsTextPrimary, DARK_TEXT_PRIMARY, LIGHT_TEXT_PRIMARY)
  @JvmStatic @ColorInt fun textSecondary(c: Context): Int = color(c, R.attr.dsTextSecondary, DARK_TEXT_SECONDARY, LIGHT_TEXT_SECONDARY)
  @JvmStatic @ColorInt fun accent(c: Context): Int = color(c, R.attr.dsAccent, DARK_ACCENT, LIGHT_ACCENT)
  @JvmStatic @ColorInt fun onAccent(c: Context): Int = color(c, R.attr.dsOnAccent, DARK_ON_ACCENT, LIGHT_ON_ACCENT)
  @JvmStatic @ColorInt fun accentTint(c: Context): Int = color(c, R.attr.dsAccentTint, DARK_ACCENT_TINT, LIGHT_ACCENT_TINT)
  @JvmStatic @ColorInt fun accentSecondary(c: Context): Int = color(c, R.attr.dsAccentSecondary, DARK_ACCENT_SECONDARY, LIGHT_ACCENT_SECONDARY)
  @JvmStatic @ColorInt fun success(c: Context): Int = color(c, R.attr.dsSuccess, DARK_SUCCESS, LIGHT_SUCCESS)
  @JvmStatic @ColorInt fun successTint(c: Context): Int = color(c, R.attr.dsSuccessTint, DARK_SUCCESS_TINT, LIGHT_SUCCESS_TINT)
  @JvmStatic @ColorInt fun warning(c: Context): Int = color(c, R.attr.dsWarning, DARK_WARNING, LIGHT_WARNING)
  @JvmStatic @ColorInt fun warningTint(c: Context): Int = color(c, R.attr.dsWarningTint, 0xFF2C2214.toInt(), 0xFFFEF6E6.toInt())
  @JvmStatic @ColorInt fun error(c: Context): Int = color(c, R.attr.dsError, DARK_ERROR, LIGHT_ERROR)
  @JvmStatic @ColorInt fun errorTint(c: Context): Int = color(c, R.attr.dsErrorTint, DARK_ERROR_TINT, LIGHT_ERROR_TINT)
  @JvmStatic @ColorInt fun info(c: Context): Int = color(c, R.attr.dsInfo, DARK_INFO, LIGHT_INFO)
  @JvmStatic @ColorInt fun infoTint(c: Context): Int = color(c, R.attr.dsInfoTint, DARK_INFO_TINT, LIGHT_INFO_TINT)

  @JvmStatic
  fun dp(context: Context, value: Int): Int =
      TypedValue.applyDimension(
              TypedValue.COMPLEX_UNIT_DIP,
              value.toFloat(),
              context.resources.displayMetrics,
          )
          .toInt()

  @JvmStatic
  fun dpF(context: Context, value: Float): Float =
      TypedValue.applyDimension(
          TypedValue.COMPLEX_UNIT_DIP,
          value,
          context.resources.displayMetrics,
      )

  @JvmStatic
  fun soraMedium(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.sora_medium) }.getOrNull()
          ?: Typeface.DEFAULT_BOLD

  @JvmStatic
  fun soraSemibold(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.sora_semibold) }.getOrNull()
          ?: Typeface.DEFAULT_BOLD

  @JvmStatic
  fun figtreeRegular(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.figtree_regular) }.getOrNull()
          ?: Typeface.SANS_SERIF

  @JvmStatic
  fun figtreeMedium(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.figtree_medium) }.getOrNull()
          ?: Typeface.SANS_SERIF

  @JvmStatic
  fun figtreeSemibold(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.figtree_semibold) }.getOrNull()
          ?: Typeface.DEFAULT_BOLD

  @JvmStatic
  fun jetbrainsMonoRegular(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono_regular) }.getOrNull()
          ?: Typeface.MONOSPACE

  @JvmStatic
  fun jetbrainsMonoMedium(context: Context): Typeface =
      runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono_medium) }.getOrNull()
          ?: Typeface.MONOSPACE

  @JvmStatic
  fun roundedSurface(
      context: Context,
      @ColorInt fillColor: Int = surface(context),
      @ColorInt strokeColor: Int = border(context),
      cornerDp: Int = RADIUS_CARD_DP,
      strokeDp: Int = 1,
  ): GradientDrawable {
    return GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      cornerRadius = if (cornerDp >= 900) dpF(context, 999f) else dpF(context, cornerDp.toFloat())
      setColor(fillColor)
      if (strokeDp > 0 && strokeColor != Color.TRANSPARENT) {
        setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeColor)
      }
    }
  }

  @JvmStatic
  fun topRoundedSheet(
      context: Context,
      @ColorInt fillColor: Int = surface(context),
      @ColorInt strokeColor: Int = border(context),
      cornerDp: Int = RADIUS_SHEET_DP,
  ): GradientDrawable {
    val r = dpF(context, cornerDp.toFloat())
    return GradientDrawable().apply {
      shape = GradientDrawable.RECTANGLE
      cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
      setColor(fillColor)
      if (strokeColor != Color.TRANSPARENT) {
        setStroke(dp(context, 1).coerceAtLeast(1), strokeColor)
      }
    }
  }

  @JvmStatic
  fun rippleSurface(
      context: Context,
      @ColorInt fillColor: Int = surface(context),
      @ColorInt strokeColor: Int = border(context),
      cornerDp: Int = RADIUS_CARD_DP,
      strokeDp: Int = 1,
  ): RippleDrawable {
    val rippleCol = ColorUtils.setAlphaComponent(accent(context), 38)
    val content = roundedSurface(context, fillColor, strokeColor, cornerDp, strokeDp)
    val mask = roundedSurface(context, Color.WHITE, Color.TRANSPARENT, cornerDp, 0)
    return RippleDrawable(ColorStateList.valueOf(rippleCol), content, mask)
  }

  @JvmStatic
  fun pillDrawable(
      context: Context,
      @ColorInt fillColor: Int = surfaceRaised(context),
      @ColorInt strokeColor: Int = border(context),
      strokeDp: Int = 1,
  ): RippleDrawable = rippleSurface(context, fillColor, strokeColor, RADIUS_PILL_DP, strokeDp)

  /** Ensures minimum 48dp x 48dp accessible touch target on smaller visual controls. */
  @JvmStatic
  fun ensureMinTapTarget(view: View, minDp: Int = 48) {
    val parent = view.parent as? View ?: return
    val minPx = dp(view.context, minDp)
    parent.post {
      val rect = android.graphics.Rect()
      view.getHitRect(rect)
      val dw = ((minPx - rect.width()) / 2).coerceAtLeast(0)
      val dh = ((minPx - rect.height()) / 2).coerceAtLeast(0)
      if (dw > 0 || dh > 0) {
        rect.inset(-dw, -dh)
        parent.touchDelegate = TouchDelegate(rect, view)
      }
    }
  }
}
