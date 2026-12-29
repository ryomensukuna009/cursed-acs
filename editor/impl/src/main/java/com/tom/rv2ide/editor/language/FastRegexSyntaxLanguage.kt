/*
 * This file is part of CURSED Android Code Studio (ROXUM-ACS).
 */
package com.tom.rv2ide.editor.language

import android.os.Bundle
import com.tom.rv2ide.editor.language.newline.BracketsNewlineHandler
import com.tom.rv2ide.editor.language.utils.CommonSymbolPairs
import com.tom.rv2ide.syntax.colorschemes.SchemeAndroidIDE
import io.github.rosemoe.sora.lang.Language.INTERRUPTION_LEVEL_SLIGHT
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager.LineTokenizeResult
import io.github.rosemoe.sora.lang.completion.CompletionCancelledException
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.smartEnter.NewlineHandler
import io.github.rosemoe.sora.lang.styling.CodeBlock
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.SymbolPairMatch
import java.io.File

/**
 * High-speed bounded regex/scanner syntax highlighter used both as a universal fallback
 * when TreeSitter/ANTLR languages are unavailable and in Light Mode so no code file ever
 * renders monochrome. Per-line scanning is strictly capped at [MAX_SCAN_CHARS_PER_LINE] (512)
 * characters so long single-line blobs (e.g. Base64 assets in `OBFUSCATE(...)`) highlight as
 * a single literal span in O(1) time (< 0.1 ms).
 */
