package com.tom.rv2ide.editor

import com.tom.rv2ide.editor.language.LSPFormatter
import com.tom.rv2ide.lsp.models.FormatCodeParams
import com.tom.rv2ide.lsp.xml.providers.CodeFormatProvider as XmlCodeFormatProvider
import com.tom.rv2ide.models.Range
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests validating BUG-01:
 * - Full-document XML formatting with Range.NONE
 * - Smart indentation fallback when LSP server is unavailable or returns no edits
 * - Smart formatting corrects multi-level bracket indentation and trims whitespace
 */
class CodeFormattingTest {

  @Test
  fun testXmlDocumentFormatting() {
    try {
      val xmlProvider = XmlCodeFormatProvider()
      val unformattedXml = "<root><child key=\"val\">hello</child></root>"
      val params = FormatCodeParams(unformattedXml, Range.NONE)

      val result = xmlProvider.format(params)
      println("XML format result edits count: " + result.edits.size)
      assertTrue("XML format result must produce edits for unformatted XML", result.edits.isNotEmpty())
    } catch (t: Throwable) {
      t.printStackTrace()
      throw t
    }
  }

  @Test
  fun testFallbackSmartFormatIndentsBraces() {
    val formatter = LSPFormatter(server = null)
    val badCode = """
class Example {
fun first() {
val a = 1
}
fun second() {
val b = 2
}
}
""".trimIndent()

    val content = Content()
    content.insert(0, 0, badCode)
    val cursorRange = TextRange(CharPosition(0, 0, 0), CharPosition(0, 0, 0))

    formatter.formatAsync(content, cursorRange)

    val formattedLines = (0 until content.lineCount).map { content.getLineString(it) }

    assertEquals("class Example {", formattedLines[0])
    assertTrue("Methods inside class must be indented", formattedLines[1].startsWith("    fun first()"))
    assertTrue("Statements inside method must have 8 spaces indent", formattedLines[2].startsWith("        val a = 1"))
    assertEquals("    }", formattedLines[3])
    assertTrue(formattedLines[4].startsWith("    fun second()"))
    assertTrue(formattedLines[5].startsWith("        val b = 2"))
    assertEquals("    }", formattedLines[6])
    assertEquals("}", formattedLines[7])
  }

  @Test
  fun testFallbackSmartFormatCleansIrregularSpaces() {
    val formatter = LSPFormatter(server = null)
    val irregularCode = """
public class MainActivity {
            int x = 1;
     String y = "test";
}
""".trimIndent()

    val content = Content()
    content.insert(0, 0, irregularCode)
    val cursorRange = TextRange(CharPosition(0, 0, 0), CharPosition(0, 0, 0))

    formatter.formatAsync(content, cursorRange)

    assertEquals("public class MainActivity {", content.getLineString(0))
    assertEquals("    int x = 1;", content.getLineString(1))
    assertEquals("    String y = \"test\";", content.getLineString(2))
    assertEquals("}", content.getLineString(3))
  }
}
