/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Unified Obsidian 6dp-8dp rounded-square UI builders for dialogs, sheets, and popups.
 */

package com.tom.rv2ide.artificial.dialogs

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

object ObsidianDialogHelper {

    val BG_CANVAS = Color.parseColor("#0D0F12")
    val BG_SURFACE = Color.parseColor("#16191F")
    val BG_CHIP = Color.parseColor("#1D212A")
    val BG_CHIP_ACTIVE = Color.parseColor("#252B37")
    val BG_INDIGO_FILL = Color.parseColor("#1A2238")
    val STROKE_HAIRLINE = Color.parseColor("#282E3A")
    val STROKE_FOCUSED = Color.parseColor("#3E485C")
    val STROKE_INDIGO = Color.parseColor("#3A4D8F")
    val TEXT_PRIMARY = Color.parseColor("#F1F3F5")
    val TEXT_SECONDARY = Color.parseColor("#9AA3B2")
    val TEXT_MUTED = Color.parseColor("#6B7280")
    val ACCENT_INDIGO = Color.parseColor("#6E8BFF")
    val STATUS_SUCCESS = Color.parseColor("#3FB950")
    val STATUS_WARNING = Color.parseColor("#D29922")
    val STATUS_ERROR = Color.parseColor("#F85149")

    fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()

    fun roundedSurface(
        ctx: Context,
        fillColor: Int = BG_SURFACE,
        strokeColor: Int = STROKE_HAIRLINE,
        cornerDp: Int = 8,
        strokeDp: Int = 1
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, cornerDp).toFloat()
            setColor(fillColor)
            if (strokeDp > 0) {
                setStroke(dp(ctx, strokeDp), strokeColor)
            }
        }
    }

    fun rippleSurface(
        ctx: Context,
        fillColor: Int = BG_SURFACE,
        strokeColor: Int = STROKE_HAIRLINE,
        cornerDp: Int = 8,
        rippleColor: Int = Color.parseColor("#336E8BFF")
    ): RippleDrawable {
        val content = roundedSurface(ctx, fillColor, strokeColor, cornerDp, if (strokeColor != 0) 1 else 0)
        val mask = roundedSurface(ctx, Color.WHITE, 0, cornerDp, 0)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    fun createDialogShell(ctx: Context, paddingDp: Int = 16): LinearLayout {
        val p = dp(ctx, paddingDp)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p, p, p, p)
            background = roundedSurface(ctx, BG_CANVAS, STROKE_HAIRLINE, 8, 1)
        }
    }

    fun createHeader(
        ctx: Context,
        title: String,
        subtitle: String? = null,
        onClose: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(ctx).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrBlank()) {
            col.addView(TextView(ctx).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(TEXT_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(col)

        if (onClose != null) {
            val closeBtn = TextView(ctx).apply {
                text = "✕"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(TEXT_SECONDARY)
                gravity = Gravity.CENTER
                background = rippleSurface(ctx, BG_CHIP, STROKE_HAIRLINE, 6)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 28), dp(ctx, 28)).apply {
                    marginStart = dp(ctx, 8)
                }
                setOnClickListener { onClose() }
            }
            row.addView(closeBtn)
        }
        return row
    }

    fun createInput(
        ctx: Context,
        hintText: String,
        initialText: String = "",
        minLines: Int = 1,
        maxLines: Int = 6
    ): EditText {
        return EditText(ctx).apply {
            hint = hintText
            setText(initialText)
            if (initialText.isNotEmpty()) setSelection(initialText.length)
            setTextColor(TEXT_PRIMARY)
            setHintTextColor(TEXT_MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            this.minLines = minLines
            this.maxLines = maxLines
            gravity = if (minLines > 1) Gravity.TOP or Gravity.START else Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
            background = roundedSurface(ctx, BG_SURFACE, STROKE_HAIRLINE, 8, 1)
        }
    }

    fun createButton(
        ctx: Context,
        label: String,
        primary: Boolean = false,
        danger: Boolean = false,
        indigo: Boolean = false,
        heightDp: Int = 38,
        onClick: () -> Unit
    ): MaterialButton {
        val bgColor = when {
            danger -> Color.parseColor("#261316")
            primary -> TEXT_PRIMARY
            indigo -> BG_INDIGO_FILL
            else -> BG_CHIP
        }
        val fgColor = when {
            danger -> STATUS_ERROR
            primary -> BG_CANVAS
            indigo -> ACCENT_INDIGO
            else -> TEXT_PRIMARY
        }
        val borderColor = when {
            danger -> Color.parseColor("#522328")
            primary -> TEXT_PRIMARY
            indigo -> STROKE_INDIGO
            else -> STROKE_HAIRLINE
        }
        return MaterialButton(ctx).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(fgColor)
            backgroundTintList = ColorStateList.valueOf(bgColor)
            strokeColor = ColorStateList.valueOf(borderColor)
            strokeWidth = dp(ctx, 1)
            cornerRadius = dp(ctx, 6)
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            elevation = 0f
            stateListAnimator = null
            setPadding(dp(ctx, 14), 0, dp(ctx, 14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(ctx, heightDp)
            )
            setOnClickListener { onClick() }
        }
    }

    fun showCustomDialog(
        ctx: Context,
        contentView: View,
        widthPercent: Float = 0.92f,
        cancelable: Boolean = true,
        softInputAdjustResize: Boolean = false
    ): AlertDialog {
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setView(contentView)
            .setCancelable(cancelable)
            .create()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (softInputAdjustResize) {
                @Suppress("DEPRECATION")
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
            }
        }
        dialog.show()
        val widthPx = (ctx.resources.displayMetrics.widthPixels * widthPercent).toInt()
        dialog.window?.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }
}
