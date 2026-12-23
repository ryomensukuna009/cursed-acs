package com.tom.rv2ide.ui

import android.text.Editable
import android.text.Selection
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.LeadingMarginSpan
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import kotlin.math.ceil

/**
 * Smart Markdown Auto-List controller for multiline [EditText] composers.
 *
 * - Typing `- ` or `* ` at line start converts to visual bullet `• ` with hanging indent.
 * - Typing `1. ` (or any integer `N. `) at line start applies hanging indent (ignores decimals like `1.5`).
 * - Pressing Enter on a populated list item continues `• ` or increments `N+1. `.
 * - Pressing Enter or Backspace on an empty list prefix (`• ` or `2. `) exits list mode cleanly.
 * - [normalizeForAi] converts visual `• ` back to standard Markdown `- ` before sending to AI engines.
 */
class MarkdownAutoListController private constructor(
    private val editText: EditText
) {
    private class ListIndentSpan(first: Int, rest: Int) : LeadingMarginSpan.Standard(first, rest)

    private var isInternalEdit = false

    private enum class PendingAction {
        NONE,
        CHECK_SPACE_TRIGGER,
        CHECK_ENTER_CONTINUE,
        CLEAR_EMPTY_PREFIX_ON_BACKSPACE
    }

    private var pendingAction = PendingAction.NONE
    private var changeStart = 0
    private var changeCount = 0
    private var pendingClearStart = 0
    private var pendingClearEnd = 0

    private val watcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            if (isInternalEdit || s == null) return
            pendingAction = PendingAction.NONE

            // Detect single-space deletion on an empty list prefix (handles IME deleteSurroundingText)
            if (count == 1 && after == 0 && start >= 0 && start < s.length && s[start] == ' ') {
                val lineStart = findLineStart(s, start)
                val lineEnd = findLineEnd(s, start + 1)
                if (start + 1 == lineEnd) {
                    val lineBefore = s.subSequence(lineStart, start + 1).toString()
                    val bulletMatch = EMPTY_BULLET_REGEX.matchEntire(lineBefore)
                    val numMatch = EMPTY_NUMBER_REGEX.matchEntire(lineBefore)
                    val indentLen = when {
                        bulletMatch != null -> bulletMatch.groupValues[1].length
                        numMatch != null -> numMatch.groupValues[1].length
                        else -> -1
                    }
                    if (indentLen >= 0) {
                        pendingAction = PendingAction.CLEAR_EMPTY_PREFIX_ON_BACKSPACE
                        pendingClearStart = lineStart + indentLen
                        pendingClearEnd = start // after the trailing space is deleted
                    }
                }
            }
        }

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (isInternalEdit || s == null) return
            if (pendingAction == PendingAction.CLEAR_EMPTY_PREFIX_ON_BACKSPACE) return

            changeStart = start
            changeCount = count

            if (before == 0 && count in 1..2) {
                val end = start + count
                if (end <= s.length) {
                    val lastChar = s[end - 1]
                    if (lastChar == ' ') {
                        pendingAction = PendingAction.CHECK_SPACE_TRIGGER
                    } else if (count == 1 && lastChar == '\n') {
                        pendingAction = PendingAction.CHECK_ENTER_CONTINUE
                    }
                }
            }
        }

        override fun afterTextChanged(s: Editable?) {
            if (s == null) return
            if (isInternalEdit) {
                applyHangingIndents(s)
                return
            }

            isInternalEdit = true
            try {
                when (pendingAction) {
                    PendingAction.CLEAR_EMPTY_PREFIX_ON_BACKSPACE -> {
                        val safeStart = pendingClearStart.coerceIn(0, s.length)
                        val safeEnd = pendingClearEnd.coerceIn(safeStart, s.length)
                        if (safeEnd > safeStart) {
                            s.delete(safeStart, safeEnd)
                            Selection.setSelection(s, safeStart.coerceIn(0, s.length))
                        }
                    }
                    PendingAction.CHECK_SPACE_TRIGGER -> {
                        handleSpaceTrigger(s, changeStart + changeCount)
                    }
                    PendingAction.CHECK_ENTER_CONTINUE -> {
                        handleEnterContinuation(s, changeStart)
                    }
                    PendingAction.NONE -> Unit
                }
                pendingAction = PendingAction.NONE
                applyHangingIndents(s)
            } finally {
                isInternalEdit = false
            }
        }
    }

    private val keyListener = View.OnKeyListener { _, keyCode, event ->
        if (isInternalEdit || event == null || event.action != KeyEvent.ACTION_DOWN) {
            return@OnKeyListener false
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            val s = editText.text ?: return@OnKeyListener false
            val selStart = editText.selectionStart
            val selEnd = editText.selectionEnd
            if (selStart == selEnd && selStart > 0) {
                val lineStart = findLineStart(s, selStart)
                val lineEnd = findLineEnd(s, selStart)
                if (selStart == lineEnd) {
                    val line = s.subSequence(lineStart, lineEnd).toString()
                    val m = EMPTY_LIST_LINE_REGEX.matchEntire(line)
                    if (m != null) {
                        val indentLen = m.groupValues[1].length
                        isInternalEdit = true
                        try {
                            val delFrom = (lineStart + indentLen).coerceIn(0, s.length)
                            s.delete(delFrom, selStart.coerceIn(delFrom, s.length))
                            Selection.setSelection(s, delFrom.coerceIn(0, s.length))
                            applyHangingIndents(s)
                        } finally {
                            isInternalEdit = false
                        }
                        return@OnKeyListener true
                    }
                }
            }
        }
        false
    }

    private fun handleSpaceTrigger(s: Editable, spaceEndPos: Int) {
        val safeEnd = spaceEndPos.coerceIn(0, s.length)
        val lineStart = findLineStart(s, safeEnd)
        if (safeEnd <= lineStart) return

        val prefixToCursor = s.subSequence(lineStart, safeEnd).toString()
        val bulletTrigger = BULLET_TRIGGER_REGEX.matchEntire(prefixToCursor)
        if (bulletTrigger != null) {
            val indentLen = bulletTrigger.groupValues[1].length
            val replaceStart = lineStart + indentLen
            s.replace(replaceStart, safeEnd, "• ")
            Selection.setSelection(s, (replaceStart + 2).coerceIn(0, s.length))
        }
    }

    private fun handleEnterContinuation(s: Editable, newlineIndex: Int) {
        if (newlineIndex < 0 || newlineIndex >= s.length || s[newlineIndex] != '\n') return
        val prevLineStart = findLineStart(s, newlineIndex)
        val prevLine = s.subSequence(prevLineStart, newlineIndex).toString()

        val bulletMatch = BULLET_LINE_REGEX.matchEntire(prevLine)
        if (bulletMatch != null) {
            val indent = bulletMatch.groupValues[1]
            val body = bulletMatch.groupValues[2]
            if (body.isBlank()) {
                val exitPos = (prevLineStart + indent.length).coerceIn(0, s.length)
                s.delete(exitPos, (newlineIndex + 1).coerceIn(exitPos, s.length))
                Selection.setSelection(s, exitPos.coerceIn(0, s.length))
            } else {
                val insertPos = (newlineIndex + 1).coerceIn(0, s.length)
                val prefix = "$indent• "
                s.insert(insertPos, prefix)
                Selection.setSelection(s, (insertPos + prefix.length).coerceIn(0, s.length))
            }
            return
        }

        val numMatch = NUMBER_LINE_REGEX.matchEntire(prevLine)
        if (numMatch != null) {
            val indent = numMatch.groupValues[1]
            val num = numMatch.groupValues[2].toLongOrNull() ?: return
            val body = numMatch.groupValues[3]
            if (body.isBlank()) {
                val exitPos = (prevLineStart + indent.length).coerceIn(0, s.length)
                s.delete(exitPos, (newlineIndex + 1).coerceIn(exitPos, s.length))
                Selection.setSelection(s, exitPos.coerceIn(0, s.length))
            } else {
                val insertPos = (newlineIndex + 1).coerceIn(0, s.length)
                val prefix = "$indent${num + 1}. "
                s.insert(insertPos, prefix)
                Selection.setSelection(s, (insertPos + prefix.length).coerceIn(0, s.length))
            }
        }
    }

    private fun applyHangingIndents(s: Editable) {
        val existing = s.getSpans(0, s.length, ListIndentSpan::class.java)
        for (span in existing) {
            s.removeSpan(span)
        }
        if (s.isEmpty()) return

        val density = editText.resources.displayMetrics.density
        val baseMarginPx = (4f * density).toInt()
        val paint = editText.paint

        var idx = 0
        val len = s.length
        while (idx <= len) {
            val lineEnd = findLineEnd(s, idx)
            if (lineEnd > idx) {
                val line = s.subSequence(idx, lineEnd).toString()
                val bulletM = BULLET_LINE_REGEX.matchEntire(line)
                val numM = if (bulletM == null) NUMBER_LINE_REGEX.matchEntire(line) else null
                val prefixWidthText = when {
                    bulletM != null -> "${bulletM.groupValues[1]}• "
                    numM != null -> "${numM.groupValues[1]}${numM.groupValues[2]}. "
                    else -> null
                }
                if (prefixWidthText != null) {
                    val restMargin = baseMarginPx + ceil(paint.measureText(prefixWidthText)).toInt()
                    s.setSpan(
                        ListIndentSpan(baseMarginPx, restMargin),
                        idx,
                        lineEnd,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            if (lineEnd >= len) break
            idx = lineEnd + 1
        }
    }

    private fun findLineStart(s: CharSequence, pos: Int): Int {
        var i = pos.coerceIn(0, s.length)
        while (i > 0 && s[i - 1] != '\n') {
            i--
        }
        return i
    }

    private fun findLineEnd(s: CharSequence, pos: Int): Int {
        var i = pos.coerceIn(0, s.length)
        while (i < s.length && s[i] != '\n') {
            i++
        }
        return i
    }

    companion object {
        private val BULLET_TRIGGER_REGEX = Regex("""^([ \t]*)[-*] $""")
        private val BULLET_LINE_REGEX = Regex("""^([ \t]*)• (.*)$""")
        private val NUMBER_LINE_REGEX = Regex("""^([ \t]*)(\d+)\. (.*)$""")
        private val EMPTY_BULLET_REGEX = Regex("""^([ \t]*)• $""")
        private val EMPTY_NUMBER_REGEX = Regex("""^([ \t]*)(\d+)\. $""")
        private val EMPTY_LIST_LINE_REGEX = Regex("""^([ \t]*)(?:•|\d+\.) $""")
        private val VISUAL_BULLET_LINE_START_REGEX = Regex("""(?m)^([ \t]*)• """)

        fun attach(editText: EditText): MarkdownAutoListController {
            return MarkdownAutoListController(editText).also { ctrl ->
                editText.addTextChangedListener(ctrl.watcher)
                editText.setOnKeyListener(ctrl.keyListener)
                editText.text?.let { ctrl.applyHangingIndents(it) }
            }
        }

        /**
         * Normalizes visual bullets (`• `) back to standard Markdown (`- `) at line starts
         * while preserving numbered list prefixes (`1. `, `2. `) and newlines for AI engines.
         */
        fun normalizeForAi(text: String): String {
            if (!text.contains('•')) return text
            return VISUAL_BULLET_LINE_START_REGEX.replace(text, "$1- ")
        }
    }
}
