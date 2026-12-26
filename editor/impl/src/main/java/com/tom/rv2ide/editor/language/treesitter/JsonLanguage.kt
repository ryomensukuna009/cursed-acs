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

package com.tom.rv2ide.editor.language.treesitter

import android.content.Context
import android.os.Bundle
import com.tom.rv2ide.editor.api.IEditor
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage.Factory
import com.tom.rv2ide.editor.language.utils.LanguageIntelliSenseBooster
import com.tom.rv2ide.editor.ui.IDECompletionPublisher
import com.tom.rv2ide.treesitter.json.TSLanguageJson
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_STRONG
import io.github.rosemoe.sora.lang.completion.CompletionCancelledException
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.util.MyCharacter

/**
 * [TreeSitterLanguage] implementation for JSON files.
 *
 * @author Akash Yadav
 */
class JsonLanguage(context: Context) :
    TreeSitterLanguage(context, TSLanguageJson.getInstance(), TS_TYPE) {

  companion object {

    const val TS_TYPE = "json"

    @JvmField val FACTORY = Factory { JsonLanguage(it) }
  }

  @Throws(CompletionCancelledException::class)
  override fun requireAutoComplete(
      content: ContentReference,
      position: CharPosition,
      publisher: CompletionPublisher,
      extraArguments: Bundle,
  ) {
    val filePath = extraArguments.getString(IEditor.KEY_FILE, null)
    val items = LanguageIntelliSenseBooster.completeJson(content, position, filePath)
    if (items.isNotEmpty()) {
      publisher.setUpdateThreshold(0)
      (publisher as? IDECompletionPublisher)?.addLSPItems(items) ?: publisher.addItems(items)
    }
  }

  override fun checkIsCompletionChar(c: Char): Boolean {
    return MyCharacter.isJavaIdentifierPart(c) || c == '"' || c == '-'
  }

  override fun getInterruptionLevel(): Int {
    return INTERRUPTION_LEVEL_STRONG
  }
}
