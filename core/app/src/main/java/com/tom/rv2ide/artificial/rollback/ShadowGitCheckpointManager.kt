package com.tom.rv2ide.artificial.rollback

import com.tom.rv2ide.editor.sync.EditorSyncManager
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ShadowCheckpointEntry(
    val turnId: String,
    val commitSha: String,
    val engine: String,
    val promptPreview: String,
    val timestamp: Long,
    val filesCount: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("turnId", turnId)
        put("commitSha", commitSha)
        put("engine", engine)
        put("promptPreview", promptPreview)
        put("timestamp", timestamp)
        put("filesCount", filesCount)
    }

    companion object {
        fun fromJson(obj: JSONObject): ShadowCheckpointEntry = ShadowCheckpointEntry(
            turnId = obj.optString("turnId", ""),
            commitSha = obj.optString("commitSha", ""),
            engine = obj.optString("engine", "CURSED"),
            promptPreview = obj.optString("promptPreview", ""),
            timestamp = obj.optLong("timestamp", 0L),
            filesCount = obj.optInt("filesCount", 0)
        )
    }
}

data class ShadowRestoreResult(
    val success: Boolean,
    val usedShadowGit: Boolean,
    val restoredFiles: List<String> = emptyList(),
    val message: String
)

/**
 * Invisible Git-backed workspace snapshot manager (`~/.acs/shadow_git/<workspaceHash>/`).
 *
 * Uses `--git-dir` + `--work-tree` so `.git` is NEVER written into the user's project directory
 * and the user's real Git repository history is never touched.
 */
object ShadowGitCheckpointManager {

    private val log = LoggerFactory.getLogger(ShadowGitCheckpointManager::class.java)
    private const val MAX_CHECKPOINTS_PER_WORKSPACE = 30
    private const val GIT_TIMEOUT_SEC = 4L
    private val workspaceLocks = ConcurrentHashMap<String, ReentrantLock>()

    private val SHADOW_EXCLUDES = listOf(
        "build/",
        "**/build/",
        "app/bin/",
        "**/app/bin/",
        "bin/",
        "**/bin/",
        "obj/",
        "**/obj/",
        "libs/",
        "**/libs/",
        ".gradle/",
        "**/.gradle/",
        ".cxx/",
        "**/.cxx/",
        "offline_build_*/",
        "**/offline_build_*/",
        "*.apk",
        "*.aab",
        "*.dex",
        "*.so",
        "*.o",
        "*.a",
        "*.class",
        "*.jar",
        "*.aar",
        "*.zip",
        "*.png",
        "*.jpg",
        "*.webp",
        "*.ttf",
        "*.otf",
        ".git/",
        "node_modules/",
        ".idea/",
        "captures/",
        ".externalNativeBuild/"
    )

    private val IGNORED_ARTIFACT_EXTENSIONS = setOf(
        "apk", "aab", "dex", "so", "o", "a", "class", "jar", "aar", "zip",
        "png", "jpg", "webp", "ttf", "otf"
    )

    private val IGNORED_ARTIFACT_DIRS = setOf(
        "build", "bin", "obj", "libs", ".gradle", ".cxx"
    )

    /**
     * Returns true if [filePath] is a compiled/binary build artifact or inside a build output directory
     * that must never appear in "X files changed" diff summaries or Review/Revert cards.
     */
    fun isIgnoredBuildArtifact(filePath: String?): Boolean {
        if (filePath.isNullOrBlank()) return false
        val norm = filePath.replace('\\', '/').trim().lowercase(java.util.Locale.ROOT)
        if (norm.isEmpty()) return false
        val segments = norm.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        // Check directory segments (all segments except the final file name)
        for (i in 0 until segments.lastIndex) {
            val seg = segments[i]
            if (seg in IGNORED_ARTIFACT_DIRS || seg.startsWith("offline_build_")) {
                return true
            }
        }
        val fileName = segments.last()
        val dot = fileName.lastIndexOf('.')
        if (dot in 1 until fileName.length - 1) {
            val ext = fileName.substring(dot + 1)
            if (ext in IGNORED_ARTIFACT_EXTENSIONS) {
                return true
            }
        }
        return false
    }

    fun isIgnoredArtifactDirName(dirName: String?): Boolean {
        if (dirName.isNullOrBlank()) return false
        val low = dirName.trim().lowercase(java.util.Locale.ROOT)
        return low in IGNORED_ARTIFACT_DIRS ||
            low.startsWith("offline_build_") ||
            low.startsWith("dump") ||
            low == ".git" ||
            low == ".work" ||
            low == ".tmp" ||
            low == ".cache" ||
            low == "node_modules" ||
            low == ".acs" ||
            low == ".idea" ||
            low == "captures" ||
            low == ".externalnativebuild"
    }

