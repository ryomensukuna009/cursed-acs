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
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.tom.rv2ide.editor.adapters.CompletionListAdapter
import com.tom.rv2ide.lsp.edits.IEditHandler
import com.tom.rv2ide.lsp.models.CompletionItem as LspCompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind
import com.tom.rv2ide.lsp.models.CompletionRecencyTracker
import com.tom.rv2ide.lsp.models.MatchLevel
import com.tom.rv2ide.lsp.util.DocumentationReferenceProvider
import com.tom.rv2ide.progress.ProgressManager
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
  private val items: MutableList<CompletionItem> = mutableListOf()
  private val baseLspItems: MutableList<LspCompletionItem> = mutableListOf()

  companion object {
    private val log = LoggerFactory.getLogger(EditorCompletionWindow::class.java)
    private const val TAG_AI_COMPLETION_HEADER = "ai_completion_header_bar"
  }

  init {
    setLayout(EditorCompletionLayout())
    setEnabledAnimation(true)
  }

  override fun isShowing(): Boolean {
    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    return popup?.isShowing ?: false
  }

  override fun setLayout(layout: CompletionLayout) {
    super.setLayout(layout)
    (layout.completionList as? ListView)?.let {
      listView = it
      it.adapter = this.adapter
      injectAiRefreshHeader(it)
      it.setOnItemLongClickListener { _, view, position, _ ->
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

  private fun injectAiRefreshHeader(lv: ListView) {
    val parent = lv.parent as? ViewGroup ?: return
    val existing = parent.findViewWithTag<LinearLayout>(TAG_AI_COMPLETION_HEADER)
    if (existing != null) {
      aiHeaderBar = existing
      return
    }
    val ctx = lv.context
    val d = ctx.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    val bar = LinearLayout(ctx).apply {
      tag = TAG_AI_COMPLETION_HEADER
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(px(10), px(3), px(6), px(3))
      layoutParams = LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          px(30),
      )
    }
    val labelTv = TextView(ctx).apply {
      text = "✦ IntelliSense"
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
      typeface = DesignTokens.figtreeMedium(ctx)
      setTextColor(DesignTokens.textSecondary(ctx))
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val refreshBtn = ImageButton(ctx).apply {
      setImageResource(ResourcesR.drawable.ic_lucide_refresh_cw)
      imageTintList = ColorStateList.valueOf(DesignTokens.accent(ctx))
      scaleType = ImageView.ScaleType.FIT_CENTER
      setPadding(px(5), px(5), px(5), px(5))
      contentDescription = "Refresh AI suggestions"
      background = DesignTokens.rippleSurface(
          ctx,
          fillColor = DesignTokens.surface(ctx),
          strokeColor = DesignTokens.border(ctx),
          cornerDp = 6,
          strokeDp = 1,
      )
      layoutParams = LinearLayout.LayoutParams(px(24), px(24))
      MotionHelper.attachPressSpring(this)
      setOnClickListener {
        editor.requestRefreshAiPredictions()
      }
    }
    bar.addView(labelTv)
    bar.addView(refreshBtn)
    val lvIdx = parent.indexOfChild(lv).coerceAtLeast(0)
    if (parent is LinearLayout) {
      parent.addView(bar, lvIdx)
    }
    aiHeaderBar = bar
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
              .coerceIn(1, 10)
        } catch (_: Throwable) {
          10
        }

    val rawAiCandidates =
        editor.getAiSuggestions()
            .ifEmpty { listOfNotNull(editor.getGhostText()?.trimEnd()) }
            .filter { it.isNotBlank() }
            .take(maxAi)

    if (rawAiCandidates.isNotEmpty()) {
      val existingKeys = HashSet<String>(rawItems.size * 2)
      for (localItem in rawItems) {
        val lbl = localItem.ideLabel.trim()
        val ins = localItem.insertText.trim()
        if (lbl.isNotEmpty()) existingKeys.add(lbl)
        if (ins.isNotEmpty()) existingKeys.add(ins)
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
        val cleanLabel = combinedLabel.take(56)
        if (existingKeys.contains(cleanLabel) || existingKeys.contains(trimmed.trim())) {
          continue
        }
        existingKeys.add(cleanLabel)
        existingKeys.add(trimmed.trim())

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

    (adapter as? CompletionListAdapter)?.currentPrefix = prefix
    if (lastAttachedItems == null || lastAttachedItems.get() != filteredItems) {
      adapter.attachValues(this, filteredItems)
      adapter.notifyDataSetInvalidated()
      lastAttachedItems = WeakReference(filteredItems)
    } else {
      adapter.notifyDataSetChanged()
    }

    val listHeight = (adapter!!.itemHeight * adapter!!.count).toFloat()
    if (listHeight == 0F) {
      hide()
      return
    }
    val headerExtra = aiHeaderBar?.let {
      if (it.height > 0) it.height.toFloat()
      else TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 32f, context.resources.displayMetrics)
    } ?: 0f
    val newHeight = listHeight + headerExtra

    editor.getComponent(EditorAutoCompletion::class.java).updateCompletionWindowPosition()
    val visibleFrame = android.graphics.Rect()
    editor.getWindowVisibleDisplayFrame(visibleFrame)
    val keyboardSafeMax =
        if (visibleFrame.height() > 0) {
          min(maxHeight, (visibleFrame.height() * 0.34f).toInt().coerceAtLeast(180))
        } else {
          maxHeight
        }
    setSize(width, min(newHeight, keyboardSafeMax.toFloat()).toInt())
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
