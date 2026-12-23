package com.tom.rv2ide.ui

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.EditText
import android.widget.OverScroller
import androidx.core.view.ViewCompat
import kotlin.math.abs

/**
 * Adds native Android momentum (fling) scrolling and parent touch-interception protection
 * to any scrollable multiline [EditText].
 */
class EditTextFlingHelper(private val editText: EditText) {

    private val overScroller = OverScroller(editText.context)
    private val viewConfig = ViewConfiguration.get(editText.context)
    private val touchSlop = viewConfig.scaledTouchSlop
    private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity
    private val maxFlingVelocity = viewConfig.scaledMaximumFlingVelocity

    private var velocityTracker: VelocityTracker? = null
    private var downY = 0f
    private var isVerticalDragging = false

    fun onTouchEvent(event: MotionEvent?, callSuper: (MotionEvent?) -> Boolean): Boolean {
        if (event == null) return callSuper(null)

        val scrollable = editText.canScrollVertically(-1) || editText.canScrollVertically(1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!overScroller.isFinished) {
                    overScroller.abortAnimation()
                }
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                downY = event.y
                isVerticalDragging = false
                if (scrollable) {
                    editText.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                if (!isVerticalDragging && abs(event.y - downY) > touchSlop && scrollable) {
                    isVerticalDragging = true
                }
                if (scrollable || isVerticalDragging) {
                    editText.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP -> {
                velocityTracker?.addMovement(event)
                val tracker = velocityTracker
                velocityTracker = null
                editText.parent?.requestDisallowInterceptTouchEvent(false)

                val handled = callSuper(event)
                if (isVerticalDragging && tracker != null && (editText.canScrollVertically(-1) || editText.canScrollVertically(1))) {
                    tracker.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vy = tracker.yVelocity
                    val maxScroll = computeMaxScrollY()
                    if (abs(vy) >= minFlingVelocity && maxScroll > 0) {
                        overScroller.fling(
                            editText.scrollX,
                            editText.scrollY,
                            0,
                            (-vy).toInt(),
                            0,
                            0,
                            0,
                            maxScroll
                        )
                        ViewCompat.postInvalidateOnAnimation(editText)
                    }
                }
                tracker?.recycle()
                isVerticalDragging = false
                return handled
            }
            MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.recycle()
                velocityTracker = null
                isVerticalDragging = false
                editText.parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return callSuper(event)
    }

    fun computeScroll() {
        if (overScroller.computeScrollOffset()) {
            val maxScroll = computeMaxScrollY()
            val targetY = overScroller.currY.coerceIn(0, maxScroll)
            if (editText.scrollY != targetY) {
                editText.scrollTo(editText.scrollX, targetY)
            }
            if (!overScroller.isFinished) {
                ViewCompat.postInvalidateOnAnimation(editText)
            }
        }
    }

    fun computeMaxScrollY(): Int {
        val layout = editText.layout ?: return 0
        val visibleHeight = (editText.height - editText.totalPaddingTop - editText.totalPaddingBottom)
            .coerceAtLeast(0)
        return (layout.height - visibleHeight).coerceAtLeast(0)
    }
}