    private fun lockFor(workspaceRoot: File): ReentrantLock {
        val key = runCatching { workspaceRoot.canonicalPath }.getOrDefault(workspaceRoot.absolutePath)
        return workspaceLocks.computeIfAbsent(key) { ReentrantLock() }
    }

    fun resolveGitBinary(): File? {
        val candidates = listOfNotNull(
            runCatching { File(Environment.BIN_DIR, "git") }.getOrNull(),
            File("/data/data/com.tom.rv2ide/files/usr/bin/git"),
            File("/system/bin/git")
        )
        return candidates.firstOrNull { it.exists() && it.isFile && it.canExecute() }
    }

    fun isGitAvailable(): Boolean = resolveGitBinary() != null

    fun getShadowDir(workspaceRoot: File): File {
        val home = runCatching { Environment.HOME }.getOrNull()
            ?: File(System.getProperty("java.io.tmpdir") ?: ".", "acs_home")
        val canonical = runCatching { workspaceRoot.canonicalPath }.getOrDefault(workspaceRoot.absolutePath)
        val hash = sha256(canonical).take(16)
        return File(home, ".acs/shadow_git/$hash")
    }

    private fun getIndexFile(shadowDir: File): File = File(shadowDir, "acs_checkpoints.json")

    /**
     * Captures a pre-turn workspace snapshot before an AI turn runs.
     * Safe and fast (< 250ms typical); gracefully returns null if `git` is unavailable.
     */
    suspend fun captureBeforeTurn(
        workspaceRoot: File?,
        turnId: String,
        engine: String,
        promptPreview: String
    ): ShadowCheckpointEntry? = withContext(Dispatchers.IO) {
        if (workspaceRoot == null || !workspaceRoot.exists() || !workspaceRoot.isDirectory) return@withContext null
        val gitBin = resolveGitBinary() ?: return@withContext null

        lockFor(workspaceRoot).withLock {
            val startMs = System.currentTimeMillis()
            val shadowDir = getShadowDir(workspaceRoot)
            if (!ensureInitializedLocked(gitBin, shadowDir, workspaceRoot)) {
                return@withContext null
            }

            // Stage workspace respecting info/exclude
            val addRes = runGit(gitBin, shadowDir, workspaceRoot, listOf("add", "-A"))
            if (addRes.first != 0) {
                log.warn("[ShadowGit] git add failed: {}", addRes.second)
                return@withContext null
            }

            val hasHead = runGit(gitBin, shadowDir, workspaceRoot, listOf("rev-parse", "--verify", "HEAD")).first == 0
            val diffSummary = if (hasHead) {
                runGit(gitBin, shadowDir, workspaceRoot, listOf("diff", "--cached", "--name-only")).second
                    .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            } else {
                runGit(gitBin, shadowDir, workspaceRoot, listOf("ls-files", "--cached")).second
                    .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }

            val cleanPrompt = promptPreview.replace('\n', ' ').replace('\r', ' ').trim().take(80)
            val ts = System.currentTimeMillis()
            val commitMsg = buildString {
                appendLine("[ACS:$engine] ${cleanPrompt.ifBlank { "AI Turn Checkpoint" }}")
                appendLine()
                appendLine("ACS-Turn-Id: $turnId")
                appendLine("ACS-Engine: $engine")
                append("ACS-Timestamp: $ts")
            }

            val commitArgs = mutableListOf("commit", "--allow-empty", "-m", commitMsg)
            val commitRes = runGit(gitBin, shadowDir, workspaceRoot, commitArgs)
            if (commitRes.first != 0) {
                log.warn("[ShadowGit] git commit failed: {}", commitRes.second)
                return@withContext null
            }

            val shaRes = runGit(gitBin, shadowDir, workspaceRoot, listOf("rev-parse", "HEAD"))
            val commitSha = shaRes.second.trim()
            if (shaRes.first != 0 || commitSha.isBlank()) return@withContext null

            val tagName = "acs-turn-${turnId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)}"
            runGit(gitBin, shadowDir, workspaceRoot, listOf("tag", "-f", tagName, commitSha))

            val entry = ShadowCheckpointEntry(
                turnId = turnId,
                commitSha = commitSha,
                engine = engine,
                promptPreview = cleanPrompt.ifBlank { "Workspace snapshot" },
                timestamp = ts,
                filesCount = diffSummary.size
            )
            appendAndPruneIndexLocked(gitBin, shadowDir, entry)
            val elapsed = System.currentTimeMillis() - startMs
            log.info("[ShadowGit] Captured checkpoint {} ({}) in {}ms", commitSha.take(8), engine, elapsed)
            entry
        }
    }

