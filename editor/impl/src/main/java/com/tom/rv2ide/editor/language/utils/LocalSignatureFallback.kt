/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.editor.language.utils

import com.tom.rv2ide.lsp.models.MarkupContent
import com.tom.rv2ide.lsp.models.ParameterInformation
import com.tom.rv2ide.lsp.models.SignatureHelp
import com.tom.rv2ide.lsp.models.SignatureInformation
import java.io.File

/**
 * Fast, non-blocking local fallback provider for parameter/signature hints inside `(...)`.
 * Covers Android/Kotlin/Java, C/C++/NDK/JNI/ImGui, JS/TS built-ins plus declarations in the active buffer.
 */
object LocalSignatureFallback {

  private data class KnownSig(
      val name: String,
      val label: String,
      val params: List<String>,
      val doc: String = "",
  )

  private val BUILTINS: Map<String, KnownSig> =
      listOf(
              // Android & Kotlin
              KnownSig("Log.d", "Log.d(tag: String, msg: String): Int", listOf("tag: String", "msg: String"), "Send a DEBUG log message"),
              KnownSig("Log.e", "Log.e(tag: String, msg: String, tr: Throwable? = null): Int", listOf("tag: String", "msg: String", "tr: Throwable?"), "Send an ERROR log message"),
              KnownSig("Log.i", "Log.i(tag: String, msg: String): Int", listOf("tag: String", "msg: String"), "Send an INFO log message"),
              KnownSig("Log.w", "Log.w(tag: String, msg: String): Int", listOf("tag: String", "msg: String"), "Send a WARN log message"),
              KnownSig("Toast.makeText", "Toast.makeText(context: Context, text: CharSequence, duration: Int): Toast", listOf("context: Context", "text: CharSequence", "duration: Int")),
              KnownSig("findViewById", "findViewById<T : View>(id: Int): T", listOf("id: Int")),
              KnownSig("setContentView", "setContentView(layoutResID: Int)", listOf("layoutResID: Int")),
              KnownSig("withContext", "withContext(context: CoroutineContext, block: suspend CoroutineScope.() -> T): T", listOf("context: CoroutineContext", "block: suspend CoroutineScope.() -> T")),
              KnownSig("launch", "launch(context: CoroutineContext = EmptyCoroutineContext, block: suspend CoroutineScope.() -> Unit): Job", listOf("context: CoroutineContext", "block: suspend () -> Unit")),
              KnownSig("LaunchedEffect", "LaunchedEffect(key1: Any?, block: suspend CoroutineScope.() -> Unit)", listOf("key1: Any?", "block: suspend CoroutineScope.() -> Unit")),
              KnownSig("println", "println(message: Any?)", listOf("message: Any?")),
              KnownSig("String.format", "String.format(format: String, vararg args: Any?): String", listOf("format: String", "args: Any?")),
              // C / C++ / NDK / JNI / ImGui
              KnownSig("printf", "int printf(const char *format, ...)", listOf("const char *format", "...")),
              KnownSig("snprintf", "int snprintf(char *str, size_t size, const char *format, ...)", listOf("char *str", "size_t size", "const char *format", "...")),
              KnownSig("malloc", "void* malloc(size_t size)", listOf("size_t size")),
              KnownSig("calloc", "void* calloc(size_t num, size_t size)", listOf("size_t num", "size_t size")),
              KnownSig("realloc", "void* realloc(void *ptr, size_t new_size)", listOf("void *ptr", "size_t new_size")),
              KnownSig("memcpy", "void* memcpy(void *dest, const void *src, size_t n)", listOf("void *dest", "const void *src", "size_t n")),
              KnownSig("memset", "void* memset(void *ptr, int value, size_t num)", listOf("void *ptr", "int value", "size_t num")),
              KnownSig("memmove", "void* memmove(void *dest, const void *src, size_t n)", listOf("void *dest", "const void *src", "size_t n")),
              KnownSig("mmap", "void* mmap(void *addr, size_t length, int prot, int flags, int fd, off_t offset)", listOf("void *addr", "size_t length", "int prot", "int flags", "int fd", "off_t offset")),
              KnownSig("mprotect", "int mprotect(void *addr, size_t len, int prot)", listOf("void *addr", "size_t len", "int prot")),
              KnownSig("dlopen", "void* dlopen(const char *filename, int flag)", listOf("const char *filename", "int flag")),
              KnownSig("dlsym", "void* dlsym(void *handle, const char *symbol)", listOf("void *handle", "const char *symbol")),
              KnownSig("__android_log_print", "int __android_log_print(int prio, const char *tag, const char *fmt, ...)", listOf("int prio", "const char *tag", "const char *fmt", "...")),
              KnownSig("ImGui::Begin", "bool ImGui::Begin(const char* name, bool* p_open = NULL, ImGuiWindowFlags flags = 0)", listOf("const char* name", "bool* p_open = NULL", "ImGuiWindowFlags flags = 0")),
              KnownSig("ImGui::SliderFloat", "bool ImGui::SliderFloat(const char* label, float* v, float v_min, float v_max, const char* format = \"%.3f\")", listOf("const char* label", "float* v", "float v_min", "float v_max", "const char* format")),
              KnownSig("ImGui::Checkbox", "bool ImGui::Checkbox(const char* label, bool* v)", listOf("const char* label", "bool* v")),
              KnownSig("ImGui::Button", "bool ImGui::Button(const char* label, const ImVec2& size = ImVec2(0, 0))", listOf("const char* label", "const ImVec2& size")),
              KnownSig("DobbyHook", "int DobbyHook(void *address, void *fake_func, void **out_origin_func)", listOf("void *address", "void *fake_func", "void **out_origin_func")),
              // JS / TS
              KnownSig("console.log", "console.log(...data: any[]): void", listOf("...data: any[]")),
              KnownSig("fetch", "fetch(input: RequestInfo | URL, init?: RequestInit): Promise<Response>", listOf("input: RequestInfo | URL", "init?: RequestInit")),
              KnownSig("setTimeout", "setTimeout(handler: TimerHandler, timeout?: number, ...args: any[]): number", listOf("handler: TimerHandler", "timeout?: number", "...args: any[]")),
              KnownSig("addEventListener", "addEventListener(type: string, listener: EventListenerOrEventListenerObject, options?: boolean | AddEventListenerOptions): void", listOf("type: string", "listener", "options?")),
              KnownSig("Interceptor.attach", "Interceptor.attach(target: NativePointerValue, callbacks: InvocationListenerCallbacks): InvocationListener", listOf("target: NativePointerValue", "callbacks")),
          )
          .associateBy { it.name }

