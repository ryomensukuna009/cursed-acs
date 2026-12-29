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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import com.blankj.utilcode.util.FileUtils
import com.blankj.utilcode.util.SizeUtils
import com.tom.rv2ide.editor.R.string
import com.tom.rv2ide.ui.design.DesignTokens
import com.tom.rv2ide.editor.adapters.CompletionListAdapter
import com.tom.rv2ide.editor.api.IEditor
import com.tom.rv2ide.editor.api.ILspEditor
import com.tom.rv2ide.editor.language.IDELanguage
import com.tom.rv2ide.editor.language.groovy.GroovyLanguage
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguageProvider
import com.tom.rv2ide.editor.schemes.IDEColorScheme
import com.tom.rv2ide.editor.schemes.IDEColorSchemeProvider
import com.tom.rv2ide.editor.snippets.AbstractSnippetVariableResolver
import com.tom.rv2ide.editor.snippets.FileVariableResolver
import com.tom.rv2ide.editor.snippets.WorkspaceVariableResolver
import com.tom.rv2ide.eventbus.events.editor.ChangeType
import com.tom.rv2ide.eventbus.events.editor.ColorSchemeInvalidatedEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentChangeEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentCloseEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentOpenEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentSaveEvent
import com.tom.rv2ide.eventbus.events.editor.DocumentSelectedEvent
import com.tom.rv2ide.flashbar.Flashbar
import com.tom.rv2ide.lsp.api.ILanguageClient
import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.java.utils.CancelChecker
import com.tom.rv2ide.lsp.models.Command
import com.tom.rv2ide.lsp.models.DefinitionParams
import com.tom.rv2ide.lsp.models.DefinitionResult
import com.tom.rv2ide.lsp.models.ExpandSelectionParams
import com.tom.rv2ide.lsp.models.ReferenceParams
import com.tom.rv2ide.lsp.models.ReferenceResult
import com.tom.rv2ide.lsp.models.ShowDocumentParams
import com.tom.rv2ide.lsp.models.SignatureHelp
import com.tom.rv2ide.lsp.models.SignatureHelpParams
import com.tom.rv2ide.models.Position
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.preferences.internal.EditorPreferences
import com.tom.rv2ide.progress.ICancelChecker
import com.tom.rv2ide.syntax.colorschemes.DynamicColorScheme
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import com.tom.rv2ide.tasks.JobCancelChecker
import com.tom.rv2ide.tasks.cancelIfActive
import com.tom.rv2ide.tasks.launchAsyncWithProgress
import com.tom.rv2ide.utils.DocumentUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashInfo
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import io.github.rosemoe.sora.widget.IDEEditorSearcher
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import io.github.rosemoe.sora.widget.component.EditorBuiltinComponent
import io.github.rosemoe.sora.widget.component.EditorTextActionWindow
import java.io.File
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import org.slf4j.LoggerFactory

/**
 * [CodeEditor] implementation for the IDE.
 *
 * @author Akash Yadav
 */
