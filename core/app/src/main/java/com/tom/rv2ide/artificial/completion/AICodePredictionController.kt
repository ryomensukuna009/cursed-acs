/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.artificial.completion

import android.content.Context
import android.content.SharedPreferences
import android.util.LruCache
import com.tom.rv2ide.editor.ui.IDEEditor
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.event.SubscriptionReceipt
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call

/**
 * Coordinates debounced, non-blocking, cancellable AI inline ghost-text predictions
 * directly on [IDEEditor] using the Personal API Provider configured in [AICodePredictionStore].
 */
class AICodePredictionController(
    context: Context,
    private val editor: IDEEditor,
    private val scope: CoroutineScope,
) {

  private val appContext = context.applicationContext
  private val aiPrefs = appContext.getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)

  private val pendingJob = AtomicReference<Job?>(null)
  private val inFlightCall = AtomicReference<Call?>(null)
  private val requestGeneration = AtomicLong(0L)
  private val cache = LruCache<String, List<String>>(32)

  private var contentReceipt: SubscriptionReceipt<ContentChangeEvent>? = null
  private var selectionReceipt: SubscriptionReceipt<SelectionChangeEvent>? = null
  private var isAttached = false

  private val prefListener =
      SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "code_completion_enabled" || key?.startsWith("pred_") == true) {
          if (key == "pred_max_suggestions" || key == "pred_model_id" || key == "pred_base_url") {
            cache.evictAll()
          }
          if (!AICodePredictionStore.isEnabled(appContext)) {
            cancelPendingAndClearGhost()
          }
        }
      }

  fun attach() {
    if (isAttached) return
    isAttached = true
    aiPrefs.registerOnSharedPreferenceChangeListener(prefListener)
    editor.onRefreshAiPredictionsRequested = { refreshNow() }

    contentReceipt =
        editor.subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
          if (!isAttached || editor.isSuppressingContentEvents || editor.isReleased) return@subscribeEvent

          cancelPending()

          if (!com.tom.rv2ide.preferences.internal.EditorPreferences.enableIntelliSense || !editor.isEditable) {
            return@subscribeEvent
          }

          when (event.action) {
            ContentChangeEvent.ACTION_INSERT -> {
              val inserted = event.changedText?.toString().orEmpty()
              // Skip bulk pastes or empty inserts to keep predictions intentional and snappy
              if (inserted.isEmpty() || inserted.length > 16) return@subscribeEvent
              schedulePrediction()
            }
            ContentChangeEvent.ACTION_DELETE -> {
              val deletedLen = event.changedText?.length ?: 0
              if (deletedLen !in 1..12 || editor.cursor.isSelected) return@subscribeEvent
              val lineNum = event.changeStart.line
              val col = event.changeStart.column
              val text = editor.text
              if (lineNum in 0 until text.lineCount) {
                val lineText = text.getLineString(lineNum)
                val safeCol = col.coerceIn(0, lineText.length)
                val charBefore = if (safeCol > 0) lineText[safeCol - 1] else '\u0000'
                val charAfter = if (safeCol < lineText.length) lineText[safeCol] else '\u0000'
                val prefix = lineText.substring(0, safeCol)
                if (Character.isJavaIdentifierPart(charBefore) ||
                    Character.isJavaIdentifierPart(charAfter) ||
                    prefix.endsWith(".") ||
                    prefix.endsWith("::") ||
                    prefix.endsWith("->")) {
                  schedulePrediction()
                }
              }
            }
          }
        }

    selectionReceipt =
        editor.subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
          if (!isAttached) return@subscribeEvent
          val c = editor.cursor
          if (c == null || c.isSelected || (editor.hasGhostText() && !editor.isCursorAtGhostAnchor())) {
            cancelPendingAndClearGhost()
          }
        }
  }

  fun detach() {
    if (!isAttached) return
    isAttached = false
    try {
      aiPrefs.unregisterOnSharedPreferenceChangeListener(prefListener)
    } catch (_: Throwable) {}
    try {
      contentReceipt?.unsubscribe()
    } catch (_: Throwable) {}
    try {
      selectionReceipt?.unsubscribe()
    } catch (_: Throwable) {}
    contentReceipt = null
    selectionReceipt = null
    editor.onRefreshAiPredictionsRequested = null
    cancelPendingAndClearGhost()
  }

  fun refreshNow() {
    if (!isAttached || editor.isReleased || !editor.isEditable ||
        !com.tom.rv2ide.preferences.internal.EditorPreferences.enableIntelliSense) return
    cancelPending()
    cache.evictAll()
    schedulePrediction(immediate = true)
  }

  private fun cancelPending() {
    requestGeneration.incrementAndGet()
    pendingJob.getAndSet(null)?.cancel()
    inFlightCall.getAndSet(null)?.cancel()
    editor.setAiPredictionInFlight(false)
    editor.post {
      if (!editor.isReleased) {
        (editor.getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java)
            as? com.tom.rv2ide.editor.ui.EditorCompletionWindow)
            ?.setAiPredictionLoading(false)
      }
    }
  }

  private fun cancelPendingAndClearGhost() {
    cancelPending()
    editor.post {
      if (!editor.isReleased) {
        (editor.getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java)
            as? com.tom.rv2ide.editor.ui.EditorCompletionWindow)
            ?.updateStreamedAiSuggestions(emptyList())
        editor.clearGhostText()
      }
    }
  }

  private fun schedulePrediction(immediate: Boolean = false) {
    if (!com.tom.rv2ide.preferences.internal.EditorPreferences.enableIntelliSense) return
    if (!AICodePredictionStore.isReady(appContext)) return

    val config = AICodePredictionStore.loadConfig(appContext)
    val apiKey = AICodePredictionStore.getApiKey(appContext)
    if (!AICodePredictionStore.hasCredentials(config, apiKey)) return
    val maxSuggestions = aiPrefs.getInt("pred_max_suggestions", config.maxAiSuggestions).coerceIn(1, 50)

    val job =
        scope.launch {
          if (!immediate) {
            delay(config.debounceMs)
          }
          if (!isActive || !isAttached || editor.isReleased) return@launch
          if (!com.tom.rv2ide.preferences.internal.EditorPreferences.enableIntelliSense) return@launch
          if (!AICodePredictionStore.isReady(appContext)) return@launch

          // Snapshot bounded context window and cursor coordinates on Main thread
          val snapshot =
              withContext(Dispatchers.Main) {
                if (!isAttached || editor.isReleased || editor.isSuppressingContentEvents) {
                  return@withContext null
                }
                val cur = editor.cursor ?: return@withContext null
                if (cur.isSelected) return@withContext null

                val anchorLine = cur.leftLine
                val anchorCol = cur.leftColumn
                val textContent = editor.text
                if (anchorLine < 0 || anchorLine >= textContent.lineCount) return@withContext null

                val curLineText = textContent.getLineString(anchorLine)
                val safeCol = anchorCol.coerceIn(0, curLineText.length)
                val lineBeforeCursor = curLineText.substring(0, safeCol)
                val lineAfterCursor = curLineText.substring(safeCol)

                if (!immediate && lineBeforeCursor.isBlank() && anchorLine == 0) return@withContext null

                val startLine = (anchorLine - config.contextLinesBefore).coerceAtLeast(0)
                val preSb = StringBuilder()
                for (l in startLine until anchorLine) {
                  preSb.append(textContent.getLineString(l)).append('\n')
                }
                preSb.append(lineBeforeCursor)

                val sufSb = StringBuilder(lineAfterCursor)
                val endLine =
                    (anchorLine + config.contextLinesAfter).coerceAtMost(textContent.lineCount - 1)
                for (l in (anchorLine + 1)..endLine) {
                  sufSb.append('\n').append(textContent.getLineString(l))
                }

                val file = editor.file
                val ext = file?.extension?.lowercase().orEmpty()
                ContextSnapshot(
                    line = anchorLine,
                    column = safeCol,
                    fileName = file?.name ?: "Untitled",
                    language = mapLanguageName(ext),
                    prefix = preSb.toString(),
                    suffix = sufSb.toString(),
                )
              } ?: return@launch

          val cacheKey =
              "${maxSuggestions}|${snapshot.language}|${snapshot.prefix.takeLast(300)}|${snapshot.suffix.take(120)}"
          if (!immediate) {
            cache.get(cacheKey)?.let { cached ->
              withContext(Dispatchers.Main) {
                applyIfStillAtCursor(snapshot.line, snapshot.column, cached)
              }
              return@launch
            }
          }

          val myGen = requestGeneration.incrementAndGet()
          editor.setAiPredictionInFlight(true)
          editor.post {
            if (!editor.isReleased) {
              (editor.getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java)
                  as? com.tom.rv2ide.editor.ui.EditorCompletionWindow)
                  ?.setAiPredictionLoading(true)
            }
          }

          val predictions =
              withContext(Dispatchers.IO) {
                try {
                  AICodePredictionClient.requestPredictionsStreaming(
                      config = config,
                      apiKey = apiKey,
                      language = snapshot.language,
                      fileName = snapshot.fileName,
                      prefix = snapshot.prefix,
                      suffix = snapshot.suffix,
                      maxSuggestions = maxSuggestions,
                      onCallCreated = { call ->
                        val prev = inFlightCall.getAndSet(call)
                        if (prev != null && prev !== call) {
                          prev.cancel()
                        }
                        if (!isActive || !isAttached || requestGeneration.get() != myGen) {
                          call.cancel()
                        }
                      },
                      onSuggestionReady = { partial ->
                        if (isActive && isAttached && requestGeneration.get() == myGen && partial.isNotEmpty()) {
                          editor.post {
                            if (isAttached && requestGeneration.get() == myGen) {
                              applyIfStillAtCursor(snapshot.line, snapshot.column, partial)
                            }
                          }
                        }
                      },
                      context = appContext,
                  )
                } catch (_: CancellationException) {
                  emptyList()
                } catch (_: Throwable) {
                  emptyList()
                } finally {
                  inFlightCall.set(null)
                  if (requestGeneration.get() == myGen) {
                    editor.setAiPredictionInFlight(false)
                    editor.post {
                      if (!editor.isReleased) {
                        (editor.getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java)
                            as? com.tom.rv2ide.editor.ui.EditorCompletionWindow)
                            ?.setAiPredictionLoading(false)
                      }
                    }
                  }
                }
              }

          if (!isActive || !isAttached || predictions.isEmpty()) return@launch
          cache.put(cacheKey, predictions)

          withContext(Dispatchers.Main) {
            applyIfStillAtCursor(snapshot.line, snapshot.column, predictions)
          }
        }

    pendingJob.getAndSet(job)?.cancel()
  }

  private fun applyIfStillAtCursor(expectedLine: Int, expectedCol: Int, suggestions: List<String>) {
    if (!isAttached || editor.isReleased || editor.isSuppressingContentEvents ||
        !com.tom.rv2ide.preferences.internal.EditorPreferences.enableIntelliSense) return
    val cur = editor.cursor ?: return
    if (cur.isSelected || cur.leftLine != expectedLine || cur.leftColumn != expectedCol) {
      return
    }
    val best = suggestions.firstOrNull() ?: return
    (editor.getComponent(io.github.rosemoe.sora.widget.component.EditorAutoCompletion::class.java)
        as? com.tom.rv2ide.editor.ui.EditorCompletionWindow)
        ?.updateStreamedAiSuggestions(suggestions)
    editor.setGhostText(best)
    editor.setAiSuggestions(suggestions)
  }

  private fun mapLanguageName(ext: String): String {
    return when (ext) {
      "kt", "kts" -> "kotlin"
      "java" -> "java"
      "cpp", "cc", "cxx", "hpp", "hh" -> "cpp"
      "c", "h" -> "c"
      "xml" -> "xml"
      "gradle" -> "groovy"
      "json" -> "json"
      "js", "jsx", "mjs", "cjs" -> "javascript"
      "ts", "tsx" -> "typescript"
      "py" -> "python"
      "sh" -> "bash"
      "md" -> "markdown"
      else -> ext.ifBlank { "text" }
    }
  }

  private data class ContextSnapshot(
      val line: Int,
      val column: Int,
      val fileName: String,
      val language: String,
      val prefix: String,
      val suffix: String,
  )
}
