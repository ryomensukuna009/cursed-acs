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

package com.tom.rv2ide.lsp.xml.models

import com.tom.rv2ide.lsp.xml.providers.format.FormatElementCategory
import com.tom.rv2ide.lsp.xml.providers.format.FormatElementCategory.PreserveSpace
import com.tom.rv2ide.preferences.internal.XmlPreferences
import org.eclipse.lemminx.dom.DOMElement
import org.eclipse.lemminx.dom.builder.BaseXmlFormattingOptions
import org.eclipse.lemminx.dom.builder.EmptyElements

/**
 * Options for XML code formatting.
 *
 * @author Akash Yadav
 */
open class XMLFormattingOptions : BaseXmlFormattingOptions() {

  override val isTrimFinalNewLine: Boolean
    get() = try { XmlPreferences.trimFinalNewLine } catch (_: Throwable) { false }

  override val isInsertFinalNewLine: Boolean
    get() = try { XmlPreferences.insertFinalNewLine } catch (_: Throwable) { true }

  override val isSplitAttributes: Boolean
    get() = try { XmlPreferences.splitAttributes } catch (_: Throwable) { true }

  override val isJoinCDataLines: Boolean
    get() = try { XmlPreferences.joinCDataLines } catch (_: Throwable) { false }

  override val isJoinCommentLines: Boolean
    get() = try { XmlPreferences.joinCommentLines } catch (_: Throwable) { true }

  override val isJoinContentLines: Boolean
    get() = try { XmlPreferences.joinContentLines } catch (_: Throwable) { false }

  override val isSpaceBeforeEmptyCloseTag: Boolean
    get() = try { XmlPreferences.spaceBeforeEmptyCloseTag } catch (_: Throwable) { true }

  override val isPreserveEmptyContent: Boolean
    get() = try { XmlPreferences.preserveEmptyContent } catch (_: Throwable) { true }

  override val isPreserveAttributeLineBreaks: Boolean
    get() = try { XmlPreferences.preserveAttributeLineBreaks } catch (_: Throwable) { true }

  override val isClosingBracketNewLine: Boolean
    get() = try { XmlPreferences.closingBracketNewLine } catch (_: Throwable) { false }

  override val isTrimTrailingWhitespace: Boolean
    get() = try { XmlPreferences.trimTrailingWhitespace } catch (_: Throwable) { true }

  override val maxLineWidth: Int
    get() = try { XmlPreferences.maxLineWidth } catch (_: Throwable) { 80 }

  override val preservedNewLines: Int
    get() = try { XmlPreferences.preservedNewLines } catch (_: Throwable) { 2 }

  override val splitAttributesIndentSize: Int
    get() = try { XmlPreferences.splitAttributesIndentSize } catch (_: Throwable) { 2 }

  override val emptyElementsBehavior: EmptyElements
    get() = try {
      EmptyElements.valueOf(XmlPreferences.emptyElementsBehavior)
    } catch (_: Throwable) {
      EmptyElements.Collapse
    }

  private val preserveSpace =
      listOf(
          "xsl:text",
          "xsl:comment",
          "xsl:processing-instruction",
          "literallayout",
          "programlisting",
          "screen",
          "synopsis",
          "pre",
          "xd:pre",
      )

  fun getFormatElementCategory(element: DOMElement): FormatElementCategory? {
    return preserveSpace.find { it == element.tagName }?.let { PreserveSpace }
  }
}
