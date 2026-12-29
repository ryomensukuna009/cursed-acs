package com.tom.rv2ide.artificial.secrets

import android.content.Context
import com.tom.rv2ide.artificial.preferences.AIAgentPreferences
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Enforces `.acsignore` + built-in safe credential excludes across repo maps, file search,
 * file reads, directory listings, and `@` file attachments so sensitive files never leak to cloud LLMs.
 */
object AcsIgnoreManager {

    const val PREF_SECRET_GUARD_ENABLED = "pref_secret_guard_acsignore_enabled"

    val DEFAULT_SAFE_PATTERNS = listOf(
        "local.properties",
        "*.jks",
        "*.keystore",
        "*.p12",
        "google-services.json",
        ".env",
        ".env.*"
    )

    private data class Rule(
        val pattern: String,
        val isNegation: Boolean,
        val dirOnly: Boolean,
        val regex: Regex,
        val matchBasenameOnly: Boolean
    )

    private data class CachedRules(
        val ignoreFileMtime: Long,
        val ignoreFileExists: Boolean,
        val rules: List<Rule>
    )

    private val cache = ConcurrentHashMap<String, CachedRules>()

    fun invalidateCache(projectRoot: File? = null) {
        if (projectRoot == null) {
            cache.clear()
        } else {
            val key = runCatching { projectRoot.canonicalPath }.getOrDefault(projectRoot.absolutePath)
            cache.remove(key)
        }
    }

