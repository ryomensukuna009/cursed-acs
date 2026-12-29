/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.utils

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shared persistent log writer and root-cause extractor for all Gradle builds,
 * Offline NDK builds, and Project Initialization / Sync runs.
 *
 * All writes use atomic temp-file replacement and execute strictly on [Dispatchers.IO].
 */
object BuildLogErrorExtractor {

  const val LOGS_REL_DIR = ".acs/logs"
  const val BUILD_LOG_REL_PATH = ".acs/logs/last_build_output.txt"
  const val INIT_LOG_REL_PATH = ".acs/logs/last_init_output.txt"

  private const val MAX_PERSISTED_CHARS = 512_000
  private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  data class ExtractedLogErrors(
      val extractedErrors: List<String>,
      val summary: String,
      val tailLines: List<String>,
  )

  fun buildLogFile(projectRoot: File): File = File(projectRoot, BUILD_LOG_REL_PATH)

  fun initLogFile(projectRoot: File): File = File(projectRoot, INIT_LOG_REL_PATH)

  fun ensureLogsIgnored(projectRoot: File) {
    val gitIgnore = File(projectRoot, ".gitignore")
    if (gitIgnore.isFile) {
      appendIgnoreLineIfMissing(gitIgnore, "$LOGS_REL_DIR/")
    }
    removeLogsIgnoreFromAcsIgnore(projectRoot)
  }

  /**
   * Automatically removes any `.acs/logs/` (or bare auto-added `.acs/`) entry from `.acsignore`
   * so already-affected projects immediately allow agents to read build & init logs.
   */
  fun removeLogsIgnoreFromAcsIgnore(projectRoot: File) {
    val acsIgnore = File(projectRoot, ".acsignore")
    if (!acsIgnore.isFile) return
    runCatching {
      val lines = acsIgnore.readLines(Charsets.UTF_8)
      val cleaned = lines.filterNot { raw ->
        val t = raw.trim()
        t == "$LOGS_REL_DIR/" || t == LOGS_REL_DIR || t == "/$LOGS_REL_DIR/" || t == ".acs/" || t == ".acs"
      }
      if (cleaned.size != lines.size) {
        if (cleaned.all { it.isBlank() }) {
          acsIgnore.delete()
        } else {
          acsIgnore.writeText(cleaned.joinToString("\n") + "\n", Charsets.UTF_8)
        }
        com.tom.rv2ide.artificial.secrets.AcsIgnoreManager.invalidateCache(projectRoot)
      }
    }
  }

  private fun appendIgnoreLineIfMissing(ignoreFile: File, rule: String) {
    runCatching {
      val content = ignoreFile.readText(Charsets.UTF_8)
      val lines = content.lineSequence().map { it.trim() }.toSet()
      if (".acs/" in lines || rule in lines || "$LOGS_REL_DIR" in lines) return
      val prefix =
          if (content.isNotEmpty() && !content.endsWith("\n")) "$content\n" else content
      ignoreFile.writeText("$prefix$rule\n", Charsets.UTF_8)
    }
  }

  fun writeBuildLogAsync(
      projectRoot: File?,
      rawLog: String,
      headerMeta: String? = null,
  ) {
    if (projectRoot == null) return
    ioScope.launch { writeBuildLogAtomically(projectRoot, rawLog, headerMeta) }
  }

  fun writeInitLogAsync(
      projectRoot: File?,
      rawLog: String,
      headerMeta: String? = null,
  ) {
    if (projectRoot == null) return
    ioScope.launch { writeInitLogAtomically(projectRoot, rawLog, headerMeta) }
  }

  fun writeBuildLogAtomically(
      projectRoot: File?,
      rawLog: String,
      headerMeta: String? = null,
  ): File? {
    if (projectRoot == null || !projectRoot.isDirectory) return null
    return writeLogAtomically(buildLogFile(projectRoot), projectRoot, rawLog, headerMeta)
  }

  fun writeInitLogAtomically(
      projectRoot: File?,
      rawLog: String,
      headerMeta: String? = null,
  ): File? {
    if (projectRoot == null || !projectRoot.isDirectory) return null
    return writeLogAtomically(initLogFile(projectRoot), projectRoot, rawLog, headerMeta)
  }

