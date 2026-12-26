package com.tom.rv2ide.artificial.quota

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Lightweight circular Red/Green quota indicator ring (24dp x 24dp default, 2.5dp stroke).
 * Zero allocations in [onDraw].
 *
 * - Green (#3FB950): remaining quota fraction
 * - Red (#F85149): used / consumed quota fraction (starting at 12 o'clock, clockwise)
 * - Amber (#D29922) / Red split: temporary HTTP 429 cooldown
 * - Muted Track (#282E3A): unchecked / loading
 */
class QuotaRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class RingState {
        UNCHECKED,
        HEALTHY_UNLIMITED,
        USAGE_RATIO,
        RATE_LIMITED,
        EXHAUSTED
    }

    private val density = context.resources.displayMetrics.density
    private val defaultSizePx = (24f * density + 0.5f).toInt()
    private val strokePx = 2.5f * density

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = COLOR_TRACK
    }

    private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = COLOR_GREEN
    }

    private val redPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = COLOR_RED
    }

    private val amberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        color = COLOR_AMBER
    }

    private val arcRect = RectF()
    private var ringState: RingState = RingState.UNCHECKED
    private var usedFraction: Float = 0f

    fun setQuotaState(state: RingState, usedFraction: Float? = null) {
        val clamped = usedFraction?.coerceIn(0f, 1f) ?: 0f
        if (ringState == state && kotlin.math.abs(this.usedFraction - clamped) < 0.001f) {
            return
        }
        ringState = state
        this.usedFraction = clamped
        invalidate()
    }

    fun bindFromUsage(
        usedPercent: Float?,
        isExhausted: Boolean,
        isRateLimited: Boolean,
        isHealthyUnknown: Boolean = false
    ) {
        when {
            isExhausted -> setQuotaState(RingState.EXHAUSTED, 1f)
            isRateLimited -> setQuotaState(RingState.RATE_LIMITED, usedPercent ?: 0.5f)
            usedPercent != null -> setQuotaState(RingState.USAGE_RATIO, usedPercent.coerceIn(0f, 1f))
            isHealthyUnknown -> setQuotaState(RingState.HEALTHY_UNLIMITED, 0f)
            else -> setQuotaState(RingState.UNCHECKED, 0f)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(defaultSizePx, widthMeasureSpec)
        val h = resolveSize(defaultSizePx, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val pad = strokePx * 0.6f + maxOf(paddingLeft, paddingRight, paddingTop, paddingBottom)
        val size = minOf(w, h).toFloat()
        val left = (w - size) * 0.5f + pad
        val top = (h - size) * 0.5f + pad
        val right = (w + size) * 0.5f - pad
        val bottom = (h + size) * 0.5f - pad
        if (right > left && bottom > top) {
            arcRect.set(left, top, right, bottom)
        } else {
            arcRect.set(strokePx, strokePx, maxOf(strokePx * 2f, w - strokePx), maxOf(strokePx * 2f, h - strokePx))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (arcRect.width() <= 0f || arcRect.height() <= 0f) return

        trackPaint.color = com.tom.rv2ide.ui.design.DesignTokens.border(context)
        greenPaint.color = com.tom.rv2ide.ui.design.DesignTokens.success(context)
        redPaint.color = com.tom.rv2ide.ui.design.DesignTokens.error(context)
        amberPaint.color = com.tom.rv2ide.ui.design.DesignTokens.warning(context)

        when (ringState) {
            RingState.UNCHECKED -> {
                canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
            }
            RingState.HEALTHY_UNLIMITED -> {
                canvas.drawArc(arcRect, -90f, 360f, false, greenPaint)
            }
            RingState.EXHAUSTED -> {
                canvas.drawArc(arcRect, -90f, 360f, false, redPaint)
            }
            RingState.RATE_LIMITED -> {
                canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
                canvas.drawArc(arcRect, -90f, 180f, false, amberPaint)
                canvas.drawArc(arcRect, 90f, 180f, false, redPaint)
            }
            RingState.USAGE_RATIO -> {
                val used = usedFraction.coerceIn(0f, 1f)
                if (used <= 0.005f) {
                    canvas.drawArc(arcRect, -90f, 360f, false, greenPaint)
                } else if (used >= 0.995f) {
                    canvas.drawArc(arcRect, -90f, 360f, false, redPaint)
                } else {
                    canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)
                    val usedSweep = used * 360f
                    val remSweep = 360f - usedSweep
                    val remPaint = if (used >= 0.80f) amberPaint else greenPaint
                    // Green/Amber = remaining quota, Red = used quota starting at 12 o'clock
                    canvas.drawArc(arcRect, -90f + usedSweep, remSweep, false, remPaint)
                    canvas.drawArc(arcRect, -90f, usedSweep, false, redPaint)
                }
            }
        }
    }

    companion object {
        val COLOR_GREEN = Color.parseColor("#34D399")
        val COLOR_RED = Color.parseColor("#FF5C6C")
        val COLOR_AMBER = Color.parseColor("#FFB454")
        val COLOR_TRACK = Color.parseColor("#2A2F38")
    }
}
