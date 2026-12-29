/*
 *  This file is part of CURSED Android Code Studio.
 *
 *  CURSED Android Code Studio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  CURSED Android Code Studio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with CURSED Android Code Studio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import com.tom.rv2ide.utils.customOrJBMono
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.text.NumberFormat
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MT Manager–style disk-backed virtualized viewer & byte-range patcher for huge files (> 2 MB).
 *
 * - Builds a compact primitive `LongArray` byte-offset index + logical line array in a single
 *   streaming pass on [Dispatchers.IO].
 * - Splits mega-lines (e.g. minified single-line `script.json`) on UTF-8 boundaries into bounded
 *   virtual rows so memory usage stays flat.
 * - Decodes and highlights only bound visible rows on demand (LRU cached + viewport-only regex).
 * - Supports whole-file Stream Find (Prev/Next), Jump to Line / %, fast thumb scrubbing, and
 *   Tap-to-Edit atomic byte-range patching back to disk without truncation.
 */
@SuppressLint("ViewConstructor")
class VirtualizedLargeFileView(
    context: Context,
    private val file: File,
    private val scope: CoroutineScope,
    private val onProgressChanged: (Int) -> Unit = {},
    private val onSavedOnDisk: (File) -> Unit = {},
) : LinearLayout(context), Closeable {

  companion object {
    private const val MAX_ROW_BYTES = 1_400
    private const val ROW_CACHE_CAPACITY = 512
    private const val INITIAL_FAST_PUBLISH_ROWS = 25_000
    private const val PROGRESSIVE_PUBLISH_STEP = 150_000
    private const val PREFETCH_RADIUS = 40
    private const val STREAM_SEARCH_CHUNK = 128 * 1024
    private const val INDEX_BUFFER_BYTES = 64 * 1024

    private val KEYWORD_REGEX =
        Regex(
            """\b(?:abstract|as|async|await|bool|boolean|break|byte|case|catch|char|class|companion|const|continue|data|default|do|double|else|enum|extends|false|final|finally|float|for|fun|get|goto|if|implements|import|in|inline|inner|int|interface|internal|IntPtr|is|lateinit|long|namespace|new|null|object|operator|out|override|package|private|protected|public|readonly|return|sealed|set|short|static|string|String|struct|super|suspend|switch|this|throw|true|try|typeof|uint|ulong|unsafe|using|val|var|virtual|void|when|where|while)\b"""
        )
    private val NUMBER_REGEX = Regex("""\b0[xX][0-9a-fA-F]+\b|\b-?\d+(?:\.\d+)?(?:[fFdDlLuU]+)?\b""")
    private val STRING_REGEX = Regex(""""(?:\\.|[^"\\]){0,240}"|'(?:\\.|[^'\\]){0,120}'""")
    private val COMMENT_REGEX = Regex("""//[^\n]*|/\*.*?\*/""")
  }

  private data class CachedLine(
      val rawText: String,
      val styled: CharSequence,
      val isDarkSnapshot: Boolean,
      val querySnapshot: String?,
      val isMatchSnapshot: Boolean,
  )

  private data class SearchMatch(
      val rowIndex: Int,
      val byteOffset: Long,
      val logicalLine: Int,
  )

  private data class IndexSnapshot(
      val fileSize: Long,
      val rowOffsets: LongArray,
      val rowLogicalLines: IntArray,
      val totalRows: Int,
      val totalLogicalLines: Int,
  )

  private val engineLock = Any()
  private var raf: RandomAccessFile? = null

  @Volatile private var indexSnapshot = IndexSnapshot(0L, longArrayOf(0L), intArrayOf(1), 0, 0)
  @Volatile private var currentSearchQuery: String? = null
  @Volatile private var lastSearchByteOffset: Long = -1L
  @Volatile private var activeMatchRowIndex: Int = -1
  @Volatile private var pendingInitialLine: Int = 0
  @Volatile private var isClosed: Boolean = false

  private val rowCache = LruCache<Int, CachedLine>(ROW_CACHE_CAPACITY)
  private val pendingDecodeRows: MutableSet<Int> =
      java.util.Collections.synchronizedSet(HashSet())
  private var indexJob: Job? = null
  private var searchJob: Job? = null

  private val recyclerView: RecyclerView
  private val layoutManager: LinearLayoutManager
  private val adapter = VirtualLinesAdapter()

  private val findBarContainer: LinearLayout
  private val findInput: EditText
  private val findMatchStatusTv: TextView
  private val bottomStrip: LinearLayout
  private val bottomStatusTv: TextView
  private val fastThumbTrack: FrameLayout
  private val fastThumbHandle: View

  private var findBtnChip: TextView? = null
  private var jumpBtnChip: TextView? = null
  private var editBtnChip: TextView? = null
  private var prevBtnChip: TextView? = null
  private var nextBtnChip: TextView? = null
  private var closeFindBtn: TextView? = null
  private var isDraggingThumb = false

  private val numFmt = NumberFormat.getIntegerInstance(Locale.US)

  init {
    orientation = VERTICAL
    layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()

    // Inline Stream Find Bar (hidden until opened)
    findBarContainer =
        LinearLayout(context).apply {
          orientation = HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          visibility = GONE
          setPadding(px(10), px(6), px(10), px(6))
          layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
    findInput =
        EditText(context).apply {
          hint = "Stream find across file…"
          textSize = 13f
          isSingleLine = true
          imeOptions = EditorInfo.IME_ACTION_SEARCH
          inputType = InputType.TYPE_CLASS_TEXT
          setPadding(px(10), px(6), px(10), px(6))
          layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
          setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
              triggerStreamSearch(forward = true)
              true
            } else {
              false
            }
          }
        }
    findMatchStatusTv =
        TextView(context).apply {
          textSize = 11f
          maxLines = 1
          setPadding(px(6), 0, px(6), 0)
        }
    val prevBtn = makeStripChip("Prev") { triggerStreamSearch(forward = false) }.also { prevBtnChip = it }
    val nextBtn = makeStripChip("Next", accent = true) { triggerStreamSearch(forward = true) }.also { nextBtnChip = it }
    val closeBtn = makeStripChip("✕") { closeFindBar() }.also { closeFindBtn = it }

    findBarContainer.addView(findInput)
    findBarContainer.addView(findMatchStatusTv)
    findBarContainer.addView(prevBtn)
    findBarContainer.addView(nextBtn)
    findBarContainer.addView(closeBtn)

    // Virtualized RecyclerView + Fast Scroll Thumb overlay
    val viewerContainer = FrameLayout(context).apply {
      layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
    }

    layoutManager = LinearLayoutManager(context)
    recyclerView =
        RecyclerView(context).apply {
          this.layoutManager = this@VirtualizedLargeFileView.layoutManager
          this.adapter = this@VirtualizedLargeFileView.adapter
          itemAnimator = null
          setItemViewCacheSize(24)
          recycledViewPool.setMaxRecycledViews(0, 48)
          layoutParams = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
          addOnScrollListener(
              object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                  updatePositionIndicator()
                  if (!isDraggingThumb) {
                    syncThumbToScroll()
                  }
                }
              }
          )
        }

    fastThumbHandle =
        View(context).apply {
          layoutParams = FrameLayout.LayoutParams(px(6), px(44), Gravity.TOP or Gravity.END).apply {
            marginEnd = px(3)
          }
        }

    fastThumbTrack =
        object : FrameLayout(context) {
          @SuppressLint("ClickableViewAccessibility")
          override fun onTouchEvent(event: MotionEvent): Boolean {
            val total = indexSnapshot.totalRows
            if (total <= 1 || height <= 0) return false
            when (event.actionMasked) {
              MotionEvent.ACTION_DOWN,
              MotionEvent.ACTION_MOVE -> {
                isDraggingThumb = true
                parent?.requestDisallowInterceptTouchEvent(true)
                val usableH = (height - fastThumbHandle.height).coerceAtLeast(1)
                val thumbTop = (event.y - fastThumbHandle.height / 2f).coerceIn(0f, usableH.toFloat())
                fastThumbHandle.translationY = thumbTop
                val fraction = (thumbTop / usableH).coerceIn(0f, 1f)
                val targetRow = (fraction * (total - 1)).toInt().coerceIn(0, total - 1)
                layoutManager.scrollToPositionWithOffset(targetRow, 0)
                updatePositionIndicator()
                return true
              }
              MotionEvent.ACTION_UP,
              MotionEvent.ACTION_CANCEL -> {
                isDraggingThumb = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
              }
            }
            return super.onTouchEvent(event)
          }
        }.apply {
          layoutParams =
              FrameLayout.LayoutParams(px(24), LayoutParams.MATCH_PARENT, Gravity.END)
          addView(fastThumbHandle)
        }

    viewerContainer.addView(recyclerView)
    viewerContainer.addView(fastThumbTrack)

    // Sleek Bottom Utility Strip
    bottomStrip =
        LinearLayout(context).apply {
          orientation = HORIZONTAL
          gravity = Gravity.CENTER_VERTICAL
          setPadding(px(10), px(6), px(10), px(6))
          layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
    bottomStatusTv =
        TextView(context).apply {
          text = "Indexing…"
          textSize = 11f
          typeface = DesignTokens.jetbrainsMonoRegular(context)
          maxLines = 1
          ellipsize = TextUtils.TruncateAt.END
          layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
    val findChip = makeStripChip("Find") { toggleFindBar() }.also { findBtnChip = it }
    val jumpChip = makeStripChip("Jump") { promptJumpToLineOrPercent() }.also { jumpBtnChip = it }
    val editChip =
        makeStripChip("Edit Line", accent = true) { openEditDialogForVisibleTopRow() }.also {
          editBtnChip = it
        }

    bottomStrip.addView(bottomStatusTv)
    bottomStrip.addView(findChip)
    bottomStrip.addView(jumpChip)
    bottomStrip.addView(editChip)

    addView(findBarContainer)
    addView(viewerContainer)
    addView(bottomStrip)

    refreshTheme()
  }

  private fun makeStripChip(label: String, accent: Boolean = false, onClick: () -> Unit): TextView {
    val d = resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    return TextView(context).apply {
      text = label
      textSize = 11f
      typeface = DesignTokens.figtreeMedium(context)
      gravity = Gravity.CENTER
      setPadding(px(9), px(4), px(9), px(4))
      isClickable = true
      isFocusable = true
      layoutParams = LinearLayout.LayoutParams(
          LayoutParams.WRAP_CONTENT,
          LayoutParams.WRAP_CONTENT
      ).apply { marginStart = px(5) }
      MotionHelper.attachPressSpring(this)
      setOnClickListener { onClick() }
      tag = accent
    }
  }

  fun loadInitial(initialLineZeroBased: Int = 0) {
    pendingInitialLine = initialLineZeroBased.coerceAtLeast(0)
    rebuildIndexAndDisplay(preserveRowIndex = -1)
  }

  fun reloadIndex() {
    val curFirst = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
    rebuildIndexAndDisplay(preserveRowIndex = curFirst)
  }

  fun refreshTheme() {
    val bg = DesignTokens.bg(context)
    val surf = DesignTokens.surface(context)
    val surfRaised = DesignTokens.surfaceRaised(context)
    val border = DesignTokens.border(context)
    val txtPri = DesignTokens.textPrimary(context)
    val txtSec = DesignTokens.textSecondary(context)
    val accent = DesignTokens.accent(context)
    val onAccent = DesignTokens.onAccent(context)

    setBackgroundColor(bg)
    recyclerView.setBackgroundColor(bg)
    findBarContainer.setBackgroundColor(surfRaised)
    bottomStrip.setBackgroundColor(surfRaised)
    bottomStatusTv.setTextColor(txtSec)
    findMatchStatusTv.setTextColor(txtSec)
    findInput.apply {
      setTextColor(txtPri)
      setHintTextColor(txtSec)
      background = DesignTokens.roundedSurface(context, bg, border, cornerDp = 8, strokeDp = 1)
    }

    fastThumbHandle.background =
        GradientDrawable().apply {
          shape = GradientDrawable.RECTANGLE
          cornerRadius = resources.displayMetrics.density * 3f
          setColor(ColorUtils.setAlphaComponent(accent, 180))
        }

    fun styleChip(chip: TextView?) {
      chip ?: return
      val isAcc = chip.tag == true
      chip.setTextColor(if (isAcc) onAccent else txtPri)
      chip.background =
          DesignTokens.roundedSurface(
              context,
              fillColor = if (isAcc) accent else surf,
              strokeColor = if (isAcc) accent else border,
              cornerDp = 8,
              strokeDp = 1,
          )
    }
    styleChip(findBtnChip)
    styleChip(jumpBtnChip)
    styleChip(editBtnChip)
    styleChip(prevBtnChip)
    styleChip(nextBtnChip)
    styleChip(closeFindBtn)

    rowCache.evictAll()
    adapter.notifyDataSetChanged()
  }

  fun openFindBar() {
    findBarContainer.visibility = View.VISIBLE
    findInput.requestFocus()
    findInput.selectAll()
  }

  private fun closeFindBar() {
    findBarContainer.visibility = View.GONE
    currentSearchQuery = null
    activeMatchRowIndex = -1
    lastSearchByteOffset = -1L
    findMatchStatusTv.text = ""
    rowCache.evictAll()
    adapter.notifyDataSetChanged()
  }

  private fun toggleFindBar() {
    if (findBarContainer.visibility == View.VISIBLE) {
      closeFindBar()
    } else {
      openFindBar()
    }
  }

  private fun rebuildIndexAndDisplay(preserveRowIndex: Int) {
    indexJob?.cancel()
    pendingDecodeRows.clear()
    onProgressChanged(10)
    bottomStatusTv.text = "Indexing ${file.name}…"

    indexJob =
        scope.launch(Dispatchers.Main.immediate) {
          var fastPublished = false
          var appliedInitialJump = false

          fun publishSnapshot(snap: IndexSnapshot, finalPass: Boolean) {
            if (isClosed) return
            val prevCount = indexSnapshot.totalRows
            indexSnapshot = snap
            if (!fastPublished) {
              rowCache.evictAll()
              adapter.notifyDataSetChanged()
              fastPublished = true
            } else if (snap.totalRows > prevCount) {
              adapter.notifyItemRangeInserted(prevCount, snap.totalRows - prevCount)
            } else if (snap.totalRows < prevCount) {
              rowCache.evictAll()
              adapter.notifyDataSetChanged()
            }

            if (!appliedInitialJump && snap.totalRows > 0) {
              val candidateRow =
                  when {
                    preserveRowIndex >= 0 ->
                        if (preserveRowIndex < snap.totalRows || finalPass) {
                          preserveRowIndex.coerceIn(0, (snap.totalRows - 1).coerceAtLeast(0))
                        } else {
                          -1
                        }
                    pendingInitialLine > 0 -> {
                      val maxLineInSnap = snap.totalLogicalLines
                      if (pendingInitialLine + 1 <= maxLineInSnap || finalPass) {
                        resolveRowForLogicalLine(pendingInitialLine + 1, snap)
                      } else {
                        -1
                      }
                    }
                    else -> 0
                  }
              if (candidateRow >= 0) {
                appliedInitialJump = true
                if (pendingInitialLine > 0 || finalPass) {
                  pendingInitialLine = 0
                }
                if (candidateRow > 0) {
                  layoutManager.scrollToPositionWithOffset(candidateRow, 0)
                }
              }
            }
            if (finalPass) {
              onProgressChanged(100)
            }
            updatePositionIndicator()
            syncThumbToScroll()
          }

          val built =
              withContext(Dispatchers.IO) {
                synchronized(engineLock) {
                  runCatching { raf?.close() }
                  raf = runCatching { RandomAccessFile(file, "r") }.getOrNull()
                }
                buildDiskIndex { partialSnap ->
                  post {
                    publishSnapshot(partialSnap, finalPass = false)
                  }
                }
              }
          if (isClosed) return@launch
          publishSnapshot(built, finalPass = true)
        }
  }

  private fun buildDiskIndex(onPartialSnapshot: (IndexSnapshot) -> Unit = {}): IndexSnapshot {
    if (!file.exists() || !file.isFile) {
      return IndexSnapshot(0L, longArrayOf(0L), intArrayOf(1), 0, 0)
    }
    val fLen = file.length()
    if (fLen == 0L) {
      return IndexSnapshot(0L, longArrayOf(0L), intArrayOf(1), 1, 1)
    }

    var cap = 2048
    var offsets = LongArray(cap)
    var lines = IntArray(cap)
    var count = 0
    var fastPublished = false
    var nextProgressiveThreshold = INITIAL_FAST_PUBLISH_ROWS + PROGRESSIVE_PUBLISH_STEP

    fun pushRow(startOff: Long, logicalLine: Int) {
      if (count >= cap) {
        val nextCap = cap * 2
        offsets = offsets.copyOf(nextCap)
        lines = lines.copyOf(nextCap)
        cap = nextCap
      }
      offsets[count] = startOff
      lines[count] = logicalLine
      count++
    }

    var currentLogicalLine = 1
    var rowBytes = 0
    var filePos = 0L
    pushRow(0L, 1)

    val buf = ByteArray(INDEX_BUFFER_BYTES)
    var lastProgressReport = 0L
    FileInputStream(file).use { fis ->
      while (true) {
        if (isClosed) break
        val n = fis.read(buf)
        if (n <= 0) break
        for (i in 0 until n) {
          val b = buf[i].toInt() and 0xFF
          val byteOffset = filePos + i
          if (b == 0x0A) { // '\n'
            val nextStart = byteOffset + 1L
            if (nextStart < fLen) {
              currentLogicalLine++
              pushRow(nextStart, currentLogicalLine)
            }
            rowBytes = 0
          } else {
            // Avoid splitting UTF-8 continuation bytes (10xxxxxx) when wrapping mega-lines
            if (rowBytes >= MAX_ROW_BYTES && (b and 0xC0) != 0x80) {
              pushRow(byteOffset, currentLogicalLine)
              rowBytes = 0
            }
            rowBytes++
          }
        }
        filePos += n
        if (!fastPublished && count >= INITIAL_FAST_PUBLISH_ROWS) {
          fastPublished = true
          onPartialSnapshot(
              IndexSnapshot(
                  fileSize = fLen,
                  rowOffsets = offsets.copyOf(count),
                  rowLogicalLines = lines.copyOf(count),
                  totalRows = count,
                  totalLogicalLines = currentLogicalLine,
              )
          )
        } else if (fastPublished && count >= nextProgressiveThreshold) {
          nextProgressiveThreshold = count + PROGRESSIVE_PUBLISH_STEP
          onPartialSnapshot(
              IndexSnapshot(
                  fileSize = fLen,
                  rowOffsets = offsets.copyOf(count),
                  rowLogicalLines = lines.copyOf(count),
                  totalRows = count,
                  totalLogicalLines = currentLogicalLine,
              )
          )
        }
        if (fLen > 0L && filePos - lastProgressReport >= 1024L * 1024L) {
          lastProgressReport = filePos
          val pct = ((filePos * 85L) / fLen).toInt().coerceIn(10, 95)
          post { if (!isClosed) onProgressChanged(pct) }
        }
      }
    }

    return IndexSnapshot(
        fileSize = fLen,
        rowOffsets = offsets.copyOf(count),
        rowLogicalLines = lines.copyOf(count),
        totalRows = count,
        totalLogicalLines = currentLogicalLine,
    )
  }

  private fun resolveRowForLogicalLine(lineOneBased: Int, snap: IndexSnapshot = indexSnapshot): Int {
    if (snap.totalRows <= 0) return 0
    val target = lineOneBased.coerceIn(1, snap.totalLogicalLines.coerceAtLeast(1))
    var lo = 0
    var hi = snap.totalRows - 1
    var ans = 0
    while (lo <= hi) {
      val mid = (lo + hi) ushr 1
      val l = snap.rowLogicalLines[mid]
      if (l >= target) {
        ans = mid
        hi = mid - 1
      } else {
        lo = mid + 1
      }
    }
    return ans
  }

  private fun resolveRowForByteOffset(byteOffset: Long, snap: IndexSnapshot = indexSnapshot): Int {
    if (snap.totalRows <= 0) return 0
    val target = byteOffset.coerceIn(0L, (snap.fileSize - 1L).coerceAtLeast(0L))
    var lo = 0
    var hi = snap.totalRows - 1
    var ans = 0
    while (lo <= hi) {
      val mid = (lo + hi) ushr 1
      if (snap.rowOffsets[mid] <= target) {
        ans = mid
        lo = mid + 1
      } else {
        hi = mid - 1
      }
    }
    return ans
  }

  private fun readRowRawText(rowIdx: Int, snap: IndexSnapshot = indexSnapshot): String {
    if (rowIdx !in 0 until snap.totalRows) return ""
    val start = snap.rowOffsets[rowIdx]
    val end = if (rowIdx + 1 < snap.totalRows) snap.rowOffsets[rowIdx + 1] else snap.fileSize
    val byteLen = (end - start).toInt().coerceIn(0, MAX_ROW_BYTES * 2)
    if (byteLen <= 0) return ""
    val bytes = ByteArray(byteLen)
    synchronized(engineLock) {
      val reader = raf ?: return ""
      var totalRead = 0
      reader.seek(start)
      while (totalRead < byteLen) {
        val n = reader.read(bytes, totalRead, byteLen - totalRead)
        if (n <= 0) break
        totalRead += n
      }
      var trimEnd = totalRead
      while (trimEnd > 0 && (bytes[trimEnd - 1] == '\n'.code.toByte() || bytes[trimEnd - 1] == '\r'.code.toByte())) {
        trimEnd--
      }
      return String(bytes, 0, trimEnd, Charsets.UTF_8)
    }
  }

  private fun highlightSyntaxAndSearch(
      raw: String,
      isDark: Boolean,
      query: String?,
      isMatchRow: Boolean,
  ): CharSequence {
    if (raw.isEmpty()) return ""
    val accent = DesignTokens.accent(context)
    val kwColor = if (isDark) Color.parseColor("#C792EA") else Color.parseColor("#7C3AED")
    val numColor = if (isDark) Color.parseColor("#F78C6C") else Color.parseColor("#C2410C")
    val strColor = if (isDark) Color.parseColor("#C3E88D") else Color.parseColor("#15803D")
    val commentColor = if (isDark) Color.parseColor("#6A737D") else Color.parseColor("#64748B")
    val matchBg = ColorUtils.setAlphaComponent(accent, if (isDark) 110 else 72)

    val ssb = SpannableStringBuilder(raw)
    if (raw.length <= 2_400) {
      NUMBER_REGEX.findAll(raw).forEach { m ->
        ssb.setSpan(ForegroundColorSpan(numColor), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      KEYWORD_REGEX.findAll(raw).forEach { m ->
        ssb.setSpan(ForegroundColorSpan(kwColor), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      STRING_REGEX.findAll(raw).forEach { m ->
        ssb.setSpan(ForegroundColorSpan(strColor), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
      COMMENT_REGEX.findAll(raw).forEach { m ->
        ssb.setSpan(ForegroundColorSpan(commentColor), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
      }
    }

    if (!query.isNullOrEmpty()) {
      var idx = 0
      while (true) {
        val hit = raw.indexOf(query, startIndex = idx, ignoreCase = true)
        if (hit < 0) break
        val end = (hit + query.length).coerceAtMost(raw.length)
        ssb.setSpan(BackgroundColorSpan(matchBg), hit, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (isMatchRow) {
          ssb.setSpan(
              ForegroundColorSpan(if (isDark) Color.WHITE else Color.BLACK),
              hit,
              end,
              Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
          )
        }
        idx = (end).coerceAtLeast(idx + 1)
      }
    }
    return SpannedString(ssb)
  }

  private fun getCachedRowIfValid(rowIdx: Int): CachedLine? {
    val isDark = DesignTokens.isDarkTheme(context)
    val q = currentSearchQuery
    val isMatch = rowIdx == activeMatchRowIndex
    val existing = rowCache.get(rowIdx) ?: return null
    return if (existing.isDarkSnapshot == isDark &&
        existing.querySnapshot == q &&
        existing.isMatchSnapshot == isMatch) {
      existing
    } else {
      null
    }
  }

  private fun decodeAndCacheRowOnIo(rowIdx: Int, snap: IndexSnapshot): CachedLine {
    val isDark = DesignTokens.isDarkTheme(context)
    val q = currentSearchQuery
    val isMatch = rowIdx == activeMatchRowIndex
    val existing = rowCache.get(rowIdx)
    if (existing != null &&
        existing.isDarkSnapshot == isDark &&
        existing.querySnapshot == q &&
        existing.isMatchSnapshot == isMatch) {
      return existing
    }
    val raw = readRowRawText(rowIdx, snap)
    val styled = highlightSyntaxAndSearch(raw, isDark, q, isMatch)
    return CachedLine(
        rawText = raw,
        styled = styled,
        isDarkSnapshot = isDark,
        querySnapshot = q,
        isMatchSnapshot = isMatch,
    ).also {
      rowCache.put(rowIdx, it)
    }
  }

  private fun requestAsyncWindowDecode(centerRow: Int) {
    val snap = indexSnapshot
    if (snap.totalRows <= 0 || isClosed) return
    val start = (centerRow - PREFETCH_RADIUS).coerceAtLeast(0)
    val end = (centerRow + PREFETCH_RADIUS).coerceAtMost(snap.totalRows - 1)
    val toDecode = ArrayList<Int>(end - start + 1)
    for (r in start..end) {
      if (getCachedRowIfValid(r) == null && pendingDecodeRows.add(r)) {
        toDecode.add(r)
      }
    }
    if (toDecode.isEmpty()) return

    scope.launch(Dispatchers.IO) {
      try {
        for (r in toDecode) {
          if (isClosed) break
          decodeAndCacheRowOnIo(r, snap)
        }
      } finally {
        pendingDecodeRows.removeAll(toDecode)
      }
      if (!isClosed) {
        withContext(Dispatchers.Main) {
          if (isClosed) return@withContext
          val firstVis = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
          val lastVis = layoutManager.findLastVisibleItemPosition().coerceAtLeast(firstVis)
          val visStart = (firstVis - 2).coerceAtLeast(start)
          val visEnd = (lastVis + 2).coerceAtMost(end)
          for (r in visStart..visEnd) {
            adapter.notifyItemChanged(r)
          }
        }
      }
    }
  }

  private fun updatePositionIndicator() {
    val snap = indexSnapshot
    if (snap.totalRows <= 0) {
      bottomStatusTv.text = "${file.name} · Empty"
      return
    }
    val firstVis = layoutManager.findFirstVisibleItemPosition().coerceIn(0, snap.totalRows - 1)
    val logicalLine = snap.rowLogicalLines[firstVis]
    val pct =
        if (snap.totalRows <= 1) 100
        else ((firstVis.toDouble() / (snap.totalRows - 1).toDouble()) * 100.0).toInt().coerceIn(0, 100)
    val mbStr = String.format(Locale.US, "%.1f MB", snap.fileSize / (1024.0 * 1024.0))
    bottomStatusTv.text =
        "Ln ${numFmt.format(logicalLine)} / ${numFmt.format(snap.totalLogicalLines)} · $mbStr · $pct%"
  }

  private fun syncThumbToScroll() {
    val snap = indexSnapshot
    if (snap.totalRows <= 1) return
    val trackH = fastThumbTrack.height
    val usableH = (trackH - fastThumbHandle.height).coerceAtLeast(1)
    val firstVis = layoutManager.findFirstVisibleItemPosition().coerceIn(0, snap.totalRows - 1)
    val frac = firstVis.toFloat() / (snap.totalRows - 1).toFloat()
    fastThumbHandle.translationY = (frac * usableH).coerceIn(0f, usableH.toFloat())
  }

  private fun triggerStreamSearch(forward: Boolean) {
    val query = findInput.text?.toString().orEmpty()
    if (query.isEmpty()) return
    val snap = indexSnapshot
    if (snap.totalRows <= 0) return

    currentSearchQuery = query
    val startRow = layoutManager.findFirstVisibleItemPosition().coerceIn(0, snap.totalRows - 1)
    val fromByte =
        if (lastSearchByteOffset >= 0L) {
          if (forward) (lastSearchByteOffset + 1L).coerceAtMost(snap.fileSize)
          else (lastSearchByteOffset - 1L).coerceAtLeast(0L)
        } else {
          snap.rowOffsets[startRow]
        }

    searchJob?.cancel()
    onProgressChanged(20)
    findMatchStatusTv.text = "Searching…"
    searchJob =
        scope.launch(Dispatchers.Main.immediate) {
          val hit =
              withContext(Dispatchers.IO) {
                if (forward) findForwardOnDisk(query, fromByte, snap)
                else findBackwardOnDisk(query, fromByte, snap)
              }
          if (isClosed) return@launch
          onProgressChanged(100)
          if (hit == null) {
            findMatchStatusTv.text = "0 matches"
            CursedToast.info(context, "No matches for \"$query\"")
            return@launch
          }
          lastSearchByteOffset = hit.byteOffset
          activeMatchRowIndex = hit.rowIndex
          findMatchStatusTv.text = "Ln ${numFmt.format(hit.logicalLine)}"
          rowCache.evictAll()
          adapter.notifyDataSetChanged()
          layoutManager.scrollToPositionWithOffset(hit.rowIndex, dp(80))
          updatePositionIndicator()
          syncThumbToScroll()
        }
  }

  private fun findForwardOnDisk(query: String, startByte: Long, snap: IndexSnapshot): SearchMatch? {
    val qBytesLen = query.toByteArray(Charsets.UTF_8).size.coerceAtLeast(query.length)
    val overlap = (qBytesLen + 32).coerceAtMost(4096)
    val fLen = snap.fileSize
    if (fLen <= 0L) return null

    RandomAccessFile(file, "r").use { reader ->
      val ranges = listOf(startByte.coerceIn(0L, fLen) until fLen, 0L until (startByte + overlap).coerceAtMost(fLen))
      for (range in ranges) {
        var pos = range.first
        val end = range.last + 1L
        val buf = ByteArray(STREAM_SEARCH_CHUNK)
        while (pos < end && !isClosed) {
          val toRead = minOf(buf.size.toLong(), end - pos).toInt()
          if (toRead <= 0) break
          reader.seek(pos)
          val n = reader.read(buf, 0, toRead)
          if (n <= 0) break
          val chunkStr = String(buf, 0, n, Charsets.UTF_8)
          val hitIdx = chunkStr.indexOf(query, ignoreCase = true)
          if (hitIdx >= 0) {
            val prefixBytes = chunkStr.substring(0, hitIdx).toByteArray(Charsets.UTF_8).size
            val absByte = (pos + prefixBytes).coerceAtMost(fLen - 1L)
            val rowIdx = resolveRowForByteOffset(absByte, snap)
            return SearchMatch(rowIdx, absByte, snap.rowLogicalLines[rowIdx])
          }
          if (pos + n >= end) break
          pos += (n - overlap).coerceAtLeast(1)
        }
      }
    }
    return null
  }

  private fun findBackwardOnDisk(query: String, fromByte: Long, snap: IndexSnapshot): SearchMatch? {
    val qBytesLen = query.toByteArray(Charsets.UTF_8).size.coerceAtLeast(query.length)
    val overlap = (qBytesLen + 32).coerceAtMost(4096)
    val fLen = snap.fileSize
    if (fLen <= 0L) return null

    RandomAccessFile(file, "r").use { reader ->
      val ranges = listOf(0L to fromByte.coerceIn(0L, fLen), (fromByte - overlap).coerceAtLeast(0L) to fLen)
      val buf = ByteArray(STREAM_SEARCH_CHUNK)
      for ((minStart, maxEnd) in ranges) {
        var blockEnd = maxEnd
        while (blockEnd > minStart && !isClosed) {
          val blockStart = (blockEnd - buf.size).coerceAtLeast(minStart)
          val len = (blockEnd - blockStart).toInt()
          if (len <= 0) break
          reader.seek(blockStart)
          val n = reader.read(buf, 0, len)
          if (n <= 0) break
          val chunkStr = String(buf, 0, n, Charsets.UTF_8)
          val hitIdx = chunkStr.lastIndexOf(query, ignoreCase = true)
          if (hitIdx >= 0) {
            val prefixBytes = chunkStr.substring(0, hitIdx).toByteArray(Charsets.UTF_8).size
            val absByte = (blockStart + prefixBytes).coerceAtMost(fLen - 1L)
            val rowIdx = resolveRowForByteOffset(absByte, snap)
            return SearchMatch(rowIdx, absByte, snap.rowLogicalLines[rowIdx])
          }
          if (blockStart <= minStart) break
          blockEnd = (blockStart + overlap).coerceAtMost(blockEnd - 1)
        }
      }
    }
    return null
  }

  private fun promptJumpToLineOrPercent() {
    val snap = indexSnapshot
    if (snap.totalRows <= 0) return
    val d = resources.displayMetrics.density
    var dlg: androidx.appcompat.app.AlertDialog? = null
    val shell = CursedDialogHelper.createDialogShell(context, 18)
    shell.addView(
        CursedDialogHelper.createHeader(
            context,
            "Jump to Line or %",
            "${numFmt.format(snap.totalLogicalLines)} lines · ${String.format(Locale.US, "%.1f MB", snap.fileSize / (1024.0 * 1024.0))}",
        ) { dlg?.dismiss() }
    )
    val input =
        CursedDialogHelper.createInput(context, "e.g. 12500 or 45%", "").apply {
          layoutParams =
              LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (12 * d).toInt()
              }
        }
    shell.addView(input)

    val row =
        LinearLayout(context).apply {
          orientation = HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (12 * d).toInt()
              }
        }
    row.addView(
        CursedDialogHelper.createPillButton(context, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 36) {
          dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = (8 * d).toInt() }
    )
    row.addView(
        CursedDialogHelper.createPillButton(context, "Jump", CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 36) {
          val raw = input.text?.toString()?.trim().orEmpty()
          if (raw.isEmpty()) return@createPillButton
          val targetRow =
              if (raw.endsWith("%")) {
                val pct = raw.dropLast(1).trim().toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: 0.0
                (((snap.totalRows - 1) * pct) / 100.0).toInt().coerceIn(0, snap.totalRows - 1)
              } else {
                val lineNum = raw.toIntOrNull()?.coerceIn(1, snap.totalLogicalLines.coerceAtLeast(1)) ?: 1
                resolveRowForLogicalLine(lineNum, snap)
              }
          dlg?.dismiss()
          layoutManager.scrollToPositionWithOffset(targetRow, dp(24))
          updatePositionIndicator()
          syncThumbToScroll()
        }
    )
    shell.addView(row)
    dlg = CursedDialogHelper.showCustomDialog(context, shell, 0.86f, softInputAdjustResize = true)
  }

  private fun openEditDialogForVisibleTopRow() {
    val snap = indexSnapshot
    if (snap.totalRows <= 0) return
    val topRow = layoutManager.findFirstVisibleItemPosition().coerceIn(0, snap.totalRows - 1)
    openEditDialogForRow(topRow, initialBlockLines = 8)
  }

  private fun openEditDialogForRow(rowIdx: Int, initialBlockLines: Int = 1) {
    val snap = indexSnapshot
    if (rowIdx !in 0 until snap.totalRows) return
    val endRowInclusive = (rowIdx + initialBlockLines - 1).coerceIn(rowIdx, snap.totalRows - 1)
    val startByte = snap.rowOffsets[rowIdx]
    val endRawByte = if (endRowInclusive + 1 < snap.totalRows) snap.rowOffsets[endRowInclusive + 1] else snap.fileSize
    val sliceLen = (endRawByte - startByte).toInt().coerceIn(0, 64 * 1024)

    scope.launch(Dispatchers.Main.immediate) {
      val (editableContent, safeEndByte, hasTrailingNewline) =
          withContext(Dispatchers.IO) {
            val originalSliceBytes = ByteArray(sliceLen)
            var totalRead = 0
            synchronized(engineLock) {
              val reader = raf ?: return@withContext Triple("", startByte, false)
              reader.seek(startByte)
              while (totalRead < sliceLen) {
                val n = reader.read(originalSliceBytes, totalRead, sliceLen - totalRead)
                if (n <= 0) break
                totalRead += n
              }
            }
            val trailingNl =
                totalRead > 0 && originalSliceBytes[totalRead - 1] == '\n'.code.toByte()
            val textContent =
                String(originalSliceBytes, 0, totalRead, Charsets.UTF_8).let {
                  if (trailingNl) it.trimEnd('\r', '\n') else it
                }
            Triple(textContent, startByte + totalRead, trailingNl)
          }
      if (isClosed) return@launch
      showSliceEditDialog(
          rowIdx,
          endRowInclusive,
          startByte,
          safeEndByte,
          editableContent,
          hasTrailingNewline,
          initialBlockLines,
          snap,
      )
    }
  }

  private fun showSliceEditDialog(
      rowIdx: Int,
      endRowInclusive: Int,
      startByte: Long,
      endRawByte: Long,
      editableContent: String,
      hasTrailingNewline: Boolean,
      initialBlockLines: Int,
      snap: IndexSnapshot,
  ) {
    val d = resources.displayMetrics.density
    var dlg: androidx.appcompat.app.AlertDialog? = null
    val shell = CursedDialogHelper.createDialogShell(context, 18)
    val startLine = snap.rowLogicalLines[rowIdx]
    val endLine = snap.rowLogicalLines[endRowInclusive]
    val title = if (startLine == endLine) "Edit Line $startLine" else "Edit Lines $startLine–$endLine"
    shell.addView(
        CursedDialogHelper.createHeader(
            context,
            title,
            "Byte range $startByte..$endRawByte · Atomic save to disk",
        ) { dlg?.dismiss() }
    )
    val editorEt =
        EditText(context).apply {
          setText(editableContent)
          textSize = 12.5f
          typeface = DesignTokens.jetbrainsMonoRegular(context)
          setTextColor(DesignTokens.textPrimary(context))
          background = DesignTokens.roundedSurface(context, DesignTokens.bg(context), DesignTokens.border(context), 10, 1)
          setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
          isSingleLine = false
          minLines = if (initialBlockLines > 1) 6 else 2
          maxLines = 14
          layoutParams =
              LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (10 * d).toInt()
              }
        }
    shell.addView(editorEt)

    val actions =
        LinearLayout(context).apply {
          orientation = HORIZONTAL
          gravity = Gravity.END
          layoutParams =
              LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = (12 * d).toInt()
              }
        }
    if (initialBlockLines == 1 && rowIdx + 1 < snap.totalRows) {
      actions.addView(
          CursedDialogHelper.createPillButton(context, "Expand Block", CursedDialogHelper.ButtonRole.SECONDARY, heightDp = 36) {
            dlg?.dismiss()
            openEditDialogForRow(rowIdx, initialBlockLines = 12)
          }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = (8 * d).toInt() }
      )
    }
    actions.addView(
        CursedDialogHelper.createPillButton(context, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 36) {
          dlg?.dismiss()
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = (8 * d).toInt() }
    )
    actions.addView(
        CursedDialogHelper.createPillButton(context, "Save Patch", CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 36) {
          val updated = editorEt.text?.toString().orEmpty()
          val withNl = if (hasTrailingNewline && !updated.endsWith('\n')) "$updated\n" else updated
          dlg?.dismiss()
          applyAtomicBytePatch(rowIdx, startByte, endRawByte, withNl)
        }
    )
    shell.addView(actions)
    dlg = CursedDialogHelper.showCustomDialog(context, shell, 0.92f, softInputAdjustResize = true)
  }

  private fun applyAtomicBytePatch(
      anchorRow: Int,
      startByte: Long,
      endByte: Long,
      replacementText: String,
  ) {
    onProgressChanged(30)
    scope.launch(Dispatchers.Main.immediate) {
      val ok =
          withContext(Dispatchers.IO) {
            runCatching {
              spliceBytesAtomically(startByte, endByte, replacementText.toByteArray(Charsets.UTF_8))
              true
            }.getOrDefault(false)
          }
      if (isClosed) return@launch
      if (ok) {
        onSavedOnDisk(file)
        CursedToast.success(context, "Patched byte range safely in ${file.name}")
        rebuildIndexAndDisplay(preserveRowIndex = anchorRow)
      } else {
        onProgressChanged(100)
        CursedToast.error(context, "Failed to save patch to ${file.name}")
      }
    }
  }

  private fun spliceBytesAtomically(startByte: Long, endByte: Long, replacement: ByteArray) {
    val curSize = file.length()
    val safeStart = startByte.coerceIn(0L, curSize)
    val safeEnd = endByte.coerceIn(safeStart, curSize)
    val oldLen = safeEnd - safeStart

    synchronized(engineLock) {
      runCatching { raf?.close() }
      raf = null

      if (replacement.size.toLong() == oldLen) {
        RandomAccessFile(file, "rw").use { writer ->
          val ch = writer.channel
          ch.position(safeStart)
          val buf = ByteBuffer.wrap(replacement)
          while (buf.hasRemaining()) ch.write(buf)
          ch.force(true)
        }
      } else {
        val tmpFile = File(file.parentFile, "${file.name}.cursed_patch.tmp")
        val copyBuf = ByteArray(128 * 1024)
        RandomAccessFile(file, "r").use { src ->
          tmpFile.outputStream().buffered().use { out ->
            var rem = safeStart
            src.seek(0L)
            while (rem > 0L) {
              val toRead = minOf(rem, copyBuf.size.toLong()).toInt()
              val n = src.read(copyBuf, 0, toRead)
              if (n <= 0) break
              out.write(copyBuf, 0, n)
              rem -= n
            }
            out.write(replacement)
            src.seek(safeEnd)
            while (true) {
              val n = src.read(copyBuf)
              if (n <= 0) break
              out.write(copyBuf, 0, n)
            }
            out.flush()
          }
        }
        if (!tmpFile.renameTo(file)) {
          tmpFile.inputStream().use { inp ->
            file.outputStream().use { out -> inp.copyTo(out) }
          }
          tmpFile.delete()
        }
      }

      raf = runCatching { RandomAccessFile(file, "r") }.getOrNull()
    }
  }

  private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

  override fun close() {
    isClosed = true
    indexJob?.cancel()
    searchJob?.cancel()
    rowCache.evictAll()
    synchronized(engineLock) {
      runCatching { raf?.close() }
      raf = null
    }
  }

  private inner class VirtualLinesAdapter : RecyclerView.Adapter<VirtualLinesAdapter.LineHolder>() {

    inner class LineHolder(val rowView: LinearLayout) : RecyclerView.ViewHolder(rowView) {
      val gutterTv: TextView
      val codeTv: TextView

      init {
        val ctx = rowView.context
        rowView.apply {
          orientation = HORIZONTAL
          gravity = Gravity.TOP
          setPadding(dp(4), dp(2), dp(22), dp(2))
          layoutParams =
              RecyclerView.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              )
        }
        gutterTv =
            TextView(ctx).apply {
              minWidth = dp(52)
              gravity = Gravity.END
              setPadding(dp(2), 0, dp(8), 0)
              layoutParams =
                  LinearLayout.LayoutParams(
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
            }
        codeTv =
            TextView(ctx).apply {
              layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
              setLineSpacing(0f, 1.18f)
            }
        rowView.addView(gutterTv)
        rowView.addView(codeTv)
      }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LineHolder {
      return LineHolder(LinearLayout(parent.context))
    }

    override fun onBindViewHolder(holder: LineHolder, position: Int) {
      val snap = indexSnapshot
      if (position !in 0 until snap.totalRows) return
      val isContinuation = position > 0 && snap.rowLogicalLines[position] == snap.rowLogicalLines[position - 1]
      val logicalLine = snap.rowLogicalLines[position]
      val cached = getCachedRowIfValid(position)
      val fontSizeSp = EditorPreferences.fontSize.coerceIn(9f, 24f)
      val monoTf = customOrJBMono(EditorPreferences.useCustomFont)
      val isMatch = position == activeMatchRowIndex

      holder.gutterTv.apply {
        textSize = (fontSizeSp - 1.5f).coerceAtLeast(8.5f)
        typeface = monoTf
        setTextColor(
            if (isMatch) DesignTokens.accent(context)
            else DesignTokens.textSecondary(context)
        )
        text = if (isContinuation) "↳" else logicalLine.toString()
      }
      holder.codeTv.apply {
        textSize = fontSizeSp
        typeface = monoTf
        if (cached != null) {
          setTextColor(DesignTokens.textPrimary(context))
          text = cached.styled
        } else {
          setTextColor(DesignTokens.textSecondary(context))
          text = "…"
          requestAsyncWindowDecode(position)
        }
      }
      holder.rowView.setBackgroundColor(
          if (isMatch) DesignTokens.accentTint(context) else Color.TRANSPARENT
      )
      holder.rowView.setOnClickListener {
        openEditDialogForRow(position, initialBlockLines = 1)
      }
    }

    override fun onViewRecycled(holder: LineHolder) {
      holder.codeTv.text = null
      holder.gutterTv.text = null
      holder.rowView.setOnClickListener(null)
      super.onViewRecycled(holder)
    }

    override fun getItemCount(): Int = indexSnapshot.totalRows
  }
}
