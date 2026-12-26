package com.tom.rv2ide.editor.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import com.tom.rv2ide.editor.databinding.LayoutFindInFileBinding
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.SingleTextWatcher
import io.github.rosemoe.sora.event.PublishSearchResultEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.event.SubscriptionReceipt
import io.github.rosemoe.sora.widget.EditorSearcher.SearchOptions
import java.util.regex.Pattern

/**
 * Sleek inline Find & Replace bar docked at the top of [IDEEditor] with match counter,
 * Case/Whole-Word/Regex toggles, and expandable Replace / Replace All controls.
 */
@SuppressLint("ViewConstructor")
class EditorSearchLayout(context: Context, val editor: IDEEditor) : FrameLayout(context) {

  private var searchInputTextWatcher: TextWatcher? = null
  private var caseSensitive = false
  private var wholeWord = false
  private var useRegex = false
  private var replaceExpanded = false
  private val findInFileBinding: LayoutFindInFileBinding
  private var searchVisibilityListener: ((Boolean) -> Unit)? = null
  private var searchEventReceipt: SubscriptionReceipt<PublishSearchResultEvent>? = null
  private var selectionEventReceipt: SubscriptionReceipt<SelectionChangeEvent>? = null

  init {
    findInFileBinding = LayoutFindInFileBinding.inflate(LayoutInflater.from(context))
    findInFileBinding.prev.setOnClickListener {
      if (editor.searcher.hasQuery()) {
        editor.searcher.gotoPrevious()
        updateMatchCounter()
      }
    }
    findInFileBinding.next.setOnClickListener {
      if (editor.searcher.hasQuery()) {
        editor.searcher.gotoNext()
        updateMatchCounter()
      }
    }
    findInFileBinding.replace.setOnClickListener {
      if (!editor.searcher.hasQuery()) return@setOnClickListener
      val rep = findInFileBinding.replaceInput.text?.toString().orEmpty()
      editor.searcher.replaceCurrentMatch(rep)
      postDelayed({ updateMatchCounter() }, 40L)
    }
    findInFileBinding.replaceAll.setOnClickListener {
      if (!editor.searcher.hasQuery()) return@setOnClickListener
      val rep = findInFileBinding.replaceInput.text?.toString().orEmpty()
      editor.searcher.replaceAll(rep) {
        post { updateMatchCounter() }
      }
    }
    findInFileBinding.close.setOnClickListener { closeSearchMode() }

    findInFileBinding.toggleReplace.setOnClickListener {
      setReplaceExpanded(!replaceExpanded)
    }

    TooltipCompat.setTooltipText(findInFileBinding.toggleCase, "Match Case (Aa)")
    TooltipCompat.setTooltipText(findInFileBinding.toggleWord, "Whole Word (\\b)")
    TooltipCompat.setTooltipText(findInFileBinding.toggleRegex, "Regular Expression (.*)")
    TooltipCompat.setTooltipText(findInFileBinding.prev, "Previous Match")
    TooltipCompat.setTooltipText(findInFileBinding.next, "Next Match")
    TooltipCompat.setTooltipText(findInFileBinding.close, "Close Find")

    findInFileBinding.toggleCase.setOnClickListener {
      caseSensitive = !caseSensitive
      applyOptionPillStates()
      reapplySearch()
    }
    findInFileBinding.toggleWord.setOnClickListener {
      wholeWord = !wholeWord
      if (wholeWord) useRegex = false
      applyOptionPillStates()
      reapplySearch()
    }
    findInFileBinding.toggleRegex.setOnClickListener {
      useRegex = !useRegex
      if (useRegex) wholeWord = false
      applyOptionPillStates()
      reapplySearch()
    }

    findInFileBinding.root.visibility = View.GONE
    applyOptionPillStates()

    addView(
        findInFileBinding.root,
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
    )
  }

  private fun setReplaceExpanded(expanded: Boolean) {
    replaceExpanded = expanded
    findInFileBinding.replaceRow.visibility = if (expanded) View.VISIBLE else View.GONE
    val dur = if (MotionHelper.isReduceMotionEnabled(context)) 0L else 150L
    findInFileBinding.toggleReplace.animate().rotation(if (expanded) 90f else 0f).setDuration(dur).start()
  }

  private fun buildSearchOptions(): SearchOptions {
    val type =
        when {
          useRegex -> SearchOptions.TYPE_REGULAR_EXPRESSION
          wholeWord -> SearchOptions.TYPE_WHOLE_WORD
          else -> SearchOptions.TYPE_NORMAL
        }
    return SearchOptions(type, !caseSensitive)
  }

  private fun applyOptionPillStates() {
    styleOptionPill(findInFileBinding.toggleCase, caseSensitive)
    styleOptionPill(findInFileBinding.toggleWord, wholeWord)
    styleOptionPill(findInFileBinding.toggleRegex, useRegex)
  }

