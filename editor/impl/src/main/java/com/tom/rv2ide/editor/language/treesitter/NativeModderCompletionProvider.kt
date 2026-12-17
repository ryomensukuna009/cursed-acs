/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 */

package com.tom.rv2ide.editor.language.treesitter

import com.tom.rv2ide.lsp.models.CompletionItem
import com.tom.rv2ide.lsp.models.CompletionItemKind
import com.tom.rv2ide.lsp.models.InsertTextFormat
import com.tom.rv2ide.lsp.models.MatchLevel
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * High-speed native C/C++, JNI, ImGui, Hook, EGL/OpenGL, NDK build, and Java/Kotlin overlay
 * completion engine with local header/symbol indexing and camelCase/fuzzy subsequence scoring.
 */
object NativeModderCompletionProvider {

  data class ModderCandidate(
    val label: String,
    val insertText: String,
    val badge: String,
    val signature: String,
    val description: String,
    val kind: CompletionItemKind,
    val isSnippet: Boolean = insertText.contains("\${")
  )

  private data class CachedHeaderSymbols(
    val lastModified: Long,
    val symbols: List<ModderCandidate>
  )

  private val headerCache = ConcurrentHashMap<String, CachedHeaderSymbols>()

  private val STRUCT_OR_CLASS_REGEX =
    Regex("""\b(?:class|struct|enum(?:\s+class)?)\s+([A-Za-z_][A-Za-z0-9_]*)""")
  private val DEFINE_REGEX =
    Regex("""^\s*#\s*define\s+([A-Za-z_][A-Za-z0-9_]*)(?:\(([^)]*)\))?(?:\s+(.+))?$""", RegexOption.MULTILINE)
  private val FUNCTION_REGEX =
    Regex("""^(?!\s*(?:if|for|while|switch|catch|return|else)\b)\s*(?:[A-Za-z_][A-Za-z0-9_:*&<>\s]+?\s+)([A-Za-z_][A-Za-z0-9_]*)\s*\(([^;{}]{0,120})\)\s*(?:const\s*)?(?:\{|;)""", RegexOption.MULTILINE)
  private val OFFSET_CONST_REGEX =
    Regex("""\b(?:static\s+|inline\s+|constexpr\s+|const\s+|extern\s+)*(?:uintptr_t|uint64_t|uint32_t|int|float|double|bool|void\s*\*|auto)\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;]{1,40});""")
  private val INCLUDE_LOCAL_REGEX =
    Regex("""^\s*#\s*include\s+"([^"]+)"""", RegexOption.MULTILINE)

  fun completeCpp(
    content: ContentReference,
    position: CharPosition,
    filePath: String?
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()

    val prefix = extractPrefix(lineToCursor)
    val trimmedEnd = lineToCursor.trimEnd()
    val isArrow = trimmedEnd.endsWith("->") || lineToCursor.substringBeforeLast(prefix, lineToCursor).endsWith("->")
    val isScope = trimmedEnd.endsWith("::") || lineToCursor.substringBeforeLast(prefix, lineToCursor).endsWith("::")
    val isDot = trimmedEnd.endsWith(".") || lineToCursor.substringBeforeLast(prefix, lineToCursor).endsWith(".")
    val isPreproc = lineToCursor.trimStart().startsWith("#")

    if (prefix.isBlank() && !isArrow && !isScope && !isDot && !isPreproc) {
      return emptyList()
    }

    val localSymbols = collectLocalSymbols(content.toString(), filePath)
    val allCandidates = LinkedHashMap<String, ModderCandidate>(MODDER_CATALOG.size + localSymbols.size)
    // Local project symbols take precedence on exact name
    for (sym in localSymbols) {
      allCandidates.putIfAbsent(sym.label, sym)
    }
    for (item in MODDER_CATALOG) {
      allCandidates.putIfAbsent(item.label, item)
    }

    val scopeQualifier = extractQualifierBefore(lineToCursor, prefix, "::")
    val memberObject = extractQualifierBefore(lineToCursor, prefix, "->")
      ?: extractQualifierBefore(lineToCursor, prefix, ".")

    val scored = ArrayList<Pair<Int, CompletionItem>>(64)
    for (candidate in allCandidates.values) {
      val matchTier = computeCandidateMatchTier(
        candidate = candidate,
        prefix = prefix,
        isPreproc = isPreproc,
        isScope = isScope,
        scopeQualifier = scopeQualifier,
        isMemberAccess = isArrow || isDot,
        memberObject = memberObject
      ) ?: continue

      val item = CompletionItem().apply {
        ideLabel = candidate.label
        detail = "[${candidate.badge}] ${candidate.description}"
        overrideTypeText = candidate.signature
        insertText = candidate.insertText
        ideSortText = "${matchTier.toString().padStart(2, '0')}_${candidate.label}"
        insertTextFormat =
          if (candidate.isSnippet) InsertTextFormat.SNIPPET else InsertTextFormat.PLAIN_TEXT
        completionKind = candidate.kind
        matchLevel = when {
          prefix.isEmpty() -> MatchLevel.CASE_INSENSITIVE_PREFIX
          candidate.label.startsWith(prefix) -> MatchLevel.CASE_SENSITIVE_PREFIX
          candidate.label.startsWith(prefix, ignoreCase = true) -> MatchLevel.CASE_INSENSITIVE_PREFIX
          else -> MatchLevel.PARTIAL_MATCH
        }
        editHandler = CppEditHandler(candidate.label, candidate.insertText)
      }
      scored.add(matchTier to item)
    }

    scored.sortWith(compareBy<Pair<Int, CompletionItem>> { it.first }.thenBy { it.second.ideLabel.length }.thenBy { it.second.ideLabel })
    return scored.take(70).map { it.second }
  }

  fun completeNdkBuild(
    fileName: String,
    content: ContentReference,
    position: CharPosition
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val prefix = extractPrefix(lineToCursor)
    if (prefix.isEmpty() && !lineToCursor.trimEnd().endsWith(":=")) return emptyList()

    val lowerName = fileName.lowercase(Locale.ROOT)
    val pool = when {
      lowerName == "application.mk" -> APPLICATION_MK_CATALOG
      lowerName.endsWith(".cmake") || lowerName == "cmakelists.txt" -> CMAKE_CATALOG
      else -> ANDROID_MK_CATALOG
    }
    val out = ArrayList<Pair<Int, CompletionItem>>()
    for (c in pool) {
      val tier = computeScore(c.label, prefix, c.description) ?: continue
      out.add(
        tier to CompletionItem().apply {
          ideLabel = c.label
          detail = "[${c.badge}] ${c.description}"
          overrideTypeText = c.signature
          insertText = c.insertText
          ideSortText = "${tier.toString().padStart(2, '0')}_${c.label}"
          insertTextFormat = if (c.isSnippet) InsertTextFormat.SNIPPET else InsertTextFormat.PLAIN_TEXT
          completionKind = c.kind
          matchLevel = CompletionItem.matchLevel(c.label, prefix)
          editHandler = CppEditHandler(c.label, c.insertText)
        }
      )
    }
    out.sortBy { it.first }
    return out.map { it.second }
  }

  fun completeJvmOverlayBridge(
    isKotlin: Boolean,
    content: ContentReference,
    position: CharPosition
  ): List<CompletionItem> {
    val lineText = content.getLine(position.line)
    val safeCol = position.column.coerceIn(0, lineText.length)
    val lineToCursor = lineText.subSequence(0, safeCol).toString()
    val prefix = extractPrefix(lineToCursor)
    if (prefix.length < 2) return emptyList()

    val pool = if (isKotlin) KOTLIN_OVERLAY_BRIDGE else JAVA_OVERLAY_BRIDGE
    val out = ArrayList<Pair<Int, CompletionItem>>()
    for (c in pool) {
      val tier = computeScore(c.label, prefix, c.description) ?: continue
      out.add(
        tier to CompletionItem().apply {
          ideLabel = c.label
          detail = "[${c.badge}] ${c.description}"
          overrideTypeText = c.signature
          insertText = c.insertText
          ideSortText = "9_${tier}_${c.label}"
          insertTextFormat = if (c.isSnippet) InsertTextFormat.SNIPPET else InsertTextFormat.PLAIN_TEXT
          completionKind = c.kind
          matchLevel = CompletionItem.matchLevel(c.label, prefix)
          editHandler = CppEditHandler(c.label, c.insertText)
        }
      )
    }
    out.sortBy { it.first }
    return out.map { it.second }
  }

  private fun extractPrefix(lineToCursor: String): String {
    var i = lineToCursor.length
    while (i > 0) {
      val c = lineToCursor[i - 1]
      if (c.isLetterOrDigit() || c == '_' || c == '#' || c == '$' || c == ':') {
        i--
      } else {
        break
      }
    }
    return lineToCursor.substring(i)
  }

  private fun extractQualifierBefore(lineToCursor: String, prefix: String, op: String): String? {
    val beforePrefix = if (prefix.isNotEmpty() && lineToCursor.endsWith(prefix)) {
      lineToCursor.dropLast(prefix.length)
    } else {
      lineToCursor.trimEnd()
    }
    if (!beforePrefix.endsWith(op)) return null
    val raw = beforePrefix.dropLast(op.length).takeLastWhile { it.isLetterOrDigit() || it == '_' || it == '(' || it == ')' }
    return raw.trimEnd('(', ')').ifBlank { null }
  }

  private fun computeCandidateMatchTier(
    candidate: ModderCandidate,
    prefix: String,
    isPreproc: Boolean,
    isScope: Boolean,
    scopeQualifier: String?,
    isMemberAccess: Boolean,
    memberObject: String?
  ): Int? {
    val label = candidate.label

    if (isPreproc) {
      if (!label.startsWith("#") && candidate.badge != "MAC") return null
      val cleanPrefix = prefix.removePrefix("#")
      val cleanLabel = label.removePrefix("#")
      if (cleanPrefix.isEmpty()) return 1
      return computeScore(cleanLabel, cleanPrefix, candidate.description)
    }

    if (isScope) {
      val q = scopeQualifier
      if (!q.isNullOrBlank()) {
        if (!label.startsWith("$q::", ignoreCase = true)) return null
        val memberPrefix = prefix.substringAfterLast("::")
        if (memberPrefix.isEmpty()) return 0
        val memberName = label.substringAfter("$q::")
        return computeScore(memberName, memberPrefix, candidate.description)
      } else if (label.contains("::")) {
        return computeScore(label, prefix, candidate.description)
      }
      return null
    }

    if (isMemberAccess) {
      val mPrefix = prefix.substringAfterLast("->").substringAfterLast(".")
      val isJniEnv = memberObject?.contains("env", ignoreCase = true) == true
      val isDrawList = memberObject?.contains("draw", ignoreCase = true) == true ||
        memberObject?.contains("dl", ignoreCase = true) == true ||
        memberObject?.contains("DrawList", ignoreCase = true) == true
      val isIo = memberObject?.equals("io", ignoreCase = true) == true

      val relevant = when {
        isJniEnv -> candidate.badge == "JNI" && label.contains("env->")
        isDrawList -> candidate.badge == "IMGUI" && label.contains("Add")
        isIo -> candidate.badge == "IMGUI" && label.contains("GetIO")
        else -> candidate.badge in setOf("JNI", "IMGUI", "FN", "VAR")
      }
      if (!relevant && mPrefix.isEmpty()) return null
      if (mPrefix.isEmpty()) return if (relevant) 0 else 4
      val memberTarget = label.substringAfterLast("->").substringAfterLast(".")
      return computeScore(memberTarget, mPrefix, candidate.description)
    }

    if (prefix.isBlank()) return null
    return computeScore(label, prefix, candidate.description)
  }

  private fun computeScore(label: String, prefix: String, description: String): Int? {
    if (prefix.isEmpty()) return 4
    val cleanQuery = prefix.trim()
    val tail = label.substringAfterLast("::").substringAfterLast("->").substringAfterLast(".")

    if (label.startsWith(cleanQuery)) return 0
    if (label.startsWith(cleanQuery, ignoreCase = true)) return 1
    if (tail.startsWith(cleanQuery)) return 2
    if (tail.startsWith(cleanQuery, ignoreCase = true)) return 3

    // CamelCase / separator initials match: e.g., "igcb" -> "ImGui::Checkbox", "w2s" -> "WorldToScreen"
    if (cleanQuery.length >= 2 && matchesInitials(label, cleanQuery)) {
      return 4
    }

    if (tail.contains(cleanQuery, ignoreCase = true)) return 5
    if (label.contains(cleanQuery, ignoreCase = true)) return 6

    // Ordered fuzzy subsequence on tail or full label (require >= 2 chars)
    if (cleanQuery.length >= 2 && isOrderedSubsequence(label, cleanQuery)) {
      return 7
    }

    if (cleanQuery.length >= 3 && description.contains(cleanQuery, ignoreCase = true)) {
      return 8
    }
    return null
  }

  private fun matchesInitials(target: String, query: String): Boolean {
    val initials = StringBuilder()
    var prevSep = true
    for (c in target) {
      when {
        c == '_' || c == ':' || c == '.' || c == '-' || c == '>' -> prevSep = true
        c.isUpperCase() || c.isDigit() || prevSep -> {
          initials.append(c.lowercaseChar())
          prevSep = false
        }
        else -> prevSep = false
      }
    }
    val initStr = initials.toString()
    val q = query.lowercase(Locale.ROOT)
    return isOrderedSubsequence(initStr, q)
  }

  private fun isOrderedSubsequence(target: String, query: String): Boolean {
    var qi = 0
    val ql = query.length
    val qLower = query.lowercase(Locale.ROOT)
    for (c in target) {
      if (qi < ql && c.lowercaseChar() == qLower[qi]) {
        qi++
        if (qi == ql) return true
      }
    }
    return false
  }

  private fun collectLocalSymbols(currentText: String, filePath: String?): List<ModderCandidate> {
    val out = ArrayList<ModderCandidate>(48)
    val seen = HashSet<String>()

    fun addUnique(c: ModderCandidate) {
      if (seen.add(c.label)) out.add(c)
    }

    // 1. Fast scan of current editor buffer
    scanBufferSymbols(currentText, "LOCAL").forEach(::addUnique)

    // 2. Scan locally #include "..." headers relative to current file & project jni/cpp directories
    val currentFile = filePath?.let { File(it) } ?: return out
    val parentDir = currentFile.parentFile ?: return out
    val searchRoots = buildList {
      add(parentDir)
      parentDir.parentFile?.let { p ->
        add(File(p, "include"))
        add(File(p, "jni"))
        add(File(p, "cpp"))
      }
    }.distinct()

    val includePaths = INCLUDE_LOCAL_REGEX.findAll(currentText).map { it.groupValues[1] }.take(20).toList()
    var scannedFiles = 0
    for (inc in includePaths) {
      if (scannedFiles >= 24) break
      val resolved = searchRoots.asSequence().map { File(it, inc) }.firstOrNull { it.isFile && it.length() < 180_000L }
      if (resolved != null) {
        scannedFiles++
        getOrIndexHeaderFile(resolved).forEach(::addUnique)
      }
    }

    // Also scan sibling headers in the same directory (up to 12 small headers)
    parentDir.listFiles()?.asSequence()
      ?.filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("h", "hpp", "hh") && it.length() < 120_000L && it != currentFile }
      ?.take(12)
      ?.forEach { hdr ->
        getOrIndexHeaderFile(hdr).forEach(::addUnique)
      }

    return out
  }