    fun listCheckpoints(workspaceRoot: File?): List<ShadowCheckpointEntry> {
        if (workspaceRoot == null || !workspaceRoot.exists()) return emptyList()
        val shadowDir = getShadowDir(workspaceRoot)
        val indexFile = getIndexFile(shadowDir)
        if (!indexFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
            val list = mutableListOf<ShadowCheckpointEntry>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(ShadowCheckpointEntry.fromJson(it)) }
            }
            list.sortedByDescending { it.timestamp }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun findCheckpointByTurnId(workspaceRoot: File?, turnId: String): ShadowCheckpointEntry? {
        if (turnId.isBlank()) return null
        return listCheckpoints(workspaceRoot).firstOrNull { it.turnId == turnId }
    }

    /**
     * Restores the workspace cleanly to [commitShaOrTurnId], removes untracked/added non-excluded files
     * introduced after that snapshot, and reloads all affected open editor tabs via [EditorSyncManager].
     */
    suspend fun restoreCheckpoint(
        workspaceRoot: File?,
        commitShaOrTurnId: String
    ): ShadowRestoreResult = withContext(Dispatchers.IO) {
        if (workspaceRoot == null || !workspaceRoot.exists() || !workspaceRoot.isDirectory) {
            return@withContext ShadowRestoreResult(false, false, emptyList(), "Workspace root not available.")
        }
        val gitBin = resolveGitBinary()
            ?: return@withContext ShadowRestoreResult(false, false, emptyList(), "git binary unavailable on device.")

        lockFor(workspaceRoot).withLock {
            val shadowDir = getShadowDir(workspaceRoot)
            if (!File(shadowDir, "HEAD").exists()) {
                return@withContext ShadowRestoreResult(false, true, emptyList(), "No shadow git checkpoints exist for this workspace.")
            }

            val resolvedSha = listCheckpoints(workspaceRoot)
                .firstOrNull { it.turnId == commitShaOrTurnId || it.commitSha == commitShaOrTurnId }
                ?.commitSha
                ?: commitShaOrTurnId

            val verify = runGit(gitBin, shadowDir, workspaceRoot, listOf("cat-file", "-t", resolvedSha))
            if (verify.first != 0 || !verify.second.trim().equals("commit", ignoreCase = true)) {
                return@withContext ShadowRestoreResult(false, true, emptyList(), "Checkpoint '$commitShaOrTurnId' not found.")
            }

            // Stage current state first into index so diff detects all working-tree changes
            runGit(gitBin, shadowDir, workspaceRoot, listOf("add", "-A"))

            val diffFiles = runGit(
                gitBin, shadowDir, workspaceRoot,
                listOf("diff", "--name-only", resolvedSha)
            ).second.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toMutableSet()

            // Identify files added since target commit (either untracked or staged relative to target)
            val addedInWorktree = runGit(
                gitBin, shadowDir, workspaceRoot,
                listOf("diff", "--name-only", "--diff-filter=A", resolvedSha)
            ).second.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

            val checkoutRes = runGit(gitBin, shadowDir, workspaceRoot, listOf("checkout", resolvedSha, "--", "."))
            if (checkoutRes.first != 0) {
                return@withContext ShadowRestoreResult(
                    false, true, emptyList(),
                    "Shadow git checkout failed: ${checkoutRes.second.take(200)}"
                )
            }

            // Remove files that were created after target checkpoint
            for (rel in addedInWorktree) {
                val targetFile = File(workspaceRoot, rel)
                if (isSafelyInsideWorkspace(workspaceRoot, targetFile) && targetFile.exists() && targetFile.isFile) {
                    if (targetFile.delete()) {
                        diffFiles.add(rel)
                    }
                }
            }
            // Also clean any remaining untracked non-excluded files created during/after turn
            runGit(gitBin, shadowDir, workspaceRoot, listOf("clean", "-fd"))

            val restoredList = diffFiles.toList().sorted()
            val reloadFiles = restoredList.mapNotNull { rel ->
                val f = File(workspaceRoot, rel)
                if (f.exists() && f.isFile) f else null
            }
            if (reloadFiles.isNotEmpty()) {
                EditorSyncManager.notifyFilesModified(reloadFiles)
            }

            ShadowRestoreResult(
                success = true,
                usedShadowGit = true,
                restoredFiles = restoredList,
                message = if (restoredList.isEmpty()) {
                    "Workspace already matches checkpoint ${resolvedSha.take(7)}."
                } else {
                    "Restored ${restoredList.size} file(s) to checkpoint ${resolvedSha.take(7)}."
                }
            )
        }
    }