  private fun styleOptionPill(view: TextView, active: Boolean) {
    val d = context.resources.displayMetrics.density
    view.typeface = DesignTokens.jetbrainsMonoMedium(context)
    if (active) {
      view.setTextColor(DesignTokens.accent(context))
      view.background =
          GradientDrawable().apply {
            setColor(DesignTokens.accentTint(context))
            setStroke((1 * d).toInt().coerceAtLeast(1), DesignTokens.accent(context))
            cornerRadius = 8f * d
          }
    } else {
      view.setTextColor(DesignTokens.textSecondary(context))
      view.background =
          GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = 8f * d
          }
    }
  }

  private fun subscribeSearcherEvents() {
    if (searchEventReceipt == null) {
      searchEventReceipt =
          editor.subscribeEvent(PublishSearchResultEvent::class.java) { _, _ ->
            post { updateMatchCounter() }
          }
    }
    if (selectionEventReceipt == null) {
      selectionEventReceipt =
          editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
            if (findInFileBinding.root.visibility == View.VISIBLE) {
              post { updateMatchCounter() }
            }
          }
    }
  }

  private fun unsubscribeSearcherEvents() {
    searchEventReceipt?.unsubscribe()
    searchEventReceipt = null
    selectionEventReceipt?.unsubscribe()
    selectionEventReceipt = null
  }

  private fun updateMatchCounter() {
    val searcher = editor.searcher
    if (!searcher.hasQuery()) {
      findInFileBinding.matchCounter.text = "0/0"
      findInFileBinding.matchCounter.setTextColor(DesignTokens.textSecondary(context))
      return
    }
    val total = searcher.matchedPositionCount
    val current = searcher.currentMatchedPositionIndex
    if (total <= 0) {
      findInFileBinding.matchCounter.text = "0/0"
      findInFileBinding.matchCounter.setTextColor(DesignTokens.error(context))
    } else {
      val displayIdx = if (current >= 0) current + 1 else 0
      findInFileBinding.matchCounter.text = "$displayIdx/$total"
      findInFileBinding.matchCounter.setTextColor(DesignTokens.accent(context))
    }
  }

  @JvmOverloads
  fun beginSearchMode(expandReplace: Boolean = false) {
    subscribeSearcherEvents()
    if (searchInputTextWatcher == null) {
      searchInputTextWatcher = SearchInputTextChangeListener(editor)
      findInFileBinding.searchInput.addTextChangedListener(searchInputTextWatcher)
    }

    findInFileBinding.searchInput.setOnEditorActionListener { _, actionId, _ ->
      if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_NEXT) {
        if (editor.searcher.hasQuery()) {
          editor.searcher.gotoNext()
          updateMatchCounter()
        }
        true
      } else {
        false
      }
    }

    // Pre-fill selected text if single-line
    val cur = editor.cursor
    if (cur.isSelected && cur.leftLine == cur.rightLine) {
      val selected =
          editor.text.subContent(cur.leftLine, cur.leftColumn, cur.rightLine, cur.rightColumn)
              .toString()
      if (selected.isNotEmpty() && selected.length <= 80) {
        findInFileBinding.searchInput.setText(selected)
        findInFileBinding.searchInput.setSelection(selected.length)
      }
    }

    setReplaceExpanded(expandReplace)
    val wasVisible = findInFileBinding.root.visibility == View.VISIBLE
    findInFileBinding.root.visibility = View.VISIBLE
    if (!wasVisible) {
      if (MotionHelper.isReduceMotionEnabled(context)) {
        findInFileBinding.root.alpha = 1f
        findInFileBinding.root.translationY = 0f
      } else {
        findInFileBinding.root.alpha = 0f
        findInFileBinding.root.translationY = -20f
        findInFileBinding.root.animate().alpha(1f).translationY(0f).setDuration(150L).start()
      }
      searchVisibilityListener?.invoke(true)
    }

    findInFileBinding.searchInput.requestFocus()
    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.showSoftInput(findInFileBinding.searchInput, InputMethodManager.SHOW_IMPLICIT)
    reapplySearch()
  }

  fun closeSearchMode() {
    searchInputTextWatcher?.let {
      findInFileBinding.searchInput.removeTextChangedListener(it)
      searchInputTextWatcher = null
    }
    unsubscribeSearcherEvents()
    val wasVisible = findInFileBinding.root.visibility == View.VISIBLE
    findInFileBinding.root.visibility = View.GONE
    editor.searcher.stopSearch()
    editor.searcher.onClose()
    if (wasVisible) {
      searchVisibilityListener?.invoke(false)
    }
  }

  private fun reapplySearch() {
    val q = findInFileBinding.searchInput.text?.toString().orEmpty()
    val opts = buildSearchOptions()
    editor.searcher.updateSearchOptions(opts)
    if (q.isBlank()) {
      editor.searcher.stopSearch()
      updateMatchCounter()
      return
    }
    val validQuery =
        if (useRegex) {
          try {
            Pattern.compile(q)
            q
          } catch (_: Throwable) {
            ""
          }
        } else {
          q
        }
    if (validQuery.isNotEmpty()) {
      editor.searcher.search(validQuery, opts)
    } else {
      editor.searcher.stopSearch()
      updateMatchCounter()
    }
  }

  inner class SearchInputTextChangeListener(val editor: IDEEditor?) : SingleTextWatcher() {

    override fun onTextChanged(
        s: CharSequence,
        start: Int,
        before: Int,
        count: Int,
    ) {
      if (editor == null) return
      if (TextUtils.isEmpty(s)) {
        editor.searcher.stopSearch()
        updateMatchCounter()
        return
      }
      reapplySearch()
    }
  }

  fun setOnSearchVisibilityChangeListener(listener: ((Boolean) -> Unit)?) {
    searchVisibilityListener = listener
  }
}
