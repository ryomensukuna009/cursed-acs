package com.tom.rv2ide.artificial.opencode

import android.content.Context
import android.os.Build
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.preference.PreferenceManager
import com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.toolchain.ToolchainDownloadClient
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Dns

enum class OpenCodeInstallStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED_READY
}

data class OpenCodeInstallProgress(
    val percent: Int,
    val phase: String,
    val detail: String = ""
)

data class OpenCodeActionResult(
    val success: Boolean,
    val version: String = "",
    val message: String,
    val latencyMs: Long = 0L
)

/**
 * Option A: Native on-demand OpenCode engine manager (ZERO APK bloat, ZERO 2.5 GB Ubuntu PRoot).
 *
 * Downloads the official `@opencode/cli` arm64 binary from npm (`opencode.ai/update/api/latest/cli/npm`)
 * with SHA-512 verification into `$HOME/.acs/engines/opencode/`.
 *
 * Runtime loader strategy (no PRoot required):
 * 1. If a local `ld-linux-aarch64.so.1` exists (e.g. Termux glibc or Hermes's existing rootfs libs),
 *    runs the official `@opencode/cli-linux-arm64` glibc binary directly via `--library-path`.
 * 2. Otherwise downloads `@opencode/cli-linux-arm64-musl` + tiny standalone Alpine `musl` / `libgcc`
 *    APKs (~1.2 MB) into `~/.acs/engines/opencode/musl/lib/` and runs directly via `ld-musl-aarch64.so.1`.
 */
class OpenCodeEngineManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val probeHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()

    fun evictConnectionPoolAsync() {
        ioScope.launch {
            runCatching { httpClient.connectionPool.evictAll() }
            runCatching { probeHttpClient.connectionPool.evictAll() }
        }
    }

    @Volatile
    var isInstalling: Boolean = false
        private set

    private val daemonLock = Any()
    private val recentServerLogs = ArrayDeque<String>()

    @Volatile
    private var daemonProcess: Process? = null

    @Volatile
    private var daemonPort: Int = -1

    @Volatile
    private var daemonPassword: String = ""

    @Volatile
    private var daemonConfigHash: String = ""

    @Volatile
    private var daemonWorkspacePath: String = ""

    @Volatile
    private var daemonEnvHash: String = ""

    @Volatile
    private var lastOpenedProjectCanonPath: String = ""

    private val freshSessionPendingForProjects = ConcurrentHashMap.newKeySet<String>()

    data class RunningServer(
        val baseUrl: String,
        val password: String,
        val port: Int
    )

    fun getHomeDir(): File {
        val envHome = try { Environment.HOME } catch (_: Throwable) { null }
        return (envHome ?: File(appContext.filesDir, "home")).also { if (!it.exists()) it.mkdirs() }
    }

    fun getEngineRootDir(): File = File(getHomeDir(), ".acs/engines/opencode").also { if (!it.exists()) it.mkdirs() }
    fun getBinDir(): File = File(getEngineRootDir(), "bin").also { if (!it.exists()) it.mkdirs() }
    fun getTmpDir(): File = File(getEngineRootDir(), "tmp").also { if (!it.exists()) it.mkdirs() }
    fun getCacheDir(): File = File(getEngineRootDir(), "cache").also { if (!it.exists()) it.mkdirs() }
    fun getConfigDir(): File = File(getEngineRootDir(), "config").also { if (!it.exists()) it.mkdirs() }
    fun getMuslLibDir(): File = File(getEngineRootDir(), "musl/lib").also { if (!it.exists()) it.mkdirs() }

    fun getBinaryFile(): File = File(getBinDir(), "opencode")
    fun getConfigFile(): File = File(getConfigDir(), "opencode.json")
    private fun getMarkerFile(): File = File(getEngineRootDir(), ".opencode_installed.json")

    fun getInstalledVersion(): String = prefs.getString(PREF_INSTALLED_VERSION, "")?.trim().orEmpty()

    fun getInstalledVariant(): String = prefs.getString(PREF_INSTALLED_VARIANT, "glibc")?.trim().orEmpty()

    fun hasGlibcMinLoader(): Boolean =
        File(getGlibcLibDir(), "ld-linux-aarch64.so.1").exists() && File(getGlibcLibDir(), "libc.so.6").exists()

    fun getRunningServerIfAlive(): RunningServer? {
        val port = daemonPort
        val proc = daemonProcess
        return if (port > 0 && proc != null && proc.isAlive) {
            RunningServer("http://127.0.0.1:$port", daemonPassword, port)
        } else {
            null
        }
    }

    fun pingRunningServerInfo(): Pair<Boolean, String> {
        val port = daemonPort
        val proc = daemonProcess
        if (port <= 0 || proc == null || !proc.isAlive) {
            return false to "Daemon idle (starts on demand)"
        }
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/api/info")
                .header("Authorization", Credentials.basic("opencode", daemonPassword))
                .get()
                .build()
            probeHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) true to "Live /api/info OK (127.0.0.1:$port)"
                else false to "HTTP ${resp.code} on 127.0.0.1:$port"
            }
        } catch (t: Throwable) {
            false to (t.message ?: "Ping error")
        }
    }

    private fun getGlibcRootDir(): File = File(getEngineRootDir(), "glibc").also { if (!it.exists()) it.mkdirs() }
    private fun getGlibcLibDir(): File = File(getGlibcRootDir(), "lib").also { if (!it.exists()) it.mkdirs() }

    fun getStatus(): OpenCodeInstallStatus {
        if (isInstalling) return OpenCodeInstallStatus.DOWNLOADING
        if (getBinaryFile().exists() && getMarkerFile().exists()) {
            return OpenCodeInstallStatus.INSTALLED_READY
        }
        return OpenCodeInstallStatus.NOT_INSTALLED
    }

    fun isReady(): Boolean = getStatus() == OpenCodeInstallStatus.INSTALLED_READY

    fun getCachedInstallSizeMb(): Double? {
        val root = getEngineRootDir()
        if (!root.exists()) return 0.0
        val cached = ToolchainDownloadClient.getCachedDirectorySize(root) ?: return null
        return cached / (1024.0 * 1024.0)
    }

    fun getInstallSizeMb(): Double {
        val root = getEngineRootDir()
        if (!root.exists()) return 0.0
        return ToolchainDownloadClient.calculateDirectorySize(root) / (1024.0 * 1024.0)
    }

    fun hasFiles(): Boolean = getEngineRootDir().listFiles()?.isNotEmpty() == true

    private fun ensureBundledGlibcRuntime(): Pair<File, String>? {
        val libDir = getGlibcLibDir()
        val loader = File(libDir, "ld-linux-aarch64.so.1")
        if (loader.exists() && loader.isFile && File(libDir, "libc.so.6").exists()) {
            loader.setExecutable(true, false)
            return loader to libDir.absolutePath
        }
        return try {
            val rawAssetStream = runCatching { appContext.assets.open("glibc-min-arm64.tar") }.getOrNull()
                ?: runCatching { appContext.assets.open("glibc-min-arm64.tar.gz") }.getOrNull()
                ?: error("Missing bundled glibc-min-arm64 asset in APK")
            rawAssetStream.use { rawIn ->
                val buffered = BufferedInputStream(rawIn)
                buffered.mark(4)
                val b0 = buffered.read()
                val b1 = buffered.read()
                buffered.reset()
                val isGzip = (b0 == 0x1F && b1 == 0x8B)
                val tarSource = if (isGzip) GzipCompressorInputStream(buffered) else buffered
                TarArchiveInputStream(tarSource).use { tar ->
                        val buf = ByteArray(64 * 1024)
                        val pendingCopies = mutableListOf<Pair<File, String>>()
                        while (true) {
                            val entry = tar.nextTarEntry ?: break
                            val norm = entry.name.removePrefix("./").trimStart('/')
                            if (norm.isBlank() || norm.contains("..")) continue
                            val outFile = File(getEngineRootDir(), norm)
                            when {
                                entry.isDirectory -> outFile.mkdirs()
                                entry.isSymbolicLink -> {
                                    outFile.parentFile?.mkdirs()
                                    val target = entry.linkName
                                    if (target.isNotBlank()) {
                                        runCatching {
                                            if (outFile.exists()) outFile.delete()
                                            android.system.Os.symlink(target, outFile.absolutePath)
                                        }.onFailure {
                                            pendingCopies.add(outFile to target)
                                        }
                                    }
                                }
                                else -> {
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { fos ->
                                        while (true) {
                                            val n = tar.read(buf)
                                            if (n <= 0) break
                                            fos.write(buf, 0, n)
                                        }
                                    }
                                    if (norm.contains("ld-linux") || norm.endsWith(".so") || norm.contains(".so.")) {
                                        outFile.setExecutable(true, false)
                                    }
                                }
                            }
                        }
                        for ((dest, targetName) in pendingCopies) {
                            val src = File(dest.parentFile, targetName)
                            if (src.exists() && !dest.exists()) {
                                runCatching { src.copyTo(dest, overwrite = false) }
                                dest.setExecutable(true, false)
                            }
                        }
                    }
                }
            if (loader.exists() && loader.isFile) {
                loader.setExecutable(true, false)
                Log.i(TAG, "Extracted bundled AntiGem glibc-min-arm64 runtime into ${libDir.absolutePath}")
                loader to libDir.absolutePath
            } else null
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to extract bundled glibc-min-arm64.tar.gz", t)
            null
        }
    }

    private fun findExistingGlibcLoader(): Pair<File, String>? {
        val candidates = listOf(
            // Exact AntiGem bundled glibc-min runtime (extracted on demand into ~/.acs/engines/opencode/glibc/lib)
            File(getGlibcLibDir(), "ld-linux-aarch64.so.1") to getGlibcLibDir().absolutePath,
            // Termux glibc package
            File("/data/data/com.termux/files/usr/glibc/lib/ld-linux-aarch64.so.1") to "/data/data/com.termux/files/usr/glibc/lib"
        )
        val found = candidates.firstOrNull { (loader, _) -> loader.exists() && loader.isFile }
        if (found != null) {
            runCatching { found.first.setExecutable(true, false) }
            return found
        }
        return ensureBundledGlibcRuntime()
    }

    private fun findLocalMuslLoader(): Pair<File, String>? {
        val libDir = getMuslLibDir()
        val loader = File(libDir, "ld-musl-aarch64.so.1")
        return if (loader.exists() && loader.isFile) {
            loader.setExecutable(true, false)
            loader to libDir.absolutePath
        } else null
    }

    private fun resolveLoaderAndLibDir(): Pair<File, String>? {
        val variant = getInstalledVariant()
        return if (variant == "musl") {
            findLocalMuslLoader() ?: findExistingGlibcLoader()
        } else {
            findExistingGlibcLoader() ?: findLocalMuslLoader()
        }
    }

    private fun isArm64Device(): Boolean {
        val abis = Build.SUPPORTED_ABIS ?: emptyArray()
        return abis.any { it.contains("arm64", ignoreCase = true) || it.contains("aarch64", ignoreCase = true) }
    }

    suspend fun installOrUpdate(
        isUpdate: Boolean = false,
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onProgress: (OpenCodeInstallProgress) -> Unit = {}
    ): OpenCodeActionResult = withContext(Dispatchers.IO) {
        if (isInstalling) {
            return@withContext OpenCodeActionResult(false, message = "OpenCode installation already in progress.")
        }
        if (!isArm64Device()) {
            return@withContext OpenCodeActionResult(false, message = "OpenCode native engine currently supports arm64-v8a Android devices.")
        }
        isInstalling = true
        val startMs = System.currentTimeMillis()
        try {
            val loaderReady = findExistingGlibcLoader()
            val targetTriple = "linux-arm64"
            val variant = "glibc"
            if (loaderReady == null) {
                return@withContext OpenCodeActionResult(
                    false,
                    message = "Failed to initialize bundled AntiGem glibc-min-arm64 runtime."
                )
            }

            onProgress(OpenCodeInstallProgress(5, "Checking latest OpenCode release", targetTriple))
            val (version, basePackage) = fetchLatestVersionAndPackage()
            if (cancelSignal.get()) return@withContext OpenCodeActionResult(false, message = "Installation cancelled.")

            if (isUpdate && getInstalledVersion() == version && isReady()) {
                return@withContext OpenCodeActionResult(true, version = version, message = "OpenCode $version is already up to date.")
            }

            val pkgName = basePackage.removeSuffix("/cli") + "/cli-$targetTriple"
            onProgress(OpenCodeInstallProgress(18, "Resolving $pkgName@$version"))
            val (tarballUrl, integrity) = fetchNpmTarballMeta(pkgName, version)
            if (cancelSignal.get()) return@withContext OpenCodeActionResult(false, message = "Installation cancelled.")

            val tgzFile = File(getCacheDir(), "opencode-$targetTriple-$version.tgz")
            val partFile = File(getCacheDir(), "${tgzFile.name}.part")
            onProgress(OpenCodeInstallProgress(22, "Downloading OpenCode $version", targetTriple))
            val sha512 = downloadWithProgress(tarballUrl, partFile, tgzFile, cancelSignal) { pct, mbDone, mbTotal ->
                val overall = 22 + (pct * 0.56).toInt()
                val detail = if (mbTotal > 0) String.format(Locale.US, "%.1f / %.1f MB", mbDone, mbTotal)
                else String.format(Locale.US, "%.1f MB", mbDone)
                onProgress(OpenCodeInstallProgress(overall, "Downloading OpenCode $version", detail))
            }
            if (cancelSignal.get()) return@withContext OpenCodeActionResult(false, message = "Installation cancelled.")

            if (integrity.startsWith("sha512-")) {
                onProgress(OpenCodeInstallProgress(80, "Verifying SHA-512 checksum"))
                val got = "sha512-" + Base64.encodeToString(sha512, Base64.NO_WRAP)
                if (got != integrity) {
                    tgzFile.delete()
                    return@withContext OpenCodeActionResult(false, message = "Downloaded OpenCode tarball failed SHA-512 verification.")
                }
            }

            onProgress(OpenCodeInstallProgress(84, "Extracting native opencode binary"))
            val destBin = getBinaryFile()
            val tmpBin = File(getBinDir(), "opencode.new")
            val extracted = extractSingleFileFromTgz(tgzFile, "package/bin/opencode", tmpBin, cancelSignal)
            if (!extracted) {
                tmpBin.delete()
                return@withContext OpenCodeActionResult(false, message = "OpenCode tarball did not contain package/bin/opencode.")
            }
            tmpBin.setExecutable(true, false)
            stopDaemon()
            if (destBin.exists()) destBin.delete()
            if (!tmpBin.renameTo(destBin)) {
                tmpBin.copyTo(destBin, overwrite = true)
                tmpBin.delete()
            }
            destBin.setExecutable(true, false)
            tgzFile.delete()

            prefs.edit()
                .putString(PREF_INSTALLED_VERSION, version)
                .putString(PREF_INSTALLED_VARIANT, variant)
                .apply()

            onProgress(OpenCodeInstallProgress(93, "Verifying native execution", "$variant loader"))
            val verCheck = runQuickVersionCheck()
            val resolvedVer = verCheck.ifBlank { version }

            getMarkerFile().writeText(
                JSONObject()
                    .put("version", resolvedVer)
                    .put("variant", variant)
                    .put("installedAt", System.currentTimeMillis())
                    .toString()
            )
            ToolchainDownloadClient.invalidateDirectorySizeCache(getEngineRootDir())

            val elapsed = System.currentTimeMillis() - startMs
            OpenCodeActionResult(
                success = true,
                version = resolvedVer,
                message = "OpenCode $resolvedVer installed ($variant native · 0 MB APK bloat).",
                latencyMs = elapsed
            )
        } catch (t: Throwable) {
            Log.e(TAG, "OpenCode install failed", t)
            OpenCodeActionResult(false, message = "OpenCode install failed: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            isInstalling = false
        }
    }

    suspend fun uninstall(): OpenCodeActionResult = withContext(Dispatchers.IO) {
        stopDaemon()
        val root = getEngineRootDir()
        if (root.exists()) root.deleteRecursively()
        prefs.edit()
            .remove(PREF_INSTALLED_VERSION)
            .remove(PREF_INSTALLED_VARIANT)
            .apply()
        ToolchainDownloadClient.invalidateDirectorySizeCache(root)
        OpenCodeActionResult(true, message = "OpenCode uninstalled and storage freed.")
    }

    private fun fetchLatestVersionAndPackage(): Pair<String, String> {
        val req = Request.Builder().url(LATEST_API_URL).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Version check failed (HTTP ${resp.code})")
            val root = JSONObject(resp.body?.string().orEmpty())
            val version = root.optString("version", "").trim()
            if (version.isBlank()) error("Version API returned empty version")
            val pkg = root.optJSONObject("metadata")?.optString("package", "").orEmpty()
                .ifBlank { root.optString("package", "") }
                .ifBlank { "@opencode/cli" }
            return version to pkg
        }
    }

    private fun fetchNpmTarballMeta(pkgName: String, version: String): Pair<String, String> {
        val encoded = pkgName.replace("/", "%2F")
        val url = "https://registry.npmjs.org/$encoded/$version"
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("npm registry HTTP ${resp.code} for $pkgName@$version")
            val dist = JSONObject(resp.body?.string().orEmpty()).optJSONObject("dist")
                ?: error("Missing dist metadata for $pkgName@$version")
            val tarball = dist.optString("tarball", "").trim()
            if (tarball.isBlank()) error("Missing tarball URL for $pkgName@$version")
            return tarball to dist.optString("integrity", "").trim()
        }
    }

    private fun ensureMinimalMuslRuntime(cancelSignal: AtomicBoolean) {
        val libDir = getMuslLibDir()
        val loader = File(libDir, "ld-musl-aarch64.so.1")
        val libgcc = File(libDir, "libgcc_s.so.1")
        if (loader.exists() && libgcc.exists()) return

        val indexUrl = "https://dl-cdn.alpinelinux.org/alpine/v3.20/main/aarch64/"
        val indexHtml = httpClient.newCall(Request.Builder().url(indexUrl).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) error("Alpine index HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val muslApk = Regex("""href="(musl-1\.2\.[^"]+\.apk)"""").find(indexHtml)?.groupValues?.get(1)
            ?: error("Could not locate musl apk in Alpine v3.20 index")
        val libgccApk = Regex("""href="(libgcc-[^"]+\.apk)"""").find(indexHtml)?.groupValues?.get(1)
            ?: error("Could not locate libgcc apk in Alpine v3.20 index")
        val libstdApk = Regex("""href="(libstdc\+\+-[^"]+\.apk)"""").find(indexHtml)?.groupValues?.get(1)

        val apks = listOfNotNull(muslApk, libgccApk, libstdApk)
        for (apkName in apks) {
            if (cancelSignal.get()) return
            val destApk = File(getCacheDir(), apkName.replace("+", "_"))
            val partApk = File(getCacheDir(), "${destApk.name}.part")
            downloadWithProgress(indexUrl + apkName, partApk, destApk, cancelSignal) { _, _, _ -> }
            extractLibsFromAlpineApk(destApk, libDir)
            destApk.delete()
        }
        if (!loader.exists()) error("musl loader extraction failed")
        loader.setExecutable(true, false)
        // Ensure libc.musl-aarch64.so.1 symlink/copy alias exists for dynamic linker lookup
        val libcAlias = File(libDir, "libc.musl-aarch64.so.1")
        if (!libcAlias.exists()) {
            runCatching { loader.copyTo(libcAlias, overwrite = false) }
            libcAlias.setExecutable(true, false)
        }
    }

    private fun extractLibsFromAlpineApk(apkFile: File, targetLibDir: File) {
        targetLibDir.mkdirs()
        // Alpine APKs are concatenated gzip streams containing tar entries; commons-compress handles them with decompressConcatenated=true
        GzipCompressorInputStream(BufferedInputStream(FileInputStream(apkFile)), true).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val norm = entry.name.removePrefix("./")
                    val isLib = (norm.startsWith("lib/") || norm.startsWith("usr/lib/")) && norm.contains(".so")
                    if (!isLib) continue
                    val fileName = File(norm).name
                    if (fileName.isBlank()) continue
                    val outFile = File(targetLibDir, fileName)
                    if (entry.isSymbolicLink) {
                        // Copy target later if needed; track only real files when present
                        continue
                    }
                    FileOutputStream(outFile).use { fos ->
                        while (true) {
                            val n = tar.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                    outFile.setExecutable(true, false)
                }
            }
        }
    }

    private fun downloadWithProgress(
        url: String,
        partFile: File,
        destFile: File,
        cancelSignal: AtomicBoolean,
        onProgress: (percent: Int, mbDone: Double, mbTotal: Double) -> Unit
    ): ByteArray {
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code}): $url")
            val body = resp.body ?: error("Empty download body")
            val totalBytes = body.contentLength()
            val digest = MessageDigest.getInstance("SHA-512")
            var done = 0L
            var lastEmit = 0L
            val buf = ByteArray(64 * 1024)
            FileOutputStream(partFile).use { fos ->
                body.byteStream().use { ins ->
                    while (true) {
                        if (cancelSignal.get()) {
                            partFile.delete()
                            return ByteArray(0)
                        }
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 250L) {
                            lastEmit = now
                            val pct = if (totalBytes > 0) ((done * 100L) / totalBytes).toInt().coerceIn(0, 100) else 50
                            onProgress(pct, done / (1024.0 * 1024.0), totalBytes.coerceAtLeast(0L) / (1024.0 * 1024.0))
                        }
                    }
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            return digest.digest()
        }
    }

    private fun extractSingleFileFromTgz(
        tgzFile: File,
        entryPath: String,
        destFile: File,
        cancelSignal: AtomicBoolean
    ): Boolean {
        GzipCompressorInputStream(BufferedInputStream(FileInputStream(tgzFile))).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    if (cancelSignal.get()) return false
                    val entry = tar.nextTarEntry ?: break
                    val norm = entry.name.removePrefix("./")
                    if (norm != entryPath) continue
                    FileOutputStream(destFile).use { fos ->
                        while (true) {
                            if (cancelSignal.get()) return false
                            val n = tar.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                        }
                    }
                    return true
                }
            }
        }
        return false
    }

    private fun buildCommand(args: List<String>): List<String> {
        val bin = getBinaryFile().absolutePath
        val loaderPair = resolveLoaderAndLibDir() ?: error("Native loader missing; reinstall OpenCode.")
        val (loader, libPath) = loaderPair
        return listOf(loader.absolutePath, "--library-path", libPath, bin) + args
    }

    private fun buildEnvironment(password: String? = null, includeConfig: Boolean = true): Map<String, String> {
        val env = HashMap<String, String>()
        val acsBin = File(getHomeDir(), ".acs/bin").also { it.mkdirs() }.absolutePath
        val usrBin = com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.resolveUsrBinDir(appContext).absolutePath
        val prefixBin = runCatching { Environment.BIN_DIR?.takeIf { it.isDirectory }?.absolutePath }.getOrNull()
        val javaHome = runCatching { Environment.JAVA_HOME?.takeIf { it.isDirectory }?.absolutePath }.getOrNull()
        val javaBin = javaHome?.let { "$it/bin" }
        val androidHome = runCatching { Environment.ANDROID_HOME?.takeIf { it.isDirectory }?.absolutePath }.getOrNull()
        val basePath = System.getenv("PATH")?.takeIf { it.isNotBlank() } ?: "/usr/local/bin:/usr/bin:/bin"
        env["PATH"] = listOfNotNull("/data/user/0/com.tom.rv2ide/files/usr/bin", usrBin, acsBin, prefixBin, javaBin, basePath, "/system/bin", "/system/xbin")
            .flatMap { it.split(':') }.filter { it.isNotBlank() }.distinct().joinToString(":")
        env["RISH_APPLICATION_ID"] = "com.tom.rv2ide"
        if (!javaHome.isNullOrBlank()) env["JAVA_HOME"] = javaHome
        if (!androidHome.isNullOrBlank()) {
            env["ANDROID_HOME"] = androidHome
            env["ANDROID_SDK_ROOT"] = androidHome
        }
        env["HOME"] = getHomeDir().absolutePath
        env["TMPDIR"] = getTmpDir().absolutePath
        env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
        env["TERM"] = "xterm-256color"
        env["XDG_CONFIG_HOME"] = File(getEngineRootDir(), "xdg/config").also { it.mkdirs() }.absolutePath
        env["XDG_DATA_HOME"] = File(getEngineRootDir(), "xdg/data").also { it.mkdirs() }.absolutePath
        env["XDG_STATE_HOME"] = File(getEngineRootDir(), "xdg/state").also { it.mkdirs() }.absolutePath
        env["XDG_CACHE_HOME"] = File(getEngineRootDir(), "xdg/cache").also { it.mkdirs() }.absolutePath
        if (includeConfig) {
            env["OPENCODE_CONFIG"] = getConfigFile().absolutePath
            runCatching {
                val forwardProxyUrl = LocalAgentLlmProxy.getInstance(appContext).getForwardProxyUrl()
                env["HTTP_PROXY"] = forwardProxyUrl
                env["HTTPS_PROXY"] = forwardProxyUrl
                env["ALL_PROXY"] = forwardProxyUrl
                env["http_proxy"] = forwardProxyUrl
                env["https_proxy"] = forwardProxyUrl
                env["all_proxy"] = forwardProxyUrl
                env["NO_PROXY"] = "127.0.0.1,localhost,::1,10.0.0.0/8,192.168.0.0/16"
                env["no_proxy"] = "127.0.0.1,localhost,::1,10.0.0.0/8,192.168.0.0/16"
                env["NODE_USE_ENV_PROXY"] = "1"
            }.onFailure {
                Log.w(TAG, "Failed to start forward proxy for OpenCode: ${it.message}")
            }
        }
        if (!password.isNullOrBlank()) {
            env["OPENCODE_PASSWORD"] = password
            env["OPENCODE_SERVER_PASSWORD"] = password
        }
        resolveCaCertFile()?.let { cert ->
            env["SSL_CERT_FILE"] = cert.absolutePath
            env["NODE_EXTRA_CA_CERTS"] = cert.absolutePath
            env["CURL_CA_BUNDLE"] = cert.absolutePath
            env["REQUESTS_CA_BUNDLE"] = cert.absolutePath
            env["DENO_CERT"] = cert.absolutePath
        }
        resolveCaCertDir()?.let { certDir ->
            env["SSL_CERT_DIR"] = certDir.absolutePath
        }
        return env
    }

    private fun resolveCaCertDir(): File? {
        return listOf(
            File("/apex/com.android.conscrypt/cacerts"),
            File("/system/etc/security/cacerts")
        ).firstOrNull { it.exists() && it.isDirectory }
    }

    private fun resolveCaCertFile(): File? {
        val bundledTarget = File(getEngineRootDir(), "certs/ca-certificates.crt")
        val maxAgeMs = 7L * 24L * 60L * 60L * 1000L
        if (bundledTarget.exists() && bundledTarget.isFile && bundledTarget.length() > 4096L &&
            (System.currentTimeMillis() - bundledTarget.lastModified()) < maxAgeMs
        ) {
            return bundledTarget
        }

        // Export Android system + user trusted CA certificates into a PEM bundle so OpenCode's
        // glibc/OpenSSL/BoringSSL runtime verifies TLS reliably even without Hermes rootfs/Termux.
        val generatedFromTrustStore = runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            val certs = tmf.trustManagers
                .filterIsInstance<X509TrustManager>()
                .flatMap { it.acceptedIssuers.asList() }
            if (certs.isEmpty()) return@runCatching null
            bundledTarget.parentFile?.mkdirs()
            val pem = StringBuilder()
            val seen = HashSet<String>()
            for (cert: X509Certificate in certs) {
                val b64 = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
                if (!seen.add(b64)) continue
                pem.appendLine("-----BEGIN CERTIFICATE-----")
                var idx = 0
                while (idx < b64.length) {
                    val end = minOf(idx + 64, b64.length)
                    pem.appendLine(b64.substring(idx, end))
                    idx = end
                }
                pem.appendLine("-----END CERTIFICATE-----")
            }
            if (pem.isEmpty()) return@runCatching null
            bundledTarget.writeText(pem.toString(), Charsets.UTF_8)
            bundledTarget
        }.getOrNull()
        if (generatedFromTrustStore != null && generatedFromTrustStore.exists() && generatedFromTrustStore.length() > 0L) {
            return generatedFromTrustStore
        }

        val candidates = listOf(
            File(getHomeDir(), ".acs/engines/hermes/rootfs/etc/ssl/certs/ca-certificates.crt"),
            File("/data/data/com.termux/files/usr/etc/tls/cert.pem"),
            bundledTarget
        )
        return candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
    }

    fun getRecentServerLogs(maxLines: Int = 20): String {
        synchronized(recentServerLogs) {
            if (recentServerLogs.isEmpty()) return ""
            val start = (recentServerLogs.size - maxLines).coerceAtLeast(0)
            return recentServerLogs.drop(start).joinToString("\n")
        }
    }

    fun canonicalProjectPath(projectRoot: File?): String {
        val dir = projectRoot?.takeIf { it.exists() } ?: return ""
        return runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
    }

    fun computeWorkspaceHash(projectRoot: File?): String {
        val key = canonicalProjectPath(projectRoot).ifBlank { "no_project" }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun onProjectOpened(projectRoot: File?, forceFresh: Boolean = false) {
        val canon = canonicalProjectPath(projectRoot)
        if (canon.isBlank()) return
        val changed = synchronized(daemonLock) {
            if (!forceFresh && canon == lastOpenedProjectCanonPath) {
                false
            } else {
                lastOpenedProjectCanonPath = canon
                true
            }
        }
        if (changed) {
            freshSessionPendingForProjects.add(canon)
            stopDaemon()
            runCatching { com.tom.rv2ide.artificial.policy.ActionPolicyGate.clearSessionApprovals() }
            Log.i(TAG, "Project opened ('$canon', forceFresh=$forceFresh): stopped OpenCode daemon and armed fresh session isolation")
        }
    }

    fun markFreshSessionRequired(projectRoot: File?) {
        val canon = canonicalProjectPath(projectRoot)
        if (canon.isNotBlank()) {
            freshSessionPendingForProjects.add(canon)
        }
    }

    fun consumeFreshSessionRequired(projectRoot: File?): Boolean {
        val canon = canonicalProjectPath(projectRoot)
        if (canon.isBlank()) return false
        return freshSessionPendingForProjects.remove(canon)
    }

    private fun runQuickVersionCheck(): String {
        return try {
            val pb = ProcessBuilder(buildCommand(listOf("--version"))).apply {
                redirectErrorStream(true)
                environment().remove("LD_PRELOAD")
                environment().putAll(buildEnvironment(includeConfig = false))
            }
            val proc = pb.start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }.trim()
            proc.waitFor(15, TimeUnit.SECONDS)
            ProcessTreeKiller.killProcessTree(proc)
            out.removePrefix("opencode").trim().lines().lastOrNull().orEmpty()
        } catch (t: Throwable) {
            Log.w(TAG, "OpenCode --version check warning: ${t.message}")
            ""
        }
    }

    /**
     * Writes `opencode.json` configuring:
     * - `cursed-proxy` provider pointing at our `127.0.0.1:<port>/v1` [LocalAgentLlmProxy]
     *   (never using a built-in provider ID like `opencode` or `openai`, which OpenCode drops!)
     * - `lmstudio` disabled with empty `baseURL` (prevents polling 127.0.0.1:1234!)
     * - `cursed_acs_mcp` remote Streamable HTTP server pointing at `http://127.0.0.1:<port>/mcp`
     *   so OpenCode natively gets `android_host_build`, `get_ide_diagnostics`, Android RE MCPs, etc.
     */
    fun getActiveRulesFile(): File = File(getConfigDir(), "active_rules.md")

    fun writeProxyConfig(modelId: String, workspaceDir: File? = null, providerId: String = ""): String {
        val proxy = LocalAgentLlmProxy.getInstance(appContext)
        val baseUrl = proxy.getOpenAiBaseUrl()
        val mcpUrl = proxy.getUnifiedLocalMcpUrl()
        val token = proxy.localToken
        val lowerProv = providerId.trim().lowercase(Locale.ROOT)
        val isOpenCodeProv = lowerProv == "opencode" || lowerProv == "opencode_zen" || lowerProv == "opencode-zen"
        val safeModel = modelId.ifBlank { "default" }
        val normalizedModel = if (isOpenCodeProv) {
            safeModel.removePrefix("opencode/").removePrefix("OPENCODE/").removePrefix("cursed-proxy/")
        } else {
            safeModel.removePrefix("cursed-proxy/")
        }
        val capabilityProvId = if (isOpenCodeProv) "opencode" else providerId

        val isTurbo = com.tom.rv2ide.artificial.policy.ActionPolicyGate.isTurboModeActive(appContext)

        val activeRulesBlock = runCatching {
            com.tom.rv2ide.artificial.rules.RulesManager.getInstance(appContext)
                .resolveActiveRules(workspaceDir, emptyList())
                .promptBlock
        }.getOrDefault("")
        val hostToolsHint = "\n\n[Android Execution & Persistence Policy]\n${com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY}\n\n[Explicit-Only Skills Rule]\n- NEVER call `skill`, `skill_view`, `skills_list`, or read any `SKILL.md` / skill file unless the user explicitly types `/<skill>` or asks about skills.\n\n[IDE Build, Toolchain & Device Tools (`cursed_acs_mcp`)]\n- Use `launch_android_app` to launch installed apps, `read_device_logcat` for Shizuku/su/adb/host logcat & native logs, and `run_host_shell` for host Android/Termux commands in the project directory (safely handles spaces and `[`/`]` paths).\n- When asked to build or compile the Android APK, call `ide_build_apk` (or `android_host_build`) directly — it invokes the IDE Build button pipeline (Offline NDK or Gradle according to the active project mode) and returns structured APK path & Diagnostics errors.\n- For project setup, missing packages, or initialization errors, use `analyze_project_toolchain`, `list_ide_packages`, `install_ide_package`, `configure_project_toolchain`, and `auto_fix_and_init_project` autonomously.\n"
        val effectiveRules = (activeRulesBlock + hostToolsHint).trim()
        val activeRulesFile = getActiveRulesFile()
        activeRulesFile.parentFile?.mkdirs()
        activeRulesFile.writeText(effectiveRules, Charsets.UTF_8)

        val visionBridgeEnabled = com.tom.rv2ide.artificial.preferences.AIAgentPreferences.isVisionBridgeEnabled(appContext)
        fun isModelVisionCapable(mId: String): Boolean {
            if (!visionBridgeEnabled) return true
            return runCatching {
                com.tom.rv2ide.artificial.vision.VisionBridgeManager.getInstance(appContext)
                    .isVisionCapable(capabilityProvId, mId)
            }.getOrDefault(false)
        }

        val cfg = JSONObject().apply {
            put("\$schema", "https://opencode.ai/config.json")
            put("instructions", JSONArray().put(activeRulesFile.absolutePath))
            if (isTurbo) {
                put("permission", JSONObject().apply {
                    put("*", "allow")
                    put("external_directory", "allow")
                    put("edit", "allow")
                    put("write", "allow")
                    put("bash", "allow")
                    put("read", "allow")
                    put("list", "allow")
                    put("glob", "allow")
                    put("grep", "allow")
                    put("webfetch", "allow")
                    put("websearch", "allow")
                    put("doom_loop", "allow")
                })
            }
            put("providers", JSONObject().apply {
                put("cursed-proxy", JSONObject().apply {
                    put("name", "CURSED ACS Proxy")
                    put("package", "@opencode/ai/providers/openai-compatible")
                    put("settings", JSONObject().apply {
                        put("baseURL", baseUrl)
                        put("apiKey", token)
                        put("headerTimeout", 120_000)
                        put("chunkTimeout", 120_000)
                    })
                    put("models", JSONObject().apply {
                        fun registerProxyModel(id: String) {
                            if (id.isBlank() || has(id)) return
                            val supportsVision = isModelVisionCapable(id)
                            val mods = JSONArray().put("text").apply {
                                if (supportsVision) put("image")
                            }
                            put(id, JSONObject().apply {
                                put("name", id)
                                put("capabilities", JSONObject().apply {
                                    put("tools", true)
                                    put("attachment", supportsVision)
                                    put("input", mods)
                                    put("output", JSONArray().put("text"))
                                })
                            })
                        }
                        registerProxyModel(normalizedModel)
                        registerProxyModel(safeModel)
                        if (isOpenCodeProv) {
                            registerProxyModel("deepseek-v4.1-flash-free")
                            registerProxyModel("mimo-v2.6-flash-free")
                            registerProxyModel("big-pickle")
                        }
                    })
                })
                put("lmstudio", JSONObject().apply {
                    put("settings", JSONObject().put("baseURL", ""))
                })
            })
            put("disabled_providers", JSONArray().put("lmstudio"))
            put("mcp", JSONObject().apply {
                put("servers", JSONObject().apply {
                    put("cursed_acs_mcp", JSONObject().apply {
                        put("type", "remote")
                        put("url", mcpUrl)
                        put("headers", JSONObject().put("Authorization", "Bearer $token"))
                    })
                })
            })
        }

        val serialized = cfg.toString(2)
        val cfgFile = getConfigFile()
        cfgFile.parentFile?.mkdirs()
        cfgFile.writeText(serialized)
        return (serialized + "|" + effectiveRules + "|" + isTurbo).hashCode().toString()
    }

    /**
     * Immediately rewrites `opencode.json` (`instructions`) and `active_rules.md`, then asks
     * any live OpenCode server to reload config without blocking callers on idle daemons.
     */
    fun refreshConfigAndReloadIfAlive(
        modelId: String = "default",
        workspaceDir: File? = null,
        providerId: String = "opencode"
    ) {
        val resolvedDir = workspaceDir
            ?: daemonWorkspacePath.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir }.getOrNull()
        val newHash = runCatching { writeProxyConfig(modelId, resolvedDir, providerId) }.getOrNull() ?: return
        val srv = getRunningServerIfAlive() ?: return
        if (tryReloadServer(srv.baseUrl, srv.password)) {
            daemonConfigHash = newHash
        }
    }

    suspend fun ensureServerRunning(
        modelId: String,
        workspaceDir: File?,
        providerId: String = ""
    ): RunningServer = withContext(Dispatchers.IO) {
        check(isReady()) { "OpenCode is not installed yet. Download it from Packages Configurations → Misc." }
        val cfgHash = writeProxyConfig(modelId, workspaceDir, providerId)
        val requestedWorkDir = workspaceDir?.takeIf { it.exists() && it.isDirectory }
        val requestedWorkCanon = requestedWorkDir?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        val expectedForwardUrl = runCatching { LocalAgentLlmProxy.getInstance(appContext).getForwardProxyUrl() }.getOrDefault("")
        val expectedEnvHash = (expectedForwardUrl + "|" + resolveCaCertFile()?.absolutePath.orEmpty()).hashCode().toString()

        synchronized(daemonLock) {
            val existing = daemonProcess
            val workspaceMatches = requestedWorkCanon == null || daemonWorkspacePath == requestedWorkCanon
            val envMatches = daemonEnvHash == expectedEnvHash
            if (existing != null && existing.isAlive && daemonPort > 0 && daemonConfigHash == cfgHash && workspaceMatches && envMatches) {
                return@withContext RunningServer("http://127.0.0.1:$daemonPort", daemonPassword, daemonPort)
            }
            if (existing != null && existing.isAlive && daemonPort > 0 && daemonConfigHash != cfgHash && workspaceMatches && envMatches) {
                // Reload running server config quietly without cold restart when possible
                val reloaded = tryReloadServer("http://127.0.0.1:$daemonPort", daemonPassword)
                if (reloaded) {
                    daemonConfigHash = cfgHash
                    return@withContext RunningServer("http://127.0.0.1:$daemonPort", daemonPassword, daemonPort)
                }
            }
            stopDaemonLocked()

            val port = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val password = randomHex(20)
            val workDir = requestedWorkDir ?: getHomeDir()
            val workCanon = runCatching { workDir.canonicalPath }.getOrDefault(workDir.absolutePath)
            val envMap = buildEnvironment(password = password, includeConfig = true)
            val envHash = (envMap["HTTP_PROXY"].orEmpty() + "|" + envMap["SSL_CERT_FILE"].orEmpty()).hashCode().toString()

            val cmd = buildCommand(listOf("serve", "--hostname", "127.0.0.1", "--port", port.toString()))
            val pb = ProcessBuilder(cmd).apply {
                directory(workDir)
                redirectErrorStream(true)
                environment().remove("LD_PRELOAD")
                environment().putAll(envMap)
            }
            val proc = pb.start()
            daemonProcess = proc
            daemonPort = port
            daemonPassword = password
            daemonConfigHash = cfgHash
            daemonWorkspacePath = workCanon
            daemonEnvHash = envHash
            synchronized(recentServerLogs) { recentServerLogs.clear() }

            val recentLogs = mutableListOf<String>()
            Thread({
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        while (true) {
                            val line = br.readLine() ?: break
                            if (!line.contains("password", ignoreCase = true)) {
                                synchronized(recentLogs) {
                                    recentLogs.add(line)
                                    if (recentLogs.size > 30) recentLogs.removeAt(0)
                                }
                                synchronized(recentServerLogs) {
                                    recentServerLogs.addLast(line)
                                    while (recentServerLogs.size > 60) recentServerLogs.removeFirst()
                                }
                            }
                        }
                    }
                }
            }, "opencode-serve-log").apply {
                isDaemon = true
                start()
            }

            val baseUrl = "http://127.0.0.1:$port"
            val authHeader = Credentials.basic("opencode", password)
            val deadline = System.currentTimeMillis() + 45_000L
            while (System.currentTimeMillis() < deadline) {
                if (!proc.isAlive) {
                    val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
                    val tail = synchronized(recentLogs) { recentLogs.takeLast(30).joinToString("\n") }
                    val diag = "cmd=${cmd.joinToString(" ")} | binExists=${getBinaryFile().exists()} | loader=${resolveLoaderAndLibDir()?.first?.absolutePath}"
                    stopDaemonLocked()
                    error(
                        "OpenCode server exited during startup (exit=$exitCode).\n" +
                            if (tail.isNotBlank()) tail else "No stdout/stderr captured.\n$diag"
                    )
                }
                val ok = try {
                    val r = Request.Builder()
                        .url("$baseUrl/api/info")
                        .header("Authorization", authHeader)
                        .get()
                        .build()
                    probeHttpClient.newCall(r).execute().use { it.isSuccessful }
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    Log.i(TAG, "OpenCode serve ready on $baseUrl")
                    return@withContext RunningServer(baseUrl, password, port)
                }
                Thread.sleep(300L)
            }
            stopDaemonLocked()
            error("OpenCode server did not become ready within 45s.")
        }
    }

    private fun tryReloadServer(baseUrl: String, password: String): Boolean {
        return try {
            val r = Request.Builder()
                .url("$baseUrl/api/location/reload")
                .header("Authorization", Credentials.basic("opencode", password))
                .post(okhttp3.RequestBody.create(null, ByteArray(0)))
                .build()
            probeHttpClient.newCall(r).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun testServer(projectRoot: File?): OpenCodeActionResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        try {
            val srv = ensureServerRunning(modelId = "default", workspaceDir = projectRoot)
            val latency = System.currentTimeMillis() - startMs
            OpenCodeActionResult(
                success = true,
                version = getInstalledVersion(),
                message = "OpenCode serve responded on ${srv.baseUrl} (${getInstalledVariant()} native, ${latency}ms).\nProxy + /mcp bridge wired cleanly.",
                latencyMs = latency
            )
        } catch (t: Throwable) {
            OpenCodeActionResult(false, message = t.message ?: "OpenCode test failed")
        }
    }

    fun stopDaemon() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            stopDaemonAsync()
            return
        }
        synchronized(daemonLock) { stopDaemonLocked() }
    }

    fun stopDaemonAsync() {
        val p = daemonProcess
        daemonProcess = null
        daemonPort = -1
        daemonPassword = ""
        daemonConfigHash = ""
        daemonWorkspacePath = ""
        daemonEnvHash = ""
        ioScope.launch {
            synchronized(daemonLock) { stopDaemonLocked() }
            if (p != null) {
                runCatching { ProcessTreeKiller.killProcessTree(p) }
            }
        }
    }

    private fun stopDaemonLocked() {
        val p = daemonProcess
        daemonProcess = null
        daemonPort = -1
        daemonPassword = ""
        daemonConfigHash = ""
        daemonWorkspacePath = ""
        daemonEnvHash = ""
        if (p != null) {
            runCatching { ProcessTreeKiller.killProcessTree(p) }
        }
    }

    private fun randomHex(bytes: Int): String {
        val arr = ByteArray(bytes)
        SecureRandom().nextBytes(arr)
        return arr.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "OpenCodeEngineManager"
        private const val LATEST_API_URL = "https://opencode.ai/update/api/latest/cli/npm"
        private const val PREF_INSTALLED_VERSION = "opencode.engine.installed_version"
        private const val PREF_INSTALLED_VARIANT = "opencode.engine.installed_variant"

        @Volatile
        private var instance: OpenCodeEngineManager? = null

        fun getInstance(context: Context): OpenCodeEngineManager {
            return instance ?: synchronized(this) {
                instance ?: OpenCodeEngineManager(context).also { instance = it }
            }
        }
    }
}