  private fun getOrIndexHeaderFile(file: File): List<ModderCandidate> {
    val key = file.absolutePath
    val mod = file.lastModified()
    val cached = headerCache[key]
    if (cached != null && cached.lastModified == mod) {
      return cached.symbols
    }
    val text = try { file.readText() } catch (_: Throwable) { return emptyList() }
    val syms = scanBufferSymbols(text, file.name)
    headerCache[key] = CachedHeaderSymbols(mod, syms)
    return syms
  }

  private fun scanBufferSymbols(text: String, sourceName: String): List<ModderCandidate> {
    val list = ArrayList<ModderCandidate>(32)
    val trimmedText = if (text.length > 150_000) text.substring(0, 150_000) else text

    STRUCT_OR_CLASS_REGEX.findAll(trimmedText).take(60).forEach { m ->
      val name = m.groupValues[1]
      if (name.length >= 2) {
        list.add(
          ModderCandidate(
            label = name,
            insertText = name,
            badge = "VAR",
            signature = "type ($sourceName)",
            description = "Local type from $sourceName",
            kind = CompletionItemKind.CLASS,
            isSnippet = false
          )
        )
      }
    }

    DEFINE_REGEX.findAll(trimmedText).take(60).forEach { m ->
      val name = m.groupValues[1]
      val args = m.groupValues[2]
      val valPreview = m.groupValues[3].trim().take(28)
      val insert = if (args.isNotBlank()) "$name(\${1:${args.substringBefore(',').trim()}})" else name
      list.add(
        ModderCandidate(
          label = name,
          insertText = insert,
          badge = "MAC",
          signature = valPreview.ifBlank { "macro" },
          description = "#define in $sourceName",
          kind = CompletionItemKind.VALUE,
          isSnippet = args.isNotBlank()
        )
      )
    }

    OFFSET_CONST_REGEX.findAll(trimmedText).take(80).forEach { m ->
      val name = m.groupValues[1]
      val rhs = m.groupValues[2].trim().take(24)
      list.add(
        ModderCandidate(
          label = name,
          insertText = name,
          badge = "VAR",
          signature = rhs,
          description = "Local variable/offset ($sourceName)",
          kind = CompletionItemKind.VARIABLE,
          isSnippet = false
        )
      )
    }

    FUNCTION_REGEX.findAll(trimmedText).take(80).forEach { m ->
      val fn = m.groupValues[1]
      val params = m.groupValues[2].trim()
      if (fn !in setOf("if", "for", "while", "switch", "return", "sizeof", "alignof")) {
        val snippetText = if (params.isBlank() || params == "void") "$fn()" else "$fn(\${1:${params.substringBefore(',').trim().substringAfterLast(' ')}})"
        list.add(
          ModderCandidate(
            label = fn,
            insertText = snippetText,
            badge = "FN",
            signature = "(${params.take(26)})",
            description = "Local function ($sourceName)",
            kind = CompletionItemKind.FUNCTION,
            isSnippet = snippetText.contains("\${")
          )
        )
      }
    }

    return list
  }

