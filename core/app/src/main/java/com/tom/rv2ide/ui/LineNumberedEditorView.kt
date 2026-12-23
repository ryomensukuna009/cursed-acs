package com.tom.rv2ide.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import kotlin.math.ceil

/**
 * Obsidian-themed multiline editor with a pixel-locked line-number gutter and smooth
 * [OverScroller] momentum fling scrolling (handles wrapped lines cleanly via [android.text.Layout]).
 */
class LineNumberedEditorView(
    context: Context,
    hintText: String,
    initialText: String,
    minLines: Int = 8,
    maxLines: Int = 14,
    onLineCountChanged: ((Int) -> Unit)? = null
) : LinearLayout(context) {

    val editText: SmoothFlingRulesEditText
    private val gutterView: LineNumberGutterView

    init {
        orientation = HORIZONTAL
        background = ObsidianDialogHelper.roundedSurface(
            context,
            ObsidianDialogHelper.BG_SURFACE,
            ObsidianDialogHelper.STROKE_HAIRLINE,
            8,
            1
        )
        clipToOutline = true

        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        editText = SmoothFlingRulesEditText(context).apply {
            hint = hintText
            setText(initialText)
            if (initialText.isNotEmpty()) setSelection(initialText.length)
            setTextColor(ObsidianDialogHelper.TEXT_PRIMARY)
            setHintTextColor(ObsidianDialogHelper.TEXT_MUTED)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setLineSpacing(px(2).toFloat(), 1.12f)
            this.minLines = minLines
            this.maxLines = maxLines
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = null
            setPadding(px(10), px(10), px(12), px(10))
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        gutterView = LineNumberGutterView(context, editText).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT)
        }

        val divider = View(context).apply {
            setBackgroundColor(ObsidianDialogHelper.STROKE_HAIRLINE)
            layoutParams = LayoutParams(px(1).coerceAtLeast(1), LayoutParams.MATCH_PARENT)
        }

        addView(gutterView)
        addView(divider)
        addView(editText)

        editText.onScrollSync = { gutterView.invalidate() }
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val str = s?.toString().orEmpty()
                gutterView.rebuildLineIndex(str)
                onLineCountChanged?.invoke(countLogicalLines(str))
            }
        })

        gutterView.rebuildLineIndex(initialText)
        onLineCountChanged?.invoke(countLogicalLines(initialText))
    }

    fun getCurrentLineCount(): Int = countLogicalLines(editText.text?.toString().orEmpty())

    companion object {
        fun countLogicalLines(text: String): Int {
            if (text.isEmpty()) return 0
            var count = 1
            for (ch in text) {
                if (ch == '\n') count++
            }
            return count
        }
    }

    class SmoothFlingRulesEditText(context: Context) : EditText(context) {
        private val flingHelper = EditTextFlingHelper(this)
        var onScrollSync: (() -> Unit)? = null

        override fun onTouchEvent(event: MotionEvent?): Boolean {
            return flingHelper.onTouchEvent(event) { super.onTouchEvent(it) }
        }

        override fun computeScroll() {
            super.computeScroll()
            flingHelper.computeScroll()
        }

        override fun onScrollChanged(horiz: Int, vert: Int, oldHoriz: Int, oldVert: Int) {
            super.onScrollChanged(horiz, vert, oldHoriz, oldVert)
            onScrollSync?.invoke()
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            onScrollSync?.invoke()
        }
    }

    private class LineNumberGutterView(
        context: Context,
        private val targetEditText: EditText
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private val hPadPx = (8 * d).toInt()
        private var lineStartOffsets: IntArray = intArrayOf(0)
        private var totalLines: Int = 1

        private val bgPaint = Paint().apply {
            color = Color.parseColor("#111419")
            style = Paint.Style.FILL
        }

        private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#6B7280")
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.RIGHT
        }

        fun rebuildLineIndex(text: String) {
            val starts = ArrayList<Int>(maxOf(16, text.length / 28))
            starts.add(0)
            for (i in text.indices) {
                if (text[i] == '\n') {
                    starts.add(i + 1)
                }
            }
            lineStartOffsets = starts.toIntArray()
            val newTotal = starts.size.coerceAtLeast(1)
            val oldDigits = totalLines.toString().length.coerceAtLeast(2)
            val newDigits = newTotal.toString().length.coerceAtLeast(2)
            totalLines = newTotal
            if (oldDigits != newDigits) {
                requestLayout()
            }
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            numPaint.textSize = targetEditText.textSize
            numPaint.typeface = targetEditText.typeface ?: Typeface.MONOSPACE
            val digits = totalLines.toString().length.coerceAtLeast(3)
            val sample = "8".repeat(digits)
            val textW = ceil(numPaint.measureText(sample).toDouble()).toInt()
            val desiredW = textW + hPadPx * 2
            val h = getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
            setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), h)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

            val layout = targetEditText.layout ?: return
            val editable = targetEditText.text ?: return

            numPaint.textSize = targetEditText.textSize
            numPaint.typeface = targetEditText.typeface ?: Typeface.MONOSPACE

            val scrollY = targetEditText.scrollY
            val padTop = targetEditText.totalPaddingTop
            val clipBottom = height - targetEditText.totalPaddingBottom

            val firstVisLine = layout.getLineForVertical((scrollY - padTop).coerceAtLeast(0))
            val lastVisLine = layout.getLineForVertical((scrollY + height - padTop).coerceAtLeast(0))
            val xRight = (width - hPadPx).toFloat()

            canvas.save()
            canvas.clipRect(0, padTop / 2, width, clipBottom.coerceAtLeast(padTop))
            for (visLine in firstVisLine..lastVisLine) {
                val startOff = layout.getLineStart(visLine)
                val isLogicalStart = visLine == 0 || (startOff > 0 && editable[startOff - 1] == '\n')
                if (isLogicalStart) {
                    val lineNumber = findLogicalLineNumber(startOff)
                    val baselineY = (padTop + layout.getLineBaseline(visLine) - scrollY).toFloat()
                    canvas.drawText(lineNumber.toString(), xRight, baselineY, numPaint)
                }
            }
            canvas.restore()
        }

        private fun findLogicalLineNumber(offset: Int): Int {
            var lo = 0
            var hi = lineStartOffsets.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = lineStartOffsets[mid]
                when {
                    v == offset -> return mid + 1
                    v < offset -> lo = mid + 1
                    else -> hi = mid - 1
                }
            }
            return (lo).coerceAtLeast(1)
        }
    }
}
