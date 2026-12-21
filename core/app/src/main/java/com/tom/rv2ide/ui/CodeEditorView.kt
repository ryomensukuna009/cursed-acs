package com.tom.rv2ide.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.FrameLayout
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.core.view.isVisible
import com.blankj.utilcode.util.SizeUtils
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
import io.github.rosemoe.sora.text.LineSeparator
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.Magnifier
import java.io.Closeable
import java.io.File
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
import android.graphics.Typeface

@SuppressLint("ViewConstructor")
class CodeEditorView(context: Context, file: File, selection: Range) :
    LinearLayoutCompat(context), Closeable {

  private var _binding: LayoutCodeEditorBinding? = null
  private var _searchLayout: EditorSearchLayout? = null
  private var _suggestionView: SuggestionView? = null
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
  }

  init {
    _binding = LayoutCodeEditorBinding.inflate(LayoutInflater.from(context))

    val isHeavyFile = file.exists() && file.length() > 512 * 1024L
    binding.editor.file = file
    binding.editor.apply {
      isHighlightCurrentBlock = !isHeavyFile
      isHighlightCurrentLine = true
      setPinLineNumber(EditorPreferences.pinLineNumbers)
      props.autoCompletionOnComposing = true
      props.deleteMultiSpaces = if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
      props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
      props.stickyScroll = EditorPreferences.stickyScrollEnabled && !isHeavyFile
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

    orientation = VERTICAL

    removeAllViews()
    
    // Wrap the editor in a FrameLayout so we can overlay the suggestion view
    val editorContainer = FrameLayout(context).apply {
      layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
      addView(binding.root)
      _suggestionView?.let { addView(it) }
    }
    
    addView(editorContainer)
    addView(searchLayout, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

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
      if (editorFile != null && (editorFile.extension == "kt")) {
        startDiagnosticAnalysis(editorFile)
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
    _binding?.editor?.onEditorSelected()
        ?: run { log.warn("onEditorSelected() called but no editor instance is available") }
  }

  /** Begins search mode and shows the [search layout][EditorSearchLayout]. */
  fun beginSearch() {
    if (_binding == null || _searchLayout == null) {
      log.warn("Editor layout is null content=$binding, searchLayout=$searchLayout")
      return
    }

    searchLayout.beginSearchMode()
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
    runOnUiThread {
      (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.refreshTabModifiedState(file)
    }

    return true
  }

  private fun startDiagnosticAnalysis(file: File) {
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
      _binding?.editor?.isEditable = true
    }
  }

  private fun readFileAndApplySelection(file: File, selection: Range) {
    codeEditorScope.launch(Dispatchers.Main.immediate) {
      updateReadWriteProgress(0)

      withEditingDisabled {
        val content =
            withContext(readWriteContext) {
              selection.validate()
              file.readContent(this@CodeEditorView::updateReadWriteProgress)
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
    binding.editor.setupLanguage(file)
    binding.editor.setLanguageServer(createLanguageServer(file))

    if (IDELanguageClientImpl.isInitialized()) {
      binding.editor.setLanguageClient(IDELanguageClientImpl.getInstance())
    }

    binding.editor.file = file

    if (file.extension == "kt") {
      binding.editor.initDiagnosticHandling()
      startDiagnosticAnalysis(file)
    }
    binding.editor.initCompletionTooltips()
    binding.editor.initHoverTooltips()

    (context as? BaseEditorActivity?)?.refreshSymbolInput()
    (context as? Activity?)?.invalidateOptionsMenu()
    (context as? com.tom.rv2ide.activities.editor.EditorHandlerActivity)?.let { handler: com.tom.rv2ide.activities.editor.EditorHandlerActivity ->
      handler.breadcrumbCoordinator?.updateBreadcrumbs()
      handler.stickyScrollCoordinator?.updateStickyHeader()
    }
  }

  private fun createLanguageServer(file: File): ILanguageServer? {
    if (!file.isFile) {
      return null
    }

    val serverID: String =
        when (file.extension) {
          "java" -> JavaLanguageServer.SERVER_ID
          "xml" -> XMLLanguageServer.SERVER_ID
          "kt" -> KotlinLanguageServer.SERVER_ID
          "cpp", "c" -> ClangLanguageServer.SERVER_ID
          else -> return null
        }
    return ILanguageServerRegistry.getDefault().getServer(serverID)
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
  }

  private fun onMagnifierPrefChanged() {
    binding.editor.getComponent(Magnifier::class.java).isEnabled = EditorPreferences.useMagnifier
  }

  private fun onWordwrapPrefChanged() {
    val enabled = EditorPreferences.wordwrap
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
  }

  private fun onUseIcuPrefChanged() {
    binding.editor.props.useICULibToSelectWords = EditorPreferences.useIcu
  }

  private fun onCustomFontPrefChanged() {
    val state = EditorPreferences.useCustomFont
    val typeface = customOrJBMono(state)
    binding.editor.typefaceText = typeface
    binding.editor.typefaceLineNumber = typeface
  }

  private fun onDeleteEmptyLinesPrefChanged() {
    binding.editor.props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
  }

  private fun onDeleteTabsPrefChanged() {
    binding.editor.props.deleteMultiSpaces = if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
  }

  private fun onStickyScrollEnabeldPrefChanged() {
    binding.editor.props.stickyScroll = EditorPreferences.stickyScrollEnabled
  }

  private fun onPinLineNumbersPrefChanged() {
    binding.editor.setPinLineNumber(EditorPreferences.pinLineNumbers)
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
    }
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
    reloadJob?.cancel()
    analysisJob?.cancel()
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