  private val SHORT_BUILTINS: Map<String, KnownSig> =
      BUILTINS.entries.associate { (k, v) -> k.substringAfterLast('.').substringAfterLast("::") to v }

  fun resolve(file: File?, content: CharSequence, line: Int, column: Int): SignatureHelp? {
    return try {
      val ext = file?.extension?.lowercase().orEmpty()
      if (ext == "xml" || ext == "json") return null

      val offset = lineColToOffset(content, line, column)
      val scanStart = (offset - 1200).coerceAtLeast(0)
      val window = content.subSequence(scanStart, offset).toString()

      val callInfo = findEnclosingCall(window, ext) ?: return null
      val callName = callInfo.first
      val shortName = callName.substringAfterLast('.').substringAfterLast("::")
      val activeParam = callInfo.second

      val sig =
          BUILTINS[callName]
              ?: SHORT_BUILTINS[shortName]
              ?: findInBuffer(content, shortName)
              ?: return null

      val params = sig.params.mapTo(ArrayList(sig.params.size)) { p ->
        ParameterInformation(p, MarkupContent())
      }
      val info = SignatureInformation(sig.label, MarkupContent(), params)
      SignatureHelp(
          signatures = mutableListOf(info),
          activeSignature = 0,
          activeParameter = activeParam.coerceIn(0, (params.size - 1).coerceAtLeast(0)),
      )
    } catch (_: Throwable) {
      null
    }
  }

