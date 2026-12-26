package com.tom.rv2ide.ui.design

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.provider.Settings
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import com.tom.rv2ide.resources.R

/**
 * Centralized motion & animation engine honoring Android's Reduce Motion
 * (`ANIMATOR_DURATION_SCALE == 0f`) setting across all interactions, sheets, dialogs,
 * panels, list entries, shimmer placeholders, and streaming dots.
 */
object MotionHelper {

  const val DURATION_PRESS_MS = 120L
  const val DURATION_TOGGLE_MS = 150L
  const val DURATION_DIALOG_MS = 200L
  const val DURATION_SHEET_MS = 280L
  const val DURATION_TRANSITION_MS = 300L
  const val DURATION_PANEL_MS = 300L
  const val STAGGER_ITEM_MS = 40L

  private val decel = DecelerateInterpolator()
  private val spring = OvershootInterpolator(1.08f)

  @JvmStatic
  fun isReduceMotionEnabled(context: Context): Boolean {
    return try {
      val scale =
          Settings.Global.getFloat(
              context.contentResolver,
              Settings.Global.ANIMATOR_DURATION_SCALE,
              1f,
          )
      scale <= 0f
    } catch (_: Throwable) {
      false
    }
  }

  /** Button press spring: scales to 0.97f on press and springs back in 120ms. */
  @SuppressLint("ClickableViewAccessibility")
  @JvmStatic
  fun attachPressSpring(view: View) {
    view.setOnTouchListener { v, event ->
      if (isReduceMotionEnabled(v.context) || !v.isEnabled) return@setOnTouchListener false
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          v.animate().cancel()
          v.animate()
              .scaleX(0.97f)
              .scaleY(0.97f)
              .alpha(0.90f)
              .setDuration(DURATION_PRESS_MS)
              .setInterpolator(decel)
              .start()
        }
        MotionEvent.ACTION_UP,
        MotionEvent.ACTION_CANCEL -> {
          v.animate().cancel()
          v.animate()
              .scaleX(1f)
              .scaleY(1f)
              .alpha(1f)
              .setDuration(DURATION_PRESS_MS)
              .setInterpolator(spring)
              .start()
        }
      }
      false
    }
  }

  @JvmStatic
  fun animateDialogIn(view: View) {
    if (isReduceMotionEnabled(view.context)) {
      view.alpha = 1f
      view.scaleX = 1f
      view.scaleY = 1f
      return
    }
    view.alpha = 0f
    view.scaleX = 0.95f
    view.scaleY = 0.95f
    view.animate()
        .alpha(1f)
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(DURATION_DIALOG_MS)
        .setInterpolator(decel)
        .start()
  }

  @JvmStatic
  fun animateBottomSheetSpring(view: View) {
    if (isReduceMotionEnabled(view.context)) {
      view.alpha = 1f
      view.translationY = 0f
      return
    }
    view.alpha = 0.9f
    view.translationY = DesignTokens.dpF(view.context, 48f)
    view.animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(DURATION_SHEET_MS)
        .setInterpolator(spring)
        .start()
  }

  @JvmStatic
  fun animateTogglePulse(view: View) {
    if (isReduceMotionEnabled(view.context)) return
    view.animate().cancel()
    view.alpha = 0.72f
    view.animate().alpha(1f).setDuration(DURATION_TOGGLE_MS).setInterpolator(decel).start()
  }

  @JvmStatic
  fun animatePanelVisibility(view: View, show: Boolean, onDone: (() -> Unit)? = null) {
    view.animate().cancel()
    if (isReduceMotionEnabled(view.context)) {
      view.visibility = if (show) View.VISIBLE else View.GONE
      view.alpha = 1f
      view.translationY = 0f
      onDone?.invoke()
      return
    }
    if (show) {
      view.visibility = View.VISIBLE
      view.alpha = 0f
      view.translationY = DesignTokens.dpF(view.context, 12f)
      view.animate()
          .alpha(1f)
          .translationY(0f)
          .setDuration(DURATION_PANEL_MS)
          .setInterpolator(decel)
          .setListener(null)
          .withEndAction { onDone?.invoke() }
          .start()
    } else {
      view.animate()
          .alpha(0f)
          .setDuration(DURATION_TOGGLE_MS)
          .setInterpolator(decel)
          .setListener(
              object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                  view.visibility = View.GONE
                  view.alpha = 1f
                  onDone?.invoke()
                }
              }
          )
          .start()
    }
  }

  @JvmStatic
  fun animateItemEntry(view: View, index: Int) {
    if (isReduceMotionEnabled(view.context)) {
      view.alpha = 1f
      view.translationY = 0f
      return
    }
    val delay = (index.coerceIn(0, 10) * STAGGER_ITEM_MS)
    view.alpha = 0f
    view.translationY = DesignTokens.dpF(view.context, 8f)
    view.animate()
        .alpha(1f)
        .translationY(0f)
        .setStartDelay(delay)
        .setDuration(220L)
        .setInterpolator(decel)
        .start()
  }

  @JvmStatic
  fun staggerChildren(container: ViewGroup) {
    for (i in 0 until container.childCount) {
      val child = container.getChildAt(i)
      if (child.visibility == View.VISIBLE) {
        animateItemEntry(child, i)
      }
    }
  }
}

