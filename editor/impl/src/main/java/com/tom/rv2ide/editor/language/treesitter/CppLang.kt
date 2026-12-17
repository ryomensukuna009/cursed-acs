/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
*/

package com.tom.rv2ide.editor.language.treesitter

import android.content.Context
import android.os.Bundle
import com.tom.rv2ide.editor.language.treesitter.TreeSitterLanguage.Factory
import com.tom.rv2ide.lsp.api.ILanguageServer
import com.tom.rv2ide.lsp.api.ILanguageServerRegistry
import com.tom.rv2ide.lsp.clang.ClangLanguageServer
import com.tom.rv2ide.treesitter.cpp.TSLanguageCpp
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_STRONG
import io.github.rosemoe.sora.lang.completion.CompletionCancelledException
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.util.MyCharacter

/**
 * [TreeSitterLanguage] implementation for Cpp.
 *
 * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */
open class CppLang(context: Context) :
  TreeSitterLanguage(context, TSLanguageCpp.getInstance(), TS_TYPE_CPP) {

  companion object {

    val FACTORY = Factory { CppLang(it) }
    const val TS_TYPE_CPP = "cpp"
    const val TS_TYPE_C = "c"
    const val TS_TYPE_H = "h"
    const val TS_TYPE_HPP = "hpp"
  }

  override val languageServer: ILanguageServer?
    get() = ILanguageServerRegistry.getDefault().getServer(ClangLanguageServer.SERVER_ID)

  override fun checkIsCompletionChar(c: Char): Boolean {
    return MyCharacter.isJavaIdentifierPart(c) || c == '.' || c == ':' || c == '>' || c == '#' || c == '_'
  }

  @Throws(CompletionCancelledException::class)
  override fun requireAutoComplete(
      content: ContentReference,
      position: CharPosition,
      publisher: CompletionPublisher,
      extraArguments: Bundle,
  ) {
    CppAutoComplete.complete(content, position, publisher, extraArguments, languageServer)
  }

}
