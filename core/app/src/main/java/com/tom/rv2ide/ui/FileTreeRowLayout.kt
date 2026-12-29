package com.tom.rv2ide.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.LinearLayout
import com.tom.rv2ide.ui.design.DesignTokens
import kotlin.math.abs

/**
 * Dual-theme File Manager row that renders vertical nesting guides, active/multi-select accent bars,
 * and supports smooth horizontal swipe-right (Rename) / swipe-left (Delete) gestures.
 */
class FileTreeRowLayout
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

  private val density = context.resources.displayMetrics.density
  private val baseStartPx = 8f * density
  private val indentStepPx = 15f * density
  private val accentBarWidthPx = 3f * density
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private val swipeTriggerPx = 72f * density

  private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    strokeWidth = (1f * density).coerceAtLeast(1f)
    style = Paint.Style.STROKE
  }
  private val activeBgPaint = Paint().apply { style = Paint.Style.FILL }
  private val selectedBgPaint = Paint().apply { style = Paint.Style.FILL }
  private val multiSelectedBgPaint = Paint().apply { style = Paint.Style.FILL }
  private val accentPaint = Paint().apply { style = Paint.Style.FILL }

  private var lastThemeDark: Boolean? = null
  private var lastAccentColor: Int = 0

  var onSwipeRename: (() -> Unit)? = null
  var onSwipeDelete: (() -> Unit)? = null

  private var downX = 0f
  private var downY = 0f
  private var trackingSwipe = false

  var indentLevel: Int = 0
    set(value) {
      val clamped = value.coerceAtLeast(0)
      if (field != clamped) {
        field = clamped
        invalidate()
      }
    }

  var isActiveOpenFile: Boolean = false
    set(value) {
      if (field != value) {
        field = value
        invalidate()
      }
    }

  var isTreeSelected: Boolean = false
    set(value) {
      if (field != value) {
        field = value
        invalidate()
      }
    }

  var isMultiSelected: Boolean = false
    set(value) {
      if (field != value) {
        field = value
        invalidate()
      }
    }

  init {
    setWillNotDraw(false)
  }

  private fun syncPaints() {
    val dark = DesignTokens.isDarkTheme(context)
    val accentCol = DesignTokens.accent(context)
    if (lastThemeDark == dark && lastAccentColor == accentCol) return
    lastThemeDark = dark
    lastAccentColor = accentCol
    guidePaint.color = DesignTokens.border(context)
    activeBgPaint.color = DesignTokens.accentTint(context)
    selectedBgPaint.color = DesignTokens.surfaceRaised(context)
    multiSelectedBgPaint.color = DesignTokens.accentTint(context)
    accentPaint.color = accentCol
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (onSwipeRename == null && onSwipeDelete == null) {
      return super.onTouchEvent(event)
    }
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = event.x
        downY = event.y
        trackingSwipe = false
      }
      MotionEvent.ACTION_MOVE -> {
        val dx = event.x - downX
        val dy = event.y - downY
        if (!trackingSwipe && abs(dx) > touchSlop * 2f && abs(dx) > abs(dy) * 1.6f) {
          trackingSwipe = true
          parent?.requestDisallowInterceptTouchEvent(true)
        }
        if (trackingSwipe) {
          val maxPull = 96f * density
          translationX = dx.coerceIn(-maxPull, maxPull)
          return true
        }
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        if (trackingSwipe) {
          val finalTx = translationX
          trackingSwipe = false
          parent?.requestDisallowInterceptTouchEvent(false)
          animate().translationX(0f).setDuration(160L).start()
          if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (finalTx >= swipeTriggerPx) {
              onSwipeRename?.invoke()
              return true
            } else if (finalTx <= -swipeTriggerPx) {
              onSwipeDelete?.invoke()
              return true
            }
          }
          return true
        }
      }
    }
    return super.onTouchEvent(event)
  }

  override fun onDraw(canvas: Canvas) {
    syncPaints()
    val w = width.toFloat()
    val h = height.toFloat()
    if (isMultiSelected) {
      canvas.drawRect(0f, 0f, w, h, multiSelectedBgPaint)
      canvas.drawRect(0f, 2f * density, accentBarWidthPx, h - 2f * density, accentPaint)
    } else if (isActiveOpenFile) {
      canvas.drawRect(0f, 0f, w, h, activeBgPaint)
      canvas.drawRect(0f, 2f * density, accentBarWidthPx, h - 2f * density, accentPaint)
    } else if (isTreeSelected) {
      canvas.drawRect(0f, 0f, w, h, selectedBgPaint)
    }

    if (indentLevel > 0) {
      for (depth in 0 until indentLevel) {
        val x = baseStartPx + depth * indentStepPx + (indentStepPx * 0.45f)
        canvas.drawLine(x, 0f, x, h, guidePaint)
      }
    }

    super.onDraw(canvas)
  }
}
