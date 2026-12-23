package com.tom.rv2ide.artificial.tools

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.preference.PreferenceManager
import com.tom.rv2ide.artificial.coding.ProjectDependencyInspector
import com.tom.rv2ide.artificial.secrets.AcsIgnoreManager
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class RipgrepActionResult(
    val success: Boolean,
    val version: String = "",
    val sizeBytes: Long = 0L,
    val message: String
)

/**
 * On-demand installer and runner for static `aarch64-unknown-linux-musl` `ripgrep (rg)`.
 * Zero APK bloat: downloads ~2 MB static binary to `~/.acs/bin/rg` on user request,
 * verifies SHA-256 + ELF64 aarch64 header, and `chmod 755`s it.
 */
class RipgrepBinaryManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    var isInstalling: Boolean = false
        private set

    fun getHomeDir(): File {
        val envHome = runCatching { Environment.HOME }.getOrNull()
        return (envHome ?: File(appContext.filesDir, "home")).also { if (!it.exists()) it.mkdirs() }
    }

    fun getAcsBinDir(): File = File(getHomeDir(), ".acs/bin").also { if (!it.exists()) it.mkdirs() }

    fun getBinaryFile(): File = File(getAcsBinDir(), "rg")

    fun resolveEffectiveBinary(): File? {
        val managed = getBinaryFile()
        if (managed.exists() && managed.isFile && managed.length() > 100_000L) {
            if (!managed.canExecute()) managed.setExecutable(true, false)
            return managed
        }
        val usrBin = runCatching { File(Environment.BIN_DIR, "rg") }.getOrNull()
        if (usrBin != null && usrBin.exists() && usrBin.isFile && usrBin.canExecute()) {
            return usrBin
        }
        return null
    }

    fun isManagedInstalled(): Boolean {
        val f = getBinaryFile()
        return f.exists() && f.isFile && f.length() > 100_000L
    }

    fun isReady(): Boolean = resolveEffectiveBinary() != null

    fun getInstalledVersion(): String = prefs.getString(PREF_RG_VERSION, "")?.trim().orEmpty()

    fun getBinarySizeBytes(): Long {
        val f = resolveEffectiveBinary() ?: return 0L
        return if (f.exists()) f.length() else 0L
    }

    fun getBinarySizeMb(): Double = getBinarySizeBytes() / (1024.0 * 1024.0)

    private fun isArm64Device(): Boolean {
        val abis = Build.SUPPORTED_ABIS ?: emptyArray()
        return abis.any { it.contains("arm64", ignoreCase = true) || it.contains("aarch64", ignoreCase = true) }
    }

    suspend fun install(
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int, status: String) -> Unit = { _, _ -> }
    ): RipgrepActionResult = withContext(Dispatchers.IO) {
        if (isInstalling) {
            return@withContext RipgrepActionResult(false, message = "ripgrep installation already in progress.")
        }
        if (!isArm64Device()) {
            return@withContext RipgrepActionResult(false, message = "Static ripgrep binary targets arm64-v8a (aarch64) devices.")
        }
        isInstalling = true
        val binDir = getAcsBinDir()
        val cacheDir = File(getHomeDir(), ".acs/cache").apply { mkdirs() }
        val tmpTar = File(cacheDir, "rg-aarch64.tar.gz.part")
        val tmpBin = File(binDir, "rg.tmp")
        try {
            onProgress(10, "Resolving latest ripgrep release...")
            val releaseMeta = resolveLatestReleaseAsset()
            if (cancelSignal.get()) return@withContext RipgrepActionResult(false, message = "Cancelled.")

            onProgress(25, "Downloading ripgrep ${releaseMeta.version}...")
            val dlReq = Request.Builder()
                .url(releaseMeta.tarUrl)
                .header("User-Agent", "CURSED-ACS-Android")
                .build()
            httpClient.newCall(dlReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext RipgrepActionResult(false, message = "Download failed: HTTP ${resp.code}")
                }
                val body = resp.body ?: return@withContext RipgrepActionResult(false, message = "Empty download body")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    FileOutputStream(tmpTar).use { fos ->
                        val buf = ByteArray(16 * 1024)
                        var copied = 0L
                        while (true) {
                            if (cancelSignal.get()) return@withContext RipgrepActionResult(false, message = "Cancelled.")
                            val n = input.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            copied += n
                            if (total > 0L) {
                                val pct = 25 + ((copied * 55) / total).toInt().coerceIn(0, 55)
                                onProgress(pct, "Downloading (${copied / 1024} KB / ${total / 1024} KB)...")
                            }
                        }
                    }
                }
            }

            if (cancelSignal.get()) return@withContext RipgrepActionResult(false, message = "Cancelled.")

            // Optional SHA-256 verification if provided by GitHub release API or .sha256 sidecar
            val expectedSha = releaseMeta.sha256 ?: fetchSidecarSha256(releaseMeta.shaUrl)
            if (!expectedSha.isNullOrBlank()) {
                onProgress(82, "Verifying SHA-256 checksum...")
                val actualSha = computeSha256(tmpTar)
                if (!actualSha.equals(expectedSha.trim(), ignoreCase = true)) {
                    return@withContext RipgrepActionResult(
                        false,
                        message = "SHA-256 verification failed for ripgrep archive."
                    )
                }
            }

            onProgress(88, "Extracting static rg binary...")
            val extracted = extractRgBinaryFromTarGz(tmpTar, tmpBin)
            if (!extracted || !tmpBin.exists() || tmpBin.length() < 100_000L) {
                return@withContext RipgrepActionResult(false, message = "Failed to locate 'rg' binary inside archive.")
            }

            if (!verifyArm64Elf(tmpBin)) {
                return@withContext RipgrepActionResult(false, message = "Downloaded binary is not a valid aarch64 ELF executable.")
            }

            val finalBin = getBinaryFile()
            if (finalBin.exists()) finalBin.delete()
            if (!tmpBin.renameTo(finalBin)) {
                tmpBin.copyTo(finalBin, overwrite = true)
                tmpBin.delete()
            }
            finalBin.setExecutable(true, false)
            runCatching { Runtime.getRuntime().exec(arrayOf("chmod", "755", finalBin.absolutePath)).waitFor() }

            onProgress(95, "Verifying rg --version...")
            val verLine = runVersionCheck(finalBin).ifBlank { releaseMeta.version }
            prefs.edit().putString(PREF_RG_VERSION, verLine).apply()

            onProgress(100, "Installed $verLine")
            RipgrepActionResult(
                success = true,
                version = verLine,
                sizeBytes = finalBin.length(),
                message = "ripgrep ($verLine, ${String.format(Locale.US, "%.2f MB", finalBin.length() / (1024.0 * 1024.0))}) installed to ${finalBin.absolutePath}"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "ripgrep install failed", t)
            RipgrepActionResult(false, message = "Install error: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            tmpTar.delete()
            tmpBin.delete()
            isInstalling = false
        }
    }

    fun uninstall(): Boolean {
        val f = getBinaryFile()
        val deleted = if (f.exists()) f.delete() else true
        prefs.edit().remove(PREF_RG_VERSION).apply()
        return deleted
    }

    /**
     * Executes `< 30ms` native search using `rg` if installed; returns `null` if unavailable or on error
     * so caller seamlessly falls back to Kotlin pruned scanner.
     */
    fun searchProjectFast(
        root: File,
        query: String,
        fileExtension: String? = null,
        maxMatches: Int = 50
    ): List<ProjectDependencyInspector.SearchMatch>? {
        val rgBin = resolveEffectiveBinary() ?: return null
        if (!root.exists() || !root.isDirectory || query.isBlank()) return null

        return try {
            val cmd = mutableListOf(
                rgBin.absolutePath,
                "--line-number",
                "--no-heading",
                "--with-filename",
                "--color=never",
                "--ignore-case",
                "--fixed-strings",
                "--max-count", maxMatches.toString(),
                "--max-filesize", "512K"
            )
            val ext = fileExtension?.trim()?.trimStart('.')?.takeIf { it.isNotEmpty() }
            if (ext != null) {
                cmd.add("--glob")
                cmd.add("*.$ext")
            }
            for (dir in STANDARD_EXCLUDED_DIRS) {
                cmd.add("--glob")
                cmd.add("!$dir/**")
            }
            for (ignoreGlob in AcsIgnoreManager.toRipgrepExcludeGlobs(root)) {
                cmd.add("--glob")
                cmd.add(ignoreGlob)
            }
            cmd.add("--")
            cmd.add(query)
            cmd.add(".")

            val pb = ProcessBuilder(cmd).directory(root).redirectErrorStream(false)
            val proc = pb.start()
            val results = mutableListOf<ProjectDependencyInspector.SearchMatch>()
            proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (results.size >= maxMatches) break
                    val parts = line.split(':', limit = 3)
                    if (parts.size < 3) continue
                    val relPath = parts[0].removePrefix("./").replace('\\', '/')
                    val lineNum = parts[1].toIntOrNull() ?: continue
                    if (AcsIgnoreManager.isIgnoredRelativePath(root, relPath)) continue
                    results.add(
                        ProjectDependencyInspector.SearchMatch(
                            relativePath = relPath,
                            lineNumber = lineNum,
                            lineContent = parts[2].trim()
                        )
                    )
                }
            }
            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            val code = proc.exitValue()
            // rg returns 0 (matches), 1 (no matches), 2 (error)
            if (code != 0 && code != 1) return null
            results
        } catch (t: Throwable) {
            Log.w(TAG, "rg search failed, falling back to Kotlin scanner: ${t.message}")
            null
        }
    }

    private data class ReleaseMeta(
        val version: String,
        val tarUrl: String,
        val shaUrl: String?,
        val sha256: String?
    )

    private fun resolveLatestReleaseAsset(): ReleaseMeta {
        val fallbackVer = "14.1.1"
        val fallbackTar = "https://github.com/BurntSushi/ripgrep/releases/download/$fallbackVer/ripgrep-$fallbackVer-aarch64-unknown-linux-musl.tar.gz"
        val fallbackSha = "$fallbackTar.sha256"
        return try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/BurntSushi/ripgrep/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "CURSED-ACS-Android")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return ReleaseMeta(fallbackVer, fallbackTar, fallbackSha, null)
                val obj = JSONObject(resp.body?.string().orEmpty())
                val tag = obj.optString("tag_name", "").trim().ifBlank { fallbackVer }
                val assets = obj.optJSONArray("assets") ?: return ReleaseMeta(fallbackVer, fallbackTar, fallbackSha, null)
                var tarUrl: String? = null
                var shaUrl: String? = null
                var digestSha: String? = null
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    val url = a.optString("browser_download_url", "")
                    if (name.endsWith("-aarch64-unknown-linux-musl.tar.gz") && url.isNotBlank()) {
                        tarUrl = url
                        val rawDigest = a.optString("digest", "")
                        if (rawDigest.startsWith("sha256:")) {
                            digestSha = rawDigest.removePrefix("sha256:").trim()
                        }
                    } else if (name.endsWith("-aarch64-unknown-linux-musl.tar.gz.sha256") && url.isNotBlank()) {
                        shaUrl = url
                    }
                }
                if (tarUrl != null) {
                    ReleaseMeta(tag, tarUrl, shaUrl, digestSha)
                } else {
                    ReleaseMeta(fallbackVer, fallbackTar, fallbackSha, null)
                }
            }
        } catch (_: Throwable) {
            ReleaseMeta(fallbackVer, fallbackTar, fallbackSha, null)
        }
    }

    private fun fetchSidecarSha256(shaUrl: String?): String? {
        if (shaUrl.isNullOrBlank()) return null
        return runCatching {
            val req = Request.Builder().url(shaUrl).header("User-Agent", "CURSED-ACS-Android").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null
                else resp.body?.string()?.trim()?.split(Regex("""\s+"""))?.firstOrNull()?.takeIf { it.length == 64 }
            }
        }.getOrNull()
    }

    private fun extractRgBinaryFromTarGz(tarGz: File, destFile: File): Boolean {
        FileInputStream(tarGz).use { fis ->
            val bufIn = BufferedInputStream(fis)
            GzipCompressorInputStream(bufIn).use { gzIn ->
                TarArchiveInputStream(gzIn).use { tar ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name.trimEnd('/')
                        if (name == "rg" || name.endsWith("/rg")) {
                            destFile.parentFile?.mkdirs()
                            FileOutputStream(destFile).use { fos ->
                                while (true) {
                                    val n = tar.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                            return true
                        }
                    }
                }
            }
        }
        return false
    }

    private fun verifyArm64Elf(file: File): Boolean {
        return runCatching {
            val hdr = ByteArray(20)
            FileInputStream(file).use { it.read(hdr) } >= 20 &&
                hdr[0] == 0x7F.toByte() &&
                hdr[1] == 'E'.code.toByte() &&
                hdr[2] == 'L'.code.toByte() &&
                hdr[3] == 'F'.code.toByte() &&
                hdr[4].toInt() == 2 && // 64-bit ELF
                (((hdr[19].toInt() and 0xFF) shl 8) or (hdr[18].toInt() and 0xFF)) == 183 // EM_AARCH64
        }.getOrDefault(false)
    }

    private fun runVersionCheck(bin: File): String {
        return runCatching {
            val proc = ProcessBuilder(bin.absolutePath, "--version").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
            proc.waitFor(3, TimeUnit.SECONDS)
            out.lineSequence().firstOrNull()?.removePrefix("ripgrep")?.trim().orEmpty()
        }.getOrDefault("")
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "RipgrepBinaryManager"
        private const val PREF_RG_VERSION = "pref_ripgrep_managed_version"
        private val STANDARD_EXCLUDED_DIRS = listOf(
            "build", ".gradle", ".git", ".cxx", ".externalNativeBuild",
            "obj", "intermediates", ".idea", "node_modules", "captures"
        )

        @Volatile
        private var instance: RipgrepBinaryManager? = null

        fun getInstance(context: Context): RipgrepBinaryManager =
            instance ?: synchronized(this) {
                instance ?: RipgrepBinaryManager(context.applicationContext ?: context).also { instance = it }
            }
    }
}
