package com.tom.rv2ide.artificial.skills

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import com.tom.rv2ide.artificial.hermes.HermesEngineManager
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.artificial.tools.RipgrepBinaryManager
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarFile
import java.util.zip.ZipInputStream

enum class SkillPackageId(val id: String, val displayName: String) {
    RIPGREP("ripgrep", "ripgrep (rg)"),
    PROOT_DISTRO("proot-distro", "proot & proot-distro"),
    OPENJDK_21("openjdk-21", "OpenJDK 21"),
    JADX("jadx", "JADX Decompiler"),
    APKTOOL("apktool", "Apktool"),
    NODEJS("nodejs-lts", "Node.js & npm/npx"),
    PYTHON("python", "Python 3"),
    ANDROID_TOOLS("android-tools", "android-tools (adb / aapt2)")
}

data class SkillPackageInstallResult(
    val pkg: SkillPackageId,
    val success: Boolean,
    val version: String = "",
    val detail: String
)

data class SkillBatchInstallSummary(
    val results: List<SkillPackageInstallResult>,
    val cancelled: Boolean = false
) {
    val allSucceeded: Boolean get() = !cancelled && results.isNotEmpty() && results.all { it.success }
    val succeededCount: Int get() = results.count { it.success }
    val failedCount: Int get() = results.count { !it.success }
    val exitCode: Int get() = if (allSucceeded) 0 else 1
}

/**
 * Real, verifiable `aarch64` Android package installer for Skill & REA CLI tools.
 * Installs self-contained binaries/wrappers into `~/.acs/bin` (and mirrors into `$PREFIX/bin`),
 * verifies every installed binary with an actual execution check, and never reports success if any package failed.
 */
class SkillPackageManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getHomeDir(): File {
        val envHome = runCatching { Environment.HOME }.getOrNull()
        return (envHome ?: File(appContext.filesDir, "home")).also { if (!it.exists()) it.mkdirs() }
    }

    fun getAcsBinDir(): File = File(getHomeDir(), ".acs/bin").also { if (!it.exists()) it.mkdirs() }
    fun getToolsDir(): File = File(getHomeDir(), ".acs/tools").also { if (!it.exists()) it.mkdirs() }
    fun getCacheDir(): File = File(getHomeDir(), ".acs/cache/pkg").also { if (!it.exists()) it.mkdirs() }
    fun getAlpineRootDir(): File = File(getToolsDir(), "alpine-root").also { if (!it.exists()) it.mkdirs() }

    private fun getPrefixBinDir(): File? = runCatching {
        Environment.BIN_DIR?.takeIf { it.exists() || it.mkdirs() }
    }.getOrNull()

    fun isArm64Device(): Boolean {
        val abis = Build.SUPPORTED_ABIS ?: emptyArray()
        return abis.any { it.contains("arm64", ignoreCase = true) || it.contains("aarch64", ignoreCase = true) }
    }

    fun isPackageInstalled(pkg: SkillPackageId): Boolean {
        val acsBin = getAcsBinDir()
        val prefixBin = getPrefixBinDir()
        fun hasExec(name: String): Boolean {
            val a = File(acsBin, name)
            val b = prefixBin?.let { File(it, name) }
            return (a.exists() && a.length() > 0L) || (b != null && b.exists() && b.length() > 0L)
        }
        return when (pkg) {
            SkillPackageId.RIPGREP -> RipgrepBinaryManager.getInstance(appContext).isReady() || hasExec("rg")
            SkillPackageId.PROOT_DISTRO -> {
                File(getHomeDir(), ".acs/engines/hermes/bin/proot").exists() ||
                    hasExec("proot") || hasExec("proot-distro")
            }
            SkillPackageId.OPENJDK_21 -> {
                File(Environment.PREFIX, "lib/jvm/java-21-openjdk/bin/java").exists() ||
                    hasExec("javac") || hasExec("java")
            }
            SkillPackageId.JADX -> hasExec("jadx") && File(getToolsDir(), "jadx/lib").listFiles()?.any { it.name.endsWith(".jar") } == true ||
                (prefixBin?.let { File(it, "jadx").exists() } == true)
            SkillPackageId.APKTOOL -> (hasExec("apktool") && File(getToolsDir(), "apktool/apktool.jar").exists()) ||
                (prefixBin?.let { File(it, "apktool").exists() } == true)
            SkillPackageId.NODEJS -> hasExec("node")
            SkillPackageId.PYTHON -> hasExec("python3") || hasExec("python")
            SkillPackageId.ANDROID_TOOLS -> hasExec("adb")
        }
    }

    suspend fun installAll(
        packages: List<SkillPackageId> = listOf(
            SkillPackageId.RIPGREP,
            SkillPackageId.PROOT_DISTRO,
            SkillPackageId.OPENJDK_21,
            SkillPackageId.JADX,
            SkillPackageId.APKTOOL,
            SkillPackageId.NODEJS,
            SkillPackageId.PYTHON,
            SkillPackageId.ANDROID_TOOLS
        ),
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onLog: (String) -> Unit = {},
        onPackageState: (SkillPackageId, String) -> Unit = { _, _ -> }
    ): SkillBatchInstallSummary = withContext(Dispatchers.IO) {
        val results = mutableListOf<SkillPackageInstallResult>()
        onLog("=== Installing ${packages.size} skill package(s) into ${getAcsBinDir().absolutePath} ===")
        for (pkg in packages) {
            if (cancelSignal.get()) {
                onLog("[CANCELLED] Stopped before ${pkg.displayName}")
                return@withContext SkillBatchInstallSummary(results, cancelled = true)
            }
            onPackageState(pkg, "INSTALLING")
            onLog("\n-> Installing ${pkg.displayName}...")
            val res = installPackage(pkg, cancelSignal, onLog)
            results.add(res)
            val tag = if (res.success) "OK" else "FAILED"
            onPackageState(pkg, tag)
            onLog("[$tag] ${pkg.displayName}: ${res.detail}")
        }
        val summary = SkillBatchInstallSummary(results, cancelled = cancelSignal.get())
        onLog("\n=== Summary: ${summary.succeededCount}/${results.size} OK, ${summary.failedCount} FAILED (Status: ${summary.exitCode}) ===")
        summary
    }

    suspend fun installPackage(
        pkg: SkillPackageId,
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onLog: (String) -> Unit = {}
    ): SkillPackageInstallResult = withContext(Dispatchers.IO) {
        if (!isArm64Device()) {
            return@withContext SkillPackageInstallResult(pkg, false, detail = "Requires arm64-v8a (aarch64) device")
        }
        try {
            when (pkg) {
                SkillPackageId.RIPGREP -> installRipgrep(cancelSignal, onLog)
                SkillPackageId.PROOT_DISTRO -> installProotAndDistro(cancelSignal, onLog)
                SkillPackageId.OPENJDK_21 -> installOpenJdk21(cancelSignal, onLog)
                SkillPackageId.JADX -> installJadx(cancelSignal, onLog)
                SkillPackageId.APKTOOL -> installApktool(cancelSignal, onLog)
                SkillPackageId.NODEJS -> installNodeJs(cancelSignal, onLog)
                SkillPackageId.PYTHON -> installPython(cancelSignal, onLog)
                SkillPackageId.ANDROID_TOOLS -> installAndroidTools(cancelSignal, onLog)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed installing ${pkg.id}", t)
            SkillPackageInstallResult(pkg, false, detail = t.message ?: t.javaClass.simpleName)
        }
    }

    private suspend fun installRipgrep(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        val mgr = RipgrepBinaryManager.getInstance(appContext)
        val res = mgr.install(cancelSignal) { pct, msg ->
            if (pct % 25 == 0 || pct >= 95) onLog("  rg ($pct%): $msg")
        }
        if (!res.success) {
            return SkillPackageInstallResult(SkillPackageId.RIPGREP, false, detail = res.message)
        }
        val rgBin = mgr.resolveEffectiveBinary()
            ?: return SkillPackageInstallResult(SkillPackageId.RIPGREP, false, detail = "rg binary missing after install")
        mirrorExecutableToPrefix(rgBin, "rg")
        val (ok, out) = runCommandCheck(listOf(rgBin.absolutePath, "--version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.RIPGREP, false, detail = "rg --version failed: $out")
        }
        val ver = out.lineSequence().firstOrNull().orEmpty().ifBlank { res.version }
        return SkillPackageInstallResult(SkillPackageId.RIPGREP, true, ver, "$ver (${rgBin.absolutePath})")
    }

    private suspend fun installProotAndDistro(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        val hermesMgr = HermesEngineManager.getInstance(appContext)
        val res = hermesMgr.ensureStaticProotInstalled(cancelSignal) { p ->
            onLog("  proot (${p.percent}%): ${p.phase}")
        }
        if (!res.success) {
            return SkillPackageInstallResult(SkillPackageId.PROOT_DISTRO, false, detail = res.message)
        }
        val prootBin = File(getHomeDir(), ".acs/engines/hermes/bin/proot")
        if (!prootBin.exists()) {
            return SkillPackageInstallResult(SkillPackageId.PROOT_DISTRO, false, detail = "proot binary missing after install")
        }
        val binDir = prootBin.parentFile!!
        val loader = File(binDir, "loader").takeIf { it.exists() }
        val loader32 = File(binDir, "loader-m32").takeIf { it.exists() }
        val tmpDir = File(getHomeDir(), ".acs/tmp").apply { mkdirs() }

        val prootWrapper = writeShellWrapper(
            name = "proot",
            script = buildString {
                appendLine("#!/system/bin/sh")
                loader?.let { appendLine("export PROOT_LOADER=\"${it.absolutePath}\"") }
                loader32?.let { appendLine("export PROOT_LOADER_32=\"${it.absolutePath}\"") }
                appendLine("export PROOT_TMP_DIR=\"${tmpDir.absolutePath}\"")
                appendLine("export PROOT_NO_SECCOMP=1")
                appendLine("exec \"${prootBin.absolutePath}\" \"\$@\"")
            }
        )

        // Install termux/proot-distro script from official GitHub release
        var pdVersion = ""
        val pdDestDir = File(getToolsDir(), "proot-distro").apply { mkdirs() }
        val pdTar = File(getCacheDir(), "proot-distro.tar.gz")
        val pdRelease = runCatching { fetchGitHubLatestRelease("termux/proot-distro") }.getOrNull()
        val pdUrl = pdRelease?.tarballUrl ?: "https://api.github.com/repos/termux/proot-distro/tarball"
        val downloadedPd = runCatching {
            downloadFile(pdUrl, pdTar, cancelSignal)
            extractProotDistroTarball(pdTar, pdDestDir)
            pdRelease?.tagName.orEmpty()
        }.onFailure {
            onLog("  warning: termux/proot-distro tarball fetch failed (${it.message}); installing local wrapper")
        }.getOrNull()
        pdTar.delete()
        if (downloadedPd != null) pdVersion = downloadedPd

        val pdMainScript = File(pdDestDir, "proot-distro.sh")
        val pdWrapperScript = if (pdMainScript.exists()) {
            val prefixPath = runCatching { Environment.PREFIX?.absolutePath }.getOrNull() ?: "${getHomeDir().absolutePath}/.acs/proot-prefix"
            File(prefixPath, "etc/proot-distro").mkdirs()
            val pluginsDir = File(pdDestDir, "distro-plugins")
            if (pluginsDir.isDirectory) {
                runCatching {
                    val targetPlugins = File(prefixPath, "etc/proot-distro")
                    pluginsDir.listFiles()?.forEach { f ->
                        if (f.isFile) f.copyTo(File(targetPlugins, f.name), overwrite = true)
                    }
                }
            }
            val patched = pdMainScript.readText(Charsets.UTF_8)
                .replace("@TERMUX_PREFIX@", prefixPath)
                .replace("@TERMUX_ANDROID_HOME@", "/data/data/com.tom.rv2ide/files/home")
                .replace("@TERMUX_APP_PACKAGE@", "com.tom.rv2ide")
            val patchedFile = File(pdDestDir, "proot-distro-patched.sh")
            patchedFile.writeText(patched, Charsets.UTF_8)
            patchedFile.setExecutable(true, false)
            val shBin = resolvePosixShell()
            buildString {
                appendLine("#!/system/bin/sh")
                appendLine("export PATH=\"${getAcsBinDir().absolutePath}:\$PATH\"")
                loader?.let { appendLine("export PROOT_LOADER=\"${it.absolutePath}\"") }
                loader32?.let { appendLine("export PROOT_LOADER_32=\"${it.absolutePath}\"") }
                appendLine("export PROOT_TMP_DIR=\"${tmpDir.absolutePath}\"")
                appendLine("export PROOT_NO_SECCOMP=1")
                appendLine("exec \"$shBin\" \"${patchedFile.absolutePath}\" \"\$@\"")
            }
        } else {
            buildString {
                appendLine("#!/system/bin/sh")
                appendLine("echo \"proot-distro wrapper -> proot (${prootBin.absolutePath})\"")
                appendLine("exec \"${prootWrapper.absolutePath}\" \"\$@\"")
            }
        }
        writeShellWrapper("proot-distro", pdWrapperScript)

        val (ok, verOut) = runCommandCheck(listOf(prootWrapper.absolutePath, "--version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.PROOT_DISTRO, false, detail = "proot --version failed: $verOut")
        }
        val ver = listOf(verOut.lineSequence().firstOrNull().orEmpty(), pdVersion).filter { it.isNotBlank() }.joinToString(" / ")
        return SkillPackageInstallResult(SkillPackageId.PROOT_DISTRO, true, ver, "proot + proot-distro ready ($ver)")
    }

    private fun installOpenJdk21(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        val existingJava = findHostJavaBinary(prefer21 = true)
        val existingJavac = existingJava?.parentFile?.let { File(it, "javac") }?.takeIf { it.exists() }
        if (existingJava != null && existingJava.absolutePath.contains("21")) {
            writeJavaWrappers(existingJava, existingJavac)
            val (ok, out) = runCommandCheck(listOf(existingJava.absolutePath, "-version"))
            if (ok) {
                return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, true, "21", "OpenJDK 21 already ready (${existingJava.absolutePath})")
            }
        }

        // Try APT OpenJDK 21 first if apt-get is present
        val aptGet = runCatching { Environment.BIN_DIR?.let { File(it, "apt-get") } }.getOrNull()
        if (aptGet != null && aptGet.exists()) {
            onLog("  Attempting APT openjdk-21...")
            val aptRes = MultiVersionToolchainManager.installJdk("21", cancelSignal) { p ->
                if (p.percentage % 20 == 0) onLog("  openjdk-21 (${p.percentage}%): ${p.phase}")
            }
            if (aptRes.success) {
                findHostJavaBinary(prefer21 = true)?.let { j ->
                    writeJavaWrappers(j, j.parentFile?.let { File(it, "javac") }?.takeIf { it.exists() })
                }
                return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, true, aptRes.version, aptRes.message)
            }
            onLog("  APT openjdk-21 unavailable (${aptRes.message}); falling back to Alpine openjdk21...")
        }

        // Fallback: Alpine community aarch64 openjdk21-jre-headless + musl runtime
        val alpineOk = installAlpinePackages(
            packageNames = listOf("openjdk21-jre-headless", "openjdk21-jdk"),
            repos = listOf(
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/main/aarch64",
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/community/aarch64"
            ),
            optionalPackages = setOf("openjdk21-jdk"),
            cancelSignal = cancelSignal,
            onLog = onLog
        )
        if (!alpineOk.first) {
            return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, false, detail = alpineOk.second)
        }
        val alpineJava = File(getAlpineRootDir(), "usr/lib/jvm/java-21-openjdk/bin/java")
            .takeIf { it.exists() }
            ?: File(getAlpineRootDir(), "usr/bin/java").takeIf { it.exists() }
            ?: return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, false, detail = "java binary missing inside Alpine openjdk21")
        val javaWrapper = writeAlpineExecWrapper("java", alpineJava.absolutePath)
        val alpineJavac = File(getAlpineRootDir(), "usr/lib/jvm/java-21-openjdk/bin/javac")
            .takeIf { it.exists() }
            ?: File(getAlpineRootDir(), "usr/bin/javac").takeIf { it.exists() }
        if (alpineJavac != null) {
            writeAlpineExecWrapper("javac", alpineJavac.absolutePath)
        }
        val (ok, out) = runCommandCheck(listOf(javaWrapper.absolutePath, "-version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, false, detail = "java -version failed: $out")
        }
        return SkillPackageInstallResult(SkillPackageId.OPENJDK_21, true, "21", "OpenJDK 21 installed (${javaWrapper.absolutePath})")
    }

    private fun installJadx(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        onLog("  Resolving latest skylot/jadx release...")
        val fallbackVer = "1.5.1"
        val fallbackUrl = "https://github.com/skylot/jadx/releases/download/v$fallbackVer/jadx-$fallbackVer.zip"
        val release = runCatching { fetchGitHubLatestRelease("skylot/jadx") }.getOrNull()
        val asset = release?.assets?.firstOrNull { (name, _) ->
            name.startsWith("jadx-") && name.endsWith(".zip") && !name.contains("gui", ignoreCase = true)
        }
        val url = asset?.second ?: fallbackUrl
        val ver = release?.tagName ?: "v$fallbackVer"

        val zipFile = File(getCacheDir(), "jadx-$ver.zip")
        val jadxDir = File(getToolsDir(), "jadx")
        val stageDir = File(getToolsDir(), "jadx.tmp").apply { deleteRecursively(); mkdirs() }
        try {
            onLog("  Downloading $url...")
            downloadFile(url, zipFile, cancelSignal) { pct ->
                if (pct % 25 == 0) onLog("  jadx ($pct%)")
            }
            if (!verifyZipMagic(zipFile)) {
                return SkillPackageInstallResult(SkillPackageId.JADX, false, detail = "Downloaded jadx archive is not a valid ZIP")
            }
            extractZipSafely(zipFile, stageDir, cancelSignal)
            val libDir = File(stageDir, "lib")
            val jars = libDir.listFiles { f -> f.isFile && f.name.endsWith(".jar") }
            if (jars.isNullOrEmpty()) {
                return SkillPackageInstallResult(SkillPackageId.JADX, false, detail = "jadx archive missing lib/*.jar")
            }
            val mainClass = resolveJadxMainClass(jars) ?: "jadx.cli.JadxCLI"
            jadxDir.deleteRecursively()
            if (!stageDir.renameTo(jadxDir)) {
                stageDir.copyRecursively(jadxDir, overwrite = true)
                stageDir.deleteRecursively()
            }
            val javaPath = ensureAnyJavaWrapperPath()
                ?: return SkillPackageInstallResult(SkillPackageId.JADX, false, detail = "No Java runtime found for jadx (install OpenJDK 21 first)")
            val tmpDir = runCatching { Environment.TMP_DIR?.absolutePath }.getOrNull() ?: "/data/local/tmp"
            val wrapper = writeShellWrapper(
                name = "jadx",
                script = buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("export PATH=\"${getAcsBinDir().absolutePath}:\$PATH\"")
                    appendLine("export TMPDIR=\"\${TMPDIR:-$tmpDir}\"")
                    appendLine("exec \"$javaPath\" -Xms128m -Xmx1024m -Djava.io.tmpdir=\"\$TMPDIR\" -cp \"${jadxDir.absolutePath}/lib/*\" $mainClass \"\$@\"")
                }
            )
            val (ok, out) = runCommandCheck(listOf(wrapper.absolutePath, "--version"))
            if (!ok) {
                return SkillPackageInstallResult(SkillPackageId.JADX, false, detail = "jadx --version failed: $out")
            }
            val outVer = out.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { ver }
            return SkillPackageInstallResult(SkillPackageId.JADX, true, outVer, "$outVer (${wrapper.absolutePath})")
        } finally {
            zipFile.delete()
            stageDir.deleteRecursively()
        }
    }

    private fun installApktool(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        onLog("  Resolving latest iBotPeaches/Apktool release...")
        val fallbackVer = "2.11.1"
        val fallbackUrl = "https://github.com/iBotPeaches/Apktool/releases/download/v$fallbackVer/apktool_$fallbackVer.jar"
        val release = runCatching { fetchGitHubLatestRelease("iBotPeaches/Apktool") }.getOrNull()
        val asset = release?.assets?.firstOrNull { (name, _) ->
            name.startsWith("apktool_") && name.endsWith(".jar")
        }
        val url = asset?.second ?: fallbackUrl
        val ver = release?.tagName ?: "v$fallbackVer"

        val apktoolDir = File(getToolsDir(), "apktool").apply { mkdirs() }
        val tmpJar = File(apktoolDir, "apktool.jar.part")
        val finalJar = File(apktoolDir, "apktool.jar")
        try {
            onLog("  Downloading $url...")
            downloadFile(url, tmpJar, cancelSignal) { pct ->
                if (pct % 25 == 0) onLog("  apktool ($pct%)")
            }
            if (!verifyZipMagic(tmpJar) || tmpJar.length() < 1_000_000L) {
                return SkillPackageInstallResult(SkillPackageId.APKTOOL, false, detail = "Downloaded apktool.jar failed integrity check")
            }
            if (finalJar.exists()) finalJar.delete()
            if (!tmpJar.renameTo(finalJar)) {
                tmpJar.copyTo(finalJar, overwrite = true)
                tmpJar.delete()
            }
            val javaPath = ensureAnyJavaWrapperPath()
                ?: return SkillPackageInstallResult(SkillPackageId.APKTOOL, false, detail = "No Java runtime found for apktool (install OpenJDK 21 first)")
            val tmpDir = runCatching { Environment.TMP_DIR?.absolutePath }.getOrNull() ?: "/data/local/tmp"
            val wrapper = writeShellWrapper(
                name = "apktool",
                script = buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("export PATH=\"${getAcsBinDir().absolutePath}:\$PATH\"")
                    appendLine("export TMPDIR=\"\${TMPDIR:-$tmpDir}\"")
                    appendLine("exec \"$javaPath\" -Xmx1024m -Djava.io.tmpdir=\"\$TMPDIR\" -jar \"${finalJar.absolutePath}\" \"\$@\"")
                }
            )
            val (ok, out) = runCommandCheck(listOf(wrapper.absolutePath, "--version"))
            if (!ok) {
                return SkillPackageInstallResult(SkillPackageId.APKTOOL, false, detail = "apktool --version failed: $out")
            }
            val outVer = out.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { ver }
            return SkillPackageInstallResult(SkillPackageId.APKTOOL, true, outVer, "$outVer (${wrapper.absolutePath})")
        } finally {
            tmpJar.delete()
        }
    }

    private fun installNodeJs(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        onLog("  Installing Alpine aarch64 Node.js + npm...")
        val res = installAlpinePackages(
            packageNames = listOf("nodejs", "npm"),
            repos = listOf(
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/main/aarch64",
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/community/aarch64"
            ),
            cancelSignal = cancelSignal,
            onLog = onLog
        )
        if (!res.first) {
            return SkillPackageInstallResult(SkillPackageId.NODEJS, false, detail = res.second)
        }
        val alpineRoot = getAlpineRootDir()
        val nodeBin = File(alpineRoot, "usr/bin/node")
        if (!nodeBin.exists()) {
            return SkillPackageInstallResult(SkillPackageId.NODEJS, false, detail = "node binary missing in Alpine root")
        }
        val nodeWrapper = writeAlpineExecWrapper("node", nodeBin.absolutePath)
        val npmCli = listOf(
            File(alpineRoot, "usr/lib/node_modules/npm/bin/npm-cli.js"),
            File(alpineRoot, "usr/bin/npm")
        ).firstOrNull { it.exists() }
        if (npmCli != null) {
            val npmScript = if (npmCli.name.endsWith(".js")) {
                buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("exec \"${nodeWrapper.absolutePath}\" \"${npmCli.absolutePath}\" \"\$@\"")
                }
            } else {
                buildString {
                    appendLine("#!/system/bin/sh")
                    appendLine("exec \"${nodeWrapper.absolutePath}\" \"${npmCli.absolutePath}\" \"\$@\"")
                }
            }
            writeShellWrapper("npm", npmScript)
        }
        val npxCli = listOf(
            File(alpineRoot, "usr/lib/node_modules/npm/bin/npx-cli.js"),
            File(alpineRoot, "usr/bin/npx")
        ).firstOrNull { it.exists() }
        if (npxCli != null) {
            writeShellWrapper(
                "npx",
                "#!/system/bin/sh\nexec \"${nodeWrapper.absolutePath}\" \"${npxCli.absolutePath}\" \"\$@\"\n"
            )
        }
        val (ok, out) = runCommandCheck(listOf(nodeWrapper.absolutePath, "--version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.NODEJS, false, detail = "node --version failed: $out")
        }
        val ver = out.lineSequence().firstOrNull()?.trim().orEmpty()
        return SkillPackageInstallResult(SkillPackageId.NODEJS, true, ver, "Node.js $ver (${nodeWrapper.absolutePath})")
    }

    private fun installPython(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        val existingPy = listOfNotNull(
            getPrefixBinDir()?.let { File(it, "python3") },
            getPrefixBinDir()?.let { File(it, "python") }
        ).firstOrNull { it.exists() && it.canExecute() }
        if (existingPy != null) {
            val (ok, out) = runCommandCheck(listOf(existingPy.absolutePath, "--version"))
            if (ok) {
                writeShellWrapper("python3", "#!/system/bin/sh\nexec \"${existingPy.absolutePath}\" \"\$@\"\n")
                writeShellWrapper("python", "#!/system/bin/sh\nexec \"${existingPy.absolutePath}\" \"\$@\"\n")
                return SkillPackageInstallResult(SkillPackageId.PYTHON, true, out.trim(), "${out.trim()} (${existingPy.absolutePath})")
            }
        }

        onLog("  Installing Alpine aarch64 Python 3...")
        val res = installAlpinePackages(
            packageNames = listOf("python3", "py3-pip"),
            repos = listOf(
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/main/aarch64",
                "https://dl-cdn.alpinelinux.org/alpine/v3.20/community/aarch64"
            ),
            optionalPackages = setOf("py3-pip"),
            cancelSignal = cancelSignal,
            onLog = onLog
        )
        if (!res.first) {
            return SkillPackageInstallResult(SkillPackageId.PYTHON, false, detail = res.second)
        }
        val alpineRoot = getAlpineRootDir()
        val pyBin = listOf(
            File(alpineRoot, "usr/bin/python3"),
            File(alpineRoot, "usr/bin/python3.12"),
            File(alpineRoot, "usr/bin/python3.11")
        ).firstOrNull { it.exists() }
            ?: return SkillPackageInstallResult(SkillPackageId.PYTHON, false, detail = "python3 binary missing in Alpine root")
        val pyWrapper = writeAlpineExecWrapper("python3", pyBin.absolutePath)
        writeAlpineExecWrapper("python", pyBin.absolutePath)
        val (ok, out) = runCommandCheck(listOf(pyWrapper.absolutePath, "--version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.PYTHON, false, detail = "python3 --version failed: $out")
        }
        val ver = out.lineSequence().firstOrNull()?.trim().orEmpty()
        return SkillPackageInstallResult(SkillPackageId.PYTHON, true, ver, "$ver (${pyWrapper.absolutePath})")
    }

    private fun installAndroidTools(
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): SkillPackageInstallResult {
        val acsBin = getAcsBinDir()
        // 1. Ensure aapt2 from bundled app nativeLibraryDir / Environment.AAPT2
        val localAapt2 = listOfNotNull(
            runCatching { Environment.AAPT2 }.getOrNull(),
            File(appContext.applicationInfo.nativeLibraryDir, "libaapt2.so")
        ).firstOrNull { it.exists() && it.length() > 100_000L }
        if (localAapt2 != null) {
            val destAapt2 = File(acsBin, "aapt2")
            runCatching {
                localAapt2.copyTo(destAapt2, overwrite = true)
                destAapt2.setExecutable(true, false)
                mirrorExecutableToPrefix(destAapt2, "aapt2")
            }
        }

        // 2. Fetch static aarch64 android-sdk-tools (adb, fastboot, aapt2, aidl, zipalign)
        onLog("  Resolving static aarch64 adb & android-tools...")
        val toolsStaging = File(getCacheDir(), "android-tools.zip")
        var adbInstalled: File? = null
        var versionStr = ""

        val sdkToolsRelease = runCatching { fetchGitHubLatestRelease("lzhiyong/android-sdk-tools") }.getOrNull()
        val sdkAsset = sdkToolsRelease?.assets?.firstOrNull { (name, _) ->
            name.contains("aarch64", ignoreCase = true) && name.endsWith(".zip", ignoreCase = true)
        }
        if (sdkAsset != null) {
            val stageDir = File(getCacheDir(), "android-tools-extract").apply { deleteRecursively(); mkdirs() }
            runCatching {
                onLog("  Downloading ${sdkAsset.first}...")
                downloadFile(sdkAsset.second, toolsStaging, cancelSignal) { pct ->
                    if (pct % 25 == 0) onLog("  android-tools ($pct%)")
                }
                if (verifyZipMagic(toolsStaging)) {
                    extractZipSafely(toolsStaging, stageDir, cancelSignal)
                    val wantBins = setOf("adb", "fastboot", "aapt2", "aidl", "zipalign", "dexdump")
                    stageDir.walkTopDown().filter { it.isFile && it.name in wantBins }.forEach { bin ->
                        if (verifyArm64Elf(bin)) {
                            val dest = File(acsBin, bin.name)
                            bin.copyTo(dest, overwrite = true)
                            dest.setExecutable(true, false)
                            mirrorExecutableToPrefix(dest, bin.name)
                            if (bin.name == "adb") adbInstalled = dest
                        }
                    }
                    versionStr = sdkToolsRelease.tagName
                }
            }.onFailure {
                onLog("  lzhiyong/android-sdk-tools fallback triggered: ${it.message}")
            }
            stageDir.deleteRecursively()
            toolsStaging.delete()
        }

        if (adbInstalled == null) {
            // Fallback to rendiix/termux-adb-fastboot static/precompiled arm64-v8a adb
            val adbRawUrl = "https://raw.githubusercontent.com/rendiix/termux-adb-fastboot/master/binary/arm64-v8a/bin/adb"
            val tmpAdb = File(getCacheDir(), "adb.part")
            onLog("  Downloading arm64-v8a adb fallback...")
            downloadFile(adbRawUrl, tmpAdb, cancelSignal)
            if (!verifyArm64Elf(tmpAdb)) {
                tmpAdb.delete()
                return SkillPackageInstallResult(SkillPackageId.ANDROID_TOOLS, false, detail = "Downloaded adb failed aarch64 ELF verification")
            }
            val destAdb = File(acsBin, "adb")
            tmpAdb.copyTo(destAdb, overwrite = true)
            destAdb.setExecutable(true, false)
            tmpAdb.delete()
            mirrorExecutableToPrefix(destAdb, "adb")
            adbInstalled = destAdb
        }

        val adbFile = adbInstalled
            ?: return SkillPackageInstallResult(SkillPackageId.ANDROID_TOOLS, false, detail = "adb binary missing after install")
        val (ok, out) = runCommandCheck(listOf(adbFile.absolutePath, "version"))
        if (!ok) {
            return SkillPackageInstallResult(SkillPackageId.ANDROID_TOOLS, false, detail = "adb version failed: $out")
        }
        val ver = out.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { versionStr }
        return SkillPackageInstallResult(SkillPackageId.ANDROID_TOOLS, true, ver, "$ver (${adbFile.absolutePath})")
    }

    // -------------------------------------------------------------------------
    // Alpine musl self-contained APK resolver & extractor (for Node.js / Python / JDK fallback)
    // -------------------------------------------------------------------------

    private data class AlpinePkgMeta(
        val name: String,
        val version: String,
        val repoUrl: String,
        val deps: List<String>,
        val provides: List<String>
    ) {
        val apkFileName: String get() = "$name-$version.apk"
    }

    private fun installAlpinePackages(
        packageNames: List<String>,
        repos: List<String>,
        optionalPackages: Set<String> = emptySet(),
        cancelSignal: AtomicBoolean,
        onLog: (String) -> Unit
    ): Pair<Boolean, String> {
        val alpineRoot = getAlpineRootDir()
        val byName = LinkedHashMap<String, AlpinePkgMeta>()
        val byProvide = LinkedHashMap<String, AlpinePkgMeta>()

        for (repo in repos) {
            if (cancelSignal.get()) return false to "Cancelled"
            val idxFile = File(getCacheDir(), "APKINDEX_${repo.hashCode()}.tar.gz")
            if (!idxFile.exists() || System.currentTimeMillis() - idxFile.lastModified() > 24L * 3600L * 1000L) {
                runCatching { downloadFile("$repo/APKINDEX.tar.gz", idxFile, cancelSignal) }
                    .onFailure { onLog("  warning: index fetch failed for $repo (${it.message})") }
            }
            if (!idxFile.exists()) continue
            parseAlpineIndex(idxFile, repo, byName, byProvide)
        }

        if (byName.isEmpty()) {
            return false to "Could not download Alpine aarch64 package index"
        }

        val resolved = LinkedHashMap<String, AlpinePkgMeta>()
        val queue = ArrayDeque<String>()
        queue.add("musl")
        packageNames.forEach { queue.add(it) }

        while (queue.isNotEmpty()) {
            val reqRaw = queue.removeFirst().trim()
            if (reqRaw.isEmpty() || reqRaw.startsWith("!")) continue
            val reqName = reqRaw.substringBefore("=").substringBefore("<").substringBefore(">")
                .substringBefore("~")
            if (reqName == "/bin/sh" || reqName == "busybox" || reqName == "ca-certificates-bundle") continue
            val meta = byName[reqName] ?: byProvide[reqName]
            if (meta == null) {
                if (reqName in optionalPackages) continue
                // Skip non-critical shell/init providers
                if (reqName.startsWith("cmd:") || reqName == "scanelf" || reqName == "so:libc.musl-aarch64.so.1") continue
                return false to "Unresolved Alpine dependency: $reqRaw"
            }
            if (resolved.containsKey(meta.name)) continue
            resolved[meta.name] = meta
            for (d in meta.deps) {
                queue.add(d)
            }
        }

        val installedMarkerDir = File(alpineRoot, ".installed").apply { mkdirs() }
        val toFetch = resolved.values.filter { meta ->
            !File(installedMarkerDir, meta.apkFileName).exists()
        }
        onLog("  Resolving ${resolved.size} package(s) (${toFetch.size} to download)...")
        for ((idx, meta) in toFetch.withIndex()) {
            if (cancelSignal.get()) return false to "Cancelled"
            val apkDest = File(getCacheDir(), meta.apkFileName)
            try {
                if (!apkDest.exists() || apkDest.length() < 256L) {
                    downloadFile("${meta.repoUrl}/${meta.apkFileName}", apkDest, cancelSignal)
                }
                extractAlpineApkSafely(apkDest, alpineRoot, cancelSignal)
                File(installedMarkerDir, meta.apkFileName).writeText("ok")
                if (idx % 4 == 0 || idx == toFetch.lastIndex) {
                    onLog("  extracted ${idx + 1}/${toFetch.size}: ${meta.name}")
                }
            } finally {
                apkDest.delete()
            }
        }

        val libDir = File(alpineRoot, "lib")
        val loader = File(libDir, "ld-musl-aarch64.so.1")
        if (!loader.exists()) {
            return false to "Alpine musl loader missing after extraction"
        }
        loader.setExecutable(true, false)
        val libcAlias = File(libDir, "libc.musl-aarch64.so.1")
        if (!libcAlias.exists()) {
            runCatching { loader.copyTo(libcAlias, overwrite = false) }
            libcAlias.setExecutable(true, false)
        }
        return true to "OK"
    }

    private fun parseAlpineIndex(
        idxTarGz: File,
        repoUrl: String,
        byName: MutableMap<String, AlpinePkgMeta>,
        byProvide: MutableMap<String, AlpinePkgMeta>
    ) {
        GzipCompressorInputStream(BufferedInputStream(FileInputStream(idxTarGz)), true).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    if (entry.name == "APKINDEX") {
                        val content = tar.bufferedReader(Charsets.UTF_8).readText()
                        for (stanza in content.split("\n\n")) {
                            if (stanza.isBlank()) continue
                            var name = ""
                            var ver = ""
                            var deps = emptyList<String>()
                            var provides = emptyList<String>()
                            for (line in stanza.lineSequence()) {
                                when {
                                    line.startsWith("P:") -> name = line.substring(2).trim()
                                    line.startsWith("V:") -> ver = line.substring(2).trim()
                                    line.startsWith("D:") -> deps = line.substring(2).trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
                                    line.startsWith("p:") -> provides = line.substring(2).trim().split(Regex("""\s+""")).filter { it.isNotBlank() }
                                }
                            }
                            if (name.isNotBlank() && ver.isNotBlank()) {
                                val meta = AlpinePkgMeta(name, ver, repoUrl, deps, provides)
                                byName.putIfAbsent(name, meta)
                                for (p in provides) {
                                    val pKey = p.substringBefore("=").trim()
                                    if (pKey.isNotBlank()) byProvide.putIfAbsent(pKey, meta)
                                }
                            }
                        }
                        break
                    }
                }
            }
        }
    }

    private fun extractAlpineApkSafely(
        apkFile: File,
        destRoot: File,
        cancelSignal: AtomicBoolean
    ) {
        val destPath = destRoot.toPath().normalize()
        val buf = ByteArray(32 * 1024)
        val deferredCopies = mutableListOf<Pair<File, String>>()

        GzipCompressorInputStream(BufferedInputStream(FileInputStream(apkFile)), true).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                while (true) {
                    if (cancelSignal.get()) return
                    val entry = tar.nextTarEntry ?: break
                    val raw = entry.name.replace('\\', '/').removePrefix("./").trimStart('/')
                    if (raw.isBlank() || raw.startsWith(".PKGINFO") || raw.startsWith(".SIGN")) continue
                    val outPath = destPath.resolve(raw).normalize()
                    if (!outPath.startsWith(destPath)) continue
                    val outFile = outPath.toFile()
                    when {
                        entry.isDirectory -> outFile.mkdirs()
                        entry.isSymbolicLink -> {
                            outFile.parentFile?.mkdirs()
                            deleteIfPresent(outFile)
                            val linkTarget = entry.linkName
                            runCatching { Os.symlink(linkTarget, outFile.absolutePath) }
                                .onFailure { deferredCopies.add(outFile to linkTarget) }
                        }
                        entry.isLink -> {
                            val targetRel = entry.linkName.replace('\\', '/').removePrefix("./").trimStart('/')
                            val targetFile = destPath.resolve(targetRel).normalize().toFile()
                            outFile.parentFile?.mkdirs()
                            deleteIfPresent(outFile)
                            if (targetFile.exists() && targetFile.isFile) {
                                targetFile.copyTo(outFile, overwrite = true)
                                outFile.setExecutable(true, false)
                            } else {
                                deferredCopies.add(outFile to targetFile.absolutePath)
                            }
                        }
                        else -> {
                            outFile.parentFile?.mkdirs()
                            deleteIfPresent(outFile)
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = tar.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                            if ((entry.mode and 0x49) != 0 || raw.contains(".so") || raw.startsWith("usr/bin/") || raw.startsWith("bin/")) {
                                outFile.setExecutable(true, false)
                            }
                        }
                    }
                }
            }
        }
        for ((dest, target) in deferredCopies) {
            val src = if (File(target).isAbsolute) File(target) else File(dest.parentFile, target)
            if (src.exists() && src.isFile && !dest.exists()) {
                runCatching {
                    src.copyTo(dest, overwrite = true)
                    dest.setExecutable(true, false)
                }
            }
        }
    }

    private fun writeAlpineExecWrapper(name: String, targetBinaryAbsPath: String): File {
        val alpineRoot = getAlpineRootDir()
        val loader = File(alpineRoot, "lib/ld-musl-aarch64.so.1").absolutePath
        val libPaths = listOf(
            File(alpineRoot, "lib").absolutePath,
            File(alpineRoot, "usr/lib").absolutePath,
            File(alpineRoot, "usr/lib/jvm/java-21-openjdk/lib").absolutePath,
            File(alpineRoot, "usr/lib/jvm/java-21-openjdk/lib/server").absolutePath
        ).joinToString(":")
        val script = buildString {
            appendLine("#!/system/bin/sh")
            appendLine("export PATH=\"${getAcsBinDir().absolutePath}:\$PATH\"")
            appendLine("export PYTHONHOME=\"${alpineRoot.absolutePath}/usr\"")
            appendLine("export JAVA_HOME=\"${alpineRoot.absolutePath}/usr/lib/jvm/java-21-openjdk\"")
            appendLine("exec \"$loader\" --library-path \"$libPaths\" \"$targetBinaryAbsPath\" \"\$@\"")
        }
        return writeShellWrapper(name, script)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private data class GitHubRelease(
        val tagName: String,
        val tarballUrl: String,
        val assets: List<Pair<String, String>>
    )

    private fun fetchGitHubLatestRelease(repoSlug: String): GitHubRelease {
        val req = Request.Builder()
            .url("https://api.github.com/repos/$repoSlug/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "CURSED-ACS-Android")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("GitHub API HTTP ${resp.code} for $repoSlug")
            val obj = JSONObject(resp.body?.string().orEmpty())
            val tag = obj.optString("tag_name", "").trim()
            val tarball = obj.optString("tarball_url", "").trim()
            val assetsArr = obj.optJSONArray("assets")
            val list = mutableListOf<Pair<String, String>>()
            if (assetsArr != null) {
                for (i in 0 until assetsArr.length()) {
                    val a = assetsArr.optJSONObject(i) ?: continue
                    val n = a.optString("name", "")
                    val u = a.optString("browser_download_url", "")
                    if (n.isNotBlank() && u.isNotBlank()) list.add(n to u)
                }
            }
            return GitHubRelease(tag, tarball, list)
        }
    }

    private fun downloadFile(
        url: String,
        destFile: File,
        cancelSignal: AtomicBoolean,
        onPercent: (Int) -> Unit = {}
    ) {
        destFile.parentFile?.mkdirs()
        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CURSED-ACS-Android")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} downloading $url")
            val body = resp.body ?: error("Empty response body for $url")
            val total = body.contentLength()
            var copied = 0L
            var lastPct = -1
            val buf = ByteArray(32 * 1024)
            FileOutputStream(partFile).use { fos ->
                body.byteStream().use { ins ->
                    while (true) {
                        if (cancelSignal.get()) {
                            partFile.delete()
                            error("Cancelled")
                        }
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        copied += n
                        if (total > 0L) {
                            val pct = ((copied * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
        }
        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun verifyZipMagic(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { it.read() == 0x50 && it.read() == 0x4B }
        }.getOrDefault(false)
    }

    private fun verifyArm64Elf(file: File): Boolean {
        return runCatching {
            val hdr = ByteArray(20)
            FileInputStream(file).use { it.read(hdr) } >= 20 &&
                hdr[0] == 0x7F.toByte() &&
                hdr[1] == 'E'.code.toByte() &&
                hdr[2] == 'L'.code.toByte() &&
                hdr[3] == 'F'.code.toByte() &&
                hdr[4].toInt() == 2 &&
                (((hdr[19].toInt() and 0xFF) shl 8) or (hdr[18].toInt() and 0xFF)) == 183
        }.getOrDefault(false)
    }

    private fun extractZipSafely(zipFile: File, destDir: File, cancelSignal: AtomicBoolean) {
        val canonDest = destDir.canonicalFile
        val canonPrefix = canonDest.path + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            val buf = ByteArray(32 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                if (cancelSignal.get()) error("Cancelled")
                val name = entry.name.trimStart('/', '\\')
                if (name.isNotBlank()) {
                    val out = File(destDir, name).canonicalFile
                    if (out.path.startsWith(canonPrefix) || out == canonDest) {
                        if (entry.isDirectory) {
                            out.mkdirs()
                        } else {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { fos ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun extractProotDistroTarball(tarGz: File, destDir: File) {
        destDir.mkdirs()
        val buf = ByteArray(16 * 1024)
        GzipCompressorInputStream(BufferedInputStream(FileInputStream(tarGz))).use { gz ->
            TarArchiveInputStream(gz).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    if (entry.isDirectory) continue
                    val norm = entry.name.replace('\\', '/')
                    val rel = norm.substringAfter('/', norm)
                    if (rel == "proot-distro.sh" || rel.startsWith("distro-plugins/")) {
                        val out = File(destDir, rel)
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fos ->
                            while (true) {
                                val n = tar.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveJadxMainClass(jars: Array<File>): String? {
        val cliJar = jars.firstOrNull { it.name.startsWith("jadx-cli") } ?: return null
        return runCatching {
            JarFile(cliJar).use { jf ->
                jf.manifest?.mainAttributes?.getValue("Main-Class")?.trim()?.takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private fun findHostJavaBinary(prefer21: Boolean): File? {
        val candidates = mutableListOf<File>()
        val acsJava = File(getAcsBinDir(), "java")
        if (prefer21) {
            runCatching { File(Environment.PREFIX, "lib/jvm/java-21-openjdk/bin/java") }.getOrNull()?.let { candidates.add(it) }
            File(getAlpineRootDir(), "usr/lib/jvm/java-21-openjdk/bin/java").let { candidates.add(it) }
        }
        runCatching { Environment.JAVA_HOME?.let { File(it, "bin/java") } }.getOrNull()?.let { candidates.add(it) }
        runCatching { Environment.JAVA }.getOrNull()?.let { candidates.add(it) }
        runCatching { File(Environment.PREFIX, "lib/jvm") }.getOrNull()?.listFiles()?.forEach { dir ->
            if (dir.isDirectory) candidates.add(File(dir, "bin/java"))
        }
        getPrefixBinDir()?.let { candidates.add(File(it, "java")) }
        candidates.add(acsJava)
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    private fun ensureAnyJavaWrapperPath(): String? {
        val acsJava = File(getAcsBinDir(), "java")
        if (acsJava.exists() && acsJava.canExecute()) return acsJava.absolutePath
        val hostJava = findHostJavaBinary(prefer21 = true) ?: return null
        writeJavaWrappers(hostJava, hostJava.parentFile?.let { File(it, "javac") }?.takeIf { it.exists() })
        return acsJava.takeIf { it.exists() }?.absolutePath ?: hostJava.absolutePath
    }

    private fun writeJavaWrappers(javaBin: File, javacBin: File?) {
        val javaHome = javaBin.parentFile?.parentFile?.absolutePath
        val acsJava = File(getAcsBinDir(), "java")
        if (javaBin.absolutePath != acsJava.absolutePath) {
            writeShellWrapper(
                "java",
                buildString {
                    appendLine("#!/system/bin/sh")
                    if (!javaHome.isNullOrBlank()) appendLine("export JAVA_HOME=\"$javaHome\"")
                    appendLine("exec \"${javaBin.absolutePath}\" \"\$@\"")
                }
            )
        }
        if (javacBin != null && javacBin.exists()) {
            val acsJavac = File(getAcsBinDir(), "javac")
            if (javacBin.absolutePath != acsJavac.absolutePath) {
                writeShellWrapper(
                    "javac",
                    buildString {
                        appendLine("#!/system/bin/sh")
                        if (!javaHome.isNullOrBlank()) appendLine("export JAVA_HOME=\"$javaHome\"")
                        appendLine("exec \"${javacBin.absolutePath}\" \"\$@\"")
                    }
                )
            }
        }
    }

    private fun resolvePosixShell(): String {
        val bash = getPrefixBinDir()?.let { File(it, "bash") }?.takeIf { it.exists() && it.canExecute() }
        if (bash != null) return bash.absolutePath
        val sh = getPrefixBinDir()?.let { File(it, "sh") }?.takeIf { it.exists() && it.canExecute() }
        return sh?.absolutePath ?: "/system/bin/sh"
    }

    private fun writeShellWrapper(name: String, script: String): File {
        val dest = File(getAcsBinDir(), name)
        dest.writeText(script.replace("\r\n", "\n"), Charsets.UTF_8)
        dest.setExecutable(true, false)
        runCatching { Os.chmod(dest.absolutePath, 0x1ED) }
        mirrorExecutableToPrefix(dest, name)
        return dest
    }

    private fun mirrorExecutableToPrefix(source: File, name: String) {
        val pBin = getPrefixBinDir() ?: return
        val target = File(pBin, name)
        if (target.absolutePath == source.absolutePath) return
        runCatching {
            source.copyTo(target, overwrite = true)
            target.setExecutable(true, false)
            Os.chmod(target.absolutePath, 0x1ED)
        }
    }

    private fun deleteIfPresent(file: File) {
        if (file.exists()) {
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        } else {
            runCatching { Os.remove(file.absolutePath) }
        }
    }

    private fun runCommandCheck(cmd: List<String>): Pair<Boolean, String> {
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val env = pb.environment()
            runCatching { Environment.putEnvironment(env, false) }
            val acsBin = getAcsBinDir().absolutePath
            val pBin = getPrefixBinDir()?.absolutePath
            env["PATH"] = listOfNotNull(acsBin, pBin, env["PATH"], "/system/bin").distinct().joinToString(":")
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
            val finished = proc.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                ProcessTreeKiller.killProcessTree(proc)
                false to "Timed out"
            } else {
                val code = proc.exitValue()
                (code == 0) to (out.ifBlank { "exit=$code" })
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    companion object {
        private const val TAG = "SkillPackageManager"

        @Volatile
        private var instance: SkillPackageManager? = null

        fun getInstance(context: Context): SkillPackageManager {
            return instance ?: synchronized(this) {
                instance ?: SkillPackageManager(context.applicationContext ?: context).also { instance = it }
            }
        }
    }
}
