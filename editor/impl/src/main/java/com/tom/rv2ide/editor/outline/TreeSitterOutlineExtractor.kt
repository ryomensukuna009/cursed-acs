/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Tree-Sitter Fallback Outline Extractor for languages without active LSP.
 */

package com.tom.rv2ide.editor.outline

import com.tom.rv2ide.treesitter.TSNode
import com.tom.rv2ide.treesitter.TSTree

data class OutlineSymbol(
    val name: String,
    val kind: OutlineSymbolKind,
    val line: Int,              // 0-indexed line in editor
    val column: Int,
    val endLine: Int,
    val children: MutableList<OutlineSymbol> = mutableListOf()
)

enum class OutlineSymbolKind(val label: String, val iconEmoji: String) {
    CLASS("Class", "🏛"),
    INTERFACE("Interface", "⚡"),
    ENUM("Enum", "🔢"),
    METHOD("Method", "⚙"),
    FUNCTION("Function", "λ"),
    CONSTRUCTOR("Constructor", "🔨"),
    PROPERTY("Property", "📦"),
    FIELD("Field", "🔹"),
    IMPORT("Import", "📥"),
    DECLARATION("Symbol", "📍")
}

object TreeSitterOutlineExtractor {

    private val DECLARATION_TYPES = setOf(
        // Java & Kotlin
        "class_declaration", "interface_declaration", "enum_declaration",
        "method_declaration", "constructor_declaration", "field_declaration",
        "function_declaration", "property_declaration", "object_declaration",
        // C & C++
        "function_definition", "class_specifier", "struct_specifier", "declaration",
        // JavaScript & TypeScript
        "method_definition", "function_expression", "arrow_function",
        // Python
        "class_definition", "function_definition"
    )

    private val IGNORED_TYPES = setOf(
        "comment", "line_comment", "block_comment", "string", "string_literal",
        "character_literal", "number_literal"
    )

    fun extractOutlineFromSafeTree(tree: TSTree, sourceText: CharSequence): List<OutlineSymbol> {
        try {
            if (!tree.canAccess()) return extractRegexFallbackOutline(sourceText)
            val root = tree.rootNode ?: return extractRegexFallbackOutline(sourceText)
            if (!root.canAccess()) return extractRegexFallbackOutline(sourceText)
            val results = mutableListOf<OutlineSymbol>()
            traverseNode(root, sourceText, results)
            if (results.isNotEmpty()) {
                return results
            }
        } catch (_: Throwable) {}
        return extractRegexFallbackOutline(sourceText)
    }

