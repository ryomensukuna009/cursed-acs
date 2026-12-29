package com.tom.rv2ide.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.text.TextUtils
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import com.tom.rv2ide.eventbus.events.editor.ColorSchemeInvalidatedEvent
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.resources.R as ResourcesR
import com.tom.rv2ide.ui.design.CursedDialogHelper
import com.tom.rv2ide.ui.design.CursedToast
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.ui.design.MotionHelper
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.core.view.isVisible
import com.blankj.utilcode.util.SizeUtils
import com.google.android.material.button.MaterialButton
import com.tom.rv2ide.activities.editor.BaseEditorActivity
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.editor.api.IEditor
import com.tom.rv2ide.editor.databinding.LayoutCodeEditorBinding
import com.tom.rv2ide.editor.ui.EditorSearchLayout
import com.tom.rv2ide.editor.ui.IDEEditor
import com.tom.rv2ide.editor.ui.IDEEditor.Companion.createInputTypeFlags
import com.tom.rv2ide.editor.ui.cleanupCompletionTooltips
import com.tom.rv2ide.editor.ui.cleanupHoverTooltips
import com.tom.rv2ide.editor.ui.clearDiagnostics
import com.tom.rv2ide.editor.ui.initCompletionTooltips
import com.tom.rv2ide.editor.ui.initDiagnosticHandling
import com.tom.rv2ide.editor.ui.initHoverTooltips
import com.tom.rv2ide.editor.ui.updateEditorDiagnostics
import com.tom.rv2ide.editor.utils.ContentReadWrite.readContent
import com.tom.rv2ide.editor.utils.ContentReadWrite.writeTo
import com.tom.rv2ide.eventbus.events.preferences.PreferenceChangeEvent
import com.tom.rv2ide.lsp.IDELanguageClientImpl
import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.api.ILanguageServerRegistry
import com.tom.rv2ide.lsp.java.JavaLanguageServer
import com.tom.rv2ide.lsp.kotlin.KotlinLanguageServer
import com.tom.rv2ide.lsp.clang.ClangLanguageServer
import com.tom.rv2ide.lsp.models.DiagnosticResult
import com.tom.rv2ide.lsp.xml.XMLLanguageServer
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import com.tom.rv2ide.tasks.cancelIfActive
import com.tom.rv2ide.tasks.runOnUiThread
import com.tom.rv2ide.utils.customOrJBMono
import com.tom.rv2ide.artificial.completion.SuggestionView
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentIO
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.Magnifier
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory
import com.tom.rv2ide.managers.PreferenceManager