    private fun ensureInitializedLocked(gitBin: File, shadowDir: File, workspaceRoot: File): Boolean {
        val headFile = File(shadowDir, "HEAD")
        if (!headFile.exists()) {
            shadowDir.mkdirs()
            val initRes = runGit(gitBin, shadowDir, workspaceRoot, listOf("init"))
            if (initRes.first != 0) {
                log.warn("[ShadowGit] git init failed: {}", initRes.second)
                return false
            }
            runGit(gitBin, shadowDir, workspaceRoot, listOf("config", "core.bare", "false"))
            runGit(gitBin, shadowDir, workspaceRoot, listOf("config", "user.name", "CURSED ACS Shadow"))
            runGit(gitBin, shadowDir, workspaceRoot, listOf("config", "user.email", "shadow@cursed.local"))
            runGit(gitBin, shadowDir, workspaceRoot, listOf("config", "gc.auto", "256"))
        }
        val infoDir = File(shadowDir, "info").apply { mkdirs() }
        val excludeFile = File(infoDir, "exclude")
        val desired = SHADOW_EXCLUDES.joinToString("\n") + "\n"
        if (!excludeFile.exists() || excludeFile.readText(Charsets.UTF_8) != desired) {
            excludeFile.writeText(desired, Charsets.UTF_8)
        }
        return true
    }

    private fun appendAndPruneIndexLocked(gitBin: File, shadowDir: File, entry: ShadowCheckpointEntry) {
        val indexFile = getIndexFile(shadowDir)
        val existing = try {
            if (indexFile.exists()) {
                val arr = JSONArray(indexFile.readText(Charsets.UTF_8))
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { ShadowCheckpointEntry.fromJson(it) }
                }.toMutableList()
            } else mutableListOf()
        } catch (_: Throwable) {
            mutableListOf()
        }

        existing.removeAll { it.turnId == entry.turnId }
        existing.add(entry)
        val sorted = existing.sortedBy { it.timestamp }
        val kept = if (sorted.size > MAX_CHECKPOINTS_PER_WORKSPACE) {
            val dropped = sorted.dropLast(MAX_CHECKPOINTS_PER_WORKSPACE)
            for (d in dropped) {
                val tagName = "acs-turn-${d.turnId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)}"
                runGit(gitBin, shadowDir, shadowDir, listOf("tag", "-d", tagName))
            }
            sorted.takeLast(MAX_CHECKPOINTS_PER_WORKSPACE)
        } else {
            sorted
        }

        val outArr = JSONArray()
        kept.forEach { outArr.put(it.toJson()) }
        val tmp = File(shadowDir, ".acs_checkpoints.json.tmp")
        tmp.writeText(outArr.toString(), Charsets.UTF_8)
        tmp.copyTo(indexFile, overwrite = true)
        tmp.delete()
    }

    private fun runGit(
        gitBin: File,
        shadowDir: File,
        workTree: File,
        args: List<String>
    ): Pair<Int, String> {
        return try {
            val cmd = mutableListOf(
                gitBin.absolutePath,
                "--git-dir=${shadowDir.absolutePath}",
                "--work-tree=${workTree.absolutePath}"
            )
            cmd.addAll(args)
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.directory(workTree)
            val env = pb.environment()
            try {
                Environment.putEnvironment(env, false)
            } catch (_: Throwable) {}
            env["GIT_TERMINAL_PROMPT"] = "0"
            env["GIT_CONFIG_NOSYSTEM"] = "1"
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val finished = proc.waitFor(GIT_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                -1 to "git command timed out"
            } else {
                proc.exitValue() to out
            }
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun isSafelyInsideWorkspace(workspaceRoot: File, target: File): Boolean {
        val rootPath = runCatching { workspaceRoot.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        val targetPath = runCatching { target.canonicalFile.toPath().normalize() }.getOrNull() ?: return false
        return targetPath.startsWith(rootPath) && targetPath != rootPath
    }

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