    fun extractOutline(tree: TSTree?, sourceText: CharSequence): List<OutlineSymbol> {
        if (tree != null) {
            try {
                if (tree.canAccess()) {
                    val copiedTree = try {
                        tree.copy()
                    } catch (_: Throwable) {
                        null
                    }
                    if (copiedTree != null && copiedTree.canAccess()) {
                        try {
                            return extractOutlineFromSafeTree(copiedTree, sourceText)
                        } finally {
                            try {
                                copiedTree.close()
                            } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (_: Throwable) {
                // Catch native object access/lifecycle exceptions
            }
        }
        return try {
            extractRegexFallbackOutline(sourceText)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private val REGEX_DECLARATION = Regex("""^\s*(?:(?:public|protected|private|static|final|abstract|open|override|fun|def|function|class|interface|enum|object|val|var)\s+)+([A-Za-z0-9_]+)""")

    fun extractRegexFallbackOutline(sourceText: CharSequence): List<OutlineSymbol> {
        val results = mutableListOf<OutlineSymbol>()
        var lineNum = 0
        var lineStart = 0
        val len = sourceText.length
        while (lineStart < len) {
            var lineEnd = lineStart
            while (lineEnd < len && sourceText[lineEnd] != '\n' && sourceText[lineEnd] != '\r') {
                lineEnd++
            }
            val lineSub = sourceText.subSequence(lineStart, lineEnd).toString().trim()
            if (lineSub.isNotBlank() && !lineSub.startsWith("//") && !lineSub.startsWith("/*") && !lineSub.startsWith("*") && !lineSub.startsWith("#")) {
                if (lineSub.contains("class ") || lineSub.contains("interface ") || lineSub.contains("enum ") || lineSub.contains("fun ") || lineSub.contains("def ") || (lineSub.contains("(") && lineSub.contains(")") && (lineSub.endsWith("{") || lineSub.contains("{")))) {
                    val match = REGEX_DECLARATION.find(lineSub)
                    if (match != null) {
                        val symName = match.groupValues.lastOrNull { it.isNotBlank() } ?: match.value.trim()
                        val kind = when {
                            lineSub.contains("class ") -> OutlineSymbolKind.CLASS
                            lineSub.contains("interface ") -> OutlineSymbolKind.INTERFACE
                            lineSub.contains("enum ") -> OutlineSymbolKind.ENUM
                            lineSub.contains("fun ") || lineSub.contains("def ") || lineSub.contains("function ") -> OutlineSymbolKind.FUNCTION
                            else -> OutlineSymbolKind.METHOD
                        }
                        results.add(
                            OutlineSymbol(
                                name = symName,
                                kind = kind,
                                line = lineNum,
                                column = 0,
                                endLine = lineNum + 10
                            )
                        )
                    }
                }
            }
            lineNum++
            lineStart = if (lineEnd < len && sourceText[lineEnd] == '\r' && lineEnd + 1 < len && sourceText[lineEnd + 1] == '\n') lineEnd + 2 else lineEnd + 1
        }
        return results
    }

    private fun traverseNode(
        node: TSNode?,
        source: CharSequence,
        outputList: MutableList<OutlineSymbol>
    ) {
        if (node == null) return
        try {
            if (!node.canAccess()) return
            val type = node.type ?: return
            if (IGNORED_TYPES.contains(type)) return

            if (DECLARATION_TYPES.contains(type)) {
                val symbol = createSymbolFromNode(node, source)
                if (symbol != null) {
                    outputList.add(symbol)
                    val childCount = node.namedChildCount
                    for (i in 0 until childCount) {
                        if (!node.canAccess()) return
                        val child = node.getNamedChild(i) ?: continue
                        traverseNode(child, source, symbol.children)
                    }
                    return
                }
            }

            // Otherwise traverse children directly
            val childCount = node.namedChildCount
            for (i in 0 until childCount) {
                if (!node.canAccess()) return
                val child = node.getNamedChild(i) ?: continue
                traverseNode(child, source, outputList)
            }
        } catch (_: Throwable) {}
    }

    private fun createSymbolFromNode(node: TSNode, source: CharSequence): OutlineSymbol? {
        return try {
            if (!node.canAccess()) return null
            val type = node.type ?: return null
            val kind = when (type) {
                "class_declaration", "class_specifier", "class_definition" -> OutlineSymbolKind.CLASS
                "interface_declaration" -> OutlineSymbolKind.INTERFACE
                "enum_declaration" -> OutlineSymbolKind.ENUM
                "method_declaration", "method_definition" -> OutlineSymbolKind.METHOD
                "function_declaration", "function_definition" -> OutlineSymbolKind.FUNCTION
                "constructor_declaration" -> OutlineSymbolKind.CONSTRUCTOR
                "property_declaration" -> OutlineSymbolKind.PROPERTY
                "field_declaration" -> OutlineSymbolKind.FIELD
                else -> OutlineSymbolKind.DECLARATION
            }

            val name = extractNodeName(node, source) ?: return null
            val startPoint = node.startPoint ?: return null
            val endPoint = node.endPoint

            OutlineSymbol(
                name = name,
                kind = kind,
                line = startPoint.row,
                column = (startPoint.column / 2).coerceAtLeast(0),
                endLine = (endPoint?.row ?: startPoint.row).coerceAtLeast(startPoint.row)
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractNodeName(node: TSNode, source: CharSequence): String? {
        return try {
            if (!node.canAccess()) return null
            val nameNode = node.getChildByFieldName("name")
            if (nameNode != null && nameNode.canAccess()) {
                val name = getNodeText(nameNode, source).trim()
                if (name.isNotBlank()) return name
            }

            val childCount = node.namedChildCount
            for (i in 0 until childCount) {
                if (!node.canAccess()) return null
                val child = node.getNamedChild(i) ?: continue
                if (!child.canAccess()) continue
                val cType = child.type ?: continue
                if (cType == "identifier" || cType == "type_identifier" || cType == "name" || cType == "simple_identifier") {
                    val name = getNodeText(child, source).trim()
                    if (name.isNotBlank()) return name
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun getNodeText(node: TSNode, source: CharSequence): String {
        return try {
            if (!node.canAccess()) return ""
            val start = (node.startByte / 2).coerceAtLeast(0)
            val end = (node.endByte / 2).coerceAtMost(source.length)
            if (start < 0 || end <= start || end > source.length) return ""
            source.subSequence(start, end).toString()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Finds enclosing scope chain for breadcrumbs given a line in the editor.
     */
    fun findScopeChainAtLine(outline: List<OutlineSymbol>?, line: Int): List<OutlineSymbol> {
        if (outline.isNullOrEmpty() || line < 0) return emptyList()
        val chain = mutableListOf<OutlineSymbol>()
        fun searchLevel(symbols: List<OutlineSymbol>) {
            for (sym in symbols) {
                if (line >= sym.line && line <= sym.endLine) {
                    chain.add(sym)
                    if (sym.children.isNotEmpty()) {
                        searchLevel(sym.children)
                    }
                    break
                }
            }
        }
        try {
            searchLevel(outline)
        } catch (_: Throwable) {}
        return chain
    }
}