  private val MODDER_CATALOG = listOf(
    // === ImGui & DrawList ===
    ModderCandidate("ImGui::Begin", "ImGui::Begin(\"\${1:Window}\", &\${2:p_open}, \${3:ImGuiWindowFlags_None})", "IMGUI", "bool (name, *open, flags)", "Start ImGui window", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::End", "ImGui::End();", "IMGUI", "void ()", "End ImGui window", CompletionItemKind.FUNCTION, false),
    ModderCandidate("ImGui::Checkbox", "ImGui::Checkbox(\"\${1:Enable}\", &\${2:enabled})", "IMGUI", "bool (label, *v)", "Toggle boolean option", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::SliderFloat", "ImGui::SliderFloat(\"\${1:FOV}\", &\${2:value}, \${3:0.0f}, \${4:360.0f}, \"%.1f\")", "IMGUI", "bool (label, *v, min, max)", "Float slider control", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::SliderInt", "ImGui::SliderInt(\"\${1:Amount}\", &\${2:value}, \${3:0}, \${4:100})", "IMGUI", "bool (label, *v, min, max)", "Integer slider control", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::Combo", "ImGui::Combo(\"\${1:Target Bone}\", &\${2:selected}, \${3:items}, IM_ARRAYSIZE(\${3:items}))", "IMGUI", "bool (label, *curr, items)", "Dropdown combo selector", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::RadioButton", "ImGui::RadioButton(\"\${1:Option}\", &\${2:mode}, \${3:0})", "IMGUI", "bool (label, *v, v_button)", "Radio mode button", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::Button", "if (ImGui::Button(\"\${1:Action}\", ImVec2(\${2:0}, \${3:0}))) {\n    \${4}\n}", "IMGUI", "bool (label, size)", "Clickable action button", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::ColorEdit4", "ImGui::ColorEdit4(\"\${1:ESP Color}\", (float*)&\${2:color}, ImGuiColorEditFlags_NoInputs)", "IMGUI", "bool (label, float col[4])", "RGBA color picker", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::InputText", "ImGui::InputText(\"\${1:Input}\", \${2:buf}, IM_ARRAYSIZE(\${2:buf}))", "IMGUI", "bool (label, buf, size)", "Editable text field", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::BeginTabBar", "if (ImGui::BeginTabBar(\"\${1:Tabs}\")) {\n    if (ImGui::BeginTabItem(\"\${2:ESP}\")) {\n        \${3}\n        ImGui::EndTabItem();\n    }\n    ImGui::EndTabBar();\n}", "IMGUI", "bool (str_id)", "Tabbed menu bar", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::BeginTabItem", "if (ImGui::BeginTabItem(\"\${1:Tab}\")) {\n    \${2}\n    ImGui::EndTabItem();\n}", "IMGUI", "bool (label)", "Tab page item", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::CollapsingHeader", "if (ImGui::CollapsingHeader(\"\${1:Section}\")) {\n    \${2}\n}", "IMGUI", "bool (label)", "Collapsible section header", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::Separator", "ImGui::Separator();", "IMGUI", "void ()", "Horizontal divider line", CompletionItemKind.FUNCTION, false),
    ModderCandidate("ImGui::SameLine", "ImGui::SameLine(\${1:0.0f}, \${2:-1.0f});", "IMGUI", "void (offset_x, spacing)", "Place next widget inline", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::Spacing", "ImGui::Spacing();", "IMGUI", "void ()", "Vertical spacer", CompletionItemKind.FUNCTION, false),
    ModderCandidate("ImGui::PushStyleColor", "ImGui::PushStyleColor(\${1:ImGuiCol_Button}, \${2:ImVec4(0.18f, 0.25f, 0.45f, 1.0f)})", "IMGUI", "void (idx, col)", "Push style color override", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::PopStyleColor", "ImGui::PopStyleColor(\${1:1});", "IMGUI", "void (count)", "Restore pushed style color", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::PushStyleVar", "ImGui::PushStyleVar(\${1:ImGuiStyleVar_FrameRounding}, \${2:6.0f})", "IMGUI", "void (idx, val)", "Push float/vec style var", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::PopStyleVar", "ImGui::PopStyleVar(\${1:1});", "IMGUI", "void (count)", "Restore pushed style var", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList", "ImGui::GetBackgroundDrawList()", "IMGUI", "ImDrawList* ()", "Draw ESP behind menus", CompletionItemKind.FUNCTION, false),
    ModderCandidate("ImGui::GetForegroundDrawList", "ImGui::GetForegroundDrawList()", "IMGUI", "ImDrawList* ()", "Draw overlay above all windows", CompletionItemKind.FUNCTION, false),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddLine", "ImGui::GetBackgroundDrawList()->AddLine(ImVec2(\${1:x1}, \${2:y1}), ImVec2(\${3:x2}, \${4:y2}), \${5:IM_COL32(255, 255, 255, 255)}, \${6:1.5f});", "IMGUI", "void (p1, p2, col, thick)", "Draw snapline / bone line", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddRect", "ImGui::GetBackgroundDrawList()->AddRect(ImVec2(\${1:x}, \${2:y}), ImVec2(\${3:x2}, \${4:y2}), \${5:IM_COL32(0, 255, 180, 255)}, \${6:0.0f}, 0, \${7:1.5f});", "IMGUI", "void (min, max, col, rnd)", "Draw ESP bounding box", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddRectFilled", "ImGui::GetBackgroundDrawList()->AddRectFilled(ImVec2(\${1:x}, \${2:y}), ImVec2(\${3:x2}, \${4:y2}), \${5:IM_COL32(16, 20, 28, 200)}, \${6:4.0f});", "IMGUI", "void (min, max, col, rnd)", "Draw filled box / HP bar", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddCircle", "ImGui::GetBackgroundDrawList()->AddCircle(ImVec2(\${1:cx}, \${2:cy}), \${3:radius}, \${4:IM_COL32(255, 255, 255, 200)}, \${5:48}, \${6:1.5f});", "IMGUI", "void (center, r, col, segs)", "Draw FOV / radar circle", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddCircleFilled", "ImGui::GetBackgroundDrawList()->AddCircleFilled(ImVec2(\${1:cx}, \${2:cy}), \${3:3.0f}, \${4:IM_COL32(255, 64, 64, 255)});", "IMGUI", "void (center, r, col)", "Draw filled dot / head point", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetBackgroundDrawList()->AddText", "ImGui::GetBackgroundDrawList()->AddText(ImVec2(\${1:x}, \${2:y}), \${3:IM_COL32(255, 255, 255, 255)}, \"\${4:Text}\");", "IMGUI", "void (pos, col, text)", "Draw ESP name / distance label", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGui::GetIO", "ImGuiIO& io = ImGui::GetIO();", "IMGUI", "ImGuiIO& ()", "Access ImGui display size & input IO", CompletionItemKind.SNIPPET),
    ModderCandidate("ImVec2", "ImVec2(\${1:x}, \${2:y})", "IMGUI", "struct (float x, y)", "2D float vector for ImGui", CompletionItemKind.SNIPPET),
    ModderCandidate("ImVec4", "ImVec4(\${1:1.0f}, \${2:1.0f}, \${3:1.0f}, \${4:1.0f})", "IMGUI", "struct (r, g, b, a)", "4D float / RGBA vector for ImGui", CompletionItemKind.SNIPPET),
    ModderCandidate("IM_COL32", "IM_COL32(\${1:255}, \${2:255}, \${3:255}, \${4:255})", "MAC", "uint32 (r, g, b, a)", "Pack 8-bit RGBA into ImU32", CompletionItemKind.SNIPPET),
    ModderCandidate("ImGuiStyleDarkObsidian", "ImGuiStyle& style = ImGui::GetStyle();\nstyle.WindowRounding = 8.0f;\nstyle.FrameRounding = 6.0f;\nstyle.WindowBorderSize = 1.0f;\nstyle.Colors[ImGuiCol_WindowBg] = ImVec4(0.08f, 0.10f, 0.13f, 0.96f);\nstyle.Colors[ImGuiCol_Border] = ImVec4(0.16f, 0.19f, 0.24f, 1.0f);", "SNIP", "ImGui Style", "Apply Obsidian dark theme to ImGui", CompletionItemKind.SNIPPET),

    // === JNI & Android Native ===
    ModderCandidate("JNI_OnLoad", "JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {\n    JNIEnv* env = nullptr;\n    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {\n        return JNI_ERR;\n    }\n    \${1}\n    return JNI_VERSION_1_6;\n}", "JNI", "jint (JavaVM*, void*)", "JNI library entry point", CompletionItemKind.SNIPPET),
    ModderCandidate("RegisterNatives", "static const JNINativeMethod methods[] = {\n    {\"\${1:nativeInit}\", \"\${2:()V}\", reinterpret_cast<void*>(\${3:nativeInitFunc})}\n};\njclass cls = env->FindClass(\"\${4:com/example/OverlayService}\");\nenv->RegisterNatives(cls, methods, sizeof(methods) / sizeof(methods[0]));", "JNI", "jint (jclass, methods, n)", "Register JNI native methods table", CompletionItemKind.SNIPPET),
    ModderCandidate("JNINativeMethod", "{\"\${1:methodName}\", \"\${2:()V}\", reinterpret_cast<void*>(\${3:fnPtr})}", "JNI", "struct {name, sig, fnPtr}", "JNI native method descriptor", CompletionItemKind.SNIPPET),
    ModderCandidate("JNIEXPORT_FN", "extern \"C\" JNIEXPORT \${1:void} JNICALL\nJava_\${2:com_example_App}_\${3:nativeMethod}(JNIEnv* env, jobject thiz\${4}) {\n    \${5}\n}", "JNI", "JNIEXPORT function", "Standard JNI exported C function", CompletionItemKind.SNIPPET),
    ModderCandidate("env->FindClass", "env->FindClass(\"\${1:java/lang/String}\")", "JNI", "jclass (const char* name)", "Lookup JVM class descriptor", CompletionItemKind.SNIPPET),
    ModderCandidate("env->GetMethodID", "env->GetMethodID(\${1:clazz}, \"\${2:methodName}\", \"\${3:()V}\")", "JNI", "jmethodID (cls, name, sig)", "Lookup Java instance method", CompletionItemKind.SNIPPET),
    ModderCandidate("env->GetStaticMethodID", "env->GetStaticMethodID(\${1:clazz}, \"\${2:methodName}\", \"\${3:()V}\")", "JNI", "jmethodID (cls, name, sig)", "Lookup Java static method", CompletionItemKind.SNIPPET),
    ModderCandidate("env->GetFieldID", "env->GetFieldID(\${1:clazz}, \"\${2:fieldName}\", \"\${3:I}\")", "JNI", "jfieldID (cls, name, sig)", "Lookup Java instance field", CompletionItemKind.SNIPPET),
    ModderCandidate("env->NewStringUTF", "env->NewStringUTF(\"\${1:text}\")", "JNI", "jstring (const char*)", "Convert C UTF-8 string to jstring", CompletionItemKind.SNIPPET),
    ModderCandidate("env->GetStringUTFChars", "const char* \${1:str} = env->GetStringUTFChars(\${2:jstr}, nullptr);\n\${3}\nenv->ReleaseStringUTFChars(\${2:jstr}, \${1:str});", "JNI", "const char* + Release", "Safe RAII-style jstring read & release", CompletionItemKind.SNIPPET),
    ModderCandidate("AttachCurrentThread", "JNIEnv* env = nullptr;\njbool attached = false;\nif (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {\n    if (g_vm->AttachCurrentThread(&env, nullptr) == JNI_OK) attached = true;\n}\n\${1}\nif (attached) g_vm->DetachCurrentThread();", "JNI", "JavaVM->AttachCurrentThread", "Safely attach worker thread to JVM", CompletionItemKind.SNIPPET),
    ModderCandidate("__android_log_print", "__android_log_print(\${1:ANDROID_LOG_INFO}, \"\${2:MOD}\", \"\${3:%s}\", \${4:msg});", "NDK", "int (prio, tag, fmt, ...)", "Write to Android logcat", CompletionItemKind.SNIPPET),
    ModderCandidate("LOGI", "#define LOG_TAG \"\${1:CURSED_MOD}\"\n#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)\n#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)", "MAC", "Logcat macros", "Define LOGI / LOGE macros", CompletionItemKind.SNIPPET),
    ModderCandidate("pthread_create", "pthread_t \${1:tid};\npthread_create(&\${1:tid}, nullptr, [](void*) -> void* {\n    \${2}\n    return nullptr;\n}, nullptr);", "NDK", "int (tid, attr, fn, arg)", "Spawn background POSIX worker thread", CompletionItemKind.SNIPPET),
    ModderCandidate("dlopen_dlsym", "void* \${1:handle} = dlopen(\"\${2:libil2cpp.so}\", RTLD_NOW);\nvoid* \${3:sym} = \${1:handle} ? dlsym(\${1:handle}, \"\${4:il2cpp_domain_get}\") : nullptr;", "HOOK", "dlopen + dlsym", "Load shared library & resolve symbol", CompletionItemKind.SNIPPET),
    ModderCandidate("dl_iterate_phdr", "dl_iterate_phdr([](struct dl_phdr_info* info, size_t, void* data) -> int {\n    if (info->dlpi_name && strstr(info->dlpi_name, \"\${1:libil2cpp.so}\")) {\n        *reinterpret_cast<uintptr_t*>(data) = info->dlpi_addr;\n        return 1;\n    }\n    return 0;\n}, &\${2:baseAddr});", "HOOK", "int (callback, data)", "Locate loaded library base via phdr", CompletionItemKind.SNIPPET),
    ModderCandidate("mprotect", "long page = sysconf(_SC_PAGESIZE);\nuintptr_t aligned = \${1:addr} & ~(page - 1);\nmprotect(reinterpret_cast<void*>(aligned), page, PROT_READ | PROT_WRITE | PROT_EXEC);", "HOOK", "int (addr, len, prot)", "Update memory page RWX permissions", CompletionItemKind.SNIPPET),
    ModderCandidate("findLibraryBase", "uintptr_t FindLibraryBase(const char* libName) {\n    FILE* fp = fopen(\"/proc/self/maps\", \"r\");\n    if (!fp) return 0;\n    char line[512];\n    uintptr_t addr = 0;\n    while (fgets(line, sizeof(line), fp)) {\n        if (strstr(line, libName)) {\n            addr = static_cast<uintptr_t>(strtoull(line, nullptr, 16));\n            break;\n        }\n    }\n    fclose(fp);\n    return addr;\n}", "HOOK", "uintptr_t (const char*)", "/proc/self/maps base address finder", CompletionItemKind.SNIPPET),
    ModderCandidate("sleep_for_ms", "std::this_thread::sleep_for(std::chrono::milliseconds(\${1:100}));", "NDK", "chrono sleep", "Sleep current thread safely", CompletionItemKind.SNIPPET),

    // === Hooking, Memory & Offsets ===
    ModderCandidate("DobbyHook", "DobbyHook(reinterpret_cast<void*>(\${1:targetAddr}), reinterpret_cast<void*>(&\${2:hook_Fn}), reinterpret_cast<void**>(&\${3:orig_Fn}));", "HOOK", "int (addr, replace, orig)", "Install Dobby inline hook", CompletionItemKind.SNIPPET),
    ModderCandidate("MSHookFunction", "MSHookFunction(reinterpret_cast<void*>(\${1:targetAddr}), reinterpret_cast<void*>(&\${2:hook_Fn}), reinterpret_cast<void**>(&\${3:orig_Fn}));", "HOOK", "void (addr, hook, orig)", "Install Substrate ARM32/ARM64 hook", CompletionItemKind.SNIPPET),
    ModderCandidate("A64HookFunction", "A64HookFunction(reinterpret_cast<void*>(\${1:targetAddr}), reinterpret_cast<void*>(&\${2:hook_Fn}), reinterpret_cast<void**>(&\${3:orig_Fn}));", "HOOK", "void (addr, hook, orig)", "Install And64InlineHook on arm64-v8a", CompletionItemKind.SNIPPET),
    ModderCandidate("hook_trampoline", "static \${1:void} (*orig_\${2:Target})(\${3:void* instance}) = nullptr;\nstatic \${1:void} hook_\${2:Target}(\${3:void* instance}) {\n    if (instance != nullptr) {\n        \${4}\n    }\n    return orig_\${2:Target}(\${5:instance});\n}", "HOOK", "orig + hook pair", "Full trampoline hook function pair", CompletionItemKind.SNIPPET),
    ModderCandidate("MemoryPatch::createWithHex", "MemoryPatch::createWithHex(\"\${1:libil2cpp.so}\", \${2:0x0}, \"\${3:00 00 A0 E3 1E FF 2F E1}\").Modify();", "HOOK", "MemoryPatch (lib, off, hex)", "KittyMemory hex byte patch", CompletionItemKind.SNIPPET),
    ModderCandidate("KittyMemory::getLibraryBaseMap", "KittyMemory::getLibraryBaseMap(\"\${1:libil2cpp.so}\")", "HOOK", "ProcMap (libName)", "Resolve KittyMemory base ProcMap", CompletionItemKind.SNIPPET),
    ModderCandidate("KittyMemory::getAbsoluteAddress", "KittyMemory::getAbsoluteAddress(\"\${1:libil2cpp.so}\", \${2:0x0})", "HOOK", "uintptr_t (lib, offset)", "Calculate runtime address from RVA", CompletionItemKind.SNIPPET),
    ModderCandidate("Read<T>", "template <typename T>\ninline T Read(uintptr_t addr) {\n    return addr > 0x10000 ? *reinterpret_cast<const T*>(addr) : T{};\n}", "HOOK", "T (uintptr_t addr)", "Null-safe typed pointer reader", CompletionItemKind.SNIPPET),
    ModderCandidate("Write<T>", "template <typename T>\ninline void Write(uintptr_t addr, const T& val) {\n    if (addr > 0x10000) *reinterpret_cast<T*>(addr) = val;\n}", "HOOK", "void (uintptr_t, T)", "Null-safe typed pointer writer", CompletionItemKind.SNIPPET),
    ModderCandidate("ptr_chain_check", "uintptr_t \${1:ptr} = *reinterpret_cast<uintptr_t*>(\${2:base} + \${3:offset});\nif (\${1:ptr} == 0) return;", "HOOK", "null-safe chain", "Guard against invalid dereference", CompletionItemKind.SNIPPET),
    ModderCandidate("reinterpret_cast", "reinterpret_cast<\${1:uintptr_t}>(\${2:ptr})", "SNIP", "cast<T>(expr)", "Low-level pointer reinterpretation cast", CompletionItemKind.SNIPPET),
    ModderCandidate("offsetof", "offsetof(\${1:StructType}, \${2:field})", "MAC", "size_t (type, member)", "Compile-time struct field byte offset", CompletionItemKind.SNIPPET),
    ModderCandidate("std::atomic", "std::atomic<\${1:bool}> \${2:g_Ready}{\${3:false}};", "VAR", "std::atomic<T>", "Thread-safe atomic state flag", CompletionItemKind.SNIPPET),

    // === Unity / IL2CPP / 3D Math / OpenGL & EGL ===
    ModderCandidate("Vector2", "struct Vector2 { float x, y; };", "VAR", "struct (x, y)", "2D float coordinates struct", CompletionItemKind.SNIPPET),
    ModderCandidate("Vector3", "struct Vector3 {\n    float x, y, z;\n    float Distance(const Vector3& o) const {\n        float dx = x - o.x, dy = y - o.y, dz = z - o.z;\n        return sqrtf(dx * dx + dy * dy + dz * dz);\n    }\n};", "VAR", "struct (x, y, z)", "3D Unity Vector3 with Distance()", CompletionItemKind.SNIPPET),
    ModderCandidate("Vector4", "struct Vector4 { float x, y, z, w; };", "VAR", "struct (x, y, z, w)", "4D clip/homogenous vector", CompletionItemKind.SNIPPET),
    ModderCandidate("Quaternion", "struct Quaternion { float x, y, z, w; };", "VAR", "struct (x, y, z, w)", "Unity rotation quaternion", CompletionItemKind.SNIPPET),
    ModderCandidate("Matrix4x4", "struct Matrix4x4 { float m[4][4]; };", "VAR", "struct (4x4 float)", "4x4 view-projection matrix", CompletionItemKind.SNIPPET),
    ModderCandidate("WorldToScreen", "bool WorldToScreen(const Vector3& world, Vector2& screen, const float m[16], int width, int height) {\n    float w = world.x * m[3] + world.y * m[7] + world.z * m[11] + m[15];\n    if (w < 0.01f) return false;\n    float x = world.x * m[0] + world.y * m[4] + world.z * m[8] + m[12];\n    float y = world.x * m[1] + world.y * m[5] + world.z * m[9] + m[13];\n    screen.x = (width * 0.5f) * (1.0f + x / w);\n    screen.y = (height * 0.5f) * (1.0f - y / w);\n    return true;\n}", "FN", "bool (world, &screen, m[16])", "3D-to-2D ESP projection helper", CompletionItemKind.SNIPPET),
    ModderCandidate("Il2CppObject", "struct Il2CppObject { void* klass; void* monitor; };", "VAR", "IL2CPP base object", "Managed IL2CPP object header", CompletionItemKind.CLASS),
    ModderCandidate("Il2CppString", "struct Il2CppString {\n    Il2CppObject object;\n    int32_t length;\n    uint16_t chars[1];\n};", "VAR", "IL2CPP UTF-16 string", "Managed IL2CPP string layout", CompletionItemKind.SNIPPET),
    ModderCandidate("Il2CppArray", "template <typename T>\nstruct monoArray {\n    Il2CppObject obj;\n    void* bounds;\n    size_t max_length;\n    T m_Items[1];\n    int32_t getLength() const { return static_cast<int32_t>(max_length); }\n    T getItem(int i) const { return m_Items[i]; }\n};", "VAR", "IL2CPP / Mono Array<T>", "Generic managed array template", CompletionItemKind.SNIPPET),
    ModderCandidate("eglSwapBuffers_hook", "static EGLBoolean (*orig_eglSwapBuffers)(EGLDisplay dpy, EGLSurface surface) = nullptr;\nstatic EGLBoolean hook_eglSwapBuffers(EGLDisplay dpy, EGLSurface surface) {\n    \${1:// Initialize ImGui once and render frame here}\n    return orig_eglSwapBuffers(dpy, surface);\n}", "GL", "EGL hook trampoline", "Hook eglSwapBuffers for ImGui render", CompletionItemKind.SNIPPET),
    ModderCandidate("glViewport", "glViewport(0, 0, \${1:width}, \${2:height});", "GL", "void (x, y, w, h)", "Set OpenGL viewport dimensions", CompletionItemKind.SNIPPET),
    ModderCandidate("glGetIntegerv", "GLint \${1:viewport}[4];\nglGetIntegerv(GL_VIEWPORT, \${1:viewport});", "GL", "void (pname, GLint*)", "Read current OpenGL viewport", CompletionItemKind.SNIPPET),

    // === Modern C++ Essentials ===
    ModderCandidate("for_range", "for (const auto& \${1:item} : \${2:container}) {\n    \${3}\n}", "SNIP", "range-based for", "Iterate C++ container by const ref", CompletionItemKind.SNIPPET),
    ModderCandidate("for_index", "for (size_t \${1:i} = 0; \${1:i} < \${2:count}; ++\${1:i}) {\n    \${3}\n}", "SNIP", "indexed for", "Index loop from 0 to count", CompletionItemKind.SNIPPET),
    ModderCandidate("if_nullptr_return", "if (\${1:ptr} == nullptr) return\${2};", "SNIP", "null guard", "Early return if pointer is null", CompletionItemKind.SNIPPET),
    ModderCandidate("std::vector", "std::vector<\${1:uintptr_t}> \${2:items};", "VAR", "std::vector<T>", "Dynamic contiguous array", CompletionItemKind.SNIPPET),
    ModderCandidate("std::string", "std::string \${1:text} = \"\${2}\";", "VAR", "std::string", "Standard C++ string", CompletionItemKind.SNIPPET),
    ModderCandidate("std::unordered_map", "std::unordered_map<\${1:std::string}, \${2:uintptr_t}> \${3:map};", "VAR", "std::unordered_map<K, V>", "Hash map container", CompletionItemKind.SNIPPET),
    ModderCandidate("std::lock_guard", "std::lock_guard<std::mutex> \${1:lock}(\${2:g_mutex});", "SNIP", "RAII mutex lock", "Scoped mutex lock guard", CompletionItemKind.SNIPPET),
    ModderCandidate("#pragma once", "#pragma once\n", "MAC", "header guard", "Single-inclusion header pragma", CompletionItemKind.KEYWORD, false),
    ModderCandidate("#ifndef_guard", "#ifndef \${1:HEADER_H}\n#define \${1:HEADER_H}\n\n\${2}\n\n#endif // \${1:HEADER_H}\n", "MAC", "classic #ifndef guard", "Standard C/C++ header guard", CompletionItemKind.SNIPPET)
  )

  private val ANDROID_MK_CATALOG = listOf(
    ModderCandidate("ndk_module", "LOCAL_PATH := $(call my-dir)\n\ninclude $(CLEAR_VARS)\n\nLOCAL_MODULE := \${1:modmenu}\nLOCAL_SRC_FILES := \${2:main.cpp}\nLOCAL_C_INCLUDES := $(LOCAL_PATH)/include\nLOCAL_CPPFLAGS := -std=c++17 -O2 -fvisibility=hidden\nLOCAL_LDLIBS := -llog -landroid -lEGL -lGLESv3\n\ninclude $(BUILD_SHARED_LIBRARY)\n", "NDK", "Full Android.mk module", "Complete native shared library template", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_PATH", "LOCAL_PATH := $(call my-dir)", "NDK", "Android.mk root", "Define current directory as LOCAL_PATH", CompletionItemKind.KEYWORD, false),
    ModderCandidate("include $(CLEAR_VARS)", "include $(CLEAR_VARS)", "NDK", "Reset LOCAL_* vars", "Clear previous module variables", CompletionItemKind.KEYWORD, false),
    ModderCandidate("LOCAL_MODULE", "LOCAL_MODULE := \${1:modmenu}", "NDK", "Output .so name", "Set output shared library name", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_SRC_FILES", "LOCAL_SRC_FILES := \${1:main.cpp}", "NDK", "Source files list", "List C/C++ source files to compile", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_C_INCLUDES", "LOCAL_C_INCLUDES := $(LOCAL_PATH)/\${1:include}", "NDK", "Header search dirs", "Additional header include directories", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_CPPFLAGS", "LOCAL_CPPFLAGS := -std=c++17 -O2 -Wall", "NDK", "C++ compiler flags", "Flags passed to C++ compiler", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_CFLAGS", "LOCAL_CFLAGS := -Wno-error=format-security -fPIC", "NDK", "C/C++ compiler flags", "Flags passed to C and C++ compilers", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_LDLIBS", "LOCAL_LDLIBS := -llog -landroid -lEGL -lGLESv3", "NDK", "System link libs", "Link Android system NDK libraries", CompletionItemKind.SNIPPET),
    ModderCandidate("LOCAL_STATIC_LIBRARIES", "LOCAL_STATIC_LIBRARIES := \${1:dobby}", "NDK", "Static deps", "Link prebuilt/local static libraries", CompletionItemKind.SNIPPET),
    ModderCandidate("include $(BUILD_SHARED_LIBRARY)", "include $(BUILD_SHARED_LIBRARY)", "NDK", "Build .so artifact", "Compile module as shared library", CompletionItemKind.KEYWORD, false),
    ModderCandidate("include $(BUILD_STATIC_LIBRARY)", "include $(BUILD_STATIC_LIBRARY)", "NDK", "Build .a archive", "Compile module as static library", CompletionItemKind.KEYWORD, false)
  )

  private val APPLICATION_MK_CATALOG = listOf(
    ModderCandidate("ndk_application_template", "APP_ABI := arm64-v8a armeabi-v7a\nAPP_STL := c++_static\nAPP_PLATFORM := android-24\nAPP_OPTIM := release\n", "NDK", "Application.mk preset", "Recommended ABIs and STL settings", CompletionItemKind.SNIPPET),
    ModderCandidate("APP_ABI", "APP_ABI := \${1:arm64-v8a armeabi-v7a}", "NDK", "Target CPU ABIs", "Select arm64-v8a / armeabi-v7a / x86_64", CompletionItemKind.SNIPPET),
    ModderCandidate("APP_STL", "APP_STL := \${1:c++_static}", "NDK", "C++ STL runtime", "c++_static or c++_shared", CompletionItemKind.SNIPPET),
    ModderCandidate("APP_PLATFORM", "APP_PLATFORM := android-\${1:24}", "NDK", "Min Android API", "Target Android NDK API level", CompletionItemKind.SNIPPET),
    ModderCandidate("APP_OPTIM", "APP_OPTIM := \${1:release}", "NDK", "Build optimization", "release or debug", CompletionItemKind.SNIPPET)
  )

  private val CMAKE_CATALOG = listOf(
    ModderCandidate("cmake_minimum_required", "cmake_minimum_required(VERSION \${1:3.22.1})", "NDK", "CMake version", "Declare minimum CMake version", CompletionItemKind.SNIPPET),
    ModderCandidate("cmake_shared_template", "cmake_minimum_required(VERSION 3.22.1)\nproject(\"\${1:modmenu}\")\n\nadd_library(\${1:modmenu} SHARED \${2:src/main.cpp})\n\ntarget_include_directories(\${1:modmenu} PRIVATE \${3:src/include})\n\nfind_library(log-lib log)\ntarget_link_libraries(\${1:modmenu} \${log-lib} android EGL GLESv3)\n", "NDK", "Full CMakeLists.txt", "Native Android shared library setup", CompletionItemKind.SNIPPET),
    ModderCandidate("add_library", "add_library(\${1:native-lib} SHARED \${2:main.cpp})", "NDK", "Define library target", "Create SHARED or STATIC CMake target", CompletionItemKind.SNIPPET),
    ModderCandidate("target_include_directories", "target_include_directories(\${1:native-lib} PRIVATE \${2:include})", "NDK", "Target includes", "Add include dirs to CMake target", CompletionItemKind.SNIPPET),
    ModderCandidate("target_link_libraries", "target_link_libraries(\${1:native-lib} \${2:log android EGL GLESv3})", "NDK", "Target link libs", "Link libraries against CMake target", CompletionItemKind.SNIPPET),
    ModderCandidate("find_library", "find_library(\${1:log-lib} \${2:log})", "NDK", "Locate NDK library", "Find prebuilt Android NDK system lib", CompletionItemKind.SNIPPET)
  )

  private val JAVA_OVERLAY_BRIDGE = listOf(
    ModderCandidate("System.loadLibrary", "static {\n    System.loadLibrary(\"\${1:modmenu}\");\n}", "JNI", "Load native .so", "Load native shared library at class init", CompletionItemKind.SNIPPET),
    ModderCandidate("native_method_java", "public static native \${1:void} \${2:nativeInit}(\${3});", "JNI", "JNI declaration", "Declare Java native method bridge", CompletionItemKind.SNIPPET),
    ModderCandidate("WindowManager.LayoutParams", "WindowManager.LayoutParams \${1:params} = new WindowManager.LayoutParams(\n    WindowManager.LayoutParams.WRAP_CONTENT,\n    WindowManager.LayoutParams.WRAP_CONTENT,\n    android.os.Build.VERSION.SDK_INT >= 26\n        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY\n        : WindowManager.LayoutParams.TYPE_PHONE,\n    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,\n    android.graphics.PixelFormat.TRANSLUCENT\n);", "SNIP", "Overlay WindowParams", "Create floating Android overlay params", CompletionItemKind.SNIPPET),
    ModderCandidate("Settings.canDrawOverlays", "if (android.os.Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(\${1:context})) {\n    android.content.Intent intent = new android.content.Intent(\n        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,\n        android.net.Uri.parse(\"package:\" + \${1:context}.getPackageName())\n    );\n    \${1:context}.startActivity(intent);\n}", "SNIP", "Overlay permission check", "Check and request SYSTEM_ALERT_WINDOW", CompletionItemKind.SNIPPET),
    ModderCandidate("OverlayServiceJava", "public class \${1:OverlayService} extends android.app.Service {\n    @Override public android.os.IBinder onBind(android.content.Intent intent) { return null; }\n    @Override public void onCreate() {\n        super.onCreate();\n        \${2}\n    }\n}", "SNIP", "Android Overlay Service", "Background service hosting overlay UI", CompletionItemKind.SNIPPET)
  )

  private val KOTLIN_OVERLAY_BRIDGE = listOf(
    ModderCandidate("System.loadLibrary", "companion object {\n    init {\n        System.loadLibrary(\"\${1:modmenu}\")\n    }\n}", "JNI", "Load native .so", "Load native shared library on init", CompletionItemKind.SNIPPET),
    ModderCandidate("external fun", "private external fun \${1:nativeInit}(\${2}): \${3:Unit}", "JNI", "Kotlin JNI bridge", "Declare Kotlin external JNI function", CompletionItemKind.SNIPPET),
    ModderCandidate("WindowManager.LayoutParams", "val \${1:params} = android.view.WindowManager.LayoutParams(\n    android.view.WindowManager.LayoutParams.WRAP_CONTENT,\n    android.view.WindowManager.LayoutParams.WRAP_CONTENT,\n    if (android.os.Build.VERSION.SDK_INT >= 26)\n        android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY\n    else\n        android.view.WindowManager.LayoutParams.TYPE_PHONE,\n    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,\n    android.graphics.PixelFormat.TRANSLUCENT\n)", "SNIP", "Overlay WindowParams", "Create floating Android overlay params", CompletionItemKind.SNIPPET),
    ModderCandidate("Settings.canDrawOverlays", "if (android.os.Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(\${1:this})) {\n    startActivity(\n        android.content.Intent(\n            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,\n            android.net.Uri.parse(\"package:\$packageName\")\n        )\n    )\n}", "SNIP", "Overlay permission check", "Check and request SYSTEM_ALERT_WINDOW", CompletionItemKind.SNIPPET),
    ModderCandidate("OverlayServiceKt", "class \${1:OverlayService} : android.app.Service() {\n    override fun onBind(intent: android.content.Intent?): android.os.IBinder? = null\n    override fun onCreate() {\n        super.onCreate()\n        \${2}\n    }\n}", "SNIP", "Android Overlay Service", "Background service hosting overlay UI", CompletionItemKind.SNIPPET)
  )
}
