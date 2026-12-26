/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Unified Obsidian 6dp-8dp rounded-square UI builders for dialogs, sheets, and popups.
 */

package com.tom.rv2ide.artificial.dialogs

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.DesignTokens

/**
 * Legacy facade delegating all dialogs, inputs, surfaces, and pill buttons to the unified
 * dual-theme [CursedDialogHelper] & [DesignTokens] layer.
 */
object ObsidianDialogHelper {

  val BG_CANVAS = Color.parseColor("#0E1013")
  val BG_SURFACE = Color.parseColor("#16191E")
  val BG_CHIP = Color.parseColor("#1E2229")
  val BG_CHIP_ACTIVE = Color.parseColor("#252A33")
  val BG_INDIGO_FILL = Color.parseColor("#21183B")
  val STROKE_HAIRLINE = Color.parseColor("#2A2F38")
  val STROKE_FOCUSED = Color.parseColor("#8B5CF6")
  val STROKE_INDIGO = Color.parseColor("#8B5CF6")
  val TEXT_PRIMARY = Color.parseColor("#ECEEF2")
  val TEXT_SECONDARY = Color.parseColor("#9AA3B2")
  val TEXT_MUTED = Color.parseColor("#6E7787")
  val ACCENT_INDIGO = Color.parseColor("#8B5CF6")
  val STATUS_SUCCESS = Color.parseColor("#34D399")
  val STATUS_WARNING = Color.parseColor("#FFB454")
  val STATUS_ERROR = Color.parseColor("#FF5C6C")

  fun dp(ctx: Context, value: Int): Int = DesignTokens.dp(ctx, value)

  fun roundedSurface(
      ctx: Context,
      fillColor: Int = DesignTokens.surface(ctx),
      strokeColor: Int = DesignTokens.border(ctx),
      cornerDp: Int = 16,
      strokeDp: Int = 1,
  ): GradientDrawable =
      DesignTokens.roundedSurface(
          ctx,
          fillColor = adaptLegacyDarkColor(ctx, fillColor),
          strokeColor = adaptLegacyDarkColor(ctx, strokeColor),
          cornerDp = cornerDp,
          strokeDp = strokeDp,
      )

  fun rippleSurface(
      ctx: Context,
      fillColor: Int = DesignTokens.surface(ctx),
      strokeColor: Int = DesignTokens.border(ctx),
      cornerDp: Int = 16,
      @Suppress("UNUSED_PARAMETER") rippleColor: Int = DesignTokens.accentTint(ctx),
  ): RippleDrawable =
      DesignTokens.rippleSurface(
          ctx,
          fillColor = adaptLegacyDarkColor(ctx, fillColor),
          strokeColor = adaptLegacyDarkColor(ctx, strokeColor),
          cornerDp = cornerDp,
          strokeDp = if (strokeColor != 0) 1 else 0,
      )

  fun createDialogShell(ctx: Context, paddingDp: Int = 20): LinearLayout =
      CursedDialogHelper.createDialogShell(ctx, paddingDp)

  fun createHeader(
      ctx: Context,
      title: String,
      subtitle: String? = null,
      onClose: (() -> Unit)? = null,
  ): LinearLayout = CursedDialogHelper.createHeader(ctx, title, subtitle, onClose)

  fun createInput(
      ctx: Context,
      hintText: String,
      initialText: String = "",
      minLines: Int = 1,
      maxLines: Int = 6,
  ): EditText = CursedDialogHelper.createInput(ctx, hintText, initialText, minLines, maxLines)

  fun createButton(
      ctx: Context,
      label: String,
      primary: Boolean = false,
      danger: Boolean = false,
      indigo: Boolean = false,
      heightDp: Int = 40,
      onClick: () -> Unit,
  ): MaterialButton {
    val role =
        when {
          danger -> CursedDialogHelper.ButtonRole.DANGER
          primary -> CursedDialogHelper.ButtonRole.PRIMARY
          indigo -> CursedDialogHelper.ButtonRole.SECONDARY
          else -> CursedDialogHelper.ButtonRole.OUTLINE
        }
    return CursedDialogHelper.createPillButton(
        ctx = ctx,
        label = label,
        role = role,
        heightDp = heightDp,
        onClick = onClick,
    )
  }

  fun showCustomDialog(
      ctx: Context,
      contentView: View,
      widthPercent: Float = 0.92f,
      cancelable: Boolean = true,
      softInputAdjustResize: Boolean = false,
  ): AlertDialog =
      CursedDialogHelper.showCustomDialog(
          ctx = ctx,
          contentView = contentView,
          widthPercent = widthPercent,
          cancelable = cancelable,
          softInputAdjustResize = softInputAdjustResize,
      )

  private fun adaptLegacyDarkColor(ctx: Context, color: Int): Int {
    if (DesignTokens.isDarkTheme(ctx)) return color
    return when (color) {
      BG_CANVAS -> DesignTokens.bg(ctx)
      BG_SURFACE -> DesignTokens.surface(ctx)
      BG_CHIP, BG_CHIP_ACTIVE -> DesignTokens.surfaceRaised(ctx)
      BG_INDIGO_FILL -> DesignTokens.accentTint(ctx)
      STROKE_HAIRLINE -> DesignTokens.border(ctx)
      STROKE_FOCUSED, STROKE_INDIGO, ACCENT_INDIGO -> DesignTokens.accent(ctx)
      STATUS_SUCCESS -> DesignTokens.success(ctx)
      TEXT_PRIMARY -> DesignTokens.textPrimary(ctx)
      TEXT_SECONDARY, TEXT_MUTED -> DesignTokens.textSecondary(ctx)
      STATUS_WARNING -> DesignTokens.warning(ctx)
      STATUS_ERROR -> DesignTokens.error(ctx)
      else -> color
    }
  }
}