  private fun writeLogAtomically(
      target: File,
      projectRoot: File,
      rawLog: String,
      headerMeta: String?,
  ): File? {
    return runCatching {
      ensureLogsIgnored(projectRoot)
      val parent = target.parentFile ?: return@runCatching null
      if (!parent.exists() && !parent.mkdirs()) return@runCatching null

      val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
      val trimmedRaw =
          if (rawLog.length > MAX_PERSISTED_CHARS) {
            "[... earlier output truncated; keeping trailing $MAX_PERSISTED_CHARS chars ...]\n" +
                rawLog.takeLast(MAX_PERSISTED_CHARS)
          } else {
            rawLog
          }
      val payload = buildString {
        appendLine("=== CURSED ACS Log Snapshot ($stamp) ===")
        if (!headerMeta.isNullOrBlank()) {
          appendLine(headerMeta.trim())
        }
        appendLine("========================================")
        appendLine(trimmedRaw.ifBlank { "(no output captured)" })
      }

      val tmp = File(parent, "${target.name}.tmp.${UUID.randomUUID().toString().take(8)}")
      tmp.writeText(payload, Charsets.UTF_8)
      if (!tmp.renameTo(target)) {
        target.writeText(payload, Charsets.UTF_8)
        tmp.delete()
      }
      target
    }.getOrNull()
  }

  fun extractErrors(
      rawOutput: String,
      maxErrorLines: Int = 50,
      maxTailLines: Int = 60,
  ): ExtractedLogErrors {
    if (rawOutput.isBlank()) {
      return ExtractedLogErrors(emptyList(), "", emptyList())
    }

    val allLines = rawOutput.lines()
    val tailLines =
        allLines
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .takeLast(maxTailLines)

    val extracted = ArrayList<String>(maxErrorLines)
    val seen = HashSet<String>()

    fun addLine(raw: String) {
      if (extracted.size >= maxErrorLines) return
      val clean = raw.trimEnd()
      if (clean.isBlank()) return
      if (isRepetitiveStackTraceFrame(clean.trim())) return
      val key = clean.trim()
      if (seen.add(key)) {
        extracted.add(clean.take(400))
      }
    }

    var whatWentWrongRemaining = 0
    for (line in allLines) {
      val trimmed = line.trim()
      if (trimmed.isEmpty()) {
        if (whatWentWrongRemaining > 0) whatWentWrongRemaining--
        continue
      }

      if (trimmed.startsWith("* What went wrong:") || trimmed == "What went wrong:") {
        addLine(trimmed)
        whatWentWrongRemaining = 14
        continue
      }

      if (whatWentWrongRemaining > 0) {
        if (trimmed.startsWith("* Try:") || trimmed.startsWith("BUILD FAILED")) {
          whatWentWrongRemaining = 0
        } else {
          addLine(line)
          whatWentWrongRemaining--
          continue
        }
      }

      if (isActionableErrorLine(trimmed)) {
        addLine(line)
      }
      if (extracted.size >= maxErrorLines) break
    }

    val summary =
        if (extracted.isNotEmpty()) {
          extracted.take(8).joinToString("\n").take(1400)
        } else {
          tailLines
              .filterNot { isNonErrorSummaryNoise(it.trim()) }
              .takeLast(8)
              .joinToString("\n")
              .take(900)
        }

    return ExtractedLogErrors(
        extractedErrors = extracted,
        summary = summary,
        tailLines = tailLines,
    )
  }

  /**
   * Returns true if [rawOutput] contains an authoritative Gradle / IDE build failure banner or task failure.
   */
  fun containsBuildFailureMarker(rawOutput: String): Boolean {
    if (rawOutput.isBlank()) return false
    return rawOutput.lineSequence().any { line ->
      val t = line.trim()
      t == "BUILD FAILED" ||
          t.startsWith("BUILD FAILED in ") ||
          t.startsWith("Execution failed for task ") ||
          t.contains("❌❌ ERROR:")
    }
  }

  fun isHonestBuildSuccess(toolIsSuccess: Boolean, rawOutput: String): Boolean {
    return toolIsSuccess && !containsBuildFailureMarker(rawOutput)
  }

  fun extractStructuredBuildErrors(
      rawOutput: String,
      diagnosticErrors: List<String> = emptyList(),
      fallbackError: String? = null,
      maxErrors: Int = 55,
  ): List<String> {
    val fromRaw = extractErrors(rawOutput, maxErrorLines = maxErrors, maxTailLines = 50).extractedErrors
    val combined = (diagnosticErrors + fromRaw).distinct().toMutableList()
    if (combined.isEmpty() && !fallbackError.isNullOrBlank()) {
      fallbackError.lines()
          .map { it.trim() }
          .filter { it.isNotBlank() && !isRepetitiveStackTraceFrame(it) }
          .take(20)
          .forEach { combined.add(it.take(360)) }
    }
    return combined.distinct().take(maxErrors)
  }

  private fun isRepetitiveStackTraceFrame(trimmed: String): Boolean {
    if (trimmed.startsWith("at ")) {
      val pkg = trimmed.removePrefix("at ").trimStart()
      return pkg.startsWith("org.gradle.") ||
          pkg.startsWith("java.") ||
          pkg.startsWith("javax.") ||
          pkg.startsWith("sun.") ||
          pkg.startsWith("jdk.") ||
          pkg.startsWith("kotlin.") ||
          pkg.startsWith("groovy.") ||
          pkg.startsWith("com.android.build.") ||
          pkg.startsWith("org.codehaus.") ||
          pkg.startsWith("worker.org.gradle.")
    }
    return Regex("""^\.\.\.\s*\d+\s+more$""").matches(trimmed)
  }

