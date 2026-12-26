package com.tom.rv2ide.ui.design

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.DrawableRes
import com.blankj.utilcode.util.ActivityUtils
import com.tom.rv2ide.resources.R
import java.lang.ref.WeakReference

/**
 * Unified floating bottom toast / snackbar card with Lucide icon (success/warning/error/info),
 * Figtree Medium copy, raised surface + 1dp border, and optional Undo pill button.
 */
object CursedToast {

  enum class Type {
    SUCCESS,
    WARNING,
    ERROR,
    INFO,
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private var currentToastRef: WeakReference<View>? = null
  private var dismissRunnable: Runnable? = null

  @JvmStatic
  @JvmOverloads
  fun show(
      context: Context?,
      message: CharSequence,
      type: Type = Type.INFO,
      durationMs: Long = 2600L,
      actionLabel: String? = null,
      onAction: (() -> Unit)? = null,
  ) {
    if (message.isBlank()) return
    val act = (context as? Activity) ?: ActivityUtils.getTopActivity() ?: return
    if (act.isFinishing || act.isDestroyed) return

    val run = Runnable {
      if (act.isFinishing || act.isDestroyed) return@Runnable
      val root = act.window?.decorView as? ViewGroup ?: return@Runnable
      dismissCurrent(immediate = true)

      val d = act.resources.displayMetrics.density
      fun px(v: Int) = (v * d).toInt()

      val accentColor =
          when (type) {
            Type.SUCCESS -> DesignTokens.success(act)
            Type.WARNING -> DesignTokens.warning(act)
            Type.ERROR -> DesignTokens.error(act)
            Type.INFO -> DesignTokens.info(act)
          }

      @DrawableRes
      val iconRes =
          when (type) {
            Type.SUCCESS -> R.drawable.ic_lucide_check_circle_2
            Type.WARNING -> R.drawable.ic_lucide_alert_triangle
            Type.ERROR -> R.drawable.ic_lucide_alert_circle
            Type.INFO -> R.drawable.ic_lucide_info
          }

      val card =
          LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = DesignTokens.dpF(act, 10f)
            setPadding(px(14), px(10), px(12), px(10))
            background =
                GradientDrawable().apply {
                  shape = GradientDrawable.RECTANGLE
                  cornerRadius = DesignTokens.dpF(act, 14f)
                  setColor(DesignTokens.surfaceRaised(act))
                  setStroke(px(1).coerceAtLeast(1), DesignTokens.border(act))
                }
            isClickable = true
            isFocusable = true
          }

      card.addView(
          ImageView(act).apply {
            setImageResource(iconRes)
            imageTintList = android.content.res.ColorStateList.valueOf(accentColor)
            layoutParams =
                LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
          }
      )

      card.addView(
          TextView(act).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = DesignTokens.figtreeMedium(act)
            setTextColor(DesignTokens.textPrimary(act))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams =
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
          }
      )

      if (!actionLabel.isNullOrBlank() && onAction != null) {
        val actionBtn =
            TextView(act).apply {
              text = actionLabel
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
              typeface = DesignTokens.figtreeSemibold(act)
              setTextColor(DesignTokens.onAccent(act))
              gravity = Gravity.CENTER
              minHeight = px(32)
              setPadding(px(12), px(4), px(12), px(4))
              background =
                  DesignTokens.pillDrawable(
                      act,
                      fillColor = DesignTokens.accent(act),
                      strokeColor = Color.TRANSPARENT,
                      strokeDp = 0,
                  )
              layoutParams =
                  LinearLayout.LayoutParams(
                          ViewGroup.LayoutParams.WRAP_CONTENT,
                          ViewGroup.LayoutParams.WRAP_CONTENT,
                      )
                      .apply { marginStart = px(10) }
              setOnClickListener {
                dismissCurrent(immediate = false)
                onAction()
              }
            }
        MotionHelper.attachPressSpring(actionBtn)
        card.addView(actionBtn)
      }

      val lp =
          FrameLayout.LayoutParams(
                  FrameLayout.LayoutParams.MATCH_PARENT,
                  FrameLayout.LayoutParams.WRAP_CONTENT,
                  Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
              )
              .apply {
                val side = px(16)
                val bottom = px(72)
                setMargins(side, px(12), side, bottom)
              }

      root.addView(card, lp)
      currentToastRef = WeakReference(card)

      if (!MotionHelper.isReduceMotionEnabled(act)) {
        card.alpha = 0f
        card.translationY = DesignTokens.dpF(act, 18f)
        card.animate().alpha(1f).translationY(0f).setDuration(200L).start()
      }

      val hideRun = Runnable { dismissCurrent(immediate = false) }
      dismissRunnable = hideRun
      mainHandler.postDelayed(hideRun, durationMs.coerceAtLeast(1200L))
    }

    if (Looper.myLooper() == Looper.getMainLooper()) {
      run.run()
    } else {
      mainHandler.post(run)
    }
  }

  @JvmStatic
  fun success(context: Context?, msg: CharSequence) = show(context, msg, Type.SUCCESS)

  @JvmStatic
  fun error(context: Context?, msg: CharSequence) = show(context, msg, Type.ERROR, durationMs = 3400L)

  @JvmStatic
  fun warning(context: Context?, msg: CharSequence) = show(context, msg, Type.WARNING)

  @JvmStatic
  fun info(context: Context?, msg: CharSequence) = show(context, msg, Type.INFO)

  @JvmStatic
  fun undo(context: Context?, msg: CharSequence, onUndo: () -> Unit) =
      show(context, msg, Type.INFO, durationMs = 4000L, actionLabel = "Undo", onAction = onUndo)

  @JvmStatic
  fun dismissCurrent(immediate: Boolean = false) {
    dismissRunnable?.let { mainHandler.removeCallbacks(it) }
    dismissRunnable = null
    val view = currentToastRef?.get() ?: return
    currentToastRef = null
    val parent = view.parent as? ViewGroup ?: return
    if (immediate || MotionHelper.isReduceMotionEnabled(view.context)) {
      parent.removeView(view)
    } else {
      view.animate()
          .alpha(0f)
          .translationY(DesignTokens.dpF(view.context, 12f))
          .setDuration(150L)
          .withEndAction { parent.removeView(view) }
          .start()
    }
  }
}
