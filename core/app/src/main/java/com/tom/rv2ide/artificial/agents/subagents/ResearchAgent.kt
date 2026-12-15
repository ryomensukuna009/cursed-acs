package com.tom.rv2ide.artificial.agents.subagents

import android.content.Context
import com.tom.rv2ide.artificial.coding.AcsRepoMap
import com.tom.rv2ide.artificial.coding.ProjectDependencyInspector
import com.tom.rv2ide.artificial.tools.WebSearchManager
import com.tom.rv2ide.artificial.tools.SafeUrlFetcher
import com.tom.rv2ide.artificial.transport.CitationItem
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Result data from autonomous research step.
 */
data class ResearchResult(
    val query: String,
    val summary: String,
    val relevantFiles: List<String>,
    val symbolsFound: List<String>,
    val documentationSnippets: List<String>,
    val citations: List<CitationItem>,
    val durationMs: Long = 0L
)

/**
 * Autonomous Research Agent: performs codebase inspection, symbol queries,
 * repository map indexing, dependency analysis, and web search/doc lookups.
 */
class ResearchAgent(
    private val context: Context,
    private val webSearchManager: WebSearchManager? = null,
    private val safeUrlFetcher: SafeUrlFetcher? = null
) {
    suspend fun conductResearch(
        query: String,
        projectRoot: File?,
        explicitWebSearch: Boolean = false,
        onStatus: ((String) -> Unit)? = null
    ): ResearchResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        onStatus?.invoke("Researching codebase and context...")

        val relevantFiles = mutableListOf<String>()
        val symbolsFound = mutableListOf<String>()
        val docSnippets = mutableListOf<String>()
        val citations = mutableListOf<CitationItem>()
        val summaryBuilder = StringBuilder()

        // 1. Codebase exploration & Repo Map
        if (projectRoot != null && projectRoot.exists()) {
            try {
                val keywords = extractKeywords(query)
                val allSymbols = AcsRepoMap.scanProject(projectRoot)

                for (fs in allSymbols) {
                    for (sym in fs.symbols) {
                        if (keywords.any { sym.name.contains(it, ignoreCase = true) }) {
                            if (!symbolsFound.contains(sym.name)) {
                                symbolsFound.add(sym.name)
                            }
                            if (!relevantFiles.contains(fs.relativePath)) {
                                relevantFiles.add(fs.relativePath)
                            }
                        }
                    }
                }

                // Also search by filename/extension
                projectRoot.walkTopDown()
                    .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "xml" || it.extension == "gradle") }
                    .take(200)
                    .forEach { file ->
                        val relPath = file.relativeTo(projectRoot).path.replace('\\', '/')
                        if (keywords.any { file.name.contains(it, ignoreCase = true) }) {
                            if (!relevantFiles.contains(relPath)) {
                                relevantFiles.add(relPath)
                            }
                        }
                    }

                // Inspect dependencies and architecture
                val inspection = ProjectDependencyInspector.inspectProjectForPrompt(projectRoot, query)
                if (inspection.contextPromptBlock.isNotBlank()) {
                    docSnippets.add("Project Context:\n" + inspection.contextPromptBlock.take(1500))
                }
            } catch (_: Exception) {}
        }

        // 2. Web search and documentation lookup if requested or enabled
        val shouldSearchWeb = explicitWebSearch || (webSearchManager?.getConfig()?.enabled == true)
        if (shouldSearchWeb && webSearchManager != null) {
            onStatus?.invoke("Querying technical documentation...")
            try {
                val searchRes = webSearchManager.search(query = query, limitOverride = 5)
                for (hit in searchRes.results) {
                    citations.add(CitationItem(title = hit.title, url = hit.url, snippet = hit.snippet))
                    docSnippets.add("[Doc] ${hit.title}: ${hit.snippet}")
                }
            } catch (_: Exception) {}
        }

        val totalMs = System.currentTimeMillis() - startTime
        summaryBuilder.append("Identified ${relevantFiles.size} relevant file(s) and ${symbolsFound.size} symbol(s)")
        if (citations.isNotEmpty()) {
            summaryBuilder.append(", with ${citations.size} external documentation citation(s)")
        }
        summaryBuilder.append(".")

        ResearchResult(
            query = query,
            summary = summaryBuilder.toString(),
            relevantFiles = relevantFiles.take(15),
            symbolsFound = symbolsFound.take(20),
            documentationSnippets = docSnippets,
            citations = citations,
            durationMs = totalMs
        )
    }

    private fun extractKeywords(query: String): List<String> {
        val stopWords = setOf("the", "a", "an", "and", "or", "in", "on", "at", "to", "for", "with", "is", "are", "make", "create", "fix", "update", "how", "what", "where", "file", "code", "app", "this", "that")
        return query.split(Regex("""[^a-zA-Z0-9_]"""))
            .filter { it.length >= 3 && !stopWords.contains(it.lowercase()) }
            .distinct()
            .take(8)
    }
}