    fun isEnabled(context: Context? = null): Boolean {
        val ctx = context?.applicationContext
            ?: runCatching { com.tom.rv2ide.app.IDEApplication.instance.applicationContext }.getOrNull()
            ?: return true
        val prefs = ctx.getSharedPreferences(AIAgentPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(PREF_SECRET_GUARD_ENABLED, true)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(AIAgentPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(PREF_SECRET_GUARD_ENABLED, enabled).apply()
    }

    fun getIgnoreFile(projectRoot: File): File = File(projectRoot, ".acsignore")

    fun getDefaultIgnoreTemplate(): String = """
        # CURSED ACS .acsignore — files matching these patterns are blocked from cloud LLM reads, search, RepoMap & @ attachments.
        # Built-in defaults are always active when Secret Guard is enabled; use !pattern to un-ignore if needed.
        local.properties
        *.jks
        *.keystore
        *.p12
        google-services.json
        .env
        .env.*
        *.pem
        *.key
        secrets/
    """.trimIndent() + "\n"

    fun blockedMessage(path: String): String = "[Blocked by .acsignore: $path]"

    /**
     * Explicit allowlist for IDE diagnostic/build/init logs so agents and users can ALWAYS
     * inspect `.acs/logs/last_build_output.txt`, `.acs/logs/last_init_output.txt`, and siblings,
     * even if a project's `.acsignore` contains `.acs/` or `*.log` or `*.txt`.
     */
    fun isExplicitlyWhitelistedRelativePath(relativePath: String): Boolean {
        val normPath = relativePath.trim().replace('\\', '/').trimStart('/')
        if (normPath == ".acs/logs" || normPath.startsWith(".acs/logs/")) return true
        val norm = relativePath.replace('\\', '/').trimStart('/').trimEnd('/')
        return norm == ".acs/logs" || norm.startsWith(".acs/logs/")
    }

    /**
     * Stricter check for files manually attached by the user (`@file` / attachment chips):
     * blocks only sensitive secret patterns (`.env*`, `*.keystore`, `*.jks`, `*.p12`,
     * `google-services.json`, `*.pem`, `*.key`, `secrets/`, `local.properties` / secret patterns),
     * never blocking `.acs/logs/` or non-secret code/config files.
     */
    fun isSensitiveSecretFile(projectRoot: File?, file: File, context: Context? = null): Boolean {
        if (!isEnabled(context)) return false
        val rel = if (projectRoot != null) {
            runCatching { file.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(file.name)
        } else {
            file.name
        }
        val norm = rel.replace('\\', '/').trimStart('/').trimEnd('/')
        if (norm.isEmpty() || isExplicitlyWhitelistedRelativePath(norm)) return false
        val fileName = norm.substringAfterLast('/')
        val secretDefaults = listOf(
            "local.properties",
            "*.jks",
            "*.keystore",
            "*.p12",
            "google-services.json",
            ".env",
            ".env.*",
            "*.pem",
            "*.key",
            "secrets/"
        )
        val rules = secretDefaults.mapNotNull { compileRule(it) }
        val userSecretLines = if (projectRoot != null) {
            val f = getIgnoreFile(projectRoot)
            if (f.isFile) {
                runCatching {
                    f.readLines(Charsets.UTF_8).filter { line ->
                        val t = line.trim()
                        val tl = t.lowercase(java.util.Locale.ROOT)
                        t.isNotEmpty() && !t.startsWith("#") && (
                            tl.contains("secret") ||
                                tl.contains("token") ||
                                tl.contains("credential") ||
                                tl.contains("password") ||
                                tl.contains("apikey") ||
                                tl.contains("api_key") ||
                                tl.contains(".env") ||
                                tl.contains(".jks") ||
                                tl.contains(".keystore") ||
                                tl.contains(".p12") ||
                                tl.contains(".pem") ||
                                tl.contains(".key") ||
                                tl.contains("google-services")
                            )
                    }
                }.getOrDefault(emptyList()).mapNotNull { compileRule(it) }
            } else emptyList()
        } else emptyList()

        for (rule in (rules + userSecretLines)) {
            if (rule.dirOnly && !file.isDirectory) {
                val segments = norm.split('/')
                if (segments.dropLast(1).any { seg -> rule.regex.matches(seg) || rule.regex.matches("$seg/") }) {
                    return !rule.isNegation
                }
                continue
            }
            val matched = if (rule.matchBasenameOnly) {
                rule.regex.matches(fileName) || norm.split('/').any { rule.regex.matches(it) }
            } else {
                rule.regex.matches(norm)
            }
            if (matched) return !rule.isNegation
        }
        return false
    }

    fun isIgnored(projectRoot: File?, file: File, context: Context? = null): Boolean {
        val rawNorm = file.absolutePath.replace('\\', '/')
        if (rawNorm.endsWith("/.acs/logs") || rawNorm.contains("/.acs/logs/")) return false
        val canonNorm = runCatching { file.canonicalPath.replace('\\', '/') }.getOrNull()
        if (canonNorm != null && (canonNorm.endsWith("/.acs/logs") || canonNorm.contains("/.acs/logs/"))) return false
        if (projectRoot != null) {
            val relFromCanon = runCatching {
                val rootCanon = projectRoot.canonicalFile
                val fileCanon = file.canonicalFile
                fileCanon.relativeToOrNull(rootCanon)?.path?.replace('\\', '/')
            }.getOrNull()
            if (relFromCanon != null && isExplicitlyWhitelistedRelativePath(relFromCanon)) return false
        }
        if (!isEnabled(context)) return false
        val rel = if (projectRoot != null) {
            runCatching { file.relativeTo(projectRoot).path.replace('\\', '/') }.getOrDefault(file.name)
        } else {
            file.name
        }
        return isIgnoredRelativePath(projectRoot, rel, file.isDirectory, context)
    }

    fun isIgnoredRelativePath(
        projectRoot: File?,
        relativePath: String,
        isDirectory: Boolean = false,
        context: Context? = null
    ): Boolean {
        if (!isEnabled(context)) return false
        val norm = relativePath.replace('\\', '/').trimStart('/').trimEnd('/')
        if (norm.isEmpty()) return false
        if (isExplicitlyWhitelistedRelativePath(norm)) return false
        val rules = loadRules(projectRoot)
        val fileName = norm.substringAfterLast('/')

        var ignored = false
        for (rule in rules) {
            if (rule.dirOnly && !isDirectory) {
                // Also ignore files living inside an ignored directory
                val segments = norm.split('/')
                val dirMatch = segments.dropLast(1).any { seg ->
                    rule.regex.matches(seg) || rule.regex.matches("$seg/")
                }
                if (dirMatch) {
                    ignored = !rule.isNegation
                }
                continue
            }
            val matched = if (rule.matchBasenameOnly) {
                rule.regex.matches(fileName) || norm.split('/').any { rule.regex.matches(it) }
            } else {
                rule.regex.matches(norm)
            }
            if (matched) {
                ignored = !rule.isNegation
            }
        }
        return ignored
    }

    fun getUserPatternsCount(projectRoot: File?): Int {
        if (projectRoot == null) return 0
        val f = getIgnoreFile(projectRoot)
        if (!f.exists() || !f.isFile) return 0
        return runCatching {
            f.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .count { it.isNotEmpty() && !it.startsWith("#") }
        }.getOrDefault(0)
    }

    fun toRipgrepExcludeGlobs(projectRoot: File?): List<String> {
        if (!isEnabled()) return emptyList()
        val globs = mutableListOf<String>()
        for (raw in DEFAULT_SAFE_PATTERNS) {
            globs.add("!$raw")
        }
        if (projectRoot != null) {
            val f = getIgnoreFile(projectRoot)
            if (f.exists() && f.isFile) {
                runCatching {
                    f.readLines(Charsets.UTF_8).forEach { line ->
                        val t = line.trim()
                        val isLegacyLogsRule = t == ".acs/logs/" || t == ".acs/logs" || t == "/.acs/logs/" || t == ".acs/" || t == ".acs"
                        if (t.isNotEmpty() && !t.startsWith("#") && !isLegacyLogsRule) {
                            if (t.startsWith("!")) {
                                globs.add(t.substring(1).trim())
                            } else {
                                globs.add("!$t")
                            }
                        }
                    }
                }
            }
        }
        return globs.distinct()
    }

    private fun loadRules(projectRoot: File?): List<Rule> {
        if (projectRoot == null) {
            return DEFAULT_SAFE_PATTERNS.mapNotNull { compileRule(it) }
        }
        val key = runCatching { projectRoot.canonicalPath }.getOrDefault(projectRoot.absolutePath)
        val ignoreFile = getIgnoreFile(projectRoot)
        val exists = ignoreFile.exists() && ignoreFile.isFile
        val mtime = if (exists) ignoreFile.lastModified() else 0L
        val cached = cache[key]
        if (cached != null && cached.ignoreFileExists == exists && cached.ignoreFileMtime == mtime) {
            return cached.rules
        }

        val rawLines = mutableListOf<String>()
        rawLines.addAll(DEFAULT_SAFE_PATTERNS)
        if (exists) {
            runCatching {
                ignoreFile.readLines(Charsets.UTF_8).forEach { rawLines.add(it) }
            }
        }
        val compiled = rawLines.mapNotNull { compileRule(it) }
        cache[key] = CachedRules(mtime, exists, compiled)
        return compiled
    }

    private fun compileRule(rawLine: String): Rule? {
        var line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return null
        val isNegation = line.startsWith("!")
        if (isNegation) line = line.substring(1).trim()
        if (line.isEmpty()) return null

        val dirOnly = line.endsWith("/")
        if (dirOnly) line = line.trimEnd('/')
        val anchored = line.startsWith("/")
        if (anchored) line = line.trimStart('/')
        if (line.isEmpty()) return null

        val matchBasenameOnly = !anchored && !line.contains('/')
        val regex = globToRegex(line, matchBasenameOnly)
        return Rule(
            pattern = rawLine.trim(),
            isNegation = isNegation,
            dirOnly = dirOnly,
            regex = regex,
            matchBasenameOnly = matchBasenameOnly
        )
    }

    private fun globToRegex(glob: String, matchBasenameOnly: Boolean): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            val c = glob[i]
            when {
                c == '*' && i + 1 < glob.length && glob[i + 1] == '*' -> {
                    if (i + 2 < glob.length && glob[i + 2] == '/') {
                        sb.append("(?:.*/)?")
                        i += 3
                    } else {
                        sb.append(".*")
                        i += 2
                    }
                }
                c == '*' -> {
                    sb.append(if (matchBasenameOnly) ".*" else "[^/]*")
                    i++
                }
                c == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                c in "\\^$.|+()[]{}" -> {
                    sb.append('\\').append(c)
                    i++
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        sb.append("$")
        return Regex(sb.toString())
    }
}
