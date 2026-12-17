/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.editor.language.treesitter

import android.os.Bundle
import com.tom.rv2ide.editor.api.IEditor
import com.tom.rv2ide.editor.language.IDELanguage
import com.tom.rv2ide.editor.ui.IDECompletionPublisher
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_STRONG
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.completion.CompletionCancelledException
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandleResult
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.SymbolPairMatch
import io.github.rosemoe.sora.widget.SymbolPairMatch.DefaultSymbolPairs
import java.io.File

/**
 * Lightweight Sora language for NDK build files (Android.mk, Application.mk, CMakeLists.txt, .mk, .cmake).
 */
class NdkBuildLanguage(
  private val fileNameHint: String = "Android.mk"
) : IDELanguage() {

  override fun checkIsCompletionChar(c: Char): Boolean {
    return c.isLetterOrDigit() || c == '_' || c == '$' || c == '('
  }

  @Throws(CompletionCancelledException::class)
  override fun requireAutoComplete(
    content: ContentReference,
    position: CharPosition,
    publisher: CompletionPublisher,
    extraArguments: Bundle
  ) {
    val resolvedName = extraArguments.getString(IEditor.KEY_FILE, null)
      ?.let { File(it).name }
      ?: fileNameHint
    val items = NativeModderCompletionProvider.completeNdkBuild(resolvedName, content, position)
    if (items.isNotEmpty()) {
      (publisher as? IDECompletionPublisher)?.addLSPItems(items) ?: publisher.addItems(items)
    }
  }

  override fun getInterruptionLevel(): Int = INTERRUPTION_LEVEL_STRONG

  override fun getAnalyzeManager(): AnalyzeManager = EmptyLanguage().analyzeManager

  override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int = 0

  override fun getSymbolPairs(): SymbolPairMatch = DefaultSymbolPairs()

  override fun getNewlineHandlers(): Array<NewlineHandler> = emptyArray()

  override fun getQuickQuoteHandler() = null

  override fun destroy() {}
}