  /**
   * Returns true if the cursor at ([line], [column]) is inside a function/method declaration or
   * definition header (e.g. `void foo(`, `int bar(`, `fun baz(`, `function qux(`) rather than
   * a function call.
   */
  fun isFunctionDeclarationContext(
      content: CharSequence,
      line: Int,
      column: Int,
      fileExtension: String = "",
  ): Boolean {
    return try {
      val offset = lineColToOffset(content, line, column)
      val scanStart = (offset - 1200).coerceAtLeast(0)
      val window = content.subSequence(scanStart, offset).toString()
      val openIdx = findEnclosingOpenParenIndex(window)?.first ?: return false
      val beforeParen = window.substring(0, openIdx)
      isDeclarationBeforeOpenParen(beforeParen, fileExtension)
    } catch (_: Throwable) {
      false
    }
  }

  private fun findEnclosingOpenParenIndex(beforeCursor: String): Pair<Int, Int>? {
    var depth = 0
    var commas = 0
    var inStr: Char? = null

    var i = beforeCursor.length - 1
    while (i >= 0) {
      val ch = beforeCursor[i]
      if (inStr != null) {
        if (ch == inStr && (i == 0 || beforeCursor[i - 1] != '\\')) {
          inStr = null
        }
        i--
        continue
      }
      when (ch) {
        '"', '\'', '`' -> inStr = ch
        ')', ']', '}' -> depth++
        '[', '{' -> if (depth > 0) depth-- else return null
        ',' -> if (depth == 0) commas++
        '(' -> {
          if (depth == 0) {
            return i to commas
          } else {
            depth--
          }
        }
        ';' -> if (depth == 0) return null
      }
      i--
    }
    return null
  }

  private fun findEnclosingCall(beforeCursor: String, ext: String = ""): Pair<String, Int>? {
    val (openParenIdx, commas) = findEnclosingOpenParenIndex(beforeCursor) ?: return null
    if (openParenIdx <= 0) return null

    val beforeParen = beforeCursor.substring(0, openParenIdx)
    if (isDeclarationBeforeOpenParen(beforeParen, ext)) {
      return null
    }

    var end = openParenIdx
    while (end > 0 && beforeCursor[end - 1].isWhitespace()) end--
    var start = end
    while (start > 0) {
      val c = beforeCursor[start - 1]
      if (c.isLetterOrDigit() || c == '_' || c == '.' || c == ':' || c == '$') {
        start--
      } else {
        break
      }
    }
    val fnName = beforeCursor.substring(start, end).trim('.', ':')
    if (fnName.isEmpty() || fnName in NON_CALL_KEYWORDS) {
      return null
    }
    return fnName to commas
  }

  private val NON_CALL_KEYWORDS =
      setOf(
          "if",
          "for",
          "while",
          "when",
          "switch",
          "catch",
          "return",
          "sizeof",
          "alignof",
          "decltype",
          "typeof",
      )

  private val CALL_PREFIX_KEYWORDS =
      setOf(
          "return",
          "new",
          "throw",
          "await",
          "yield",
          "case",
          "else",
          "delete",
          "co_await",
          "co_return",
          "co_yield",
          "in",
          "is",
          "as",
      )

  private val MULTILINE_DECL_PREFIX_TOKENS =
      setOf(
          "JNIEXPORT",
          "JNICALL",
          "inline",
          "__inline",
          "__forceinline",
          "static",
          "virtual",
          "explicit",
          "constexpr",
          "consteval",
          "extern",
          "public",
          "private",
          "protected",
          "override",
          "final",
          "synchronized",
          "abstract",
          "native",
          "suspend",
          "operator",
          "infix",
          "tailrec",
          "void",
          "bool",
          "boolean",
          "char",
          "short",
          "int",
          "long",
          "float",
          "double",
          "auto",
      )

