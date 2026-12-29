/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.editor.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Rect
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import com.tom.rv2ide.editor.adapters.CompletionListAdapter
import com.tom.rv2ide.lsp.edits.IEditHandler
import com.tom.rv2ide.lsp.models.CompletionItem as LspCompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind
import com.tom.rv2ide.lsp.models.CompletionRecencyTracker
import com.tom.rv2ide.lsp.models.MatchLevel
import com.tom.rv2ide.lsp.util.DocumentationReferenceProvider
import com.tom.rv2ide.progress.ProgressManager
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.resources.R as ResourcesR
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.KeyboardUtils
import io.github.rosemoe.sora.lang.completion.CompletionItem
import io.github.rosemoe.sora.widget.component.CompletionLayout
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.min
import org.slf4j.LoggerFactory

/**
 * Completion window for the editor.
 *
 * @author Akash Yadav
 */
class EditorCompletionWindow(val editor: IDEEditor) : EditorAutoCompletion(editor) {

  private var listView: ListView? = null
  private var aiHeaderBar: LinearLayout? = null
  private var countBadgeTv: TextView? = null
  private var refreshBtn: ImageButton? = null
  private var refreshSpinner: ProgressBar? = null
  private val items: MutableList<CompletionItem> = mutableListOf()
  private val baseLspItems: MutableList<LspCompletionItem> = mutableListOf()
  private var streamedAiSuggestions: List<String> = emptyList()
  private var lastComputedContentHeight: Float = 0f
  private var lastKnownImeVisible: Boolean? = null
  private var imeObserverAttached: Boolean = false
  private val subclassInitialized: Boolean = true

  companion object {
    private val log = LoggerFactory.getLogger(EditorCompletionWindow::class.java)
    private const val TAG_AI_COMPLETION_HEADER = "ai_completion_header_bar"
    private const val TAG_AI_LABEL_TV = "ai_completion_label_tv"
    private const val TAG_AI_COUNT_BADGE = "ai_completion_count_badge"
    private const val TAG_AI_REFRESH_BTN = "ai_completion_refresh_btn"
    private const val TAG_AI_REFRESH_SPINNER = "ai_completion_refresh_spinner"
  }

  init {
    setLayout(EditorCompletionLayout())
    setEnabledAnimation(true)
    attachImeVisibilityObserver()
    syncAiHeaderWithEditor()
  }

  private fun resolveEditor(): IDEEditor? = super.getEditor() as? IDEEditor