class FastRegexSyntaxLanguage(
    private val profile: Profile,
) : IDELanguage() {

  enum class Profile {
    C_CPP,
    JAVA_KOTLIN,
    GROOVY_GRADLE,
    JS_TS,
    XML_HTML,
    JSON_CONFIG,
    SHELL_PYTHON,
    CMAKE_MK,
    DART_CSHARP,
  }

  enum class TokKind {
    NORMAL,
    KEYWORD,
    TYPE,
    STRING,
    COMMENT,
    NUMBER,
    ANNOTATION,
    XML_TAG,
    ATTR_NAME,
    OPERATOR,
    LBRACE,
    RBRACE,
  }

  data class Tok(val offset: Int, val kind: TokKind)

  private val analyzer = FastRegexAnalyzeManager(profile)
  private val symbolPairs = CommonSymbolPairs()
  private val newlineHandlers: Array<NewlineHandler> = arrayOf(
      BracketsNewlineHandler({ line ->
        val trimmed = line?.trimEnd().orEmpty()
        if (trimmed.endsWith("{") || trimmed.endsWith("(") || trimmed.endsWith("[")) getTabSize() else 0
      }, { useTab() })
  )

  override fun getAnalyzeManager(): AnalyzeManager = analyzer

  override fun getInterruptionLevel(): Int = INTERRUPTION_LEVEL_SLIGHT

  @Throws(CompletionCancelledException::class)
  override fun requireAutoComplete(
      content: ContentReference,
      position: CharPosition,
      publisher: CompletionPublisher,
      extraArguments: Bundle,
  ) {
    // Intentionally lightweight no-op so fallback/light-mode files never block on LSP.
  }

  override fun getSymbolPairs(): SymbolPairMatch = symbolPairs

  override fun getNewlineHandlers(): Array<NewlineHandler> = newlineHandlers

  override fun getIndentAdvance(content: ContentReference, line: Int, column: Int): Int {
    val lineCount = content.reference.lineCount
    if (lineCount <= 0) return 0
    val safeLine = line.coerceIn(0, lineCount - 1)
    val text = content.getLine(safeLine)
    val before = text.subSequence(0, column.coerceIn(0, text.length)).toString().trimEnd()
    return if (before.endsWith("{") || before.endsWith("(") || before.endsWith("[")) getTabSize() else 0
  }

  override fun destroy() {
    analyzer.destroy()
  }

  companion object {
    const val MAX_SCAN_CHARS_PER_LINE = 512
    private const val MAX_BLOCK_COMPUTE_LINES = 8_000
    private const val STATE_NORMAL = 0
    private const val STATE_BLOCK_COMMENT = 1

    fun profileForFile(file: File?): Profile? {
      if (file == null) return null
      val name = file.name.lowercase()
      val ext = file.extension.lowercase()
      return when {
        name == "cmakelists.txt" || name == "android.mk" || name == "application.mk" ||
            ext == "mk" || ext == "cmake" -> Profile.CMAKE_MK
        ext in setOf("c", "cc", "cpp", "cxx", "c++", "h", "hh", "hpp", "hxx", "inl") -> Profile.C_CPP
        ext in setOf("java", "kt", "kts", "aidl") -> Profile.JAVA_KOTLIN
        ext in setOf("gradle", "groovy", "gvy") -> Profile.GROOVY_GRADLE
        ext in setOf("js", "jsx", "mjs", "cjs", "ts", "tsx") -> Profile.JS_TS
        ext in setOf("xml", "html", "htm", "xhtml", "svg", "xsd", "plist") -> Profile.XML_HTML
        ext in setOf("json", "json5", "yaml", "yml", "toml", "properties", "ini", "cfg", "conf") ->
            Profile.JSON_CONFIG
        ext in setOf("sh", "bash", "zsh", "fish", "py", "pyw", "rb") -> Profile.SHELL_PYTHON
        ext in setOf("cs", "dart", "smali", "rs", "go", "swift") -> Profile.DART_CSHARP
        else -> null
      }
    }

    fun isSupportedCodeFile(file: File?): Boolean = profileForFile(file) != null

    @JvmStatic
    fun forFileIfSupported(file: File?): FastRegexSyntaxLanguage? {
      val profile = profileForFile(file) ?: return null
      return FastRegexSyntaxLanguage(profile)
    }

    @JvmStatic
    fun forFile(file: File?): FastRegexSyntaxLanguage {
      return FastRegexSyntaxLanguage(profileForFile(file) ?: Profile.JAVA_KOTLIN)
    }

    private val C_KEYWORDS = setOf(
        "alignas", "alignof", "and", "asm", "auto", "bool", "break", "case", "catch", "char",
        "char8_t", "char16_t", "char32_t", "class", "const", "consteval", "constexpr", "constinit",
        "const_cast", "continue", "co_await", "co_return", "co_yield", "decltype", "default",
        "delete", "do", "double", "dynamic_cast", "else", "enum", "explicit", "export", "extern",
        "false", "float", "for", "friend", "goto", "if", "inline", "int", "long", "mutable",
        "namespace", "new", "noexcept", "nullptr", "operator", "private", "protected", "public",
        "register", "reinterpret_cast", "requires", "return", "short", "signed", "sizeof",
        "static", "static_assert", "static_cast", "struct", "switch", "template", "this",
        "thread_local", "throw", "true", "try", "typedef", "typeid", "typename", "union",
        "unsigned", "using", "virtual", "void", "volatile", "wchar_t", "while", "NULL",
    )

    private val C_TYPES = setOf(
        "int8_t", "int16_t", "int32_t", "int64_t", "uint8_t", "uint16_t", "uint32_t", "uint64_t",
        "size_t", "ssize_t", "ptrdiff_t", "intptr_t", "uintptr_t", "string", "wstring", "vector",
        "map", "unordered_map", "set", "shared_ptr", "unique_ptr", "weak_ptr", "optional",
        "span", "string_view", "jobject", "jclass", "jstring", "jboolean", "jint", "jlong", "JNIEnv",
        "ImVec2", "ImVec4", "ImColor", "ImDrawList", "OBFUSCATE",
    )

    private val JAVA_KT_KEYWORDS = setOf(
        "abstract", "actual", "annotation", "as", "assert", "boolean", "break", "by", "byte",
        "case", "catch", "char", "class", "companion", "const", "constructor", "continue",
        "crossinline", "data", "default", "do", "double", "else", "enum", "expect", "extends",
        "external", "false", "final", "finally", "float", "for", "fun", "get", "goto", "if",
        "implements", "import", "in", "infix", "init", "inline", "inner", "instanceof", "int",
        "interface", "internal", "is", "lateinit", "long", "native", "new", "noinline", "null",
        "object", "open", "operator", "out", "override", "package", "private", "protected",
        "public", "reified", "return", "sealed", "set", "short", "static", "strictfp", "super",
        "suspend", "switch", "synchronized", "this", "throw", "throws", "transient", "true",
        "try", "typealias", "typeof", "val", "var", "vararg", "void", "volatile", "when", "where",
        "while",
    )

    private val GROOVY_KEYWORDS = JAVA_KT_KEYWORDS + setOf(
        "def", "plugins", "android", "dependencies", "implementation", "api", "compileOnly",
        "runtimeOnly", "testImplementation", "androidTestImplementation", "ksp", "kapt",
        "buildTypes", "defaultConfig", "compileOptions", "kotlinOptions", "namespace",
        "compileSdk", "minSdk", "targetSdk", "repositories", "mavenCentral", "google", "allprojects",
    )

    private val JS_KEYWORDS = setOf(
        "abstract", "any", "as", "async", "await", "boolean", "break", "case", "catch", "class",
        "const", "constructor", "continue", "debugger", "declare", "default", "delete", "do",
        "else", "enum", "export", "extends", "false", "finally", "for", "from", "function", "get",
        "if", "implements", "import", "in", "instanceof", "interface", "is", "keyof", "let",
        "module", "namespace", "never", "new", "null", "number", "object", "of", "package",
        "private", "protected", "public", "readonly", "return", "set", "static", "string",
        "super", "switch", "symbol", "this", "throw", "true", "try", "type", "typeof",
        "undefined", "unknown", "var", "void", "while", "with", "yield",
    )

    private val SHELL_PY_KEYWORDS = setOf(
        "and", "as", "assert", "async", "await", "break", "case", "class", "continue", "def",
        "del", "do", "done", "elif", "else", "esac", "except", "export", "false", "False", "fi",
        "finally", "for", "from", "function", "global", "if", "import", "in", "is", "lambda",
        "local", "None", "nonlocal", "not", "or", "pass", "raise", "readonly", "return",
        "select", "then", "true", "True", "try", "until", "while", "with", "yield",
    )

    private val CMAKE_KEYWORDS = setOf(
        "cmake_minimum_required", "project", "add_library", "add_executable", "find_library",
        "target_link_libraries", "target_include_directories", "include_directories", "set",
        "if", "elseif", "else", "endif", "foreach", "endforeach", "function", "endfunction",
        "macro", "endmacro", "include", "option", "message", "SHARED", "STATIC", "PUBLIC",
        "PRIVATE", "INTERFACE", "LOCAL_PATH", "LOCAL_MODULE", "LOCAL_SRC_FILES", "LOCAL_CFLAGS",
        "LOCAL_LDLIBS", "LOCAL_CPP_FEATURES", "BUILD_SHARED_LIBRARY", "BUILD_STATIC_LIBRARY",
        "CLEAR_VARS",
    )

    private val JSON_KEYWORDS = setOf("true", "false", "null", "yes", "no", "on", "off")

    private val COMMON_TYPES = setOf(
        "String", "CharSequence", "Integer", "Long", "Float", "Double", "Boolean", "Unit",
        "Any", "Nothing", "List", "MutableList", "Set", "MutableSet", "Map", "MutableMap",
        "HashMap", "ArrayList", "Context", "View", "Activity", "Fragment", "Intent", "Bundle",
        "File", "Uri", "Runnable", "Thread", "Handler", "Looper", "Exception", "Throwable",
        "Promise", "Array", "Object", "Record", "Partial", "Pick", "Omit", "str", "dict", "list",
        "tuple", "int", "float", "bool", "bytes",
    )
  }

  private class FastRegexAnalyzeManager(
      private val profile: Profile,
  ) : AsyncIncrementalAnalyzeManager<Int, Tok>() {

    private val keywords: Set<String> = when (profile) {
      Profile.C_CPP -> C_KEYWORDS
      Profile.JAVA_KOTLIN, Profile.DART_CSHARP -> JAVA_KT_KEYWORDS
      Profile.GROOVY_GRADLE -> GROOVY_KEYWORDS
      Profile.JS_TS -> JS_KEYWORDS
      Profile.SHELL_PYTHON -> SHELL_PY_KEYWORDS
      Profile.CMAKE_MK -> CMAKE_KEYWORDS
      Profile.JSON_CONFIG -> JSON_KEYWORDS
      Profile.XML_HTML -> emptySet()
    }

    override fun getInitialState(): Int = STATE_NORMAL

    override fun stateEquals(state: Int?, another: Int?): Boolean = state == another

    override fun tokenizeLine(
        lineText: CharSequence,
        state: Int?,
        lineIndex: Int,
    ): LineTokenizeResult<Int, Tok> {
      val len = lineText.length
      if (len == 0) {
        return LineTokenizeResult(state ?: STATE_NORMAL, listOf(Tok(0, TokKind.NORMAL)))
      }
      val scanLimit = minOf(len, MAX_SCAN_CHARS_PER_LINE)
      val tokens = ArrayList<Tok>(16)
      var curState = state ?: STATE_NORMAL

      if (profile == Profile.XML_HTML) {
        return tokenizeXmlLine(lineText, len, scanLimit, curState, tokens)
      }

      var i = 0
      if (curState == STATE_BLOCK_COMMENT) {
        val endIdx = indexOfSubstr(lineText, "*/", 0, scanLimit)
        if (endIdx < 0) {
          tokens.add(Tok(0, TokKind.COMMENT))
          return LineTokenizeResult(STATE_BLOCK_COMMENT, tokens)
        }
        tokens.add(Tok(0, TokKind.COMMENT))
        i = endIdx + 2
        curState = STATE_NORMAL
      }

      while (i < scanLimit) {
        val ch = lineText[i]
        when {
          ch.isWhitespace() -> {
            val start = i
            while (i < scanLimit && lineText[i].isWhitespace()) i++
            if (tokens.isEmpty() || tokens.last().kind != TokKind.NORMAL) {
              tokens.add(Tok(start, TokKind.NORMAL))
            }
          }
          // Line comment //
          ch == '/' && i + 1 < scanLimit && lineText[i + 1] == '/' &&
              profile != Profile.SHELL_PYTHON -> {
            tokens.add(Tok(i, TokKind.COMMENT))
            return LineTokenizeResult(STATE_NORMAL, tokens)
          }
          // Hash comment (# for sh/py/cmake/properties, #directive annotation for C/C++)
          ch == '#' -> {
            if (profile == Profile.C_CPP) {
              tokens.add(Tok(i, TokKind.ANNOTATION))
              i++
              while (i < scanLimit && (lineText[i].isLetterOrDigit() || lineText[i] == '_')) i++
            } else {
              tokens.add(Tok(i, TokKind.COMMENT))
              return LineTokenizeResult(STATE_NORMAL, tokens)
            }
          }
          // Block comment /*
          ch == '/' && i + 1 < scanLimit && lineText[i + 1] == '*' -> {
            val start = i
            val closeIdx = indexOfSubstr(lineText, "*/", i + 2, scanLimit)
            tokens.add(Tok(start, TokKind.COMMENT))
            if (closeIdx < 0) {
              return LineTokenizeResult(STATE_BLOCK_COMMENT, tokens)
            }
            i = closeIdx + 2
          }
          // String literals ("...", '...', `...`) - capped scan keeps mega-Base64 lines O(1) as one STRING span
          ch == '"' || ch == '\'' || (ch == '`' && profile == Profile.JS_TS) -> {
            val start = i
            val quote = ch
            tokens.add(Tok(start, TokKind.STRING))
            i++
            var closed = false
            while (i < scanLimit) {
              val c = lineText[i]
              if (c == '\\' && i + 1 < scanLimit) {
                i += 2
                continue
              }
              if (c == quote) {
                i++
                closed = true
                break
              }
              i++
            }
            if (!closed && scanLimit < len) {
              // Remainder of line is a long string/Base64 payload; keep entire tail colored as STRING!
              return LineTokenizeResult(curState, tokens)
            }
          }
          // @Annotation
          ch == '@' -> {
            val start = i
            i++
            while (i < scanLimit && (lineText[i].isLetterOrDigit() || lineText[i] == '_')) i++
            tokens.add(Tok(start, TokKind.ANNOTATION))
          }
          // Numbers (decimal, hex, float)
          ch.isDigit() -> {
            val start = i
            i++
            if (ch == '0' && i < scanLimit && (lineText[i] == 'x' || lineText[i] == 'X')) {
              i++
              while (i < scanLimit && (lineText[i].isDigit() || lineText[i] in 'a'..'f' || lineText[i] in 'A'..'F' || lineText[i] == '_')) {
                i++
              }
            } else {
              while (i < scanLimit && (lineText[i].isDigit() || lineText[i] == '.' || lineText[i] == '_')) i++
              while (i < scanLimit && lineText[i] in "fFdDlLuU") i++
            }
            tokens.add(Tok(start, TokKind.NUMBER))
          }
          // Identifiers / Keywords / Types
          ch.isLetter() || ch == '_' -> {
            val start = i
            i++
            while (i < scanLimit && (lineText[i].isLetterOrDigit() || lineText[i] == '_')) i++
            val word = lineText.subSequence(start, i).toString()
            val kind = when {
              word in keywords -> TokKind.KEYWORD
              profile == Profile.JSON_CONFIG && i < scanLimit && lineText[i] == ':' -> TokKind.ATTR_NAME
              word in C_TYPES || word in COMMON_TYPES -> TokKind.TYPE
              word.isNotEmpty() && word[0].isUpperCase() && word.any { it.isLowerCase() } -> TokKind.TYPE
              else -> TokKind.NORMAL
            }
            tokens.add(Tok(start, kind))
          }
          ch == '{' -> {
            tokens.add(Tok(i, TokKind.LBRACE))
            i++
          }
          ch == '}' -> {
            tokens.add(Tok(i, TokKind.RBRACE))
            i++
          }
          ch in "+-*/%=<>!&|^~?:;,.()[]" -> {
            tokens.add(Tok(i, TokKind.OPERATOR))
            i++
          }
          else -> {
            if (tokens.isEmpty() || tokens.last().kind != TokKind.NORMAL) {
              tokens.add(Tok(i, TokKind.NORMAL))
            }
            i++
          }
        }
      }

      if (len > scanLimit && (tokens.isEmpty() || tokens.last().kind != TokKind.NORMAL)) {
        tokens.add(Tok(scanLimit, TokKind.NORMAL))
      }
      if (tokens.isEmpty()) {
        tokens.add(Tok(0, TokKind.NORMAL))
      }
      return LineTokenizeResult(curState, tokens)
    }

    private fun tokenizeXmlLine(
        lineText: CharSequence,
        len: Int,
        scanLimit: Int,
        startState: Int,
        tokens: ArrayList<Tok>,
    ): LineTokenizeResult<Int, Tok> {
      var curState = startState
      var i = 0
      if (curState == STATE_BLOCK_COMMENT) {
        val endIdx = indexOfSubstr(lineText, "-->", 0, scanLimit)
        tokens.add(Tok(0, TokKind.COMMENT))
        if (endIdx < 0) return LineTokenizeResult(STATE_BLOCK_COMMENT, tokens)
        i = endIdx + 3
        curState = STATE_NORMAL
      }
      var inTag = false
      while (i < scanLimit) {
        val ch = lineText[i]
        when {
          ch == '<' && i + 3 < scanLimit &&
              lineText[i + 1] == '!' && lineText[i + 2] == '-' && lineText[i + 3] == '-' -> {
            tokens.add(Tok(i, TokKind.COMMENT))
            val endIdx = indexOfSubstr(lineText, "-->", i + 4, scanLimit)
            if (endIdx < 0) return LineTokenizeResult(STATE_BLOCK_COMMENT, tokens)
            i = endIdx + 3
          }
          ch == '<' -> {
            val start = i
            i++
            if (i < scanLimit && (lineText[i] == '/' || lineText[i] == '?' || lineText[i] == '!')) i++
            while (i < scanLimit && (lineText[i].isLetterOrDigit() || lineText[i] in "_-:.")) i++
            tokens.add(Tok(start, TokKind.XML_TAG))
            inTag = true
          }
          ch == '>' || (ch == '/' && i + 1 < scanLimit && lineText[i + 1] == '>') -> {
            tokens.add(Tok(i, TokKind.XML_TAG))
            i += if (ch == '/') 2 else 1
            inTag = false
          }
          ch == '"' || ch == '\'' -> {
            val quote = ch
            tokens.add(Tok(i, TokKind.STRING))
            i++
            var closed = false
            while (i < scanLimit) {
              if (lineText[i] == quote) {
                i++
                closed = true
                break
              }
              i++
            }
            if (!closed && scanLimit < len) {
              return LineTokenizeResult(curState, tokens)
            }
          }
          inTag && (ch.isLetter() || ch == '_') -> {
            val start = i
            while (i < scanLimit && (lineText[i].isLetterOrDigit() || lineText[i] in "_-:.")) i++
            tokens.add(Tok(start, TokKind.ATTR_NAME))
          }
          ch == '=' -> {
            tokens.add(Tok(i, TokKind.OPERATOR))
            i++
          }
          else -> {
            if (tokens.isEmpty() || tokens.last().kind != TokKind.NORMAL) {
              tokens.add(Tok(i, TokKind.NORMAL))
            }
            i++
          }
        }
      }
      if (len > scanLimit && (tokens.isEmpty() || tokens.last().kind != TokKind.NORMAL)) {
        tokens.add(Tok(scanLimit, TokKind.NORMAL))
      }
      if (tokens.isEmpty()) tokens.add(Tok(0, TokKind.NORMAL))
      return LineTokenizeResult(curState, tokens)
    }

    override fun generateSpansForLine(result: LineTokenizeResult<Int, Tok>): List<Span> {
      val toks = result.tokens
      if (toks.isEmpty()) {
        return listOf(SpanFactory.obtain(0, TextStyle.makeStyle(SchemeAndroidIDE.TEXT_NORMAL)))
      }
      val spans = ArrayList<Span>(toks.size)
      for (tok in toks) {
        val style = when (tok.kind) {
          TokKind.KEYWORD -> SchemeAndroidIDE.forKeyword()
          TokKind.TYPE -> TextStyle.makeStyle(SchemeAndroidIDE.TYPE_NAME)
          TokKind.STRING -> SchemeAndroidIDE.forString()
          TokKind.COMMENT -> SchemeAndroidIDE.forComment()
          TokKind.NUMBER -> TextStyle.makeStyle(SchemeAndroidIDE.LITERAL)
          TokKind.ANNOTATION -> TextStyle.makeStyle(SchemeAndroidIDE.ANNOTATION)
          TokKind.XML_TAG -> TextStyle.makeStyle(SchemeAndroidIDE.XML_TAG)
          TokKind.ATTR_NAME -> TextStyle.makeStyle(SchemeAndroidIDE.ATTRIBUTE_NAME)
          TokKind.OPERATOR, TokKind.LBRACE, TokKind.RBRACE ->
              TextStyle.makeStyle(SchemeAndroidIDE.OPERATOR)
          TokKind.NORMAL -> TextStyle.makeStyle(SchemeAndroidIDE.TEXT_NORMAL)
        }
        spans.add(SpanFactory.obtain(tok.offset, style))
      }
      return spans
    }

    override fun computeBlocks(
        text: Content,
        delegate: CodeBlockAnalyzeDelegate,
    ): List<CodeBlock> {
      val lineCount = text.lineCount
      if (lineCount > MAX_BLOCK_COMPUTE_LINES) return emptyList()
      val blocks = ArrayList<CodeBlock>()
      val stack = ArrayDeque<Pair<Int, Int>>()
      for (lineIdx in 0 until lineCount) {
        if (!delegate.isNotCancelled) break
        val res = getState(lineIdx) ?: continue
        for (tok in res.tokens) {
          if (tok.kind == TokKind.LBRACE) {
            stack.addLast(lineIdx to tok.offset)
          } else if (tok.kind == TokKind.RBRACE && stack.isNotEmpty()) {
            val open = stack.removeLast()
            blocks.add(
                CodeBlock().apply {
                  startLine = open.first
                  startColumn = open.second
                  endLine = lineIdx
                  endColumn = tok.offset
                }
            )
          }
        }
      }
      return blocks
    }

    private fun indexOfSubstr(
        haystack: CharSequence,
        needle: String,
        startIndex: Int,
        endLimit: Int,
    ): Int {
      val limit = endLimit - needle.length
      var i = startIndex
      while (i <= limit) {
        var matched = true
        for (j in needle.indices) {
          if (haystack[i + j] != needle[j]) {
            matched = false
            break
          }
        }
        if (matched) return i
        i++
      }
      return -1
    }
  }
}