  private fun isDeclarationBeforeOpenParen(beforeOpenParen: String, ext: String): Boolean {
    var end = beforeOpenParen.length
    while (end > 0 && beforeOpenParen[end - 1].isWhitespace()) end--
    if (end <= 0) return false

    var nameStart = end
    while (nameStart > 0) {
      val c = beforeOpenParen[nameStart - 1]
      if (c.isLetterOrDigit() || c == '_' || c == '$' || c == '~' || c == ':') {
        nameStart--
      } else {
        break
      }
    }
    val rawCallable = beforeOpenParen.substring(nameStart, end)
    val callable = rawCallable.trim(':')
    if (callable.isEmpty() || callable in NON_CALL_KEYWORDS) return false

    // Skip member calls via `.` or `->` unless Kotlin extension `fun Receiver.name(`
    val beforeNameRaw = beforeOpenParen.substring(0, nameStart)
    val isKotlinLike = ext == "kt" || ext == "kts"

    // Check statement segment on current line (or previous line if C/Java declaration spans lines)
    val lineStart = beforeNameRaw.lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
    val sameLinePrefix = beforeNameRaw.substring(lineStart)
    var prefixSegment = sameLinePrefix
    val stmtBoundary = maxOf(prefixSegment.lastIndexOf(';'), prefixSegment.lastIndexOf('{'), prefixSegment.lastIndexOf('}'))
    if (stmtBoundary >= 0) {
      prefixSegment = prefixSegment.substring(stmtBoundary + 1)
    }

    var trimmedPrefix = prefixSegment.trim()

    // Kotlin function declarations always carry `fun` (possibly followed by `<T>` and `Receiver.`)
    if (isKotlinLike) {
      val fullLineSegment = beforeOpenParen.substring(beforeOpenParen.lastIndexOf('\n') + 1)
      val stmtPart =
          fullLineSegment.substring(
              maxOf(fullLineSegment.lastIndexOf(';'), fullLineSegment.lastIndexOf('{'), fullLineSegment.lastIndexOf('}')) + 1
          )
      return Regex("""\bfun\s+(?:<[^>\n]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_?.]*\.)?$""")
          .containsMatchIn(beforeNameRaw.substring(beforeNameRaw.lastIndexOf('\n') + 1)) ||
          Regex("""(?:^|[;{}])\s*(?:[A-Za-z_@][A-Za-z0-9_<>.,?\s]*\s+)?fun\s+(?:<[^>\n]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_?.]*\.)?${Regex.escape(callable)}$""")
              .containsMatchIn(beforeOpenParen.substring(beforeOpenParen.lastIndexOf('\n') + 1).trimEnd())
    }

    // Check `.` or `->` directly before callable (e.g. `obj.foo(`, `env->FindClass(`) -> always a call in non-Kotlin
    if (trimmedPrefix.endsWith(".") || trimmedPrefix.endsWith("->")) {
      return false
    }

    // Support multiline C/Java declarations where return type/modifiers are on the immediately preceding line
    if (trimmedPrefix.isEmpty() && lineStart > 0) {
      val prevLineEnd = lineStart - 1
      val prevLineStart = beforeNameRaw.lastIndexOf('\n', prevLineEnd - 1).let { if (it < 0) 0 else it + 1 }
      val prevLine = beforeNameRaw.substring(prevLineStart, prevLineEnd).trim()
      val lastToken = prevLine.takeLastWhile { it.isLetterOrDigit() || it == '_' }
      if (prevLine.endsWith("*") || prevLine.endsWith("&") || prevLine.endsWith(">") || lastToken in MULTILINE_DECL_PREFIX_TOKENS) {
        trimmedPrefix = prevLine
      }
    }

    // C++ out-of-line constructor/destructor definition: `MyClass::MyClass(` or `MyClass::~MyClass(`
    if (trimmedPrefix.isEmpty() && callable.contains("::")) {
      val left = callable.substringBeforeLast("::")
      val right = callable.substringAfterLast("::").removePrefix("~")
      if (left.isNotEmpty() && left == right) {
        return true
      }
      return false
    }

    if (trimmedPrefix.isEmpty()) return false

    // Explicit `fun` / `function` declaration keywords (for untyped/mixed buffers too)
    if (Regex("""\b(?:fun|function)\s*\*?$""").containsMatchIn(trimmedPrefix)) {
      return true
    }

    // Strip trailing pointer/reference symbols attached to a return type (`void *`, `const char*&`)
    val withoutPtrRef = trimmedPrefix.trimEnd('*', '&', ' ', '\t')
    if (withoutPtrRef.isEmpty()) {
      // Bare `*` or `&` without a preceding type is multiplication / address-of expression, not declaration
      return false
    }

    val lastChar = withoutPtrRef.last()
    // Operators / punctuation immediately before callable indicate an expression/call, not a return type
    if (lastChar in charArrayOf('=', '(', '[', ',', '?', ':', '+', '-', '/', '%', '!', '~', '|', '^', '<')) {
      return false
    }

    // Closing `>` may be a template return type (e.g. `std::vector<int> foo(`) when preceded by identifier without spaces
    if (lastChar == '>') {
      val strippedTemplate = stripTrailingBalancedAngles(withoutPtrRef) ?: return false
      val baseTok = strippedTemplate.trimEnd().takeLastWhile { it.isLetterOrDigit() || it == '_' || it == ':' }
      return baseTok.isNotEmpty() && baseTok !in CALL_PREFIX_KEYWORDS
    }

    // Closing `]` may be array/attribute only rarely; closing `)` is usually `if (cond) foo(` -> do not suppress calls
    if (!lastChar.isLetterOrDigit() && lastChar != '_') {
      return false
    }

    val prevToken = withoutPtrRef.takeLastWhile { it.isLetterOrDigit() || it == '_' }
    if (prevToken.isEmpty() || prevToken in CALL_PREFIX_KEYWORDS) {
      return false
    }
    // Numeric literal before identifier cannot be a type
    if (prevToken[0].isDigit()) {
      return false
    }

    return true
  }

