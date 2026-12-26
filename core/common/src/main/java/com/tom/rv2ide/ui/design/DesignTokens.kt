package com.tom.rv2ide.ui.design

import android.content.Context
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

/**
 * Centralized native Android Design System tokens for CURSED ACS.
 * Resolves Dark (#0E1013) and Light (#F7F8FA) palettes, Sora/Figtree/JetBrains Mono fonts,
 * corner radius scale, spacing scale, and button/card drawables consistently across all modules.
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

  @JvmStatic
  fun isDarkTheme(context: Context): Boolean {
    val tv = TypedValue()
    if (context.theme.resolveAttribute(R.attr.dsBg, tv, true)) {
      val bg = if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
      return ColorUtils.calculateLuminance(bg) < 0.45
    }
    if (context.theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, tv, true)) {
      val surf = if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
      return ColorUtils.calculateLuminance(surf) < 0.45
    }
    val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
    return mode == Configuration.UI_MODE_NIGHT_YES
  }

  @JvmStatic
  @ColorInt
  fun color(context: Context, attrRes: Int, darkDefault: Int, lightDefault: Int): Int {
    val tv = TypedValue()
    if (context.theme.resolveAttribute(attrRes, tv, true)) {
      return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
    }
    return if (isDarkTheme(context)) darkDefault else lightDefault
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