  private fun isNonErrorSummaryNoise(trimmed: String): Boolean {
    return trimmed.startsWith("CONFIGURE SUCCESSFUL") ||
        trimmed.startsWith("BUILD SUCCESSFUL") ||
        trimmed.startsWith("=== Gradle Tooling Output")
  }

  private fun isActionableErrorLine(trimmed: String): Boolean {
    if (trimmed.startsWith("===") && trimmed.endsWith("===")) return false
    if (isRepetitiveStackTraceFrame(trimmed)) return false
    val lower = trimmed.lowercase(Locale.ROOT)
    return trimmed.startsWith("ERROR:") ||
        trimmed.startsWith("FAILURE:") ||
        trimmed.startsWith("Execution failed for task") ||
        trimmed.startsWith("Caused by:") ||
        trimmed.startsWith("e: ") ||
        trimmed.contains("e: file://") ||
        trimmed.contains(": error:", ignoreCase = true) ||
        trimmed.startsWith("Workspace Setup Error:") ||
        trimmed.startsWith("Tooling API Failure:") ||
        trimmed.startsWith("Headless ProjectManagerImpl.setupProject failed:") ||
        lower.contains("workspacemodelbuilder") ||
        lower.contains("workspace model transformation failed") ||
        lower.startsWith("error:") ||
        lower.contains("ld.lld:") ||
        lower.contains("undefined reference") ||
        lower.contains("fatal error:") ||
        lower.contains("resourceexception") ||
        lower.contains("aapt2") && (lower.contains("error") || lower.contains("failed")) ||
        lower.contains("aapt:") ||
        lower.contains("is not a valid file-based resource name character") ||
        (trimmed.startsWith("> Task ") && trimmed.endsWith("FAILED")) ||
        lower.contains("could not resolve") ||
        lower.contains("could not determine") ||
        lower.contains("multiple build operations failed") ||
        lower.contains("unsupported class file major version") ||
        lower.contains("received status code 401") ||
        lower.contains("received status code 403") ||
        lower.contains("401 unauthorized") ||
        lower.contains("403 forbidden") ||
        lower.contains("outofmemoryerror") ||
        lower.contains("exception:") ||
        lower.contains("error enum:") ||
        lower.contains("failure enum:")
  }

  fun readTailFromFile(file: File?, maxLines: Int = 50): String {
    if (file == null || !file.isFile) return ""
    return runCatching {
      file.readLines(Charsets.UTF_8)
          .filter { it.isNotBlank() }
          .takeLast(maxLines)
          .joinToString("\n")
    }.getOrDefault("")
  }

  fun readLastBuildErrorSummary(projectRoot: File?): String? {
    if (projectRoot == null) return null
    val f = buildLogFile(projectRoot)
    if (!f.isFile) return null
    val content = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
    val extracted = extractErrors(content, maxErrorLines = 20, maxTailLines = 25)
    return extracted.summary.takeIf { it.isNotBlank() }
  }

  fun readLastInitErrorSummary(projectRoot: File?): String? {
    if (projectRoot == null) return null
    val f = initLogFile(projectRoot)
    if (!f.isFile) return null
    val content = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: return null
    val extracted = extractErrors(content, maxErrorLines = 20, maxTailLines = 25)
    return extracted.summary.takeIf { it.isNotBlank() }
  }

  fun buildFixWithAiLogContext(projectRoot: File?): String {
    if (projectRoot == null) return ""
    val buildFile = buildLogFile(projectRoot)
    val initFile = initLogFile(projectRoot)
    val buildSummary = readLastBuildErrorSummary(projectRoot)
    val initSummary = readLastInitErrorSummary(projectRoot)

    if (buildSummary.isNullOrBlank() && initSummary.isNullOrBlank() && !buildFile.isFile && !initFile.isFile) {
      return ""
    }

    return buildString {
      if (!buildSummary.isNullOrBlank()) {
        appendLine()
        appendLine("Extracted Build Errors:")
        appendLine(buildSummary)
      }
      if (!initSummary.isNullOrBlank()) {
        appendLine()
        appendLine("Extracted Project Init Errors:")
        appendLine(initSummary)
      }
      appendLine()
      appendLine(
          "Full log saved at `$BUILD_LOG_REL_PATH` (and `$INIT_LOG_REL_PATH`). " +
              "Read those log files first if you need complete stack traces or surrounding task output."
      )
    }
  }
}