  private fun stripTrailingBalancedAngles(text: String): String? {
    if (!text.endsWith('>')) return null
    var depth = 0
    var i = text.length - 1
    while (i >= 0) {
      when (text[i]) {
        '>' -> depth++
        '<' -> {
          depth--
          if (depth == 0) {
            return if (i > 0 && (text[i - 1].isLetterOrDigit() || text[i - 1] == '_' || text[i - 1] == ' ')) {
              text.substring(0, i)
            } else {
              null
            }
          }
        }
        '\n', ';', '{', '}' -> return null
      }
      i--
    }
    return null
  }

  private fun findInBuffer(content: CharSequence, shortName: String): KnownSig? {
    val maxScan = minOf(content.length, 60_000)
    val text = content.subSequence(0, maxScan).toString()
    val escaped = Regex.escape(shortName)
    val ktOrJs =
        Regex("""(?:fun|function)\s+$escaped\s*\(([^)\n]{0,180})\)""")
            .find(text)
    if (ktOrJs != null) {
      val rawParams = ktOrJs.groupValues[1].trim()
      val params = splitParams(rawParams)
      return KnownSig(shortName, "$shortName($rawParams)", params)
    }

    val cOrJava =
        Regex("""(?:[A-Za-z_][A-Za-z0-9_<>*&\s]{1,40})\s+$escaped\s*\(([^)\n]{0,180})\)""")
            .find(text)
    if (cOrJava != null) {
      val rawParams = cOrJava.groupValues[1].trim()
      val params = splitParams(rawParams)
      return KnownSig(shortName, "$shortName($rawParams)", params)
    }
    return null
  }

  private fun splitParams(raw: String): List<String> {
    if (raw.isBlank()) return emptyList()
    val result = ArrayList<String>()
    val cur = StringBuilder()
    var angle = 0
    var paren = 0
    for (c in raw) {
      when (c) {
        '<' -> { angle++; cur.append(c) }
        '>' -> { if (angle > 0) angle--; cur.append(c) }
        '(' -> { paren++; cur.append(c) }
        ')' -> { if (paren > 0) paren--; cur.append(c) }
        ',' -> if (angle == 0 && paren == 0) {
          val p = cur.toString().trim()
          if (p.isNotEmpty()) result.add(p)
          cur.setLength(0)
        } else cur.append(c)
        else -> cur.append(c)
      }
    }
    val last = cur.toString().trim()
    if (last.isNotEmpty()) result.add(last)
    return result
  }

  private fun lineColToOffset(content: CharSequence, targetLine: Int, targetCol: Int): Int {
    var line = 0
    var i = 0
    val len = content.length
    while (i < len && line < targetLine) {
      if (content[i] == '\n') line++
      i++
    }
    return (i + targetCol).coerceIn(0, len)
  }
}
