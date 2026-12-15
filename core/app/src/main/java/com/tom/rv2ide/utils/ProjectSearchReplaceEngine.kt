/*
 *  This file is part of AndroidCodeStudio (ROXUM-ACS).
 *  Transactional Project-Wide Search and Safe Batch Replacement with Rollback.
 */

package com.tom.rv2ide.utils

import com.blankj.utilcode.util.FileIOUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

data class FileMatch(
    val file: File,
    val line: Int,
    val originalLine: String,
    val replacedLine: String,
    val startIndex: Int,
    val length: Int
)

data class ProjectSearchResult(
    val query: String,
    val replacement: String,
    val totalMatches: Int,
    val affectedFiles: List<File>,
    val matchesByFile: Map<File, List<FileMatch>>
)

sealed class ReplaceTransactionResult {
    data class Success(val modifiedFileCount: Int, val totalReplacements: Int) : ReplaceTransactionResult()
    data class Failure(val error: Throwable, val rolledBackCount: Int) : ReplaceTransactionResult()
}

object ProjectSearchReplaceEngine {

    private val BINARY_EXTENSIONS = setOf(
        "png", "jpg", "jpeg", "webp", "gif", "ico",
        "jar", "aar", "zip", "tar", "gz", "apk", "dex",
        "class", "so", "dylib", "dll", "exe", "bin",
        "mp3", "wav", "ogg", "mp4", "pdf", "ttf", "otf"
    )

    private val DEFAULT_EXCLUDED_DIRS = setOf(
        "build", ".gradle", ".cxx", ".git", ".idea", "node_modules", "out"
    )

    fun isBinaryFile(file: File): Boolean {
        val ext = file.extension.lowercase()
        if (BINARY_EXTENSIONS.contains(ext)) return true
        return try {
            val bytes = ByteArray(512)
            val read = file.inputStream().use { it.read(bytes) }
            if (read > 0) {
                bytes.take(read).any { it == 0.toByte() }
            } else false
        } catch (_: Exception) {
            false
        }
    }

    suspend fun searchProject(
        query: String,
        replacement: String,
        targetDirs: List<File>,
        isRegex: Boolean,
        isCaseSensitive: Boolean,
        isWholeWord: Boolean,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        onProgress: ((currentFile: String, matchesFound: Int) -> Unit)? = null
    ): ProjectSearchResult = withContext(Dispatchers.IO) {
        if (query.isEmpty() || targetDirs.isEmpty()) {
            return@withContext ProjectSearchResult(query, replacement, 0, emptyList(), emptyMap())
        }

        val pattern = try {
            val regexStr = when {
                isRegex -> query
                isWholeWord -> "\\b${Pattern.quote(query)}\\b"
                else -> Pattern.quote(query)
            }
            val flags = if (isCaseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            Pattern.compile(regexStr, flags)
        } catch (e: Exception) {
            return@withContext ProjectSearchResult(query, replacement, 0, emptyList(), emptyMap())
        }

        val matchesByFile = mutableMapOf<File, MutableList<FileMatch>>()
        var totalCount = 0

        fun processDirectory(dir: File) {
            if (cancelFlag.get()) return
            if (!dir.exists() || !dir.isDirectory) return
            if (DEFAULT_EXCLUDED_DIRS.contains(dir.name)) return

            val files = dir.listFiles() ?: return
            for (f in files) {
                if (cancelFlag.get()) return
                if (f.isDirectory) {
                    processDirectory(f)
                } else if (f.isFile && !isBinaryFile(f)) {
                    onProgress?.invoke(f.name, totalCount)
                    val content = FileIOUtils.readFile2String(f, "UTF-8") ?: continue
                    if (!pattern.matcher(content).find()) continue

                    val lines = content.lines()
                    val repPreview = if (isRegex) replacement else java.util.regex.Matcher.quoteReplacement(replacement)
                    for (lineIdx in lines.indices) {
                        val lineStr = lines[lineIdx]
                        val matcher = pattern.matcher(lineStr)
                        while (matcher.find()) {
                            val start = matcher.start()
                            val end = matcher.end()
                            val replaced = try { matcher.replaceFirst(repPreview) } catch (_: Throwable) { lineStr }
                            val match = FileMatch(
                                file = f,
                                line = lineIdx + 1,
                                originalLine = lineStr,
                                replacedLine = replaced,
                                startIndex = start,
                                length = end - start
                            )
                            matchesByFile.getOrPut(f) { mutableListOf() }.add(match)
                            totalCount++
                        }
                    }
                }
            }
        }

        for (d in targetDirs) {
            processDirectory(d)
        }

        ProjectSearchResult(
            query = query,
            replacement = replacement,
            totalMatches = totalCount,
            affectedFiles = matchesByFile.keys.toList(),
            matchesByFile = matchesByFile
        )
    }

    /**
     * Executes atomic batch replacement across all affected files.
     * Backs up files prior to writing; if any write fails, rolls back completely.
     */
    suspend fun commitSafeBatchReplace(
        searchResult: ProjectSearchResult,
        isRegex: Boolean,
        isCaseSensitive: Boolean,
        isWholeWord: Boolean
    ): ReplaceTransactionResult = withContext(Dispatchers.IO) {
        val backups = mutableMapOf<File, ByteArray>()
        val successfullyWritten = mutableListOf<File>()

        try {
            // 1. Create in-memory backups
            for (file in searchResult.affectedFiles) {
                if (file.exists()) {
                    backups[file] = file.readBytes()
                }
            }

            val pattern = run {
                val regexStr = when {
                    isRegex -> searchResult.query
                    isWholeWord -> "\\b${Pattern.quote(searchResult.query)}\\b"
                    else -> Pattern.quote(searchResult.query)
                }
                val flags = if (isCaseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                Pattern.compile(regexStr, flags)
            }

            // 2. Perform replacements
            for (file in searchResult.affectedFiles) {
                val originalText = String(backups[file] ?: continue, StandardCharsets.UTF_8)
                val isCrlf = originalText.contains("\r\n")
                val repFinal = if (isRegex) searchResult.replacement else java.util.regex.Matcher.quoteReplacement(searchResult.replacement)
                val replacedText = pattern.matcher(originalText).replaceAll(repFinal)
                val finalText = if (isCrlf) {
                    replacedText.replace(Regex("(?<!\r)\n"), "\r\n")
                } else replacedText

                file.writeText(finalText, StandardCharsets.UTF_8)
                successfullyWritten.add(file)
            }

            // 3. Notify editor synchronizer to reload open tabs
            for (file in successfullyWritten) {
                try {
                    com.tom.rv2ide.editor.sync.EditorSyncManager.notifyFileModified(file)
                } catch (_: Throwable) {}
            }

            ReplaceTransactionResult.Success(
                modifiedFileCount = successfullyWritten.size,
                totalReplacements = searchResult.totalMatches
            )
        } catch (e: Exception) {
            // Rollback on failure!
            var rollbackCount = 0
            for (file in successfullyWritten) {
                val backupBytes = backups[file]
                if (backupBytes != null) {
                    try {
                        file.writeBytes(backupBytes)
                        rollbackCount++
                    } catch (_: Throwable) {}
                }
            }
            ReplaceTransactionResult.Failure(error = e, rolledBackCount = rollbackCount)
        }
    }
}