@SuppressLint("ViewConstructor")
class CodeEditorView(context: Context, file: File, selection: Range) :
    LinearLayoutCompat(context), Closeable {

  private var _binding: LayoutCodeEditorBinding? = null
  private var _searchLayout: EditorSearchLayout? = null
  private var _suggestionView: SuggestionView? = null
  private var _ghostPillView: LinearLayout? = null
  private var _ghostPreviewTv: TextView? = null
  private var _ghostCodeBox: View? = null
  private var _ghostCodeScroll: android.widget.HorizontalScrollView? = null
  private var _ghostRefreshBtn: ImageView? = null
  private var _ghostAcceptBtn: TextView? = null
  private var _ghostDismissBtn: ImageView? = null
  private var _ghostHeaderIcon: ImageView? = null
  private var _ghostHeaderTitle: TextView? = null
  private var _fastModeBanner: LinearLayout? = null
  private var _fastModeBannerLabel: TextView? = null
  private var _fastModeBannerDismissed = false
  private var _pagedStripView: LinearLayout? = null
  private var _pagedStatusTv: TextView? = null
  private var _pagedPrevBtn: TextView? = null
  private var _pagedNextBtn: TextView? = null
  private var _pagedJumpBtn: TextView? = null
  private var _pagedFindBtn: TextView? = null
  private var _pagedEditSaveBtn: TextView? = null
  private var pagedLoader: PagedLargeFileLoader? = null
  private var virtualizedHugeView: VirtualizedLargeFileView? = null
  private var editorContainerRef: FrameLayout? = null
  private var currentPageIndex: Int = 0
  private var isHugePageUnlocked: Boolean = false
  private var isLargeFileFastModeActive: Boolean = false
  private val prefManager: PreferenceManager
    get() = BaseApplication.getBaseInstance().prefManager
    
  private val codeEditorScope =
      CoroutineScope(Dispatchers.Default + CoroutineName("CodeEditorView"))

  @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
  private val readWriteContext = newSingleThreadContext("CodeEditorView")

  private val binding: LayoutCodeEditorBinding
    get() = checkNotNull(_binding) { "Binding has been destroyed" }

  private val searchLayout: EditorSearchLayout
    get() = checkNotNull(_searchLayout) { "Search layout has been destroyed" }

  val suggestionView: SuggestionView?
    get() = _suggestionView

  private var analysisJob: Job? = null
  private var reloadJob: Job? = null
  private var lspBindJob: Job? = null
  private var aiPredictionController: com.tom.rv2ide.artificial.completion.AICodePredictionController? = null

  var currentFile: File = file
    private set

  /** Get the file of this editor. */
  val file: File?
    get() = editor?.file ?: currentFile

  /** Get the [IDEEditor] instance of this editor view. */
  val editor: IDEEditor?
    get() = _binding?.editor

  /**
   * Returns whether the content of the editor has been modified.
   *
   * @see IDEEditor.isModified
   */
  val isModified: Boolean
    get() = editor?.isModified ?: false

  companion object {
    private val log = LoggerFactory.getLogger(CodeEditorView::class.java)
    private const val TIER1_SIZE_BYTES = 400L * 1024L
    private const val TIER1_LINE_THRESHOLD = 8_000
    private const val TIER1_MINIFIED_SINGLE_LINE_CHARS = 8_000
    private const val TIER1_MINIFIED_MAX_LINES = 10
    private const val VIRTUALIZED_PLAIN_SIZE_BYTES = 512L * 1024L
    private const val VIRTUALIZED_ANY_SIZE_BYTES = 1024L * 1024L
    private const val TIER2_SIZE_BYTES = 2L * 1024L * 1024L
    private val VIRTUALIZED_PLAIN_EXTS = setOf("txt", "log", "dump", "cs", "smali", "json")
  }

  fun isVirtualizedOrLargeFile(): Boolean =
      isLargeFileFastModeActive || virtualizedHugeView != null || pagedLoader != null

  private fun shouldUseVirtualizedView(targetFile: File, fileSize: Long): Boolean {
    if (fileSize >= VIRTUALIZED_ANY_SIZE_BYTES) return true
    val ext = targetFile.extension.lowercase()
    return fileSize >= VIRTUALIZED_PLAIN_SIZE_BYTES && ext in VIRTUALIZED_PLAIN_EXTS
  }

  init {
    _binding = LayoutCodeEditorBinding.inflate(LayoutInflater.from(context))

    isLargeFileFastModeActive = false
    binding.editor.file = file
    binding.editor.apply {
      isLargeFileFastMode = false
      isLineNumberEnabled = EditorPreferences.showLineNumbers
      isHighlightCurrentBlock = true
      isHighlightCurrentLine = true
      setPinLineNumber(EditorPreferences.pinLineNumbers)
      props.autoCompletionOnComposing = true
      props.deleteMultiSpaces = if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
      props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
      props.stickyScroll = EditorPreferences.stickyScrollEnabled
      isWordwrap = EditorPreferences.wordwrap
      isBlockLineEnabled = true
      isHighlightBracketPair = true
      tabWidth = EditorPreferences.tabSize
      lineSpacingMultiplier = 1.15f
      dividerWidth = SizeUtils.dp2px(2f).toFloat()
      colorScheme = SchemeAndroidIDE.newInstance(context)
      lineSeparator = LineSeparator.LF
    }

    onCustomFontPrefChanged()

    _searchLayout = EditorSearchLayout(context, binding.editor).apply {
      setOnSearchVisibilityChangeListener { isVisible ->
        val activity = context as? BaseEditorActivity ?: return@setOnSearchVisibilityChangeListener
        activity.onEditorSearchVisibilityChanged(isVisible)
      }
    }

    // Create SuggestionView programmatically
    _suggestionView = SuggestionView(context).apply {
      layoutParams = FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.WRAP_CONTENT,
        FrameLayout.LayoutParams.WRAP_CONTENT
      ).apply {
        // Position it at the top-left of the editor with some margin
        val margin = SizeUtils.dp2px(8f)
        setMargins(margin, margin, margin, margin)
      }
      elevation = SizeUtils.dp2px(8f).toFloat()
      visibility = GONE // Hidden by default
    }

    // Bottom floating AI suggestion card is permanently disabled; all AI suggestions stream directly inside IntelliSense.
    _ghostPillView = null
    _fastModeBanner = buildFastModeBanner(context)
    _pagedStripView = buildPagedStrip(context)

    orientation = VERTICAL

    removeAllViews()

    // Wrap the editor, top inline search bar, and fast-mode banner inside FrameLayout
    val editorContainer = FrameLayout(context).apply {
      layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
      addView(binding.root)
      addView(
          searchLayout,
          FrameLayout.LayoutParams(
              FrameLayout.LayoutParams.MATCH_PARENT,
              FrameLayout.LayoutParams.WRAP_CONTENT,
              Gravity.TOP
          )
      )
      _fastModeBanner?.let { addView(it) }
      _suggestionView?.let { addView(it) }
    }
    editorContainerRef = editorContainer

    addView(editorContainer)
    _pagedStripView?.let { addView(it) }

    binding.editor.onFontSizePinchChanged = { sp ->
      if (kotlin.math.abs(EditorPreferences.fontSize - sp) >= 0.25f) {
        EditorPreferences.fontSize = sp
      }
    }

    binding.editor.onGhostTextChanged = { _ ->
      runOnUiThread {
        _ghostPillView?.animate()?.cancel()
        _ghostPillView?.visibility = View.GONE
      }
    }

    binding.editor.onAiPredictionLoadingChanged = { inFlight ->
      runOnUiThread { updateBreadcrumbAiIndicator(inFlight) }
    }

    binding.editor.isSuppressingContentEvents = true
    try {
      binding.editor.setText("Loading file…")
      binding.editor.markUnmodified()
    } finally {
      binding.editor.isSuppressingContentEvents = false
    }
    _binding?.rwProgress?.isVisible = true

    readFileAndApplySelection(file, selection)

    // Setup content change listener after initialization
    setupContentChangeListener()
  }

  private fun setupContentChangeListener() {
    binding.editor.subscribeEvent(io.github.rosemoe.sora.event.ContentChangeEvent::class.java) {
        event: io.github.rosemoe.sora.event.ContentChangeEvent,
        _: Any? ->
      if (binding.editor.isSuppressingContentEvents) {
        return@subscribeEvent
      }
      val editorFile = binding.editor.file
      if (editorFile != null) {
        if (binding.editor.isModified) {
          (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)
              ?.refreshTabModifiedState(editorFile)
        }
        if (editorFile.extension == "kt") {
          startDiagnosticAnalysis(editorFile)
        }
      }
    }
  }

  /** Get the file of this editor. Throws [IllegalStateException] if no file is available. */
  fun requireFile(): File {
    return checkNotNull(file)
  }

  /**
   * Update the file of this editor. This only updates the file reference of the editor and does not
   * resets the content.
   */
  fun updateFile(file: File) {
    currentFile = file
    val editor = _binding?.editor ?: return
    editor.file = file
    postRead(file)
  }

  /** Called when the editor has been selected and is visible to the user. */
  fun onEditorSelected() {
    val ed = _binding?.editor ?: run {
      log.warn("onEditorSelected() called but no editor instance is available")
      return
    }
    ed.onEditorSelected()
    if (virtualizedHugeView == null) {
      ed.ensureSyntaxHighlightingAndTheme(this.file)
    }
    androidx.core.view.ViewCompat.requestApplyInsets(ed)
  }

  /** Begins search mode and shows the [search layout][EditorSearchLayout]. */
  @JvmOverloads
  fun beginSearch(expandReplace: Boolean = false) {
    virtualizedHugeView?.let {
      it.openFindBar()
      return
    }
    if (_binding == null || _searchLayout == null) {
      log.warn("Editor layout is null content=$binding, searchLayout=$searchLayout")
      return
    }

    searchLayout.beginSearchMode(expandReplace)
  }

  private fun updateBreadcrumbAiIndicator(inFlight: Boolean) {
    try {
      val handler = context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity ?: return
      if (inFlight && handler.getCurrentEditor() !== this) return
      val cursorPosView =
          handler.findViewById<TextView>(com.tom.rv2ide.R.id.breadcrumbCursorPos) ?: return
      val row = cursorPosView.parent as? ViewGroup ?: return
      var badge = row.findViewWithTag<TextView>("ai_pred_inflight_badge")
      if (badge == null) {
        if (!inFlight) return
        val d = context.resources.displayMetrics.density
        badge =
            TextView(context).apply {
              tag = "ai_pred_inflight_badge"
              text = "AI…"
              textSize = 11f
              typeface = DesignTokens.figtreeMedium(context) ?: Typeface.DEFAULT_BOLD
              setTextColor(DesignTokens.accent(context))
              setPadding((6 * d).toInt(), 0, (6 * d).toInt(), 0)
              gravity = Gravity.CENTER_VERTICAL
            }
        val idx = row.indexOfChild(cursorPosView)
        if (idx >= 0) {
          row.addView(badge, idx)
        } else {
          row.addView(badge)
        }
      }
      badge.setTextColor(DesignTokens.accent(context))
      badge.visibility = if (inFlight) View.VISIBLE else View.GONE
    } catch (_: Throwable) {}
  }

  private fun bindGhostPreviewContent(ghost: String) {
    val lines = ghost.replace("\r\n", "\n").split('\n')
    val previewLines = lines.take(3).joinToString("\n")
    val extraCount = (lines.size - 3).coerceAtLeast(0)
    _ghostPreviewTv?.text =
        if (extraCount > 0) "$previewLines\n+$extraCount more lines" else previewLines
    _ghostCodeScroll?.post { _ghostCodeScroll?.scrollTo(0, 0) }
    _ghostHeaderTitle?.text =
        if (lines.size > 1) "AI Suggestion (${lines.size} lines)" else "AI Suggestion"
  }

  private fun refreshGhostCardTheme() {
    _ghostPillView?.visibility = View.GONE
  }

  private fun buildGhostPill(context: Context): LinearLayout {
    val d = context.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val maxCardW = (context.resources.displayMetrics.widthPixels * 0.88f).toInt().coerceAtMost(px(360))

    lateinit var cardRoot: LinearLayout
    cardRoot = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      visibility = View.GONE
      elevation = 10f * d
      setPadding(px(12), px(10), px(12), px(10))
      layoutParams = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT,
          FrameLayout.LayoutParams.WRAP_CONTENT,
          Gravity.BOTTOM or Gravity.END
      ).apply {
        setMargins(px(12), px(12), px(14), px(64))
      }

      // Live JetBrains Mono preview block (up to 3 lines) above action buttons with horizontal scroll
      val codeBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(10), px(8), px(10), px(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
          bottomMargin = px(8)
        }
      }
      val maxCodeBoxW = (maxCardW - px(44)).coerceAtLeast(px(140))
      val codeScroll = object : android.widget.HorizontalScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
          val mode = MeasureSpec.getMode(widthMeasureSpec)
          val size = MeasureSpec.getSize(widthMeasureSpec)
          val clampedW = if (mode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(maxCodeBoxW, MeasureSpec.AT_MOST)
          } else {
            MeasureSpec.makeMeasureSpec(minOf(size, maxCodeBoxW), mode)
          }
          super.onMeasure(clampedW, heightMeasureSpec)
        }
      }.apply {
        isFillViewport = true
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(px(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
      }
      val previewTv = TextView(context).apply {
        maxLines = 4
        setHorizontallyScrolling(true)
        textSize = 11.5f
        typeface = DesignTokens.jetbrainsMonoRegular(context) ?: Typeface.MONOSPACE
        setLineSpacing(2f * d, 1.15f)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
      }
      codeScroll.addView(previewTv)
      codeBox.addView(codeScroll)
      _ghostCodeBox = codeBox
      _ghostCodeScroll = codeScroll
      _ghostPreviewTv = previewTv
      addView(codeBox)

      // Action row: Sparkles icon + label + Accept ⇥ pill + Dismiss × button
      val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
      }
      val sparkleIcon = ImageView(context).apply {
        setImageResource(ResourcesR.drawable.ic_lucide_sparkles)
        layoutParams = LinearLayout.LayoutParams(px(16), px(16)).apply {
          marginEnd = px(6)
        }
      }
      val headerTitle = TextView(context).apply {
        text = "AI Suggestion"
        textSize = 12f
        typeface = DesignTokens.figtreeMedium(context) ?: Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
          marginEnd = px(10)
        }
      }
      val acceptTv = TextView(context).apply {
        text = "Accept  ⇥"
        textSize = 12f
        typeface = DesignTokens.figtreeMedium(context) ?: Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = px(32)
        setPadding(px(14), px(6), px(14), px(6))
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
          marginEnd = px(6)
        }
        setOnClickListener { editor?.acceptGhostText() }
      }
      MotionHelper.attachPressSpring(acceptTv)

      val refreshBtn = ImageView(context).apply {
        setImageResource(ResourcesR.drawable.ic_lucide_refresh_cw)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(px(7), px(7), px(7), px(7))
        contentDescription = "Refresh AI suggestions"
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(px(32), px(32)).apply {
          marginEnd = px(6)
        }
        setOnClickListener { editor?.requestRefreshAiPredictions() }
      }
      MotionHelper.attachPressSpring(refreshBtn)

      val dismissBtn = ImageView(context).apply {
        setImageResource(ResourcesR.drawable.ic_lucide_x)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(px(7), px(7), px(7), px(7))
        contentDescription = "Dismiss suggestion"
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(px(32), px(32))
        setOnClickListener { editor?.clearGhostText() }
      }
      MotionHelper.attachPressSpring(dismissBtn)

      _ghostHeaderIcon = sparkleIcon
      _ghostHeaderTitle = headerTitle
      _ghostRefreshBtn = refreshBtn
      _ghostAcceptBtn = acceptTv
      _ghostDismissBtn = dismissBtn

      actionsRow.addView(sparkleIcon)
      actionsRow.addView(headerTitle)
      actionsRow.addView(refreshBtn)
      actionsRow.addView(acceptTv)
      actionsRow.addView(dismissBtn)
      addView(actionsRow)
    }

    _ghostPillView = cardRoot
    refreshGhostCardTheme()
    return cardRoot
  }

  private fun buildFastModeBanner(context: Context): LinearLayout {
    val d = context.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val banner = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      visibility = View.GONE
      elevation = 6f * d
      setPadding(px(12), px(6), px(8), px(6))
      background = DesignTokens.pillDrawable(
          context,
          fillColor = DesignTokens.surfaceRaised(context),
          strokeColor = DesignTokens.border(context),
          strokeDp = 1,
      )
      layoutParams = FrameLayout.LayoutParams(
          FrameLayout.LayoutParams.WRAP_CONTENT,
          FrameLayout.LayoutParams.WRAP_CONTENT,
          Gravity.TOP or Gravity.CENTER_HORIZONTAL
      ).apply {
        topMargin = px(8)
      }
    }
    val iconIv = ImageView(context).apply {
      setImageResource(ResourcesR.drawable.ic_lucide_zap)
      setColorFilter(DesignTokens.accent(context))
      layoutParams = LinearLayout.LayoutParams(px(14), px(14)).apply { marginEnd = px(6) }
    }
    val labelTv = TextView(context).apply {
      text = "Large file mode · fast scrolling"
      textSize = 11.5f
      typeface = DesignTokens.figtreeMedium(context)
      setTextColor(DesignTokens.textPrimary(context))
      maxLines = 1
    }
    val closeIv = ImageView(context).apply {
      setImageResource(ResourcesR.drawable.ic_lucide_x)
      setColorFilter(DesignTokens.textSecondary(context))
      setPadding(px(6), px(4), px(4), px(4))
      contentDescription = "Dismiss large file banner"
      isClickable = true
      isFocusable = true
      layoutParams = LinearLayout.LayoutParams(px(24), px(24)).apply { marginStart = px(6) }
      setOnClickListener {
        _fastModeBannerDismissed = true
        banner.visibility = View.GONE
      }
    }
    banner.addView(iconIv)
    banner.addView(labelTv)
    banner.addView(closeIv)
    _fastModeBannerLabel = labelTv
    return banner
  }

  private fun buildPagedStrip(context: Context): LinearLayout {
    val d = context.resources.displayMetrics.density
    fun px(v: Int) = (v * d).toInt()
    val strip = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      visibility = View.GONE
      setBackgroundColor(DesignTokens.surfaceRaised(context))
      setPadding(px(10), px(6), px(10), px(6))
      layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    }
    fun makeChipBtn(label: String, accent: Boolean = false, onClick: () -> Unit): TextView {
      return TextView(context).apply {
        text = label
        textSize = 11f
        typeface = DesignTokens.figtreeMedium(context)
        gravity = Gravity.CENTER
        setPadding(px(8), px(4), px(8), px(4))
        setTextColor(if (accent) DesignTokens.onAccent(context) else DesignTokens.textPrimary(context))
        background = DesignTokens.roundedSurface(
            context,
            fillColor = if (accent) DesignTokens.accent(context) else DesignTokens.surface(context),
            strokeColor = if (accent) DesignTokens.accent(context) else DesignTokens.border(context),
            cornerDp = 8,
            strokeDp = 1,
        )
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = px(4) }
        MotionHelper.attachPressSpring(this)
        setOnClickListener { onClick() }
      }
    }
    val statusTv = TextView(context).apply {
      text = "Part 1 / 1 · 256 KB window"
      textSize = 11f
      typeface = DesignTokens.jetbrainsMonoRegular(context)
      setTextColor(DesignTokens.textSecondary(context))
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val prevBtn = makeChipBtn("Prev") { navigatePagedChunk(currentPageIndex - 1) }
    val nextBtn = makeChipBtn("Next") { navigatePagedChunk(currentPageIndex + 1) }
    val jumpBtn = makeChipBtn("Jump %") { promptJumpToPercent() }
    val findBtn = makeChipBtn("Stream Find") { promptStreamFind() }
    val editSaveBtn = makeChipBtn("Edit Page", accent = true) { handlePagedEditOrSave() }

    _pagedStatusTv = statusTv
    _pagedPrevBtn = prevBtn
    _pagedNextBtn = nextBtn
    _pagedJumpBtn = jumpBtn
    _pagedFindBtn = findBtn
    _pagedEditSaveBtn = editSaveBtn

    strip.addView(statusTv)
    strip.addView(prevBtn)
    strip.addView(nextBtn)
    strip.addView(jumpBtn)
    strip.addView(findBtn)
    strip.addView(editSaveBtn)
    return strip
  }

  private fun refreshPagedStripState() {
    val loader = pagedLoader ?: return
    val total = loader.totalParts
    val roTag = if (isHugePageUnlocked) "Editable" else "Read-only"
    _pagedStatusTv?.text = "Part ${currentPageIndex + 1} / $total · 256 KB · $roTag"
    _pagedPrevBtn?.apply {
      val enabled = currentPageIndex > 0
      isEnabled = enabled
      alpha = if (enabled) 1f else 0.4f
    }
    _pagedNextBtn?.apply {
      val enabled = currentPageIndex < total - 1
      isEnabled = enabled
      alpha = if (enabled) 1f else 0.4f
    }
    _pagedEditSaveBtn?.text = if (isHugePageUnlocked) "Save Page Edit" else "Edit Page"
  }

  private fun navigatePagedChunk(targetPage: Int, highlightLine: Int = 0, highlightCol: Int = 0) {
    val loader = pagedLoader ?: return
    val clamped = targetPage.coerceIn(0, loader.totalParts - 1)
    if (isHugePageUnlocked && isModified) {
      CursedToast.warning(context, "Save or discard current page edit before switching pages")
      return
    }
    codeEditorScope.launch(Dispatchers.Main.immediate) {
      updateReadWriteProgress(15)
      val loaded = withContext(readWriteContext) { loader.loadPage(clamped) }
      val ideEditor = _binding?.editor ?: return@launch
      if (ideEditor.isReleased) return@launch
      withEditingDisabled {
        ideEditor.isSuppressingContentEvents = true
        try {
          ideEditor.setSelection(0, 0)
          val args = Bundle().apply { putString(IEditor.KEY_FILE, file?.absolutePath) }
          ideEditor.setText(loaded.content, args)
          markUnmodified()
          currentPageIndex = clamped
          isHugePageUnlocked = false
          val targetLine = highlightLine.coerceIn(0, (ideEditor.text.lineCount - 1).coerceAtLeast(0))
          val targetCol = highlightCol.coerceIn(0, ideEditor.text.getColumnCount(targetLine))
          ideEditor.setSelection(targetLine, targetCol)
        } finally {
          ideEditor.isSuppressingContentEvents = false
          _binding?.rwProgress?.isVisible = false
        }
      }
      ideEditor.isEditable = false
      refreshPagedStripState()
    }
  }

  private fun promptJumpToPercent() {
    val loader = pagedLoader ?: return
    val ctx = context ?: return
    var dlg: androidx.appcompat.app.AlertDialog? = null
    val shell = CursedDialogHelper.createDialogShell(ctx, 18)
    shell.addView(CursedDialogHelper.createHeader(ctx, "Jump to File %", "${loader.totalParts} windows · ${loader.fileSize / (1024 * 1024)} MB") { dlg?.dismiss() })
    val pctInput = CursedDialogHelper.createInput(ctx, "0 - 100 (%)", "").apply {
      inputType = android.text.InputType.TYPE_CLASS_NUMBER
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = CursedDialogHelper.dp(ctx, 12)
      }
    }
    shell.addView(pctInput)
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = CursedDialogHelper.dp(ctx, 12)
      }
    }
    row.addView(CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 36) { dlg?.dismiss() }.apply {
      (layoutParams as LinearLayout.LayoutParams).marginEnd = CursedDialogHelper.dp(ctx, 8)
    })
    row.addView(CursedDialogHelper.createPillButton(ctx, "Jump", CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 36) {
      val pct = pctInput.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(0, 100) ?: 0
      val targetPage = (((loader.totalParts - 1) * pct) / 100.0).toInt().coerceIn(0, loader.totalParts - 1)
      dlg?.dismiss()
      navigatePagedChunk(targetPage)
    })
    shell.addView(row)
    dlg = CursedDialogHelper.showCustomDialog(ctx, shell, 0.86f, softInputAdjustResize = true)
  }

  private fun promptStreamFind() {
    val loader = pagedLoader ?: return
    val ctx = context ?: return
    var dlg: androidx.appcompat.app.AlertDialog? = null
    val shell = CursedDialogHelper.createDialogShell(ctx, 18)
    shell.addView(CursedDialogHelper.createHeader(ctx, "Stream Find in File", "Scans disk in 256 KB windows without loading full file") { dlg?.dismiss() })
    val queryInput = CursedDialogHelper.createInput(ctx, "Search text...", "").apply {
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = CursedDialogHelper.dp(ctx, 12)
      }
    }
    shell.addView(queryInput)
    val row = LinearLayout(ctx).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.END
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = CursedDialogHelper.dp(ctx, 12)
      }
    }
    row.addView(CursedDialogHelper.createPillButton(ctx, "Cancel", CursedDialogHelper.ButtonRole.OUTLINE, heightDp = 36) { dlg?.dismiss() }.apply {
      (layoutParams as LinearLayout.LayoutParams).marginEnd = CursedDialogHelper.dp(ctx, 8)
    })
    row.addView(CursedDialogHelper.createPillButton(ctx, "Find Next", CursedDialogHelper.ButtonRole.PRIMARY, heightDp = 36) {
      val q = queryInput.text?.toString().orEmpty()
      if (q.isEmpty()) return@createPillButton
      dlg?.dismiss()
      codeEditorScope.launch(Dispatchers.Main.immediate) {
        updateReadWriteProgress(25)
        val hit = withContext(Dispatchers.IO) { loader.streamSearch(q, startPage = currentPageIndex) }
        _binding?.rwProgress?.isVisible = false
        if (hit == null) {
          CursedToast.info(ctx, "No matches found for \"$q\"")
        } else {
          navigatePagedChunk(hit.pageIndex, hit.lineInPage, hit.columnInPage)
          CursedToast.success(ctx, "Found in Part ${hit.pageIndex + 1}/${loader.totalParts} (line ${hit.lineInPage + 1})")
        }
      }
    })
    shell.addView(row)
    dlg = CursedDialogHelper.showCustomDialog(ctx, shell, 0.88f, softInputAdjustResize = true)
  }

  private fun handlePagedEditOrSave() {
    val loader = pagedLoader ?: return
    val ideEditor = _binding?.editor ?: return
    if (!isHugePageUnlocked) {
      isHugePageUnlocked = true
      ideEditor.isEditable = true
      refreshPagedStripState()
      CursedToast.info(context, "Window unlocked for editing · tap 'Save Page Edit' to patch safely")
      return
    }
    codeEditorScope.launch(Dispatchers.Main.immediate) {
      val pageText = ideEditor.text?.toString() ?: return@launch
      updateReadWriteProgress(30)
      val savedOk = withContext(readWriteContext) {
        runCatching {
          loader.savePageEdit(currentPageIndex, pageText)
          true
        }.getOrDefault(false)
      }
      _binding?.rwProgress?.isVisible = false
      if (savedOk) {
        markUnmodified()
        notifySaved()
        file?.let { f ->
          (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(f)
        }
        isHugePageUnlocked = false
        ideEditor.isEditable = false
        refreshPagedStripState()
        CursedToast.success(context, "Saved byte-range patch for Part ${currentPageIndex + 1}")
      } else {
        CursedToast.error(context, "Failed to save page edit")
      }
    }
  }

  /** Mark this files as saved. Even if it not saved. */
  fun markAsSaved() {
    editor?.markUnmodified()
    val f = this.file
    if (f != null) {
      runOnUiThread {
        (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(f)
      }
    }
  }

  /**
   * Saves the content of the editor to the editor's file.
   *
   * @return Whether the save operation was successfully completed or not. If this method returns
   *   `false`, it means that there was an error saving the file or the content of the file was not
   *   modified and hence the save operation was skipped.
   */
  suspend fun save(): Boolean {
    val file = this.file ?: return false

    if (virtualizedHugeView != null) {
      // Huge files (> 2 MB) commit edits via atomic byte-range patches directly in the viewer.
      return false
    }

    val loader = pagedLoader
    if (loader != null) {
      if (!isModified) return false
      if (!isHugePageUnlocked) {
        log.warn("Blocked full save on read-only paged huge file {}", file.name)
        return false
      }
      val pageText = _binding?.editor?.text?.toString() ?: return false
      val ok = withContext(readWriteContext) {
        runCatching {
          loader.savePageEdit(currentPageIndex, pageText)
          true
        }.getOrDefault(false)
      }
      if (ok) {
        markUnmodified()
        notifySaved()
        runOnUiThread {
          (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(file)
          refreshPagedStripState()
        }
      }
      return ok
    }

    if (!isModified && file.exists()) {
      log.info("File was not modified. Skipping save operation for file {}", file.name)
      return false
    }

    val text =
        _binding?.editor?.text
            ?: run {
              log.error(
                  "Failed to save file. Unable to retrieve the content of editor as it is null."
              )
              return false
            }

    withContext(Dispatchers.Main.immediate) {
      withEditingDisabled {
        withContext(readWriteContext) {
          text.writeTo(file, this@CodeEditorView::updateReadWriteProgress)
        }
      }

      _binding?.rwProgress?.isVisible = false
    }

    markUnmodified()
    notifySaved()
    if (file.extension in setOf("kt", "c", "cpp")) {
      startDiagnosticAnalysis(file)
    }
    runOnUiThread {
      (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(file)
    }

    return true
  }

  private fun startDiagnosticAnalysis(file: File) {
    if (isLargeFileFastModeActive) return
    analysisJob?.cancel()

    analysisJob =
        codeEditorScope.launch {
          val debounceDelay = if (file.exists() && file.length() > 512 * 1024L) 1200L else 500L
          delay(debounceDelay)

          val editor = _binding?.editor ?: return@launch
          val languageServer = editor.languageServer

          if (
              languageServer is KotlinLanguageServer &&
                  (file.extension == "kt")
          ) {
            try {
              val result = languageServer.analyze(file.toPath())

              if (result != DiagnosticResult.NO_UPDATE) {
                withContext(Dispatchers.Main) {
                  editor.updateEditorDiagnostics(result.diagnostics)
                }
              }
            } catch (e: Exception) {
              log.error("Failed to analyze file for diagnostics", e)
            }
          }
          
          // Clang lsp
          if (
              languageServer is ClangLanguageServer &&
                  (file.extension == "cpp" || file.extension == "c")
          ) {
            try {
              val result = languageServer.analyze(file.toPath())

              if (result != DiagnosticResult.NO_UPDATE) {
                withContext(Dispatchers.Main) {
                  editor.updateEditorDiagnostics(result.diagnostics)
                }
              }
            } catch (e: Exception) {
              log.error("Failed to analyze file for diagnostics", e)
            }
          }
          
          
        }
  }

  private fun updateReadWriteProgress(progress: Int) {
    val binding = this.binding
    runOnUiThread {
      if (binding.rwProgress.isVisible && (progress < 0 || progress >= 100)) {
        binding.rwProgress.isVisible = false
        return@runOnUiThread
      }

      if (!binding.rwProgress.isVisible) {
        binding.rwProgress.isVisible = true
      }

      binding.rwProgress.progress = progress
    }
  }

  private inline fun <R : Any?> withEditingDisabled(action: () -> R): R {
    return try {
      _binding?.editor?.isEditable = false
      action()
    } finally {
      _binding?.editor?.isEditable = (pagedLoader == null || isHugePageUnlocked)
    }
  }

  private fun scanPrefixIsMinified(file: File, fileSize: Long): Boolean {
    if (fileSize <= 0L || !file.isFile) return false
    val maxScanBytes = 64 * 1024
    val buf = ByteArray(minOf(fileSize, maxScanBytes.toLong()).toInt().coerceAtLeast(0))
    if (buf.isEmpty()) return false
    return runCatching {
      file.inputStream().use { inp ->
        var total = 0
        while (total < buf.size) {
          val n = inp.read(buf, total, buf.size - total)
          if (n <= 0) break
          total += n
        }
        var curLineChars = 0
        var maxLineChars = 0
        var lineCount = 1
        for (i in 0 until total) {
          val b = buf[i].toInt() and 0xFF
          if (b == 0x0A) {
            if (curLineChars > maxLineChars) maxLineChars = curLineChars
            curLineChars = 0
            lineCount++
            if (lineCount > TIER1_MINIFIED_MAX_LINES) {
              // Normal multi-line code file: never engage Light Mode just because 1-5 lines hold base64 literals
              return@runCatching false
            }
          } else if ((b and 0xC0) != 0x80) {
            curLineChars++
          }
        }
        if (curLineChars > maxLineChars) maxLineChars = curLineChars
        lineCount <= TIER1_MINIFIED_MAX_LINES && maxLineChars >= TIER1_MINIFIED_SINGLE_LINE_CHARS
      }
    }.getOrDefault(false)
  }

  private fun isTrueMinifiedContent(content: Content): Boolean {
    val lines = content.lineCount
    if (lines <= 0 || lines > TIER1_MINIFIED_MAX_LINES) return false
    for (i in 0 until lines) {
      if (content.getColumnCount(i) >= TIER1_MINIFIED_SINGLE_LINE_CHARS) return true
    }
    return false
  }

  private fun readFileAndApplySelection(file: File, selection: Range) {
    codeEditorScope.launch(Dispatchers.Main.immediate) {
      updateReadWriteProgress(0)

      val (fileExists, fileSize, isHuge) =
          withContext(readWriteContext) {
            val ex = file.exists() && file.isFile
            val sz = if (ex) file.length() else 0L
            Triple(ex, sz, ex && shouldUseVirtualizedView(file, sz))
          }
      if (!fileExists) {
        _binding?.editor?.apply {
          isSuppressingContentEvents = true
          try {
            setText("")
            markUnmodified()
          } finally {
            isSuppressingContentEvents = false
          }
        }
        _binding?.rwProgress?.isVisible = false
        return@launch
      }
      if (isHuge) {
        pagedLoader = null
        _pagedStripView?.visibility = View.GONE
        isLargeFileFastModeActive = true
        _binding?.editor?.apply {
          isSuppressingContentEvents = true
          try {
            setText("")
            markUnmodified()
          } finally {
            isSuppressingContentEvents = false
          }
          engageLargeFileFastMode()
          visibility = View.GONE
        }
        (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.let { handler ->
          handler.breadcrumbCoordinator?.attachEditor(null)
          handler.stickyScrollCoordinator?.attachEditor(null)
        }
        val container = editorContainerRef
        if (container != null) {
          virtualizedHugeView?.close()
          virtualizedHugeView?.let { container.removeView(it) }
          val vView =
              VirtualizedLargeFileView(
                  context = context,
                  file = file,
                  scope = codeEditorScope,
                  onProgressChanged = { pct ->
                    runOnUiThread {
                      updateReadWriteProgress(pct)
                      if (pct >= 100) _binding?.rwProgress?.isVisible = false
                    }
                  },
                  onSavedOnDisk = { savedFile ->
                    markUnmodified()
                    notifySaved()
                    runOnUiThread {
                      (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)
                          ?.refreshTabModifiedState(savedFile)
                    }
                  },
              )
          virtualizedHugeView = vView
          container.addView(
              vView,
              0,
              FrameLayout.LayoutParams(
                  FrameLayout.LayoutParams.MATCH_PARENT,
                  FrameLayout.LayoutParams.MATCH_PARENT,
              ),
          )
          _fastModeBanner?.bringToFront()
          if (!_fastModeBannerDismissed) {
            _fastModeBannerLabel?.text = "Virtualized viewer · tap any line to edit"
            _fastModeBanner?.visibility = View.VISIBLE
          }
          selection.validate()
          vView.loadInitial(selection.start.line)
          return@launch
        }
      }

      virtualizedHugeView?.let { prev ->
        prev.close()
        editorContainerRef?.removeView(prev)
        virtualizedHugeView = null
      }
      _binding?.editor?.visibility = View.VISIBLE
      pagedLoader = null
      _pagedStripView?.visibility = View.GONE
      withEditingDisabled {
        val (content, minifiedPrefix) =
            withContext(readWriteContext) {
              selection.validate()
              val isMiniPrefix = scanPrefixIsMinified(file, fileSize)
              val loadedContent =
                  try {
                    file.inputStream().use { stream -> ContentIO.createFrom(stream) }
                  } catch (_: Throwable) {
                    runCatching { file.readContent(this@CodeEditorView::updateReadWriteProgress) }
                        .getOrElse { Content("") }
                  }
              loadedContent to isMiniPrefix
            }

        val engageFast =
            fileSize >= TIER1_SIZE_BYTES ||
                minifiedPrefix ||
                content.lineCount >= TIER1_LINE_THRESHOLD ||
                isTrueMinifiedContent(content)
        isLargeFileFastModeActive = engageFast
        _binding?.editor?.isLargeFileFastMode = engageFast
        if (engageFast) {
          _binding?.editor?.engageLargeFileFastMode()
          if (!_fastModeBannerDismissed) {
            _fastModeBannerLabel?.text =
                if (minifiedPrefix || isTrueMinifiedContent(content)) {
                  "Light mode · minified lines"
                } else {
                  "Large file mode · fast scrolling"
                }
            _fastModeBanner?.visibility = View.VISIBLE
          }
        } else {
          _binding?.editor?.apply {
            isHighlightCurrentBlock = true
            isBlockLineEnabled = true
            isHighlightBracketPair = true
            props.stickyScroll = EditorPreferences.stickyScrollEnabled
            isWordwrap = EditorPreferences.wordwrap
          }
        }
        initializeContent(content, file, selection)
        _binding?.rwProgress?.isVisible = false
      }
    }
  }

  /**
   * Reloads the buffer content from disk on the main thread, preserving the user's cursor position.
   * Serializes overlapping reload requests and avoids re-creating native TreeSitter analyzers mid-parse.
   */
  fun reloadContentFromDisk(preserveCursor: Boolean = true) {
    val f = this.file ?: return
    if (!f.exists() || !f.isFile) return
    virtualizedHugeView?.let {
      it.reloadIndex()
      return
    }
    if (pagedLoader != null) {
      navigatePagedChunk(currentPageIndex)
      return
    }
    val currentEditor = _binding?.editor ?: return
    if (currentEditor.isReleased) return

    reloadJob?.cancel()
    reloadJob =
        codeEditorScope.launch(Dispatchers.Main.immediate) {
          val ideEditor = _binding?.editor ?: return@launch
          if (ideEditor.isReleased) return@launch
          val currentCursor = if (preserveCursor) ideEditor.cursor else null
          val currentLine = currentCursor?.leftLine ?: 0
          val currentColumn = currentCursor?.leftColumn ?: 0

          val content =
              withContext(readWriteContext) {
                try {
                  f.readContent(this@CodeEditorView::updateReadWriteProgress)
                } catch (e: Throwable) {
                  log.error("Failed to read updated content from disk for {}", f.name, e)
                  null
                }
              } ?: return@launch

          if (_binding == null || ideEditor.isReleased) return@launch

          withEditingDisabled {
            ideEditor.isSuppressingContentEvents = true
            try {
              val existingText = try { ideEditor.text?.toString() } catch (_: Throwable) { null }
              if (existingText != content.toString()) {
                // Clamp selection to (0, 0) before replacing text so Sora never indexes stale lines
                try {
                  ideEditor.setSelection(0, 0)
                } catch (_: Throwable) {}
                val args = Bundle().apply { putString(IEditor.KEY_FILE, f.absolutePath) }
                ideEditor.setText(content, args)
              }
              markUnmodified()
              ideEditor.file = f

              // Only run full language setup if language wasn't initialized yet; avoid destroying/recreating
              // active native TreeSitterLanguage/AnalyzeManager while Sora re-parses the updated Content.
              if (ideEditor.editorLanguage == null) {
                postRead(f)
              } else {
                if (f.extension == "kt") {
                  startDiagnosticAnalysis(f)
                }
                (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.let { handler ->
                  handler.breadcrumbCoordinator?.updateBreadcrumbs()
                  handler.stickyScrollCoordinator?.updateStickyHeader()
                }
              }
              (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(f)

              if (preserveCursor) {
                try {
                  val textObj = ideEditor.text
                  val totalLines = textObj.lineCount
                  if (totalLines > 0) {
                    val targetLine = currentLine.coerceIn(0, totalLines - 1)
                    val lineLength = textObj.getColumnCount(targetLine)
                    val targetCol = currentColumn.coerceIn(0, lineLength)
                    ideEditor.setSelection(targetLine, targetCol)
                  }
                } catch (_: Throwable) {}
              }
            } catch (t: Throwable) {
              log.error("Failed to reload editor buffer from disk for {}", f.name, t)
            } finally {
              ideEditor.isSuppressingContentEvents = false
              _binding?.rwProgress?.isVisible = false
            }
          }
        }
  }

  private fun initializeContent(content: Content, file: File, selection: Range) {
    val ideEditor = binding.editor
    ideEditor.postInLifecycle {
      val args = Bundle().apply { putString(IEditor.KEY_FILE, file.absolutePath) }

      ideEditor.isSuppressingContentEvents = true
      try {
        ideEditor.setText(content, args)
        markUnmodified()
      } finally {
        ideEditor.isSuppressingContentEvents = false
      }
      postRead(file)

      ideEditor.validateRange(selection)
      ideEditor.setSelection(selection)

      configureEditorIfNeeded()
    }
  }

  private fun postRead(file: File) {
    binding.editor.file = file

    if (isLargeFileFastModeActive) {
      binding.editor.engageLargeFileFastMode()
      aiPredictionController?.detach()
      aiPredictionController = null
      (context as? BaseEditorActivity?)?.refreshSymbolInput()
      (context as? Activity?)?.invalidateOptionsMenu()
      return
    }

    binding.editor.setupLanguage(file)
    if (EditorPreferences.enableIntelliSense) {
      bindLanguageServerAsync(file)
    } else {
      binding.editor.setIntelliSenseEnabled(false)
    }

    if (IDELanguageClientImpl.isInitialized()) {
      binding.editor.setLanguageClient(IDELanguageClientImpl.getInstance())
    }

    if (file.extension == "kt") {
      binding.editor.initDiagnosticHandling()
      startDiagnosticAnalysis(file)
    }
    binding.editor.initCompletionTooltips()
    binding.editor.initHoverTooltips()

    if (aiPredictionController == null) {
      aiPredictionController =
          com.tom.rv2ide.artificial.completion.AICodePredictionController(
              context,
              binding.editor,
              codeEditorScope,
          ).also { it.attach() }
    }

    (context as? BaseEditorActivity?)?.refreshSymbolInput()
    (context as? Activity?)?.invalidateOptionsMenu()
    (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.let { handler: com.tom.rv2ide.activities.editor.EditorHandlerActivity ->
      handler.breadcrumbCoordinator?.updateBreadcrumbs()
      handler.stickyScrollCoordinator?.updateStickyHeader()
    }
  }

  private fun bindLanguageServerAsync(file: File) {
    lspBindJob?.cancel()
    if (!file.isFile || isLargeFileFastModeActive || !EditorPreferences.enableIntelliSense) {
      return
    }
    lspBindJob =
        com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.ensureLanguageServerForFileAsync(
            context = context,
            file = file,
            skipHeavyAnalysis = isLargeFileFastModeActive,
        ) { server ->
          val editorView = _binding?.editor ?: return@ensureLanguageServerForFileAsync
          if (currentFile == file &&
              !isLargeFileFastModeActive &&
              EditorPreferences.enableIntelliSense) {
            editorView.setLanguageServer(server)
            if (IDELanguageClientImpl.isInitialized()) {
              editorView.setLanguageClient(IDELanguageClientImpl.getInstance())
            }
          }
        }
  }

  private fun createLanguageServer(file: File): ILanguageServer? {
    if (!file.isFile || !EditorPreferences.enableIntelliSense) {
      return null
    }
    return com.tom.rv2ide.lifecycle.ToolchainLifecycleManager.ensureLanguageServerForFile(
        context = context,
        file = file,
        skipHeavyAnalysis = isLargeFileFastModeActive,
    )
  }

  private fun configureEditorIfNeeded() {
    onCustomFontPrefChanged()
    onFontSizePrefChanged()
    onFontLigaturesPrefChanged()
    onPrintingFlagsPrefChanged()
    onInputTypePrefChanged()
    onWordwrapPrefChanged()
    onMagnifierPrefChanged()
    onUseIcuPrefChanged()
    onDeleteEmptyLinesPrefChanged()
    onDeleteTabsPrefChanged()
    onStickyScrollEnabeldPrefChanged()
    onPinLineNumbersPrefChanged()
    onShowLineNumbersPrefChanged()
  }

  private fun onMagnifierPrefChanged() {
    binding.editor.getComponent(Magnifier::class.java).isEnabled = EditorPreferences.useMagnifier
  }

  private fun onWordwrapPrefChanged() {
    val enabled = EditorPreferences.wordwrap && !isLargeFileFastModeActive
    binding.editor.isWordwrap = enabled
  }

  private fun onInputTypePrefChanged() {
      binding.editor.inputType = createInputTypeFlags()
  }

  private fun onPrintingFlagsPrefChanged() {
    var flags = 0
    if (EditorPreferences.drawLeadingWs) {
      flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_LEADING
    }
    if (EditorPreferences.drawTrailingWs) {
      flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING
    }
    if (EditorPreferences.drawInnerWs) {
      flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_INNER
    }
    if (EditorPreferences.drawEmptyLineWs) {
      flags = flags or CodeEditor.FLAG_DRAW_WHITESPACE_FOR_EMPTY_LINE
    }
    if (EditorPreferences.drawLineBreak) {
      flags = flags or CodeEditor.FLAG_DRAW_LINE_SEPARATOR
    }
    binding.editor.nonPrintablePaintingFlags = flags
  }

  private fun onFontLigaturesPrefChanged() {
    val enabled = EditorPreferences.fontLigatures
    binding.editor.isLigatureEnabled = enabled
  }

  private fun onFontSizePrefChanged() {
    var textSize = EditorPreferences.fontSize
    if (textSize < 6 || textSize > 32) {
      textSize = 14f
    }
    binding.editor.setTextSize(textSize)
    virtualizedHugeView?.refreshTheme()
  }

  private fun onUseIcuPrefChanged() {
    binding.editor.props.useICULibToSelectWords = EditorPreferences.useIcu
  }

  private fun onCustomFontPrefChanged() {
    val state = EditorPreferences.useCustomFont
    val typeface = customOrJBMono(state)
    binding.editor.typefaceText = typeface
    binding.editor.typefaceLineNumber = typeface
    virtualizedHugeView?.refreshTheme()
  }

  private fun onDeleteEmptyLinesPrefChanged() {
    binding.editor.props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
  }

  private fun onDeleteTabsPrefChanged() {
    binding.editor.props.deleteMultiSpaces = if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
  }

  private fun onStickyScrollEnabeldPrefChanged() {
    binding.editor.props.stickyScroll = EditorPreferences.stickyScrollEnabled && !isLargeFileFastModeActive
  }

  private fun onPinLineNumbersPrefChanged() {
    binding.editor.setPinLineNumber(EditorPreferences.pinLineNumbers)
  }

  private fun onShowLineNumbersPrefChanged() {
    binding.editor.isLineNumberEnabled = EditorPreferences.showLineNumbers
  }

  private fun onEnableIntelliSensePrefChanged() {
    val enabled = EditorPreferences.enableIntelliSense
    val active = enabled && !isLargeFileFastModeActive
    binding.editor.setIntelliSenseEnabled(active)
    if (!active) {
      lspBindJob?.cancel()
      lspBindJob = null
      return
    }
    bindLanguageServerAsync(currentFile)
    aiPredictionController?.refreshNow()
  }

  internal fun markUnmodified() {
    binding.editor.markUnmodified()
  }

  internal fun markModified() {
    binding.editor.markModified()
  }

  @Subscribe(threadMode = ThreadMode.MAIN)
  @Suppress("unused")
  fun onPreferenceChanged(event: PreferenceChangeEvent) {
    if (_binding == null) {
      return
    }

    BaseApplication.getBaseInstance().prefManager
    when (event.key) {
      EditorPreferences.FONT_SIZE -> onFontSizePrefChanged()
      EditorPreferences.FONT_LIGATURES -> onFontLigaturesPrefChanged()

      EditorPreferences.FLAG_LINE_BREAK,
      EditorPreferences.FLAG_WS_INNER,
      EditorPreferences.FLAG_WS_EMPTY_LINE,
      EditorPreferences.FLAG_WS_LEADING,
      EditorPreferences.FLAG_WS_TRAILING -> onPrintingFlagsPrefChanged()
      EditorPreferences.KEYBOARD_SUGGESTIONS -> onInputTypePrefChanged()
    
      EditorPreferences.FLAG_PASSWORD -> onInputTypePrefChanged()
      EditorPreferences.WORD_WRAP -> onWordwrapPrefChanged()
      EditorPreferences.USE_MAGNIFER -> onMagnifierPrefChanged()
      EditorPreferences.USE_ICU -> onUseIcuPrefChanged()
      EditorPreferences.USE_CUSTOM_FONT -> onCustomFontPrefChanged()
      EditorPreferences.DELETE_EMPTY_LINES -> onDeleteEmptyLinesPrefChanged()
      EditorPreferences.DELETE_TABS_ON_BACKSPACE -> onDeleteTabsPrefChanged()
      EditorPreferences.STICKY_SCROLL_ENABLED -> onStickyScrollEnabeldPrefChanged()
      EditorPreferences.PIN_LINE_NUMBERS -> onPinLineNumbersPrefChanged()
      EditorPreferences.SHOW_LINE_NUMBERS -> onShowLineNumbersPrefChanged()
      EditorPreferences.ENABLE_INTELLISENSE -> onEnableIntelliSensePrefChanged()
      GeneralPreferences.UI_MODE,
      GeneralPreferences.SELECTED_THEME -> applyThemeScheme()
    }
  }

  @Subscribe(threadMode = ThreadMode.MAIN)
  @Suppress("unused")
  fun onColorSchemeInvalidated(event: ColorSchemeInvalidatedEvent) {
    applyThemeScheme()
  }

  fun applyThemeScheme() {
    virtualizedHugeView?.refreshTheme()
    val ideEditor = _binding?.editor ?: return
    if (ideEditor.isReleased) return
    ideEditor.colorScheme = SchemeAndroidIDE.newInstance(context)
    ideEditor.ensureSyntaxHighlightingAndTheme(this.file)
    ideEditor.refreshThemeVisuals()
    refreshGhostCardTheme()
  }

  internal fun notifySavedOnly() {
    notifySaved()
  }

  private fun notifySaved() {
    binding.editor.dispatchDocumentSaveEvent()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (!EventBus.getDefault().isRegistered(this)) {
      EventBus.getDefault().register(this)
    }
  }

  override fun onDetachedFromWindow() {
    super.onDetachedFromWindow()
    EventBus.getDefault().unregister(this)
  }

  override fun close() {
    lspBindJob?.cancel()
    lspBindJob = null
    reloadJob?.cancel()
    analysisJob?.cancel()
    aiPredictionController?.detach()
    aiPredictionController = null
    updateBreadcrumbAiIndicator(false)
    virtualizedHugeView?.close()
    virtualizedHugeView = null
    codeEditorScope.cancelIfActive("Cancellation was requested")
    _binding?.editor?.apply {
      clearDiagnostics()
      cleanupCompletionTooltips()
      cleanupHoverTooltips()
      notifyClose()
      release()
    }

    readWriteContext.use {}
  }
}

/**
 * Disk-backed chunked loader for multi-MB files (> 2 MB) using [FileChannel].
 * Reads fixed 256 KB windows aligned to valid UTF-8 character boundaries and nearest newlines
 * so lines and multibyte characters never split, keeping memory flat and open times under ~50ms.
 */
class PagedLargeFileLoader(
    private val file: File,
    val chunkSizeBytes: Int = DEFAULT_CHUNK_BYTES,
) {
  companion object {
    const val DEFAULT_CHUNK_BYTES = 256 * 1024
    private const val NEWLINE_SCAN_WINDOW = 16 * 1024
  }

  data class LoadedPage(
      val pageIndex: Int,
      val startByte: Long,
      val endByte: Long,
      val content: Content,
  )

  data class StreamSearchHit(
      val pageIndex: Int,
      val lineInPage: Int,
      val columnInPage: Int,
  )

  var fileSize: Long = file.length()
    private set

  val totalParts: Int
    get() = ((fileSize + chunkSizeBytes - 1L) / chunkSizeBytes).toInt().coerceAtLeast(1)

  private val pageBoundaries = HashMap<Int, LongRange>()

  private fun alignUtf8Boundary(channel: FileChannel, rawOffset: Long): Long {
    if (rawOffset <= 0L) return 0L
    if (rawOffset >= fileSize) return fileSize
    var pos = rawOffset
    val one = ByteBuffer.allocate(1)
    var steps = 0
    while (pos > 0L && steps < 3) {
      one.clear()
      channel.position(pos)
      if (channel.read(one) <= 0) break
      val b = one.get(0).toInt() and 0xFF
      if ((b and 0xC0) != 0x80) break
      pos--
      steps++
    }
    return pos
  }

  private fun snapToNearestNewline(channel: FileChannel, approxOffset: Long, preferBackward: Boolean): Long {
    val utf8Pos = alignUtf8Boundary(channel, approxOffset)
    if (utf8Pos <= 0L || utf8Pos >= fileSize) return utf8Pos

    val scanStart = (utf8Pos - NEWLINE_SCAN_WINDOW).coerceAtLeast(0L)
    val scanEnd = (utf8Pos + NEWLINE_SCAN_WINDOW).coerceAtMost(fileSize)
    val len = (scanEnd - scanStart).toInt()
    if (len <= 0) return utf8Pos

    val buf = ByteBuffer.allocate(len)
    channel.position(scanStart)
    while (buf.hasRemaining()) {
      if (channel.read(buf) <= 0) break
    }
    val bytes = buf.array()
    val mid = (utf8Pos - scanStart).toInt().coerceIn(0, bytes.size)

    if (preferBackward) {
      for (i in (mid - 1) downTo 0) {
        if (bytes[i] == '\n'.code.toByte()) return scanStart + i + 1L
      }
      for (i in mid until bytes.size) {
        if (bytes[i] == '\n'.code.toByte()) return scanStart + i + 1L
      }
    } else {
      for (i in mid until bytes.size) {
        if (bytes[i] == '\n'.code.toByte()) return scanStart + i + 1L
      }
      for (i in (mid - 1) downTo 0) {
        if (bytes[i] == '\n'.code.toByte()) return scanStart + i + 1L
      }
    }
    return utf8Pos
  }

  @Synchronized
  private fun resolvePageRange(channel: FileChannel, pageIndex: Int): LongRange {
    val idx = pageIndex.coerceIn(0, totalParts - 1)
    pageBoundaries[idx]?.let { return it }

    val startByte =
        if (idx == 0) {
          0L
        } else {
          pageBoundaries[idx - 1]?.last?.plus(1L)
              ?: snapToNearestNewline(channel, idx.toLong() * chunkSizeBytes, preferBackward = true)
        }

    val rawEnd = ((idx + 1L) * chunkSizeBytes).coerceAtMost(fileSize)
    val endByte =
        if (idx >= totalParts - 1 || rawEnd >= fileSize) {
          fileSize
        } else {
          snapToNearestNewline(channel, rawEnd, preferBackward = false).coerceAtLeast(startByte)
        }

    val range = startByte until endByte
    pageBoundaries[idx] = range
    return range
  }

  fun loadPage(pageIndex: Int): LoadedPage {
    fileSize = file.length()
    RandomAccessFile(file, "r").use { raf ->
      val channel = raf.channel
      val range = resolvePageRange(channel, pageIndex)
      val start = range.first
      val end = (range.last + 1L).coerceAtMost(fileSize)
      val byteLen = (end - start).toInt().coerceAtLeast(0)
      val bytes = ByteArray(byteLen)
      if (byteLen > 0) {
        val buf = ByteBuffer.wrap(bytes)
        channel.position(start)
        while (buf.hasRemaining()) {
          if (channel.read(buf) <= 0) break
        }
      }
      val text = String(bytes, Charsets.UTF_8)
      val content = Content(text)
      return LoadedPage(pageIndex.coerceIn(0, totalParts - 1), start, end, content)
    }
  }

  fun streamSearch(query: String, startPage: Int = 0, ignoreCase: Boolean = true): StreamSearchHit? {
    if (query.isEmpty()) return null
    val total = totalParts
    RandomAccessFile(file, "r").use { raf ->
      val channel = raf.channel
      for (step in 0 until total) {
        val pageIdx = (startPage + step) % total
        val range = resolvePageRange(channel, pageIdx)
        val start = range.first
        val end = (range.last + 1L).coerceAtMost(fileSize)
        val byteLen = (end - start).toInt().coerceAtLeast(0)
        if (byteLen <= 0) continue
        val bytes = ByteArray(byteLen)
        val buf = ByteBuffer.wrap(bytes)
        channel.position(start)
        while (buf.hasRemaining()) {
          if (channel.read(buf) <= 0) break
        }
        val chunkStr = String(bytes, Charsets.UTF_8)
        val hitIdx = chunkStr.indexOf(query, ignoreCase = ignoreCase)
        if (hitIdx >= 0) {
          var line = 0
          var lastNl = -1
          for (i in 0 until hitIdx) {
            if (chunkStr[i] == '\n') {
              line++
              lastNl = i
            }
          }
          val col = hitIdx - lastNl - 1
          return StreamSearchHit(pageIdx, line, col)
        }
      }
    }
    return null
  }

  @Synchronized
  fun savePageEdit(pageIndex: Int, newPageText: String) {
    val replacement = newPageText.toByteArray(Charsets.UTF_8)
    fileSize = file.length()
    val range =
        RandomAccessFile(file, "r").use { raf ->
          resolvePageRange(raf.channel, pageIndex)
        }
    val oldStart = range.first
    val oldEnd = (range.last + 1L).coerceAtMost(fileSize)
    val oldLen = (oldEnd - oldStart).toInt()

    if (replacement.size == oldLen) {
      RandomAccessFile(file, "rw").use { raf ->
        val ch = raf.channel
        ch.position(oldStart)
        val buf = ByteBuffer.wrap(replacement)
        while (buf.hasRemaining()) ch.write(buf)
        ch.force(true)
      }
    } else {
      val tmpFile = File(file.parentFile, "${file.name}.cursed_patch.tmp")
      val copyBuf = ByteArray(128 * 1024)
      RandomAccessFile(file, "r").use { src ->
        tmpFile.outputStream().use { out ->
          // 1. Copy prefix [0, oldStart)
          var remPrefix = oldStart
          src.seek(0L)
          while (remPrefix > 0L) {
            val toRead = minOf(remPrefix, copyBuf.size.toLong()).toInt()
            val n = src.read(copyBuf, 0, toRead)
            if (n <= 0) break
            out.write(copyBuf, 0, n)
            remPrefix -= n
          }
          // 2. Write replacement chunk
          out.write(replacement)
          // 3. Copy suffix [oldEnd, fileSize)
          src.seek(oldEnd)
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

    fileSize = file.length()
    pageBoundaries.keys.filter { it >= pageIndex }.forEach { pageBoundaries.remove(it) }
  }
}