  private fun dpToPx(
      dp: Float,
      ctx: Context? = listView?.context ?: resolveEditor()?.context,
  ): Int {
    val metrics = ctx?.resources?.displayMetrics ?: return 0
    return TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        dp,
        metrics,
    ).toInt()
  }

  private fun detectImeVisible(): Boolean {
    val insets = ViewCompat.getRootWindowInsets(editor)
    if (insets != null) {
      return insets.isVisible(WindowInsetsCompat.Type.ime())
    }
    val visibleFrame = Rect()
    editor.getWindowVisibleDisplayFrame(visibleFrame)
    val rootHeight = editor.rootView?.height ?: 0
    return rootHeight > 0 &&
        visibleFrame.height() > 0 &&
        (rootHeight - visibleFrame.height()) > dpToPx(110f)
  }

  private fun attachImeVisibilityObserver() {
    if (imeObserverAttached) return
    imeObserverAttached = true
    ViewCompat.setOnApplyWindowInsetsListener(editor) { v, windowInsets ->
      val imeNow = windowInsets.isVisible(WindowInsetsCompat.Type.ime())
      val prev = lastKnownImeVisible
      if (isShowing && prev != imeNow && !editor.isReleased) {
        editor.post {
          if (isShowing && !editor.isReleased) {
            applyResponsivePopupSize(forceReposition = true)
          }
        }
      }
      ViewCompat.onApplyWindowInsets(v, windowInsets)
    }
    editor.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
      if (isShowing && !editor.isReleased && (bottom - top) != (oldBottom - oldTop)) {
        editor.post {
          if (isShowing && !editor.isReleased) {
            applyResponsivePopupSize(forceReposition = true)
          }
        }
      }
    }
  }

  private fun applyResponsivePopupSize(forceReposition: Boolean = false) {
    if (editor.isReleased) return
    val currentAdapter = adapter ?: return
    val listHeight = (currentAdapter.itemHeight * currentAdapter.count).toFloat()
    if (listHeight <= 0f) return
    val headerExtra = aiHeaderBar?.let {
      if (it.height > 0) it.height.toFloat() else dpToPx(36f).toFloat()
    } ?: 0f
    val desiredContentHeight = (listHeight + headerExtra).coerceAtLeast(1f)
    lastComputedContentHeight = desiredContentHeight

    val visibleFrame = Rect()
    editor.getWindowVisibleDisplayFrame(visibleFrame)
    val imeVisible = detectImeVisible()
    val imeChanged = lastKnownImeVisible != null && lastKnownImeVisible != imeVisible
    lastKnownImeVisible = imeVisible

    val heightCap = if (!imeVisible) {
      val viewportH = editor.height.takeIf { it > 0 } ?: visibleFrame.height()
      val pct55 = if (viewportH > 0) (viewportH * 0.55f).toInt() else dpToPx(380f)
      val expandedTarget = pct55.coerceIn(dpToPx(340f), dpToPx(440f))
      val availCap =
          if (visibleFrame.height() > 0) {
            (visibleFrame.height() * 0.80f).toInt().coerceAtLeast(dpToPx(180f))
          } else {
            expandedTarget
          }
      min(expandedTarget, availCap)
    } else {
      if (visibleFrame.height() > 0) {
        min(maxHeight, (visibleFrame.height() * 0.34f).toInt().coerceAtLeast(180))
      } else {
        maxHeight
      }
    }

    if (forceReposition || imeChanged) {
      editor.getComponent(EditorAutoCompletion::class.java).updateCompletionWindowPosition()
    }
    setSize(width, min(desiredContentHeight, heightCap.toFloat()).toInt().coerceAtLeast(1))
  }

  override fun isShowing(): Boolean {
    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    return popup?.isShowing ?: false
  }

  override fun show() {
    val ed = resolveEditor()
    if (ed == null || ed.isReleased) return
    listView?.let { lv ->
      val parent = lv.parent as? ViewGroup
      val bar = aiHeaderBar ?: parent?.findViewWithTag<LinearLayout>(TAG_AI_COMPLETION_HEADER)
      if (parent != null && bar != null) {
        val ctx = lv.context ?: ed.context
        applyAiHeaderTheme(
            ctx = ctx,
            parent = parent,
            bar = bar,
            labelTv = bar.findViewWithTag(TAG_AI_LABEL_TV),
            countTv = countBadgeTv ?: bar.findViewWithTag(TAG_AI_COUNT_BADGE),
            refreshButton = refreshBtn ?: bar.findViewWithTag(TAG_AI_REFRESH_BTN),
            spinner = refreshSpinner ?: bar.findViewWithTag(TAG_AI_REFRESH_SPINNER),
        )
      }
    }
    syncAiHeaderWithEditor()
    super.show()
  }

  override fun setLayout(layout: CompletionLayout) {
    super.setLayout(layout)
    (layout.completionList as? ListView)?.let { lv ->
      if (subclassInitialized) {
        listView = lv
      }
      lv.adapter = this.adapter
      lv.divider = null
      lv.dividerHeight = 0
      lv.isVerticalScrollBarEnabled = true
      lv.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
      injectAiRefreshHeader(lv)
      lv.setOnItemLongClickListener { _, view, position, _ ->
        if (!subclassInitialized || position !in items.indices) {
          return@setOnItemLongClickListener false
        }
        val data =
            (items[position] as? com.tom.rv2ide.lsp.models.CompletionItem)?.data
                ?: return@setOnItemLongClickListener false
        val url =
            DocumentationReferenceProvider.getUrl(data) ?: return@setOnItemLongClickListener false
        Intent().apply {
          action = Intent.ACTION_VIEW
          setData(Uri.parse(url))
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          view.context.startActivity(this)
        }
        true
      }
    }
  }

  private fun applyAiHeaderTheme(
      ctx: Context,
      parent: ViewGroup,
      bar: LinearLayout,
      labelTv: TextView?,
      countTv: TextView?,
      refreshButton: ImageButton?,
      spinner: ProgressBar?,
  ) {
    parent.background = DesignTokens.roundedSurface(
        ctx,
        fillColor = DesignTokens.surface(ctx),
        strokeColor = DesignTokens.border(ctx),
        cornerDp = DesignTokens.RADIUS_CARD_DP,
        strokeDp = 1,
    )
    parent.elevation = dpToPx(12f, ctx).toFloat()
    parent.clipToOutline = true
    bar.setBackgroundColor(DesignTokens.surfaceRaised(ctx))
    labelTv?.apply {
      typeface = DesignTokens.figtreeSemibold(ctx)
      setTextColor(DesignTokens.textPrimary(ctx))
    }
    countTv?.apply {
      typeface = DesignTokens.jetbrainsMonoMedium(ctx)
      setTextColor(DesignTokens.accent(ctx))
      background = DesignTokens.pillDrawable(
          ctx,
          fillColor = DesignTokens.accentTint(ctx),
          strokeColor = ColorUtils.setAlphaComponent(DesignTokens.accent(ctx), 90),
          strokeDp = 1,
      )
    }
    refreshButton?.apply {
      imageTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
      background = DesignTokens.rippleSurface(
          ctx,
          fillColor = DesignTokens.surface(ctx),
          strokeColor = DesignTokens.border(ctx),
          cornerDp = 6,
          strokeDp = 1,
      )
    }
    spinner?.indeterminateTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
  }

  private fun syncAiHeaderWithEditor() {
    if (!subclassInitialized) return
    val ed = resolveEditor() ?: return
    if (ed.isReleased) return
    setAiPredictionLoading(ed.isAiPredictionInFlight)
  }

  private fun injectAiRefreshHeader(lv: ListView) {
    val parent = lv.parent as? ViewGroup ?: return
    val ctx = lv.context ?: return

    val existing = parent.findViewWithTag<LinearLayout>(TAG_AI_COMPLETION_HEADER)
    if (existing != null) {
      val existingLabel = existing.findViewWithTag<TextView>(TAG_AI_LABEL_TV)
      val existingCount = existing.findViewWithTag<TextView>(TAG_AI_COUNT_BADGE)
      val existingBtn = existing.findViewWithTag<ImageButton>(TAG_AI_REFRESH_BTN)
      val existingSpinner = existing.findViewWithTag<ProgressBar>(TAG_AI_REFRESH_SPINNER)
      applyAiHeaderTheme(ctx, parent, existing, existingLabel, existingCount, existingBtn, existingSpinner)
      if (subclassInitialized) {
        aiHeaderBar = existing
        if (existingCount != null) countBadgeTv = existingCount
        if (existingBtn != null) refreshBtn = existingBtn
        if (existingSpinner != null) refreshSpinner = existingSpinner
      }
      return
    }
    val d = ctx.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    val bar = LinearLayout(ctx).apply {
      tag = TAG_AI_COMPLETION_HEADER
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(px(10), px(4), px(8), px(4))
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          px(34),
      )
    }
    val labelTv = TextView(ctx).apply {
      tag = TAG_AI_LABEL_TV
      text = "✨ IntelliSense"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val countTv = TextView(ctx).apply {
      tag = TAG_AI_COUNT_BADGE
      text = "0"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
      setPadding(px(7), px(2), px(7), px(2))
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.WRAP_CONTENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
      ).apply { marginEnd = px(6) }
    }
    val actionSlot = FrameLayout(ctx).apply {
      layoutParams = LinearLayout.LayoutParams(px(26), px(26))
    }
    val refreshButton = ImageButton(ctx).apply {
      tag = TAG_AI_REFRESH_BTN
      setImageResource(ResourcesR.drawable.ic_lucide_refresh_cw)
      scaleType = ImageView.ScaleType.FIT_CENTER
      setPadding(px(5), px(5), px(5), px(5))
      contentDescription = "Refresh AI suggestions"
      layoutParams = FrameLayout.LayoutParams(px(26), px(26))
      MotionHelper.attachPressSpring(this)
      setOnClickListener {
        setAiPredictionLoading(true)
        resolveEditor()?.requestRefreshAiPredictions()
      }
    }
    val spinner = ProgressBar(ctx, null, android.R.attr.progressBarStyleSmall).apply {
      tag = TAG_AI_REFRESH_SPINNER
      isIndeterminate = true
      visibility = View.GONE
      layoutParams = FrameLayout.LayoutParams(px(18), px(18), Gravity.CENTER)
    }
    actionSlot.addView(refreshButton)
    actionSlot.addView(spinner)

    bar.addView(labelTv)
    bar.addView(countTv)
    bar.addView(actionSlot)

    applyAiHeaderTheme(ctx, parent, bar, labelTv, countTv, refreshButton, spinner)

    val lvIdx = parent.indexOfChild(lv).coerceAtLeast(0)
    if (parent is LinearLayout) {
      parent.addView(bar, lvIdx)
    }
    if (subclassInitialized) {
      countBadgeTv = countTv
      refreshBtn = refreshButton
      refreshSpinner = spinner
      aiHeaderBar = bar
    }
  }

  fun setAiPredictionLoading(loading: Boolean) {
    if (!subclassInitialized) return
    val ed = resolveEditor() ?: return
    if (ed.isReleased) return
    val applyUi = {
      refreshSpinner?.visibility = if (loading) View.VISIBLE else View.GONE
      refreshBtn?.visibility = if (loading) View.GONE else View.VISIBLE
    }
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
      applyUi()
    } else {
      ed.post(applyUi)
    }
  }

  fun updateStreamedAiSuggestions(suggestions: List<String>) {
    streamedAiSuggestions = suggestions.filter { it.isNotBlank() }.distinct().take(50)
    if (isShowing && !editor.isReleased) {
      refreshAiPredictionItem()
    }
  }

  override fun select(pos: Int): Boolean {
    if (pos > adapter!!.count) {
      return false
    }
    val chosen = if (pos in 0 until adapter!!.count) adapter!!.getItem(pos) as? LspCompletionItem else null
    return try {
      val ok = super.select(pos)
      if (ok && chosen != null) {
        CompletionRecencyTracker.recordAccepted(chosen.ideLabel)
      }
      ok
    } catch (e: Throwable) {
      log.warn("Unable to select completion item at {}", pos, e)
      false
    }
  }

  override fun select(): Boolean {
    val cur = currentSelection
    val chosen = if (cur in 0 until (adapter?.count ?: 0)) adapter!!.getItem(cur) as? LspCompletionItem else null
    return try {
      val ok = super.select()
      if (ok && chosen != null) {
        CompletionRecencyTracker.recordAccepted(chosen.ideLabel)
      }
      ok
    } catch (e: Throwable) {
      log.warn("Unable to select completion item", e)
      false
    }
  }

  override fun cancelCompletion() {
    if (completionThread != null) {
      ProgressManager.instance.cancel(completionThread)
    }
    super.cancelCompletion()
  }

  override fun requireCompletion() {
    if (!EditorPreferences.enableIntelliSense) {
      hide()
      return
    }
    if (cancelShowUp || !isEnabled || !editor.isAttachedToWindow) {
      return
    }

    val text = editor.text
    if (text.cursor.isSelected || checkNoCompletion()) {
      hide()
      return
    }

    if (System.nanoTime() - requestTime < editor.props.cancelCompletionNs) {
      hide()
      requestTime = System.nanoTime()
      return
    }

    cancelCompletion()
    requestTime = System.nanoTime()
    currentSelection = -1

    publisher =
        IDECompletionPublisher(
            editor.handler,
            {
              val prefix = computeCursorPrefix()
              val rawItems = publisher.items.filterIsInstance<LspCompletionItem>().toMutableList()
              baseLspItems.clear()
              baseLspItems.addAll(rawItems)
              applyItemsWithAiPrediction(rawItems, prefix, showWindow = true)
            },
            editor.editorLanguage.interruptionLevel,
        )

    publisher.setUpdateThreshold(1)

    completionThread = CompletionThread(requestTime, publisher)
    completionThread.name = "CompletionThread-$requestTime"

    setLoading(true)

    completionThread.start()
  }

  fun refreshAiPredictionItem() {
    if (!EditorPreferences.enableIntelliSense) {
      hide()
      return
    }
    if (!isShowing || editor.isReleased) return
    val prefix = computeCursorPrefix()
    val rawItems =
        if (baseLspItems.isNotEmpty()) {
          baseLspItems.toMutableList()
        } else {
          items.filterIsInstance<LspCompletionItem>().filterNot { it.isAiPrediction }.toMutableList()
        }
    applyItemsWithAiPrediction(rawItems, prefix, showWindow = false)
  }

  private fun applyItemsWithAiPrediction(
      rawItems: MutableList<LspCompletionItem>,
      prefix: String,
      showWindow: Boolean,
  ) {
    val maxAi =
        try {
          editor.context.applicationContext
              .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
              .getInt("pred_max_suggestions", 10)
              .coerceIn(1, 50)
        } catch (_: Throwable) {
          10
        }

    val editorAi = editor.getAiSuggestions()
    if (editorAi.isEmpty() && editor.getGhostText().isNullOrBlank()) {
      streamedAiSuggestions = emptyList()
    }
    val rawAiCandidates =
        (streamedAiSuggestions.ifEmpty { editorAi })
            .ifEmpty { listOfNotNull(editor.getGhostText()?.trimEnd()) }
            .filter { it.isNotBlank() }
            .distinct()
            .take(maxAi)

    if (rawAiCandidates.isNotEmpty()) {
      val existingExact = HashSet<String>(rawItems.size * 2)
      val existingCompact = HashSet<String>(rawItems.size * 2)
      for (localItem in rawItems) {
        val lbl = localItem.ideLabel.trim()
        val ins = localItem.insertText.trim()
        if (lbl.isNotEmpty()) {
          existingExact.add(lbl.lowercase(Locale.ROOT))
          existingCompact.add(lbl.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT))
        }
        if (ins.isNotEmpty()) {
          existingExact.add(ins.lowercase(Locale.ROOT))
          existingCompact.add(ins.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT))
        }
      }

      val aiItems = ArrayList<LspCompletionItem>(rawAiCandidates.size)
      for ((idx, candidate) in rawAiCandidates.withIndex()) {
        val trimmed = candidate.trimEnd()
        val firstLine = trimmed.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
        if (firstLine.isBlank()) continue
        val combinedLabel =
            if (prefix.isNotEmpty() &&
                !firstLine.startsWith(prefix) &&
                (firstLine.first().isLetterOrDigit() || firstLine.first() == '_')) {
              "$prefix$firstLine"
            } else {
              firstLine
            }
        val cleanLabel = combinedLabel.take(320)
        val combinedInsert =
            if (prefix.isNotEmpty() && !trimmed.startsWith(prefix)) {
              "$prefix${trimmed.trim()}"
            } else {
              trimmed.trim()
            }
        val keysExact =
            listOf(
                cleanLabel.trim().lowercase(Locale.ROOT),
                firstLine.trim().lowercase(Locale.ROOT),
                trimmed.trim().lowercase(Locale.ROOT),
                combinedInsert.trim().lowercase(Locale.ROOT),
            )
        val keysCompact =
            listOf(
                cleanLabel.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT),
                firstLine.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT),
                trimmed.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT),
                combinedInsert.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT),
            )
        if (keysExact.any { it.isNotEmpty() && existingExact.contains(it) } ||
            keysCompact.any { it.isNotEmpty() && existingCompact.contains(it) }) {
          continue
        }
        keysExact.filter { it.isNotEmpty() }.forEach { existingExact.add(it) }
        keysCompact.filter { it.isNotEmpty() }.forEach { existingCompact.add(it) }

        val aiItem =
            LspCompletionItem().apply {
              ideLabel = cleanLabel
              detail = "[AI] AI Suggestion #${idx + 1}"
              overrideTypeText = "AI"
              insertText = trimmed
              ideSortText = String.format(Locale.US, "00_%02d", idx)
              completionKind = CompletionItemKind.SNIPPET
              matchLevel =
                  if (prefix.isNotEmpty()) LspCompletionItem.matchLevel(ideLabel, prefix)
                  else MatchLevel.CASE_SENSITIVE_PREFIX
              isAiPrediction = true
              editHandler = object : IEditHandler {
                override fun performEdits(
                    item: LspCompletionItem,
                    editor: io.github.rosemoe.sora.widget.CodeEditor,
                    text: io.github.rosemoe.sora.text.Content,
                    line: Int,
                    column: Int,
                    index: Int,
                ) {
                  (editor as? IDEEditor)?.acceptAiSuggestion(trimmed)
                }
              }
            }
        aiItems.add(aiItem)
      }
      if (aiItems.isNotEmpty()) {
        rawItems.addAll(0, aiItems)
      }
    }

    val filteredItems: List<CompletionItem> =
        if (rawItems.isNotEmpty()) {
          LspCompletionItem.filterAndRank(rawItems, prefix)
        } else if (showWindow) {
          publisher.items
        } else {
          emptyList()
        }

    this.items.apply {
      clear()
      addAll(filteredItems)
    }

    val totalCount = filteredItems.size
    val aiCount = filteredItems.count { (it as? LspCompletionItem)?.isAiPrediction == true }
    countBadgeTv?.text = if (aiCount > 0) "$totalCount · $aiCount AI" else "$totalCount"
    setAiPredictionLoading(editor.isAiPredictionInFlight)

    (adapter as? CompletionListAdapter)?.currentPrefix = prefix
    if (lastAttachedItems == null || lastAttachedItems.get() != filteredItems) {
      val wasShowing = isShowing
      adapter.attachValues(this, filteredItems)
      if (wasShowing) {
        adapter.notifyDataSetChanged()
      } else {
        adapter.notifyDataSetInvalidated()
      }
      lastAttachedItems = WeakReference(filteredItems)
    } else {
      adapter.notifyDataSetChanged()
    }

    val listHeight = (adapter!!.itemHeight * adapter!!.count).toFloat()
    if (listHeight == 0F) {
      hide()
      return
    }
    applyResponsivePopupSize(forceReposition = true)
    if (showWindow && !isShowing) {
      show()
    }

    if (adapter!!.count >= 1 && KeyboardUtils.isHardKeyboardConnected(context)) {
      currentSelection = 0
    }
  }

  private fun computeCursorPrefix(): String {
    return try {
      val cursor = editor.cursor ?: return ""
      val lineStr = editor.text.getLineString(cursor.leftLine)
      val col = cursor.leftColumn.coerceIn(0, lineStr.length)
      val allowHyphen =
          editor.file?.extension?.lowercase() in setOf("xml", "html", "htm", "css", "scss", "json", "md")
      var i = col
      while (i > 0) {
        val c = lineStr[i - 1]
        if (c.isLetterOrDigit() || c == '_' || c == '$' || (allowHyphen && c == '-') || c == '#') {
          i--
        } else {
          break
        }
      }
      lineStr.substring(i, col)
    } catch (_: Throwable) {
      ""
    }
  }
}