/**
 * Lightweight GPU-accelerated Shimmer placeholder matching card/row/account shapes.
 */
class ShimmerPlaceholderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

  var cornerRadiusDp: Float = 16f
  private val rect = RectF()
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var animator: ValueAnimator? = null
  private var progress: Float = 0f
  private val baseColor = ContextCompat.getColor(context, R.color.ds_shimmer_base)
  private val highlightColor = ContextCompat.getColor(context, R.color.ds_shimmer_highlight)

  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    rect.set(0f, 0f, w.toFloat(), h.toFloat())
    updateShader()
  }

  private fun updateShader() {
    val w = width.toFloat().coerceAtLeast(1f)
    val startX = -w + (2f * w * progress)
    paint.shader =
        LinearGradient(
            startX,
            0f,
            startX + w,
            0f,
            intArrayOf(baseColor, highlightColor, baseColor),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    startShimmer()
  }

  override fun onDetachedFromWindow() {
    stopShimmer()
    super.onDetachedFromWindow()
  }

  fun startShimmer() {
    if (MotionHelper.isReduceMotionEnabled(context)) {
      paint.shader = null
      paint.color = baseColor
      invalidate()
      return
    }
    if (animator?.isRunning == true) return
    animator =
        ValueAnimator.ofFloat(0f, 1f).apply {
          duration = 1150L
          repeatCount = ValueAnimator.INFINITE
          addUpdateListener {
            progress = it.animatedFraction
            if (width > 0) updateShader()
            invalidate()
          }
          start()
        }
  }

  fun stopShimmer() {
    animator?.cancel()
    animator = null
  }

  override fun onDraw(canvas: Canvas) {
    val r = DesignTokens.dpF(context, cornerRadiusDp)
    canvas.drawRoundRect(rect, r, r, paint)
  }
}

/**
 * Three crisp pulsing dots for AI Agent streaming / thinking state.
 */
class TypingDotsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

  private val dots = ArrayList<View>(3)
  private val animators = ArrayList<ObjectAnimator>(3)

  init {
    orientation = HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    val size = DesignTokens.dp(context, 6)
    val gap = DesignTokens.dp(context, 5)
    val dotColor = DesignTokens.accent(context)
    for (i in 0 until 3) {
      val dot =
          View(context).apply {
            background =
                android.graphics.drawable.GradientDrawable().apply {
                  shape = android.graphics.drawable.GradientDrawable.OVAL
                  setColor(dotColor)
                }
            layoutParams =
                LayoutParams(size, size).apply {
                  if (i > 0) marginStart = gap
                }
            alpha = 0.35f
          }
      dots.add(dot)
      addView(dot)
    }
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    startPulsing()
  }

  override fun onDetachedFromWindow() {
    stopPulsing()
    super.onDetachedFromWindow()
  }

  fun startPulsing() {
    stopPulsing()
    if (MotionHelper.isReduceMotionEnabled(context)) {
      dots.forEach { it.alpha = 0.85f }
      return
    }
    dots.forEachIndexed { idx, dot ->
      val anim =
          ObjectAnimator.ofFloat(dot, View.ALPHA, 0.28f, 1.0f, 0.28f).apply {
            duration = 900L
            startDelay = idx * 160L
            repeatCount = ValueAnimator.INFINITE
            start()
          }
      animators.add(anim)
    }
  }

  fun stopPulsing() {
    animators.forEach { it.cancel() }
    animators.clear()
  }
}