open class IDEEditor
@JvmOverloads
constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
    defStyleRes: Int = 0,
    private val editorFeatures: EditorFeatures = EditorFeatures(),
) : CodeEditor(context, attrs, defStyleAttr, defStyleRes), IEditor by editorFeatures, ILspEditor {

  @Suppress("PropertyName") internal var _file: File? = null

  private var _actionsMenu: EditorActionsMenu? = null
  private var _signatureHelpWindow: SignatureHelpWindow? = null
  private var _diagnosticWindow: DiagnosticWindow? = null
  private var fileVersion = 0
  internal var isModified = false

  private val selectionChangeHandler = Handler(Looper.getMainLooper())
  private var selectionChangeRunner: Runnable? = Runnable {
    val languageClient = languageClient ?: return@Runnable
    val cursor = this.cursor ?: return@Runnable

    if (cursor.isSelected || _signatureHelpWindow?.isShowing == true) {
      return@Runnable
    }

    diagnosticWindow.showDiagnostic(
        languageClient.getDiagnosticAt(file, cursor.leftLine, cursor.leftColumn)
    )

    // Simple hover tooltip: request hover from server and show as a transient flashbar
    val server = languageServer ?: return@Runnable
    val f = file ?: return@Runnable
    val pos = cursorLSPPosition
    editorScope.launch(Dispatchers.Default) {
      val content =
          safeGet("hover request") {
            val params = DefinitionParams(f.toPath(), pos, JobCancelChecker())
            server.hover(params)
          }
      content ?: return@launch
      val text = content.value
      if (text.isNullOrBlank()) return@launch
      withContext(Dispatchers.Main) {
        // Show brief tooltip using Flashbar
        com.tom.rv2ide.utils.dismissFlashbar()
        (context as? android.app.Activity)?.flashInfo(text)
      }
    }
  }

  /**
   * The [CoroutineScope] for the editor.
   *
   * All the jobs in this scope are cancelled when the editor is released.
   */
  val editorScope = CoroutineScope(Dispatchers.Default + CoroutineName("IDEEditor"))

  protected val eventDispatcher = EditorEventDispatcher()

  private var setupTsLanguageJob: Job? = null
  private var sigHelpCancelChecker: ICancelChecker? = null

  /** Active inline AI prediction ghost text at the cursor. */
  private var _ghostText: String? = null
  private var _ghostAnchorLine: Int = -1
  private var _ghostAnchorCol: Int = -1
  private var _aiSuggestions: List<String> = emptyList()
  var onGhostTextChanged: ((String?) -> Unit)? = null
  var onRefreshAiPredictionsRequested: (() -> Unit)? = null
  @Volatile
  var isLargeFileFastMode: Boolean = false
  @Volatile
  var isAiPredictionInFlight: Boolean = false
    private set
  var onAiPredictionLoadingChanged: ((Boolean) -> Unit)? = null

  /** Track folded block start lines for gutter markers & visual folding summary. */
  private val foldedStartLines = HashSet<Int>()
  private var lastTextSizePxSnapshot: Float = -1f
  var onFontSizePinchChanged: ((Float) -> Unit)? = null

  private var ghostTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var ghostHintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var ghostBlockBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private var ghostBlockStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = SizeUtils.dp2px(1f).toFloat()
  }
  private var foldMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.FILL_AND_STROKE
    strokeWidth = SizeUtils.dp2px(1.2f).toFloat()
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private var foldPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
  private var foldPillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var foldLineScrimPaint = Paint().apply { style = Paint.Style.FILL }
  private val tmpRectF = RectF()
  private var lastPaintThemeDark: Boolean? = null

  private fun refreshThemeOverlayPaints(force: Boolean = false) {
    val dark = DesignTokens.isDarkTheme(context)
    if (!force && lastPaintThemeDark == dark) return
    lastPaintThemeDark = dark
    val accent = DesignTokens.accent(context)
    val surfaceRaised = DesignTokens.surfaceRaised(context)
    val secondary = DesignTokens.textSecondary(context)
    val bg = DesignTokens.bg(context)

    ghostTextPaint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(accent, if (dark) 225 else 210)
    ghostHintPaint.color = accent
    ghostBlockBgPaint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(surfaceRaised, 240)
    ghostBlockStrokePaint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 145)
    foldMarkerPaint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(secondary, 195)
    foldPillBgPaint.color = surfaceRaised
    foldPillTextPaint.color = accent
    foldLineScrimPaint.color = androidx.core.graphics.ColorUtils.setAlphaComponent(bg, if (dark) 140 else 175)
  }

  /** Suppresses ContentChangeEvent side effects (markModified / LSP dispatch) during disk reloads. */
  @Volatile
  var isSuppressingContentEvents: Boolean = false

  var languageServer: ILanguageServer? = null
    private set

  var languageClient: ILanguageClient? = null
    private set

  /** Whether the cursor position change animation is enabled for the editor. */
  var isEnsurePosAnimEnabled = true

  /** The text searcher for the editor. */
  lateinit var searcher: IDEEditorSearcher

  /** The signature help window for the editor. */
  val signatureHelpWindow: SignatureHelpWindow
    get() {
      return _signatureHelpWindow ?: SignatureHelpWindow(this).also { _signatureHelpWindow = it }
    }

  /** The diagnostic window for the editor. */
  val diagnosticWindow: DiagnosticWindow
    get() {
      return _diagnosticWindow ?: DiagnosticWindow(this).also { _diagnosticWindow = it }
    }

  companion object {

    private const val SELECTION_CHANGE_DELAY = 500L

    internal val log = LoggerFactory.getLogger(IDEEditor::class.java)

    /** Create input type flags for the editor. */
    fun createInputTypeFlags(): Int {
      if (EditorPreferences.keyboardSuggestions) {
        return EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE
      } else {
        var flags =
            EditorInfo.TYPE_CLASS_TEXT or
                EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE or
                EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        if (EditorPreferences.visiblePasswordFlag) {
          flags = flags or EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        return flags
      }
    }
    
  }

  init {
    run {
      editorFeatures.editor = this
      eventDispatcher.editor = this
      eventDispatcher.init(editorScope)
      initEditor()
    }
  }

  /** Set the file for this editor. */
  fun setFile(file: File?) {
    if (isReleased) {
      return
    }

    this._file = file
    file?.also { dispatchDocumentOpenEvent() }
  }

  override fun setLanguageServer(server: ILanguageServer?) {
    if (isReleased) {
      return
    }
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { setLanguageServer(server) }
      return
    }
    this.languageServer = server
    server?.also {
      this.languageClient = it.client
      snippetController.apply {
        fileVariableResolver = FileVariableResolver(this@IDEEditor)
        workspaceVariableResolver = WorkspaceVariableResolver()
      }
    }
  }

  override fun setLanguageClient(client: ILanguageClient?) {
    if (isReleased) {
      return
    }
    this.languageClient = client
  }

  override fun executeCommand(command: Command?) {
    if (isReleased) {
      return
    }
    if (command == null) {
      log.warn("Cannot execute command in editor. Command is null.")
      return
    }

    log.info(String.format("Executing command '%s' for completion item.", command.title))
    when (command.command) {
      Command.TRIGGER_COMPLETION -> {
        if (EditorPreferences.enableIntelliSense) {
          val completion = getComponent(EditorAutoCompletion::class.java)
          completion.requireCompletion()
        }
      }

      Command.TRIGGER_PARAMETER_HINTS -> signatureHelp()
      Command.FORMAT_CODE -> formatCodeAsync()
    }
  }

  override fun signatureHelp() {
    if (isReleased) {
      return
    }
    val file = this.file ?: return
    val languageServer = this.languageServer
    val client = this.languageClient
    val pos = cursorLSPPosition
    val cur = cursor
    val cursorLine = cur?.leftLine ?: 0
    val cursorCol = cur?.leftColumn ?: 0
    val docText = text
    if (docText != null &&
        com.tom.rv2ide.editor.language.utils.LocalSignatureFallback.isFunctionDeclarationContext(
            docText,
            cursorLine,
            cursorCol,
            file.extension.lowercase(),
        )) {
      post {
        if (!isReleased && _signatureHelpWindow?.isShowing == true) {
          _signatureHelpWindow?.dismiss()
        }
      }
      return
    }

    sigHelpCancelChecker?.also { it.cancel() }

    val cancelChecker = JobCancelChecker().also { this.sigHelpCancelChecker = it }

    editorScope
        .launch(Dispatchers.Default) {
          cancelChecker.job = coroutineContext[Job]

          val lspHelp =
              if (languageServer != null && client != null) {
                safeGet("signature help request") {
                  val params =
                      SignatureHelpParams(
                          file = file.toPath(),
                          position = pos,
                          content = text,
                          cancelChecker = cancelChecker,
                      )
                  languageServer.signatureHelp(params)
                }
              } else {
                null
              }

          val finalHelp =
              if (lspHelp != null && lspHelp.signatures.isNotEmpty()) {
                lspHelp
              } else {
                com.tom.rv2ide.editor.language.utils.LocalSignatureFallback.resolve(
                    file,
                    text,
                    cursorLine,
                    cursorCol,
                )
              }

          withContext(Dispatchers.Main) { showSignatureHelp(finalHelp) }
        }
        .logError("signature help request")
  }

  override fun showSignatureHelp(help: SignatureHelp?) {
    if (isReleased) {
      return
    }
    signatureHelpWindow.setupAndDisplay(help)
  }

  override fun findDefinition() {
    if (isReleased) {
      return
    }
    val languageServer = this.languageServer ?: return
    val file = file ?: return

    launchCancellableAsyncWithProgress(string.msg_finding_definition) { _, cancelChecker ->
          val result =
              safeGet("definition request") {
                val params = DefinitionParams(file.toPath(), cursorLSPPosition, cancelChecker)
                languageServer.findDefinition(params)
              }

          onFindDefinitionResult(result)
        }
        ?.logError("definition request")
  }

  override fun findReferences() {
    if (isReleased) {
      return
    }
    val languageServer = this.languageServer ?: return
    val file = file ?: return

    launchCancellableAsyncWithProgress(string.msg_finding_references) { _, cancelChecker ->
          val result =
              safeGet("references request") {
                val params = ReferenceParams(file.toPath(), cursorLSPPosition, true, cancelChecker)
                languageServer.findReferences(params)
              }

          onFindReferencesResult(result)
        }
        ?.logError("references request")
  }

  override fun expandSelection() {
    if (isReleased) {
      return
    }
    val languageServer = this.languageServer ?: return
    val file = file ?: return

    launchCancellableAsyncWithProgress(string.please_wait) { _, _ ->
          val initialRange = cursorLSPRange
          val result =
              safeGet("expand selection request") {
                val params = ExpandSelectionParams(file.toPath(), initialRange)
                languageServer.expandSelection(params)
              } ?: initialRange

          withContext(Dispatchers.Main) { setSelection(result) }
        }
        ?.logError("expand selection request")
  }

  override fun ensureWindowsDismissed() {
    if (_diagnosticWindow?.isShowing == true) {
      _diagnosticWindow?.dismiss()
    }

    if (_signatureHelpWindow?.isShowing == true) {
      _signatureHelpWindow?.dismiss()
    }

    if (_actionsMenu?.isShowing == true) {
      _actionsMenu?.dismiss()
    }
  }

  // not overridable!
  final override fun <T : EditorBuiltinComponent?> replaceComponent(
      clazz: Class<T>,
      replacement: T & Any,
  ) {
    super.replaceComponent(clazz, replacement)
  }

  // not overridable
  final override fun <T : EditorBuiltinComponent?> getComponent(clazz: Class<T>): T & Any {
    return super.getComponent(clazz)
  }

  override fun release() {
    ensureWindowsDismissed()

    if (isReleased) {
      return
    }

    super.release()

    snippetController.apply {
      (fileVariableResolver as? AbstractSnippetVariableResolver?)?.close()
      (workspaceVariableResolver as? AbstractSnippetVariableResolver?)?.close()

      fileVariableResolver = null
      workspaceVariableResolver = null
    }

    _actionsMenu?.destroy()

    _actionsMenu = null
    _signatureHelpWindow = null
    _diagnosticWindow = null

    languageServer = null
    languageClient = null

    _file = null
    fileVersion = 0
    markUnmodified()

    editorFeatures.editor = null
    eventDispatcher.editor = null

    eventDispatcher.destroy()

    selectionChangeRunner?.also { selectionChangeHandler.removeCallbacks(it) }
    selectionChangeRunner = null

    setupTsLanguageJob?.cancel("Editor is releasing resources.")

    if (editorScope.isActive) {
      editorScope.cancelIfActive("Editor is releasing resources.")
    }
    
    try {
      if (EventBus.getDefault().isRegistered(this)) {
        EventBus.getDefault().unregister(this)
      }
    } catch (e: Exception) {
      log.debug("EventBus unregister failed", e)
    }
  }

  override fun getSearcher(): EditorSearcher {
    return this.searcher
  }

  override fun getExtraArguments(): Bundle {
    return super.getExtraArguments().apply { putString(IEditor.KEY_FILE, file?.absolutePath) }
  }

  override fun ensurePositionVisible(line: Int, column: Int, noAnimation: Boolean) {
    super.ensurePositionVisible(line, column, !isEnsurePosAnimEnabled || noAnimation)
  }

  override fun getTabWidth(): Int {
    return EditorPreferences.tabSize
  }

  override fun beginSearchMode() {
    throw UnsupportedOperationException(
        "Search ActionMode is not supported. Use CodeEditorView.beginSearch() instead."
    )
  }

  override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
    super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
    if (!gainFocus) {
      ensureWindowsDismissed()
    }
  }

  /** Analyze the opened file and publish the diagnostics result. */
  open fun analyze() {
    if (isReleased) {
      return
    }
    if (editorLanguage !is IDELanguage) {
      return
    }

    val languageServer = languageServer ?: return
    val file = file ?: return

    editorScope
        .launch {
          val result = safeGet("LSP file analysis") { languageServer.analyze(file.toPath()) }
          languageClient?.publishDiagnostics(result)
        }
        .logError("LSP file analysis")
  }

  /** Mark this editor as NOT modified. */
  open fun markUnmodified() {
    this.isModified = false
  }

  /** Mark this editor as modified. */
  open fun markModified() {
    this.isModified = true
  }

  /** Notify the language server that the file in this editor is about to be closed. */
  open fun notifyClose() {
    if (isReleased) {
      return
    }
    file
        ?: run {
          log.info("Cannot notify language server. File is null.")
          return
        }

    dispatchDocumentCloseEvent()

    _actionsMenu?.unsubscribeEvents()
    selectionChangeRunner?.also { selectionChangeHandler.removeCallbacks(it) }

    selectionChangeRunner = null

    ensureWindowsDismissed()
  }

  /** Called when this editor is selected and visible to the user. */
  open fun onEditorSelected() {
    if (isReleased) {
      return
    }

    file ?: return
    dispatchDocumentSelectedEvent()
  }

  /** Dispatches the [DocumentSaveEvent] for this editor. */
  open fun dispatchDocumentSaveEvent() {
    markUnmodified()
    if (isReleased) {
      return
    }
    if (file == null) {
      return
    }
    eventDispatcher.dispatch(DocumentSaveEvent(file!!.toPath()))
  }

  /**
   * Called when the color scheme has been invalidated. This usually happens when the user reloads
   * the color schemes.
   */
  @Suppress("unused")
  @Subscribe(threadMode = ThreadMode.MAIN_ORDERED)
  open fun onColorSchemeInvalidated(event: ColorSchemeInvalidatedEvent?) {
    val file = file ?: return
    setupLanguage(file)
  }

  /**
   * Setup the editor language for the given [file].
   *
   * This applies a proper [Language] and the color scheme to the editor.
   */
  open fun engageLargeFileFastMode() {
    isLargeFileFastMode = true
    setupTsLanguageJob?.cancel()
    setupTsLanguageJob = null
    isWordwrap = false
    props.stickyScroll = false
    props.autoCompletionOnComposing = false
    isHighlightCurrentBlock = false
    isBlockLineEnabled = false
    isHighlightBracketPair = false
    foldedStartLines.clear()
    clearGhostText()
    setIntelliSenseEnabled(false)
    val fallbackLang = file?.let {
      com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.forFileIfSupported(it)
    } ?: EmptyLanguage()
    if (colorScheme == null) {
      colorScheme = SchemeAndroidIDE.newInstance(context)
    }
    setEditorLanguage(fallbackLang)
    setLanguageServer(null)
    runCatching { editorLanguage?.analyzeManager?.rerun() }
    invalidate()
  }

  open fun ensureSyntaxHighlightingAndTheme(targetFile: File? = file) {
    if (isReleased) return
    if (colorScheme == null) {
      colorScheme = SchemeAndroidIDE.newInstance(context)
    }
    val f = targetFile ?: file
    if (f != null) {
      val cur = editorLanguage
      val needsAttach =
          cur == null ||
              (cur is EmptyLanguage &&
                  com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.isSupportedCodeFile(f))
      if (needsAttach) {
        setupLanguage(f)
      }
    }
    runCatching { editorLanguage?.analyzeManager?.rerun() }
    invalidate()
    postInvalidate()
  }

  open fun setupLanguage(file: File?) {
    if (isReleased) {
      return
    }
    if (file == null) {
      return
    }
    if (isLargeFileFastMode) {
      setupTsLanguageJob?.cancel()
      setupTsLanguageJob = null
      editorScope.launch(Dispatchers.Main.immediate) {
        if (!isReleased) {
          if (colorScheme == null) {
            colorScheme = SchemeAndroidIDE.newInstance(context)
          }
          val fallbackLang =
              com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.forFileIfSupported(file)
                  ?: EmptyLanguage()
          setEditorLanguage(fallbackLang)
          runCatching { editorLanguage?.analyzeManager?.rerun() }
          invalidate()
        }
      }
      return
    }

    createLanguage(file) { language ->
      if (isReleased) {
        return@createLanguage
      }
      val resolved =
          language
              ?: com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.forFileIfSupported(file)
              ?: EmptyLanguage()
      val extension = file.extension
      if (resolved is TreeSitterLanguage) {
        IDEColorSchemeProvider.readSchemeAsync(
            context = context,
            coroutineScope = editorScope,
            type = extension,
            callbackContext = Dispatchers.Main.immediate,
        ) { scheme ->
          if (!isReleased) {
            applyTreeSitterLang(resolved, extension, scheme)
          }
        }
      } else {
        editorScope.launch(Dispatchers.Main.immediate) {
          if (!isReleased) {
            val activeScheme =
                try {
                  colorScheme as? SchemeAndroidIDE ?: SchemeAndroidIDE.newInstance(context)
                } catch (_: Throwable) {
                  SchemeAndroidIDE.newInstance(context)
                }
            if (activeScheme is DynamicColorScheme) {
              activeScheme.apply(context)
            }
            colorScheme = activeScheme
            setEditorLanguage(resolved)
            runCatching { editorLanguage?.analyzeManager?.rerun() }
            invalidate()
          }
        }
      }
    }
  }

  /**
   * Applies the given [TreeSitterLanguage] and the [color scheme][scheme] for the given
   * [file type][type].
   */
  open fun applyTreeSitterLang(
      language: TreeSitterLanguage,
      type: String,
      scheme: SchemeAndroidIDE?,
  ) {
    applyTreeSitterLangInternal(language, type, scheme)
  }

  private fun applyTreeSitterLangInternal(
      language: TreeSitterLanguage,
      type: String,
      scheme: SchemeAndroidIDE?,
  ) {
    if (isReleased) {
      return
    }
    var finalScheme =
        if (scheme != null) {
          scheme
        } else {
          log.error("Failed to read current color scheme")
          SchemeAndroidIDE.newInstance(context)
        }

    if (finalScheme is IDEColorScheme) {
      language.setupWith(finalScheme)

      if (finalScheme.getLanguageScheme(type) == null) {
        log.warn("Color scheme does not support file type '{}'", type)
        finalScheme = SchemeAndroidIDE.newInstance(context)
        language.setupWith(finalScheme)
      }
    } else {
      language.setupWith(finalScheme)
    }

    if (finalScheme is DynamicColorScheme) {
      finalScheme.apply(context)
    }

    colorScheme = finalScheme!!
    setEditorLanguage(language)
    runCatching { editorLanguage?.analyzeManager?.rerun() }
    invalidate()
  }

  private inline fun createLanguage(file: File, crossinline callback: (Language?) -> Unit) {

    // 1 -> If the given File object does not represent a file, return emtpy language
    if (!file.isFile) {
      return callback(EmptyLanguage())
    }

    // 2 -> In case a TreeSitterLanguage has been registered for this file type,
    //      Initialize the TreeSitterLanguage asynchronously and then invoke the callback
    if (TreeSitterLanguageProvider.hasTsLanguage(file)) {

      // Cancel any previous in-flight language setup to avoid concurrent native TreeSitter races
      setupTsLanguageJob?.cancel()
      // lazily create TS languages as they need to read files from assets
      setupTsLanguageJob =
          editorScope
              .launch {
                val lang =
                    try {
                      TreeSitterLanguageProvider.forFile(file, context)
                    } catch (e: Throwable) {
                      log.warn("TreeSitter init failed for {}, using FastRegex fallback", file.name, e)
                      null
                    }
                        ?: com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.forFileIfSupported(file)
                withContext(Dispatchers.Main.immediate) {
                  if (!isReleased) {
                    callback(lang)
                  }
                }
              }
              .also { job ->
                job.invokeOnCompletion { err ->
                  if (err != null) {
                    log.error("Failed to setup tree sitter language for file: {}", file, err)
                  }

                  setupTsLanguageJob = null
                }
              }

      return
    }

    // 3 -> Check if we have ANTLR4 lexer-based languages for this file,
    //      return the language if we do, otherwise return an empty language
    val ext = FileUtils.getFileExtension(file).lowercase()
    val fileNameLower = file.name.lowercase()
    val lang =
        when {
          ext == "gradle" -> GroovyLanguage()
          fileNameLower == "android.mk" ||
              fileNameLower == "application.mk" ||
              fileNameLower == "cmakelists.txt" ||
              ext == "mk" ||
              ext == "cmake" ->
              com.tom.rv2ide.editor.language.treesitter.NdkBuildLanguage(file.name)
          ext == "js" ||
              ext == "jsx" ||
              ext == "mjs" ||
              ext == "cjs" ||
              ext == "ts" ||
              ext == "tsx" ->
              com.tom.rv2ide.editor.language.treesitter.JsTsLanguage()
          else ->
              com.tom.rv2ide.editor.language.FastRegexSyntaxLanguage.forFileIfSupported(file)
                  ?: EmptyLanguage()
        }

    callback(lang)
  }

  /** Initialize the editor. */
  protected open fun initEditor() {

    lineNumberMarginLeft = SizeUtils.dp2px(2f).toFloat()

    isHighlightCurrentBlock = true
    isHighlightCurrentLine = true
    isBlockLineEnabled = true
    blockLineWidth = SizeUtils.dp2px(1f).toFloat().coerceAtLeast(1f)
    isHighlightBracketPair = true
    isScalable = true
    val minSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8f, resources.displayMetrics)
    val maxSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 30f, resources.displayMetrics)
    setScaleTextSizes(minSizePx, maxSizePx)
    setPinLineNumber(EditorPreferences.pinLineNumbers)
    tabWidth = EditorPreferences.tabSize
    lineSpacingMultiplier = 1.15f
    props.deleteMultiSpaces = if (EditorPreferences.deleteTabsOnBackspace) -1 else 1
    props.deleteEmptyLineFast = EditorPreferences.deleteEmptyLines
    props.stickyScroll = EditorPreferences.stickyScrollEnabled
    props.autoCompletionOnComposing = true
    props.autoIndent = true
    props.symbolPairAutoCompletion = true
    props.boldMatchingDelimiters = true
    props.drawSideBlockLine = true
    props.fastScrollSensitivity = 1.6f
    applyProScrollbars()

    _actionsMenu = EditorActionsMenu(this).also { it.init() }

    markUnmodified()

    searcher = IDEEditorSearcher(this)
    colorScheme = SchemeAndroidIDE.newInstance(context)
    inputType = createInputTypeFlags()
    val backgroundColor = getSystemBackgroundColor()
    setBackgroundColor(backgroundColor)
    
    val window = EditorCompletionWindow(this)
    window.setAdapter(CompletionListAdapter())
    window.isEnabled = EditorPreferences.enableIntelliSense
    replaceComponent(EditorAutoCompletion::class.java, window)

    getComponent(EditorTextActionWindow::class.java).isEnabled = false

    val backspaceCompletionRunnable = Runnable {
      if (isReleased ||
          !isEditable ||
          isLargeFileFastMode ||
          !EditorPreferences.enableIntelliSense ||
          cursor.isSelected) {
        return@Runnable
      }
      val curLine = cursor.leftLine
      val curCol = cursor.leftColumn
      if (curLine < 0 || curLine >= text.lineCount) return@Runnable
      val lineText = text.getLine(curLine)
      val safeCol = curCol.coerceIn(0, lineText.length)
      val charBefore = if (safeCol > 0) lineText[safeCol - 1] else '\u0000'
      val charAfter = if (safeCol < lineText.length) lineText[safeCol] else '\u0000'
      val prefix = lineText.subSequence(0, safeCol).toString()
      val touchesIdentifierOrMember =
          Character.isJavaIdentifierPart(charBefore) ||
              Character.isJavaIdentifierPart(charAfter) ||
              prefix.endsWith(".") ||
              prefix.endsWith("::") ||
              prefix.endsWith("->")
      if (touchesIdentifierOrMember) {
        getComponent(EditorAutoCompletion::class.java).requireCompletion()
      }
    }

    subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
      if (isReleased || isSuppressingContentEvents) {
        return@subscribeEvent
      }

      if (_ghostText != null) {
        clearGhostText()
      }

      checkForSmartDedent(event)
      markModified()
      if (foldedStartLines.isNotEmpty() && event.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) {
        foldedStartLines.clear()
      }

      removeCallbacks(backspaceCompletionRunnable)

      if (!isLargeFileFastMode &&
          EditorPreferences.enableIntelliSense &&
          event.action == ContentChangeEvent.ACTION_DELETE) {
        val deletedLen = event.changedText?.length ?: 0
        if (deletedLen in 1..12 && isEditable && !cursor.isSelected) {
          val lineNum = event.changeStart.line
          val col = event.changeStart.column
          if (lineNum in 0 until text.lineCount) {
            val lineText = text.getLine(lineNum)
            val safeCol = col.coerceIn(0, lineText.length)
            val charBefore = if (safeCol > 0) lineText[safeCol - 1] else '\u0000'
            val charAfter = if (safeCol < lineText.length) lineText[safeCol] else '\u0000'
            val linePrefix = lineText.subSequence(0, safeCol).toString()
            if (Character.isJavaIdentifierPart(charBefore) ||
                Character.isJavaIdentifierPart(charAfter) ||
                linePrefix.endsWith(".") ||
                linePrefix.endsWith("::") ||
                linePrefix.endsWith("->")) {
              postDelayed(backspaceCompletionRunnable, 120L)
            }
          }
        }
      }

      if (!isLargeFileFastMode &&
          EditorPreferences.enableIntelliSense &&
          event.action == ContentChangeEvent.ACTION_INSERT) {
        val inserted = event.changedText?.toString().orEmpty()
        if (inserted.length in 1..2 &&
            (inserted == "." || inserted == ">" || inserted == ":" || inserted == "#" ||
             inserted == "<" || inserted == "@" || inserted == "\"" || inserted == "\"\"")
        ) {
          val lineNum = event.changeEnd.line
          val col = event.changeEnd.column
          val lineText = text.getLine(lineNum)
          val linePrefix = lineText.subSequence(0, col.coerceAtMost(lineText.length)).toString()
          val lang = editorLanguage
          val shouldTrigger =
              when (lang) {
                is com.tom.rv2ide.editor.language.treesitter.CppLang,
                is com.tom.rv2ide.editor.language.treesitter.NdkBuildLanguage ->
                    linePrefix.endsWith(".") ||
                        linePrefix.endsWith("->") ||
                        linePrefix.endsWith("::") ||
                        linePrefix.trimStart().startsWith("#")
                is com.tom.rv2ide.editor.language.treesitter.KotlinLanguage ->
                    linePrefix.endsWith(".") || linePrefix.endsWith("::")
                is com.tom.rv2ide.editor.language.treesitter.JavaLanguage,
                is com.tom.rv2ide.editor.language.groovy.GroovyLanguage,
                is com.tom.rv2ide.editor.language.treesitter.JsTsLanguage ->
                    linePrefix.endsWith(".")
                is com.tom.rv2ide.editor.language.treesitter.XMLLanguage ->
                    linePrefix.endsWith("<") ||
                        linePrefix.endsWith("@") ||
                        linePrefix.endsWith("android:") ||
                        linePrefix.endsWith("app:") ||
                        linePrefix.endsWith("tools:")
                is com.tom.rv2ide.editor.language.treesitter.JsonLanguage ->
                    inserted.startsWith("\"")
                else -> false
              }
          if (shouldTrigger) {
            post {
              if (!isReleased) {
                getComponent(EditorAutoCompletion::class.java).requireCompletion()
              }
            }
          }
        }
      }

      file ?: return@subscribeEvent

      editorScope.launch {
        dispatchDocumentChangeEvent(event)
        checkForSignatureHelp(event)
      }
    }

    subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
      if (isReleased) {
        return@subscribeEvent
      }

      if (_diagnosticWindow?.isShowing == true) {
        _diagnosticWindow?.dismiss()
      }

      if (_ghostText != null) {
        val c = cursor
        if (c == null || c.isSelected || c.leftLine != _ghostAnchorLine || c.leftColumn != _ghostAnchorCol) {
          clearGhostText()
        }
      }

      selectionChangeRunner?.also {
        selectionChangeHandler.removeCallbacks(it)
        selectionChangeHandler.postDelayed(it, SELECTION_CHANGE_DELAY)
      }
    }

    EventBus.getDefault().register(this)
  }

  private fun isSystemInDarkMode(): Boolean {
      val nightModeFlags = context.resources.configuration.uiMode and 
              android.content.res.Configuration.UI_MODE_NIGHT_MASK
      return nightModeFlags == android.content.res.Configuration.UI_MODE_NIGHT_YES
  }
  
  private fun getSystemBackgroundColor(): Int {
      val typedValue = android.util.TypedValue()
      val theme = context.theme
      
      // Try to get the background color from Material3 attributes
      return when {
          // Material 3 background
          theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, typedValue, true) -> {
              typedValue.data
          }
          // Fallback to Material 2 background
          theme.resolveAttribute(com.google.android.material.R.attr.backgroundColor, typedValue, true) -> {
              typedValue.data
          }
          // Android system background
          theme.resolveAttribute(android.R.attr.colorBackground, typedValue, true) -> {
              typedValue.data
          }
          // Ultimate fallback
          else -> {
              if (isSystemInDarkMode()) 0xFF1E1E1E.toInt() else 0xFFFFFFFF.toInt()
          }
      }
  }

  private inline fun launchCancellableAsyncWithProgress(
      @StringRes message: Int,
      crossinline action:
          suspend CoroutineScope.(flashbar: Flashbar, cancelChecker: ICancelChecker) -> Unit,
  ): Job? {
    if (isReleased) {
      return null
    }

    return editorScope.launchAsyncWithProgress(
        configureFlashbar = { builder, cancelChecker ->
          configureFlashbar(builder, message, cancelChecker)
        },
        action = action,
    )
  }

  protected open suspend fun onFindDefinitionResult(
      result: DefinitionResult?,
  ) =
      withContext(Dispatchers.Main) {
        if (isReleased) {
          return@withContext
        }

        val languageClient =
            languageClient
                ?: run {
                  log.error("No language client found to handle the definitions result")
                  return@withContext
                }

        if (result == null) {
          log.error("Invalid definitions result from language server (null)")
          flashError(string.msg_no_definition)
          return@withContext
        }

        val locations = result.locations
        if (locations.isEmpty()) {
          log.error("No definitions found")
          flashError(string.msg_no_definition)
          return@withContext
        }

        if (locations.size != 1) {
          languageClient.showLocations(locations)
          return@withContext
        }

        val (file1, range) = locations[0]
        if (DocumentUtils.isSameFile(file1, file!!.toPath())) {
          setSelection(range)
          return@withContext
        }

        languageClient.showDocument(ShowDocumentParams(file1, range))
      }

  protected open suspend fun onFindReferencesResult(result: ReferenceResult?) =
      withContext(Dispatchers.Main) {
        if (isReleased) {
          return@withContext
        }

        val languageClient =
            languageClient
                ?: run {
                  log.error("No language client found to handle the references result")
                  return@withContext
                }

        if (result == null) {
          log.error("Invalid references result from language server (null)")
          flashError(string.msg_no_references)
          return@withContext
        }

        val locations = result.locations
        if (locations.isEmpty()) {
          log.error("No references found")
          flashError(string.msg_no_references)
          return@withContext
        }

        if (result.locations.size == 1) {
          val (file, range) = result.locations[0]

          if (DocumentUtils.isSameFile(file, getFile()!!.toPath())) {
            setSelection(range)
            return@withContext
          }
        }

        languageClient.showLocations(result.locations)
      }

  protected open fun dispatchDocumentOpenEvent() {
    if (isReleased) {
      return
    }

    val file = this.file ?: return

    this.fileVersion = 0

    val openEvent = DocumentOpenEvent(file.toPath(), text.toString(), fileVersion)

    eventDispatcher.dispatch(openEvent)
  }

  protected open fun dispatchDocumentChangeEvent(event: ContentChangeEvent) {
    if (isReleased || isLargeFileFastMode) {
      return
    }

    val file = file?.toPath() ?: return
    var type = ChangeType.INSERT
    if (event.action == ContentChangeEvent.ACTION_DELETE) {
      type = ChangeType.DELETE
    } else if (event.action == ContentChangeEvent.ACTION_SET_NEW_TEXT) {
      type = ChangeType.NEW_TEXT
    }
    var changeDelta = if (type == ChangeType.NEW_TEXT) 0 else event.changedText.length
    if (type == ChangeType.DELETE) {
      changeDelta = -changeDelta
    }
    val start = event.changeStart
    val end = event.changeEnd
    val changeRange =
        Range(
            Position(start.line, start.column, start.index),
            Position(end.line, end.column, end.index),
        )
    val changedText = event.changedText.toString()
    val changeEvent =
        DocumentChangeEvent(
            file,
            changedText,
            text.toString(),
            ++fileVersion,
            type,
            changeDelta,
            changeRange,
        )

    eventDispatcher.dispatch(changeEvent)
  }

  protected open fun dispatchDocumentSelectedEvent() {
    if (isReleased) {
      return
    }
    val file = file ?: return
    eventDispatcher.dispatch(DocumentSelectedEvent(file.toPath()))
  }

  protected open fun dispatchDocumentCloseEvent() {
    if (isReleased) {
      return
    }
    val file = file ?: return

    eventDispatcher.dispatch(DocumentCloseEvent(file.toPath(), cursorLSPRange))
  }

  /**
   * Checks if the content change event should trigger signature help. Signature help trigger
   * characters are :
   * * `'('` (parentheses)
   * * `','` (comma)
   *
   * @param event The content change event.
   */
  private fun checkForSignatureHelp(event: ContentChangeEvent) {
    if (isReleased || isLargeFileFastMode || file == null) {
      return
    }
    val changeLength = event.changedText.length
    if (event.action != ContentChangeEvent.ACTION_INSERT || changeLength < 1 || changeLength > 2) {
      // change length will be 1 if ',' is inserted
      // changeLength will be 2 as '(' and ')' are inserted at the same time
      return
    }

    val ch = event.changedText[0]
    if (ch == '(' || ch == ',') {
      signatureHelp()
    }
  }

  @Volatile
  private var isSmartDedenting = false

  /**
   * Intelligently dedents line when typing closing brace '}' on an indented line.
   * Matches indentation level of the corresponding opening brace '{'.
   */
  private fun checkForSmartDedent(event: ContentChangeEvent) {
    if (isReleased || isLargeFileFastMode || isSmartDedenting) return
    if (event.action != ContentChangeEvent.ACTION_INSERT) return
    val changed = event.changedText?.toString() ?: return
    if (changed != "}") return

    val textContent = this.text ?: return
    val lineIndex = event.changeStart.line
    val colIndex = event.changeStart.column
    if (lineIndex < 0 || lineIndex >= textContent.lineCount) return

    val currentLine = textContent.getLine(lineIndex).toString()
    if (colIndex > currentLine.length) return
    val prefix = currentLine.substring(0, colIndex)
    if (prefix.isEmpty() || prefix.any { it != ' ' && it != '\t' }) {
      return // Not pure leading indentation before closing brace
    }

    val curTabWidth = tabWidth.coerceAtLeast(2)
    val curIndent = io.github.rosemoe.sora.text.TextUtils.countLeadingSpaceCount(prefix, curTabWidth)
    if (curIndent <= 0) return

    // Scan backwards to find the balancing opening brace
    var depth = 1
    var targetIndent = -1
    for (l in (lineIndex - 1) downTo 0.coerceAtLeast(lineIndex - 400)) {
      val fullLine = textContent.getLine(l).toString()
      val lineStr = if (fullLine.contains("//")) fullLine.substringBefore("//") else fullLine
      for (i in (lineStr.length - 1) downTo 0) {
        val c = lineStr[i]
        if (c == '}') depth++
        else if (c == '{') {
          depth--
          if (depth == 0) {
            targetIndent = io.github.rosemoe.sora.text.TextUtils.countLeadingSpaceCount(fullLine, curTabWidth)
            break
          }
        }
      }
      if (depth == 0) break
    }

    if (targetIndent < 0) {
      targetIndent = (curIndent - curTabWidth).coerceAtLeast(0)
    }

    if (curIndent > targetIndent) {
      isSmartDedenting = true
      try {
        val useTab = (editorLanguage as? IDELanguage)?.useTab() ?: false
        val newIndentStr = io.github.rosemoe.sora.text.TextUtils.createIndent(targetIndent, curTabWidth, useTab)
        textContent.replace(lineIndex, 0, lineIndex, prefix.length, newIndentStr)
        // Position cursor right after the closing brace on the newly dedented line
        val newCol = newIndentStr.length + 1
        setSelection(lineIndex, newCol)
      } catch (_: Throwable) {
      } finally {
        isSmartDedenting = false
      }
    }
  }

  private fun configureFlashbar(
      builder: Flashbar.Builder,
      @StringRes message: Int,
      cancelChecker: ICancelChecker,
  ) {
    builder.message(message).primaryActionText(android.R.string.cancel).primaryActionTapListener {
        bar: Flashbar ->
      cancelChecker.cancel()
      bar.dismiss()
    }
  }

  private inline fun <T> safeGet(name: String, action: () -> T): T? {
    return try {
      action()
    } catch (err: Throwable) {
      logError(err, name)
      null
    }
  }

  private fun Job.logError(action: String): Job = apply {
    invokeOnCompletion { err -> logError(err, action) }
  }

  private fun logError(err: Throwable?, action: String) {
    err ?: return
    if (CancelChecker.isCancelled(err)) {
      log.warn("{} has been cancelled", action)
    } else {
      log.error("{} failed", action)
    }
  }

  override fun setSelectionAround(line: Int, column: Int) {
    editorFeatures.setSelectionAround(line, column)
  }

  // ==================== Inline Ghost-Text AI Completion ====================

  fun setAiPredictionInFlight(inFlight: Boolean) {
    if (isReleased) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { setAiPredictionInFlight(inFlight) }
      return
    }
    if (isAiPredictionInFlight == inFlight) return
    isAiPredictionInFlight = inFlight
    onAiPredictionLoadingChanged?.invoke(inFlight)
  }

  fun hasGhostText(): Boolean = !_ghostText.isNullOrEmpty()

  fun getGhostText(): String? = _ghostText

  fun getAiSuggestions(): List<String> = _aiSuggestions

  var isCompletionEnabled: Boolean
    get() =
        if (isReleased) false
        else getComponent(EditorAutoCompletion::class.java).isEnabled
    set(value) {
      if (isReleased) return
      getComponent(EditorAutoCompletion::class.java).isEnabled = value && !isLargeFileFastMode
    }

  fun dismissCompletion() {
    if (isReleased) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { dismissCompletion() }
      return
    }
    runCatching { getComponent(EditorAutoCompletion::class.java).hide() }
  }

  fun setIntelliSenseEnabled(enabled: Boolean) {
    if (isReleased) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { setIntelliSenseEnabled(enabled) }
      return
    }
    val allowCompletion = enabled && !isLargeFileFastMode
    isCompletionEnabled = allowCompletion
    if (!allowCompletion) {
      dismissCompletion()
      _aiSuggestions = emptyList()
      clearGhostText()
      setAiPredictionInFlight(false)
    }
  }

  fun setAiSuggestions(suggestions: List<String>) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { setAiSuggestions(suggestions) }
      return
    }
    if (!EditorPreferences.enableIntelliSense) {
      _aiSuggestions = emptyList()
      return
    }
    _aiSuggestions = suggestions.filter { it.isNotBlank() }.distinct().take(10)
    try {
      (getComponent(EditorAutoCompletion::class.java) as? EditorCompletionWindow)
          ?.takeIf { it.isShowing }
          ?.refreshAiPredictionItem()
    } catch (_: Throwable) {}
  }

  fun requestRefreshAiPredictions() {
    if (!EditorPreferences.enableIntelliSense) return
    onRefreshAiPredictionsRequested?.invoke()
  }

  fun isCursorAtGhostAnchor(): Boolean {
    val cur = cursor ?: return false
    return !_ghostText.isNullOrEmpty() &&
        !cur.isSelected &&
        cur.leftLine == _ghostAnchorLine &&
        cur.leftColumn == _ghostAnchorCol
  }

  fun setGhostText(suggestion: String?) = showGhostText(suggestion)

  fun showGhostText(suggestion: String?) {
    if (isReleased) return
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { showGhostText(suggestion) }
      return
    }
    if (!EditorPreferences.enableIntelliSense) {
      clearGhostText()
      return
    }
    val cleaned = suggestion?.trimEnd('\r')
    if (cleaned.isNullOrEmpty()) {
      clearGhostText()
      return
    }
    val cur = cursor
    if (cur == null || cur.isSelected) {
      clearGhostText()
      return
    }
    _ghostAnchorLine = cur.leftLine
    _ghostAnchorCol = cur.leftColumn
    _ghostText = cleaned
    refreshThemeOverlayPaints(force = true)
    onGhostTextChanged?.invoke(cleaned)
    try {
      (getComponent(EditorAutoCompletion::class.java) as? EditorCompletionWindow)
          ?.takeIf { it.isShowing }
          ?.refreshAiPredictionItem()
    } catch (_: Throwable) {}
    invalidate()
    postInvalidateOnAnimation()
  }

  fun refreshThemeVisuals() {
    refreshThemeOverlayPaints(force = true)
    applyProScrollbars()
    invalidate()
  }

  fun clearGhostText() {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      post { clearGhostText() }
      return
    }
    if (_ghostText == null && _aiSuggestions.isEmpty()) return
    _ghostText = null
    _aiSuggestions = emptyList()
    _ghostAnchorLine = -1
    _ghostAnchorCol = -1
    onGhostTextChanged?.invoke(null)
    try {
      (getComponent(EditorAutoCompletion::class.java) as? EditorCompletionWindow)
          ?.takeIf { it.isShowing }
          ?.refreshAiPredictionItem()
    } catch (_: Throwable) {}
    invalidate()
  }

  fun acceptAiSuggestion(suggestion: String): Boolean {
    if (suggestion.isBlank() || isReleased || !isEditable) return false
    if (suggestion == _ghostText) {
      return acceptGhostText()
    }
    val cur = cursor ?: return false
    val line = cur.leftLine
    val col = cur.leftColumn
    clearGhostText()
    return try {
      text.insert(line, col, suggestion)
      val lines = suggestion.split('\n')
      if (lines.size == 1) {
        val targetCol = (col + lines[0].length).coerceAtMost(text.getColumnCount(line))
        setSelection(line, targetCol)
      } else {
        val targetLine = (line + lines.size - 1).coerceAtMost(text.lineCount - 1)
        val targetCol = lines.last().length.coerceAtMost(text.getColumnCount(targetLine))
        setSelection(targetLine, targetCol)
      }
      notifyIMEExternalCursorChange()
      performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
      true
    } catch (_: Throwable) {
      false
    }
  }

  fun acceptGhostText(): Boolean {
    val suggestion = _ghostText ?: return false
    if (isReleased || !isEditable) return false
    val cur = cursor ?: return false
    val line = cur.leftLine
    val col = cur.leftColumn
    clearGhostText()
    try {
      text.insert(line, col, suggestion)
      val lines = suggestion.split('\n')
      if (lines.size == 1) {
        val targetCol = (col + lines[0].length).coerceAtMost(text.getColumnCount(line))
        setSelection(line, targetCol)
      } else {
        val targetLine = (line + lines.size - 1).coerceAtMost(text.lineCount - 1)
        val targetCol = lines.last().length.coerceAtMost(text.getColumnCount(targetLine))
        setSelection(targetLine, targetCol)
      }
      notifyIMEExternalCursorChange()
      performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
      return true
    } catch (_: Throwable) {
      return false
    }
  }

  override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
    if (_ghostText != null && event != null) {
      if (keyCode == KeyEvent.KEYCODE_TAB) {
        if (acceptGhostText()) return true
      } else if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
        clearGhostText()
        return true
      }
    }
    return super.onKeyDown(keyCode, event)
  }

  // ==================== Code Folding & Gutter Markers ====================

  private fun resolveEffectiveCodeBlocks(): List<io.github.rosemoe.sora.lang.styling.CodeBlock> {
    if (isLargeFileFastMode) return emptyList()
    val existing = styles?.blocks
    if (!existing.isNullOrEmpty()) return existing
    val docText = text ?: return emptyList()
    val lineCount = docText.lineCount.coerceAtMost(3500)
    if (lineCount < 3) return emptyList()
    val stack = ArrayDeque<Pair<Int, Int>>()
    val blocks = ArrayList<io.github.rosemoe.sora.lang.styling.CodeBlock>()
    for (i in 0 until lineCount) {
      val lineStr = docText.getLineString(i)
      var inSingle = false
      var inDouble = false
      var escaped = false
      for (cIdx in lineStr.indices) {
        val ch = lineStr[cIdx]
        if (escaped) {
          escaped = false
          continue
        }
        if (ch == '\\') {
          escaped = true
          continue
        }
        if (!inSingle && ch == '"') {
          inDouble = !inDouble
          continue
        }
        if (!inDouble && ch == '\'') {
          inSingle = !inSingle
          continue
        }
        if (inSingle || inDouble) continue
        if (ch == '/' && cIdx + 1 < lineStr.length && lineStr[cIdx + 1] == '/') break
        if (ch == '{') {
          stack.addLast(i to cIdx)
        } else if (ch == '}' && stack.isNotEmpty()) {
          val (startL, startC) = stack.removeLast()
          if (i - startL >= 2) {
            blocks.add(
                io.github.rosemoe.sora.lang.styling.CodeBlock().apply {
                  startLine = startL
                  startColumn = startC
                  endLine = i
                  endColumn = cIdx
                }
            )
          }
        }
      }
    }
    if (blocks.isNotEmpty()) {
      styles?.let { s ->
        s.blocks = blocks
        s.finishBuilding()
      }
    }
    return blocks
  }

  fun foldAllBlocks(): Int {
    val blocks = resolveEffectiveCodeBlocks()
    foldedStartLines.clear()
    for (b in blocks) {
      if (b.endLine - b.startLine >= 2) {
        foldedStartLines.add(b.startLine)
      }
    }
    invalidate()
    return foldedStartLines.size
  }

  fun unfoldAllBlocks() {
    foldedStartLines.clear()
    invalidate()
  }

  fun toggleFoldAtLine(line: Int): Boolean {
    val blocks = resolveEffectiveCodeBlocks()
    val block = blocks.firstOrNull { it.startLine == line && it.endLine - it.startLine >= 2 }
        ?: blocks.filter { line in it.startLine..it.endLine && it.endLine - it.startLine >= 2 }
            .maxByOrNull { it.startLine }
        ?: return false
    if (!foldedStartLines.remove(block.startLine)) {
      foldedStartLines.add(block.startLine)
    }
    invalidate()
    return true
  }

  fun getFoldedBlockCount(): Int = foldedStartLines.size

  // ==================== Pinch-to-Zoom & Fast Scrollbars ====================

  private fun applyProScrollbars() {
    val d = resources.displayMetrics.density
    val accentColor = DesignTokens.accent(context)
    val vThumb =
        GradientDrawable().apply {
          setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accentColor, 95))
          cornerRadius = 3f * d
          setSize((5f * d).toInt().coerceAtLeast(4), (36f * d).toInt())
        }
    val hThumb =
        GradientDrawable().apply {
          setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(accentColor, 75))
          cornerRadius = 3f * d
          setSize((36f * d).toInt(), (4f * d).toInt().coerceAtLeast(4))
        }
    verticalScrollbarThumbDrawable = vThumb
    horizontalScrollbarThumbDrawable = hThumb
    isVerticalScrollBarEnabled = true
    isHorizontalScrollBarEnabled = true
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      lastTextSizePxSnapshot = textSizePx
      // Check tap on gutter fold chevron zone
      val dividerX = measureTextRegionOffset()
      val hitZoneStart = (dividerX - SizeUtils.dp2px(18f)).coerceAtLeast(0f)
      if (event.x in hitZoneStart..dividerX + SizeUtils.dp2px(6f)) {
        val tappedLine = ((event.y + offsetY) / rowHeight).toInt()
        val blocks = styles?.blocks.orEmpty()
        if (blocks.any { it.startLine == tappedLine && it.endLine - it.startLine >= 2 }) {
          toggleFoldAtLine(tappedLine)
          return true
        }
      }
    }
    val handled = super.onTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
      val currentPx = textSizePx
      if (lastTextSizePxSnapshot > 0f && kotlin.math.abs(currentPx - lastTextSizePxSnapshot) > 0.4f) {
        lastTextSizePxSnapshot = currentPx
        val sp = currentPx / resources.displayMetrics.scaledDensity
        val clampedSp = sp.coerceIn(8f, 30f)
        EditorPreferences.fontSize = clampedSp
        onFontSizePinchChanged?.invoke(clampedSp)
      }
    }
    return handled
  }

  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    refreshThemeOverlayPaints()
    // Sora's EditorRenderer compensates View scrollX/scrollY during super.onDraw and restores it.
    // Translate back to viewport coordinates before drawing overlays measured against offsetX/offsetY.
    canvas.save()
    canvas.translate(scrollX.toFloat(), scrollY.toFloat())
    try {
      drawCodeFoldingGutterAndSummary(canvas)
      drawInlineGhostText(canvas)
    } finally {
      canvas.restore()
    }
  }

  private fun drawCodeFoldingGutterAndSummary(canvas: Canvas) {
    if (isLargeFileFastMode) return
    val blocks = styles?.blocks ?: return
    if (blocks.isEmpty()) return
    val firstVis = firstVisibleLine
    val lastVis = lastVisibleLine
    val gutterEdgeX = measureTextRegionOffset()
    if (gutterEdgeX <= 0f) return
    val d = resources.displayMetrics.density
    val markerX = (gutterEdgeX - 8f * d).coerceAtLeast(4f * d)
    val markerRadius = 3.2f * d

    // Dim folded body line ranges subtly & draw fold pill on header line
    if (foldedStartLines.isNotEmpty()) {
      foldPillTextPaint.typeface = typefaceText
      foldPillTextPaint.textSize = textSizePx * 0.85f
      for (b in blocks) {
        if (!foldedStartLines.contains(b.startLine)) continue
        if (b.endLine < firstVis || b.startLine > lastVis) continue
        // Scrim folded interior lines so collapsed region reads effortlessly
        for (l in (b.startLine + 1)..b.endLine) {
          if (l < firstVis || l > lastVis) continue
          val top = (getRowTop(l) - offsetY).toFloat()
          val bottom = (getRowBottom(l) - offsetY).toFloat()
          canvas.drawRect(gutterEdgeX, top, width.toFloat(), bottom, foldLineScrimPaint)
        }
        if (b.startLine in firstVis..lastVis) {
          val lineCols = try { text.getColumnCount(b.startLine) } catch (_: Throwable) { 0 }
          val endX = getCharOffsetX(b.startLine, lineCols) + 8f * d
          val baseline = (getRowBaseline(b.startLine) - offsetY).toFloat()
          val hiddenLines = (b.endLine - b.startLine).coerceAtLeast(1)
          val pillLabel = "… $hiddenLines lines"
          val textW = foldPillTextPaint.measureText(pillLabel)
          val padH = 6f * d
          val pillTop = (getRowTop(b.startLine) - offsetY + 2f * d)
          val pillBottom = (getRowBottom(b.startLine) - offsetY - 2f * d)
          tmpRectF.set(endX, pillTop, endX + textW + padH * 2f, pillBottom)
          canvas.save()
          canvas.clipRect(gutterEdgeX, 0f, width.toFloat(), height.toFloat())
          canvas.drawRoundRect(tmpRectF, 4f * d, 4f * d, foldPillBgPaint)
          canvas.drawText(pillLabel, endX + padH, baseline, foldPillTextPaint)
          canvas.restore()
        }
      }
    }

    // Draw clean fold/unfold triangles on foldable start lines in visible viewport
    for (b in blocks) {
      if (b.startLine < firstVis || b.startLine > lastVis) continue
      if (b.endLine - b.startLine < 2) continue
      val cy = (getRowTop(b.startLine) + getRowBottom(b.startLine)) * 0.5f - offsetY
      val isFolded = foldedStartLines.contains(b.startLine)
      val path = android.graphics.Path()
      if (isFolded) {
        // Right-pointing triangle ▸
        path.moveTo(markerX - markerRadius * 0.6f, cy - markerRadius)
        path.lineTo(markerX + markerRadius * 0.8f, cy)
        path.lineTo(markerX - markerRadius * 0.6f, cy + markerRadius)
        path.close()
      } else {
        // Down-pointing chevron ▾
        path.moveTo(markerX - markerRadius, cy - markerRadius * 0.55f)
        path.lineTo(markerX + markerRadius, cy - markerRadius * 0.55f)
        path.lineTo(markerX, cy + markerRadius * 0.65f)
        path.close()
      }
      canvas.drawPath(path, foldMarkerPaint)
    }
  }

  private fun drawInlineGhostText(canvas: Canvas) {
    val ghost = _ghostText ?: return
    if (ghost.isEmpty() || isReleased) return
    val cur = cursor ?: return
    if (cur.isSelected) return
    val line = cur.leftLine
    val col = cur.leftColumn
    if (line != _ghostAnchorLine || col != _ghostAnchorCol) return

    val rowH = rowHeight.toFloat().coerceAtLeast(18f)
    val charLayout =
        try {
          layout?.getCharLayoutOffset(line, col)
        } catch (_: Throwable) {
          null
        }
    val visualRow =
        if (isWordwrap) {
          val docY = charLayout?.getOrNull(0) ?: (getCharOffsetY(line, col) + offsetY)
          val guessed = ((docY - 1f) / rowH).toInt().coerceAtLeast(0)
          guessed.coerceAtMost((try { layout?.rowCount ?: lineCount } catch (_: Throwable) { lineCount } - 1).coerceAtLeast(0))
        } else {
          if (line < firstVisibleLine || line > lastVisibleLine) return
          line
        }

    val textStartX = measureTextRegionOffset()
    val cursorX =
        if (charLayout != null) {
          textStartX + charLayout[1] - offsetX
        } else {
          getCharOffsetX(line, col)
        }
    val rowTopPx = (getRowTop(visualRow) - offsetY).toFloat()
    val rowBottomPx = (getRowBottom(visualRow) - offsetY).toFloat()
    val baseline = (getRowBaseline(visualRow) - offsetY).toFloat()
    if (rowBottomPx < 0f || rowTopPx > height.toFloat()) return
    val d = resources.displayMetrics.density

    val monoBase = DesignTokens.jetbrainsMonoRegular(context) ?: typefaceText
    ghostTextPaint.textSize = textSizePx
    ghostTextPaint.typeface = Typeface.create(monoBase, Typeface.ITALIC)
    ghostHintPaint.textSize = textSizePx * 0.78f
    ghostHintPaint.typeface = DesignTokens.figtreeMedium(context) ?: Typeface.DEFAULT_BOLD

    val lines = ghost.split('\n')
    val firstLineText = lines.firstOrNull().orEmpty()
    val lineCols = try { text.getColumnCount(line) } catch (_: Throwable) { col }
    val hasTrailingCharsOnLine = col < lineCols

    canvas.save()
    canvas.clipRect(textStartX, 0f, width.toFloat(), height.toFloat())

    if (firstLineText.isNotEmpty()) {
      val textW = ghostTextPaint.measureText(firstLineText)
      val drawX = (if (hasTrailingCharsOnLine) cursorX + 4f * d else cursorX).coerceAtLeast(textStartX)
      if (hasTrailingCharsOnLine || lines.size == 1) {
        val top = rowTopPx + 1f * d
        val bottom = rowBottomPx - 1f * d
        tmpRectF.set(drawX - 2f * d, top, (drawX + textW + 8f * d).coerceAtMost(width.toFloat() - 2f * d), bottom)
        canvas.drawRoundRect(tmpRectF, 4f * d, 4f * d, ghostBlockBgPaint)
        if (hasTrailingCharsOnLine) {
          canvas.drawRoundRect(tmpRectF, 4f * d, 4f * d, ghostBlockStrokePaint)
        }
      }
      canvas.drawText(firstLineText, drawX, baseline, ghostTextPaint)
      if (lines.size == 1) {
        val tabBadge = " ⇥"
        val badgeX = drawX + textW + (if (hasTrailingCharsOnLine) 6f * d else 2f * d)
        if (badgeX + ghostHintPaint.measureText(tabBadge) < width.toFloat() - 4f * d) {
          canvas.drawText(tabBadge, badgeX, baseline, ghostHintPaint)
        }
      }
    } else if (lines.size > 1) {
      canvas.drawText(" ⇥", cursorX.coerceAtLeast(textStartX) + 2f * d, baseline, ghostHintPaint)
    }

    if (lines.size > 1) {
      val lineStr = try { text.getLineString(line) } catch (_: Throwable) { "" }
      val leadingWs = lineStr.takeWhile { it == ' ' || it == '\t' }
      val indentX = getCharOffsetX(line, leadingWs.length.coerceAtMost(lineCols)).coerceIn(textStartX + 4f * d, (width.toFloat() - 80f * d).coerceAtLeast(textStartX + 4f * d))
      val extraLines = lines.drop(1).take(6)
      val maxLineW = extraLines.maxOfOrNull { ghostTextPaint.measureText(it) } ?: 0f
      val boxTop = rowBottomPx + 2f * d
      val boxBottom = boxTop + extraLines.size * rowH + 8f * d
      val boxRight = (indentX + maxLineW + 18f * d).coerceAtMost(width.toFloat() - 6f * d)
      tmpRectF.set(indentX - 4f * d, boxTop, boxRight.coerceAtLeast(indentX + 48f * d), boxBottom)
      canvas.drawRoundRect(tmpRectF, 8f * d, 8f * d, ghostBlockBgPaint)
      canvas.drawRoundRect(tmpRectF, 8f * d, 8f * d, ghostBlockStrokePaint)

      extraLines.forEachIndexed { idx, lText ->
        val y = boxTop + (idx + 1) * rowH - (rowH - textSizePx) * 0.3f
        canvas.drawText(lText, indentX + 4f * d, y, ghostTextPaint)
      }
    }

    canvas.restore()
  }
}
