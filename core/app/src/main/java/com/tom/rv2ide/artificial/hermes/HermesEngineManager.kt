package com.tom.rv2ide.artificial.hermes

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import androidx.preference.PreferenceManager
import com.tom.rv2ide.artificial.agents.Agents
import com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpTransportType
import com.tom.rv2ide.artificial.plugins.PluginManager
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.rules.RulesManager
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class HermesInstallStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED_READY,
    CUSTOM_COMMAND
}

data class HermesInstallProgress(
    val percent: Int,
    val phase: String,
    val detail: String = ""
)

data class HermesActionResult(
    val success: Boolean,
    val version: String = "",
    val message: String,
    val latencyMs: Long = 0L
)

data class HermesCacheCleanResult(
    val reclaimedBytes: Long,
    val remainingSizeMb: Double
)

/**
 * On-demand installer, lifecycle manager, and ecosystem sync engine for Nous Research Hermes Agent.
 * Zero APK bloat: nothing is bundled inside the APK; rootfs + Python venv download into
 * `$HOME/.acs/engines/hermes/` on user request.
 */
class HermesEngineManager private constructor(context: Context) {

    private val appContext = context.applicationContext ?: context
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val healthProbeClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .build()

    fun evictConnectionPoolAsync() {
        ioScope.launch {
            runCatching { httpClient.connectionPool.evictAll() }
            runCatching { healthProbeClient.connectionPool.evictAll() }
        }
    }

    fun pingHealthEndpoint(url: String): Boolean {
        return try {
            val req = Request.Builder().url(url).get().build()
            healthProbeClient.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Throwable) {
            false
        }
    }

    @Volatile
    var isInstalling: Boolean = false
        private set

    fun getHomeDir(): File {
        val envHome = try { Environment.HOME } catch (_: Throwable) { null }
        return (envHome ?: File(appContext.filesDir, "home")).also { if (!it.exists()) it.mkdirs() }
    }

    fun getEngineRootDir(): File = File(getHomeDir(), ".acs/engines/hermes").also { if (!it.exists()) it.mkdirs() }
    fun getBinDir(): File = File(getEngineRootDir(), "bin").also { if (!it.exists()) it.mkdirs() }
    fun getTmpDir(): File = File(getEngineRootDir(), "tmp").also { if (!it.exists()) it.mkdirs() }
    fun getRootfsDir(): File = File(getEngineRootDir(), "rootfs")
    fun getCacheDir(): File = File(getEngineRootDir(), "cache").also { if (!it.exists()) it.mkdirs() }
    fun getHermesHomeDir(): File = File(getHomeDir(), ".acs/hermes_home").also { if (!it.exists()) it.mkdirs() }

    private fun getHermesExecInRootfs(): File = File(getRootfsDir(), "opt/hermes-venv/bin/hermes")
    private fun getInstalledMarkerFile(): File = File(getEngineRootDir(), ".hermes_installed.json")

    fun isCustomCommandEnabled(): Boolean = prefs.getBoolean(PREF_USE_CUSTOM_CMD, false)

    fun setCustomCommandEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(PREF_USE_CUSTOM_CMD, enabled).apply()
    }

    fun getCustomAcpCommand(): String =
        prefs.getString(PREF_CUSTOM_CMD, "hermes acp")?.trim().orEmpty().ifBlank { "hermes acp" }

    fun setCustomAcpCommand(cmd: String) {
        prefs.edit().putString(PREF_CUSTOM_CMD, cmd.trim().ifBlank { "hermes acp" }).apply()
    }

    fun getInstalledVersion(): String = prefs.getString(PREF_INSTALLED_VERSION, "")?.trim().orEmpty()

    fun getStatus(): HermesInstallStatus {
        if (isInstalling) return HermesInstallStatus.DOWNLOADING
        if (isCustomCommandEnabled() && getCustomAcpCommand().isNotBlank()) {
            return HermesInstallStatus.CUSTOM_COMMAND
        }
        if (getHermesExecInRootfs().exists() && getInstalledMarkerFile().exists()) {
            return HermesInstallStatus.INSTALLED_READY
        }
        return HermesInstallStatus.NOT_INSTALLED
    }

    fun isReady(): Boolean {
        val st = getStatus()
        return st == HermesInstallStatus.INSTALLED_READY || st == HermesInstallStatus.CUSTOM_COMMAND
    }

    fun getInstallSizeMb(): Double {
        val root = getEngineRootDir()
        if (!root.exists()) return 0.0
        val bytes = com.tom.rv2ide.toolchain.ToolchainDownloadClient.calculateDirectorySize(root)
        return bytes / (1024.0 * 1024.0)
    }

    fun getCachedInstallSizeMb(): Double? {
        val root = getEngineRootDir()
        if (!root.exists()) return 0.0
        val cached = com.tom.rv2ide.toolchain.ToolchainDownloadClient.getCachedDirectorySize(root) ?: return null
        return cached / (1024.0 * 1024.0)
    }

    suspend fun installOrUpdate(
        isUpdate: Boolean = false,
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onProgress: (HermesInstallProgress) -> Unit = {}
    ): HermesActionResult = withContext(Dispatchers.IO) {
        if (isInstalling) {
            return@withContext HermesActionResult(false, message = "Hermes installation already in progress.")
        }
        isInstalling = true
        val startMs = System.currentTimeMillis()
        try {
            if (!isUpdate || !getHermesExecInRootfs().exists()) {
                // Step 1: Ensure statically linked Android PRoot + loader in ~/.acs/engines/hermes/bin/
                // (No APT proot dependency; downloads directly via verified HTTPS release)
                onProgress(HermesInstallProgress(6, "Checking static Android PRoot binary"))
                val prootRes = ensureStaticProotInstalled(cancelSignal, onProgress)
                if (!prootRes.success) {
                    return@withContext HermesActionResult(false, message = prootRes.message)
                }
                if (cancelSignal.get()) return@withContext HermesActionResult(false, message = "Installation cancelled.")

                // Step 2: Download minimal Ubuntu Base 24.04 rootfs for device ABI
                val rootfsDir = getRootfsDir()
                val etcResolv = File(rootfsDir, "etc/resolv.conf")
                val extractedMarker = File(rootfsDir, ".rootfs_extracted_ok")
                if (!rootfsDir.exists() || !extractedMarker.exists() || !File(rootfsDir, "usr/bin/apt-get").exists()) {
                    val archInfo = resolveDeviceUbuntuArch()
                    onProgress(HermesInstallProgress(20, "Resolving Ubuntu 24.04 ${archInfo.first} rootfs"))
                    val rootfsUrl = resolveUbuntuBaseUrl(archInfo.first)
                    val tarFile = File(getCacheDir(), "ubuntu-base-24.04-${archInfo.first}.tar.gz")
                    val partFile = File(getCacheDir(), "${tarFile.name}.part")

                    onProgress(HermesInstallProgress(25, "Downloading Ubuntu Base (${archInfo.first})", rootfsUrl))
                    downloadFileWithResumeAndProgress(
                        url = rootfsUrl,
                        partFile = partFile,
                        destFile = tarFile,
                        cancelSignal = cancelSignal,
                        minExistingBytes = 5_000_000L
                    ) { pct, mbDone, mbTotal ->
                        val overall = 25 + (pct * 0.30).toInt()
                        val detail = if (mbTotal > 0) String.format(Locale.US, "%.1f / %.1f MB", mbDone, mbTotal) else String.format(Locale.US, "%.1f MB", mbDone)
                        onProgress(HermesInstallProgress(overall, "Downloading Ubuntu Base rootfs", detail))
                    }
                    if (cancelSignal.get()) return@withContext HermesActionResult(false, message = "Installation cancelled.")

                    // Verify gzip magic bytes (0x1f 0x8b) and non-trivial tarball size
                    verifyGzipTarball(tarFile)

                    onProgress(HermesInstallProgress(58, "Extracting rootfs (SELinux-safe)", rootfsDir.absolutePath))
                    if (rootfsDir.exists()) rootfsDir.deleteRecursively()
                    rootfsDir.mkdirs()
                    extractTarGzSafely(tarFile, rootfsDir, cancelSignal)
                    if (cancelSignal.get()) return@withContext HermesActionResult(false, message = "Installation cancelled.")
                    extractedMarker.writeText("ok\n")
                }

                // Ensure standard mount/temp directories and DNS/hosts inside rootfs
                ensureRootfsDirectoriesAndDns(rootfsDir, etcResolv)

                // Step 2B: Fast PRoot rootfs smoke test so any seccomp/loader issue surfaces immediately
                onProgress(HermesInstallProgress(64, "Verifying PRoot rootfs execution", "id && echo PROOT_OK"))
                val (smokeExit, smokeOut) = runInProot("id && echo PROOT_OK", timeoutSec = 20L, cancelSignal = cancelSignal)
                if (smokeExit != 0 || !smokeOut.contains("PROOT_OK")) {
                    val errDetail = smokeOut.lines().lastOrNull { it.isNotBlank() } ?: "exit=$smokeExit"
                    return@withContext HermesActionResult(
                        false,
                        message = "PRoot rootfs smoke test failed ($errDetail)"
                    )
                }
            }

            if (cancelSignal.get()) return@withContext HermesActionResult(false, message = "Installation cancelled.")

            // Step 3: Bootstrap Python + pip + hermes-agent[acp] inside isolated PRoot
            onProgress(HermesInstallProgress(68, "Bootstrapping Python & pip in PRoot", "apt-get install python3-venv python3-pip"))
            val bootstrapCmd = """
                export DEBIAN_FRONTEND=noninteractive
                apt-get update -qq
                apt-get install -y --no-install-recommends python3 python3-venv python3-pip curl ca-certificates git
                if [ ! -d /opt/hermes-venv ]; then
                  python3 -m venv /opt/hermes-venv
                fi
                /opt/hermes-venv/bin/pip install --upgrade pip wheel
                /opt/hermes-venv/bin/pip install --upgrade 'hermes-agent[acp,mcp]' || /opt/hermes-venv/bin/pip install --upgrade 'hermes-agent[acp]' || /opt/hermes-venv/bin/pip install --upgrade 'git+https://github.com/NousResearch/hermes-agent.git#egg=hermes-agent[acp,mcp]'
                /opt/hermes-venv/bin/python -c "import mcp.client.streamable_http" 2>/dev/null || /opt/hermes-venv/bin/pip install --no-input 'mcp==1.26.0' || /opt/hermes-venv/bin/pip install --no-input 'mcp>=1.9.0'
            """.trimIndent()

            val bootRes = runInProot(bootstrapCmd, timeoutSec = 900L, cancelSignal = cancelSignal) { line ->
                val lower = line.lowercase(Locale.ROOT)
                val pct = when {
                    lower.contains("installing collected packages") -> 90
                    lower.contains("downloading") || lower.contains("collecting") -> 82
                    lower.contains("python3-venv") || lower.contains("unpacking") -> 74
                    else -> 78
                }
                onProgress(HermesInstallProgress(pct, "Installing hermes-agent[acp]", line.take(80)))
            }
            if (cancelSignal.get()) return@withContext HermesActionResult(false, message = "Installation cancelled.")
            if (bootRes.first != 0 && !getHermesExecInRootfs().exists()) {
                return@withContext HermesActionResult(
                    false,
                    message = "Hermes bootstrap failed (exit ${bootRes.first}): ${bootRes.second.takeLast(400)}"
                )
            }

            // Step 4: Verify execution (`hermes --version` and `hermes acp --help`)
            onProgress(HermesInstallProgress(95, "Verifying hermes --version & acp", ""))
            val verCheck = runInProot("/opt/hermes-venv/bin/hermes --version && /opt/hermes-venv/bin/hermes acp --help >/dev/null", timeoutSec = 30L)
            if (verCheck.first != 0) {
                return@withContext HermesActionResult(
                    false,
                    message = "Hermes binary verification failed: ${verCheck.second.takeLast(300)}"
                )
            }

            val versionLine = verCheck.second.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "installed"
            prefs.edit().putString(PREF_INSTALLED_VERSION, versionLine).apply()
            getInstalledMarkerFile().writeText(
                JSONObject().apply {
                    put("version", versionLine)
                    put("installedAt", System.currentTimeMillis())
                }.toString(2)
            )
            com.tom.rv2ide.toolchain.ToolchainDownloadClient.invalidateDirectorySizeCache(getEngineRootDir())

            onProgress(HermesInstallProgress(98, "Cleaning temporary install caches", "Reclaiming apt/pip/tarball space"))
            val reclaimedBytes = runCatching { cleanInstallCachesSync() }.getOrDefault(0L)
            val reclaimedNote = if (reclaimedBytes > 0L) {
                String.format(Locale.US, " · cleaned %.1f MB cache", reclaimedBytes / (1024.0 * 1024.0))
            } else {
                ""
            }

            onProgress(HermesInstallProgress(100, "Hermes Agent ready", "$versionLine$reclaimedNote"))
            HermesActionResult(
                success = true,
                version = versionLine,
                message = "Hermes Agent installed & verified ($versionLine$reclaimedNote)",
                latencyMs = System.currentTimeMillis() - startMs
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Hermes install failed", t)
            HermesActionResult(false, message = t.message ?: t.javaClass.simpleName)
        } finally {
            isInstalling = false
        }
    }

    suspend fun testHermesAcp(projectRoot: File?): HermesActionResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        if (!isReady()) {
            return@withContext HermesActionResult(false, message = "Hermes Agent is not installed.")
        }
        try {
            val proxy = LocalAgentLlmProxy.getInstance(appContext)
            proxy.activeProjectRoot = projectRoot
            syncContextToHermesHome(projectRoot, emptyList())
            val pb = buildAcpProcessBuilder(projectRoot)
            val proc = pb.start()
            try {
                val initReq = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", "initialize")
                    put("params", JSONObject().apply {
                        put("protocolVersion", 1)
                        put("clientInfo", JSONObject().apply {
                            put("name", "CURSED-ACS")
                            put("version", "2.0")
                        })
                    })
                }
                proc.outputStream.write((initReq.toString() + "\n").toByteArray(Charsets.UTF_8))
                proc.outputStream.flush()

                val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                val deadline = System.currentTimeMillis() + 20_000L
                var matchedLine: String? = null
                while (System.currentTimeMillis() < deadline) {
                    val line = reader.readLine() ?: break
                    if (line.trim().startsWith("{") && line.contains("\"id\":1")) {
                        matchedLine = line
                        break
                    }
                }
                if (matchedLine != null) {
                    val resp = JSONObject(matchedLine)
                    val agentInfo = resp.optJSONObject("result")?.optJSONObject("agentInfo")
                    val name = agentInfo?.optString("name", "hermes-acp") ?: "hermes-acp"
                    val ver = agentInfo?.optString("version", getInstalledVersion()) ?: getInstalledVersion()
                    HermesActionResult(
                        success = true,
                        version = ver,
                        message = "ACP handshake OK ($name $ver)",
                        latencyMs = System.currentTimeMillis() - startMs
                    )
                } else {
                    val errTail = runCatching {
                        proc.errorStream.bufferedReader().readText().takeLast(300)
                    }.getOrDefault("")
                    HermesActionResult(
                        success = false,
                        message = "ACP initialize timed out or closed. ${errTail.ifBlank { "" }}".trim(),
                        latencyMs = System.currentTimeMillis() - startMs
                    )
                }
            } finally {
                com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(proc)
            }
        } catch (t: Throwable) {
            HermesActionResult(
                success = false,
                message = "Hermes ACP test error: ${t.message ?: t.javaClass.simpleName}",
                latencyMs = System.currentTimeMillis() - startMs
            )
        }
    }

    suspend fun cleanInstallCaches(): HermesCacheCleanResult = withContext(Dispatchers.IO) {
        val reclaimed = cleanInstallCachesSync()
        com.tom.rv2ide.toolchain.ToolchainDownloadClient.invalidateDirectorySizeCache(getEngineRootDir())
        val remainingMb = getInstallSizeMb()
        HermesCacheCleanResult(reclaimedBytes = reclaimed, remainingSizeMb = remainingMb)
    }

    /**
     * Safely removes temporary installation caches (downloaded archives, apt `.deb`s, pip/uv caches,
     * and rootfs `/tmp` contents) without touching `<rootfs>/opt/hermes` or the Python venv.
     */
    private fun cleanInstallCachesSync(): Long {
        var reclaimed = 0L

        fun deleteSafeNoFollow(target: File) {
            if (!target.exists() && !java.nio.file.Files.isSymbolicLink(target.toPath())) return
            val isSymlink = java.nio.file.Files.isSymbolicLink(target.toPath())
            if (isSymlink) {
                runCatching { target.delete() }
                return
            }
            if (target.isDirectory) {
                target.listFiles()?.forEach { child -> deleteSafeNoFollow(child) }
                runCatching { target.delete() }
            } else {
                val len = target.length()
                if (runCatching { target.delete() }.getOrDefault(false)) {
                    reclaimed += len
                }
            }
        }

        // 1. Cached rootfs .tar.gz, proot .zip, and partial downloads in ~/.acs/engines/hermes/cache/
        getCacheDir().listFiles()?.forEach { child ->
            deleteSafeNoFollow(child)
        }

        val rootfs = getRootfsDir()
        if (rootfs.exists()) {
            // 2. <rootfs>/var/cache/apt/archives/*.deb + partial/ (keep archives/ dir intact for future apt-get)
            val aptArchives = File(rootfs, "var/cache/apt/archives")
            if (aptArchives.exists() && aptArchives.isDirectory) {
                aptArchives.listFiles()?.forEach { child ->
                    if (child.name.endsWith(".deb") || child.name == "partial") {
                        deleteSafeNoFollow(child)
                    }
                }
            }

            // 3. <rootfs>/root/.cache/pip and <rootfs>/root/.cache/uv
            deleteSafeNoFollow(File(rootfs, "root/.cache/pip"))
            deleteSafeNoFollow(File(rootfs, "root/.cache/uv"))

            // 4. <rootfs>/tmp/* (preserve tmp directory itself with 0777)
            val rootfsTmp = File(rootfs, "tmp")
            if (rootfsTmp.exists() && rootfsTmp.isDirectory) {
                rootfsTmp.listFiles()?.forEach { child ->
                    deleteSafeNoFollow(child)
                }
                runCatching { Os.chmod(rootfsTmp.absolutePath, 0x1FF) }
            }
        }

        return reclaimed
    }

    fun uninstall(): Boolean {
        return try {
            AcpAgentClient.shutdownDaemon()
            prefs.edit().remove(PREF_INSTALLED_VERSION).apply()
            val deleted = getEngineRootDir().deleteRecursively()
            com.tom.rv2ide.toolchain.ToolchainDownloadClient.invalidateDirectorySizeCache(getEngineRootDir())
            deleted
        } catch (e: Exception) {
            Log.e(TAG, "Failed uninstalling Hermes", e)
            false
        }
    }

    @Volatile
    private var mcpSdkVerified: Boolean = false

    fun isMcpSdkInstalled(): Boolean {
        if (mcpSdkVerified) return true
        if (isCustomCommandEnabled()) return true
        val libDir = File(getRootfsDir(), "opt/hermes-venv/lib")
        val found = libDir.listFiles()?.any { pyDir ->
            pyDir.isDirectory && pyDir.name.startsWith("python") &&
                File(pyDir, "site-packages/mcp/client/streamable_http.py").isFile
        } == true
        if (found) mcpSdkVerified = true
        return found
    }

    /**
     * Self-heals existing Hermes installs created before `[mcp]` extra was added (e.g. Fix 28-31).
     * Without Python `mcp` SDK in `/opt/hermes-venv`, Hermes `tools/mcp_tool.py` sets
     * `_MCP_AVAILABLE = False` and silently skips `mcp_servers` from `config.yaml`.
     */
    fun ensureMcpSdkInstalled(): Boolean {
        if (isMcpSdkInstalled()) return true
        if (isCustomCommandEnabled() || !getHermesExecInRootfs().exists()) return false
        Log.i(TAG, "Hermes venv missing Python 'mcp' SDK — installing mcp==1.26.0 for built-in MCP bridge...")
        val (exit, out) = runInProot(
            "/opt/hermes-venv/bin/pip install --no-input 'mcp==1.26.0' || /opt/hermes-venv/bin/pip install --no-input 'mcp>=1.9.0'",
            timeoutSec = 180L
        )
        val ok = exit == 0 && isMcpSdkInstalled()
        if (ok) {
            Log.i(TAG, "Installed Python 'mcp' SDK into Hermes venv successfully.")
        } else {
            Log.w(TAG, "Failed installing Python 'mcp' SDK (exit=$exit): ${out.takeLast(300)}")
        }
        return ok
    }

    fun getMcpConfigSignature(projectRoot: File?): String {
        val proxyPort = runCatching { LocalAgentLlmProxy.getInstance(appContext).ensureStarted() }.getOrDefault(-1)
        val enabled = runCatching {
            McpClientManager.getInstance(appContext).getServers(projectRoot).filter { it.enabled }
        }.getOrDefault(emptyList())
        val mcpPart = if (enabled.isEmpty()) "none" else enabled.joinToString(";") { srv ->
            val kind = if (BuiltInMcpServerBridge.isBuiltInServer(srv)) "builtin" else srv.transportType.name
            "${srv.id}:$kind:${srv.endpointUrl}:${srv.command}"
        }
        return "port=$proxyPort;host=v41;mcpSdk=${isMcpSdkInstalled()};$mcpPart".hashCode().toString()
    }

    private fun shellSingleQuote(raw: String): String =
        "'" + raw.replace("'", "'\"'\"'") + "'"

    fun resolveEffectiveProjectRoot(projectRoot: File?): File {
        val resolved = projectRoot?.takeIf { it.isDirectory }
            ?: runCatching { SharedBuildOrchestrator.getActiveProjectDir()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.projects.IProjectManager.getInstance().projectDir?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.problems.ProjectProblemRegistry.getInstance().getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()
            ?: runCatching { com.tom.rv2ide.utils.ProjectHelper.getProjectRoot()?.takeIf { it.isDirectory } }.getOrNull()
        return resolved ?: getHomeDir()
    }

    /**
     * Syncs Global Rules, Project AGENT.md / .acsrules, glob rules, enabled /skills,
     * enabled Plugins, and active MCP servers into `HERMES_HOME` before starting a turn.
     */
    fun syncContextToHermesHome(projectRoot: File?, activeAndReferencedPaths: List<String> = emptyList()) {
        val resolvedProject = resolveEffectiveProjectRoot(projectRoot)
        val hermesHome = getHermesHomeDir()
        val proxy = LocalAgentLlmProxy.getInstance(appContext)
        proxy.activeProjectRoot = resolvedProject
        proxy.ensureStarted()
        val openAiBaseUrl = proxy.getOpenAiBaseUrl()
        val localToken = proxy.localToken

        val reg = ProviderRegistryManager.getInstance(appContext)
        val profile = reg.getActiveProfile()
        val modelId = Agents(appContext).getAgent().ifBlank { profile.selectedModelId }.ifBlank { "gpt-4o-mini" }

        val buildMode = runCatching { SharedBuildOrchestrator.getCurrentBuildMode() }.getOrDefault(BuildMode.GRADLE)
        val activeNdk = runCatching { NdkResolver.findActiveNdkDir(resolvedProject, buildMode) }.getOrNull()
        val androidHome = try { Environment.ANDROID_HOME?.takeIf { it.exists() } } catch (_: Throwable) { null }
        val usrBinHost = BuiltInMcpServerBridge.resolveUsrBinDir(appContext).absolutePath
        val acsBinHost = File(getHomeDir(), ".acs/bin").also { it.mkdirs() }.absolutePath

        // 1. Write .env (provide every env key Hermes v0.19.0 may resolve)
        File(hermesHome, ".env").writeText(
            buildString {
                appendLine("OPENAI_API_KEY=$localToken")
                appendLine("OPENROUTER_API_KEY=$localToken")
                appendLine("OPENAI_BASE_URL=$openAiBaseUrl")
                appendLine("HERMES_BASE_URL=$openAiBaseUrl")
                appendLine("HERMES_MODEL=$modelId")
                appendLine("PYTHONUNBUFFERED=1")
                appendLine("HERMES_VERIFY_ON_STOP=0")
                appendLine("RISH_APPLICATION_ID=com.tom.rv2ide")
                appendLine("PWD=${resolvedProject.absolutePath}")
                appendLine("CURSED_PROJECT_ROOT=${resolvedProject.absolutePath}")
                if (androidHome != null) {
                    appendLine("ANDROID_HOME=${androidHome.absolutePath}")
                    appendLine("ANDROID_SDK_ROOT=${androidHome.absolutePath}")
                }
                if (activeNdk != null && activeNdk.exists()) {
                    appendLine("ANDROID_NDK_HOME=${activeNdk.absolutePath}")
                    appendLine("ANDROID_NDK_ROOT=${activeNdk.absolutePath}")
                }
                appendLine("PATH=/opt/hermes-venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/data/user/0/com.tom.rv2ide/files/usr/bin:$usrBinHost:$acsBinHost:/system/bin:/system/xbin")
            }
        )

        // 2. Sync Rules + Plugin Rules + Toolchain Isolation into $HERMES_HOME/AGENTS.md
        val toolchainBlock = buildString {
            appendLine("=== CURSED ACS TOOLCHAIN & WORKSPACE ===")
            appendLine("Workspace: ${resolvedProject.absolutePath}")
            if (resolvedProject.absolutePath.any { it == ' ' || it == '[' || it == ']' }) {
                appendLine("Bracket/Space Path Rule: This workspace path contains spaces/brackets. Always single-quote paths in shell commands (e.g. ${shellSingleQuote(resolvedProject.absolutePath)}) and prefer relative paths or cursed_acs_mcp tools without passing unescaped brackets into glob patterns.")
            }
            if (buildMode == BuildMode.OFFLINE_NDK) {
                appendLine("Build Mode: OFFLINE_NDK (Java + C/C++ NDK via ndk-build / OfflineBuildEngine only; no Kotlin/Compose).")
                appendLine("Offline NDK: ${activeNdk?.absolutePath ?: "\$HOME/offline-ndk/aide_ndk_arm64"} (NEVER mix with Online Gradle/SDK NDK).")
            } else {
                appendLine("Build Mode: GRADLE (Online Gradle + Android SDK/NDK).")
                appendLine("Online NDK: ${activeNdk?.absolutePath ?: "\$ANDROID_HOME/ndk"} (NEVER mix with \$HOME/offline-ndk).")
            }
            appendLine("Execution & Persistence Policy:")
            appendLine(BuiltInMcpServerBridge.ANDROID_EXECUTION_PERSISTENCE_POLICY)
            appendLine("- EXPLICIT-ONLY SKILLS RULE: NEVER call `skill_view`, `skills_list`, `skill_manage`, or read any `SKILL.md` / skill file unless the user explicitly types `/<skill>` or asks about skills.")
            appendLine("- For comment-only, formatting, or single-line text edits: verify by reading back edited lines with read_file; do NOT run compilers, ndk-build, or /tmp/hermes-verify-* scripts.")
            appendLine("- Give ONE concise final summary after all tool steps finish; never repeat the same summary block multiple times.")
            appendLine("- Host/Device & Build Tools (`cursed_acs_mcp`): Use `launch_android_app`, `read_device_logcat`, `run_host_shell`, `ide_build_apk`, `android_host_build`, `get_ide_diagnostics`, and RE/Memory tools (`apk_manifest`, `apk_inspect`, `dex_search`, `il2cpp_search`, `arm_patch_calc`, `memory_*`).")
            appendLine("- Autonomous Toolchain & Auto-Fix (`cursed_acs_mcp`): Use `analyze_project_toolchain`, `list_ide_packages`, `install_ide_package`, `configure_project_toolchain`, and `auto_fix_and_init_project` to diagnose mismatches, download missing JDK/Gradle/NDK/SDK/AAPT2 packages, switch Offline NDK <-> Gradle modes, and fix init errors directly.")
        }.trim()
        val rulesBundle = RulesManager.getInstance(appContext).resolveActiveRules(resolvedProject, activeAndReferencedPaths)
        val pluginRules = runCatching { PluginManager.getInstance(appContext).buildEnabledPluginRulesBlock() }.getOrDefault("")
        val combinedRules = buildString {
            // Put mandatory user/project rules (.acsrules, agent.md, AGENTS.md) FIRST at highest priority
            if (rulesBundle.promptBlock.isNotBlank()) {
                appendLine(rulesBundle.promptBlock)
                appendLine()
            }
            if (pluginRules.isNotBlank() && !rulesBundle.promptBlock.contains(pluginRules)) {
                appendLine("=== ENABLED PLUGINS RULES ===")
                appendLine(pluginRules)
                appendLine()
            }
            appendLine(toolchainBlock)
        }.trim().let { raw ->
            if (raw.length > 9800) raw.take(9740).trimEnd() + "\n...[rules trimmed]" else raw
        }
        val agentsMd = File(hermesHome, "AGENTS.md")
        if (combinedRules.isNotBlank()) {
            agentsMd.writeText(combinedRules)
        } else if (agentsMd.exists()) {
            agentsMd.delete()
        }

        // 3. Sync enabled /skills + plugin skills into $HERMES_HOME/skills/
        val hermesSkillsDir = File(hermesHome, "skills").apply { mkdirs() }
        val enabledSkills = SkillManager.getInstance(appContext).discoverSkills(projectRoot).filter { it.enabled }
        val enabledIds = enabledSkills.map { it.id }.toSet()
        hermesSkillsDir.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name !in enabledIds) {
                child.deleteRecursively()
            }
        }
        for (sk in enabledSkills) {
            val targetDir = File(hermesSkillsDir, sk.id).apply { mkdirs() }
            val mdContent = runCatching { File(sk.skillMdPath).readText() }.getOrDefault("")
            if (mdContent.isNotBlank()) {
                File(targetDir, "SKILL.md").writeText(mdContent)
            }
        }

        // 4. Sync custom provider + MCP Servers into $HERMES_HOME/config.yaml
        val mcpMgr = McpClientManager.getInstance(appContext)
        val enabledMcps = mcpMgr.getServers(projectRoot).filter { it.enabled }
        val externalMcps = enabledMcps.filterNot { BuiltInMcpServerBridge.isBuiltInServer(it) }
        val unifiedUrl = proxy.getUnifiedLocalMcpUrl()
        val yaml = buildString {
            appendLine("model:")
            appendLine("  provider: \"custom\"")
            appendLine("  name: \"${yamlEscape(modelId)}\"")
            appendLine("  default: \"${yamlEscape(modelId)}\"")
            appendLine("  base_url: \"${yamlEscape(openAiBaseUrl)}\"")
            appendLine("  api_key: \"${yamlEscape(localToken)}\"")
            appendLine("  api_mode: \"chat_completions\"")
            appendLine("agent:")
            appendLine("  verify_on_stop: false")
            appendLine("  verify_guidance: false")
            appendLine("  max_verify_nudges: 0")
            appendLine("custom_providers:")
            appendLine("  - name: \"cursed-local\"")
            appendLine("    base_url: \"${yamlEscape(openAiBaseUrl)}\"")
            appendLine("    api_key: \"${yamlEscape(localToken)}\"")
            appendLine("    api_mode: \"chat_completions\"")
            appendLine("mcp_servers:")
            appendLine("  cursed_acs_mcp:")
            appendLine("    enabled: true")
            appendLine("    url: \"${yamlEscape(unifiedUrl)}\"")
            appendLine("    headers:")
            appendLine("      Authorization: \"Bearer ${yamlEscape(localToken)}\"")
            appendLine("    skip_preflight: true")
            appendLine("    timeout: 180")
            if (externalMcps.isNotEmpty()) {
                for (srv in externalMcps) {
                    val safeKey = srv.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
                    if (srv.transportType == McpTransportType.SSE_HTTP && srv.endpointUrl.startsWith("http")) {
                        appendLine("  $safeKey:")
                        appendLine("    url: \"${yamlEscape(srv.endpointUrl)}\"")
                        if (srv.endpointUrl.lowercase(Locale.ROOT).substringBefore("?").endsWith("/sse")) {
                            appendLine("    transport: \"sse\"")
                        } else {
                            appendLine("    skip_preflight: true")
                        }
                        appendLine("    timeout: 120")
                        if (srv.headers.isNotEmpty()) {
                            appendLine("    headers:")
                            srv.headers.forEach { (hk, hv) ->
                                appendLine("      ${yamlEscape(hk)}: \"${yamlEscape(hv)}\"")
                            }
                        }
                    } else if (srv.transportType == McpTransportType.STDIO && srv.command.isNotBlank()) {
                        appendLine("  $safeKey:")
                        appendLine("    command: \"${yamlEscape(srv.command)}\"")
                        if (srv.args.isNotEmpty()) {
                            appendLine("    args: [${srv.args.joinToString(", ") { "\"${yamlEscape(it)}\"" }}]")
                        }
                        if (srv.env.isNotEmpty()) {
                            appendLine("    env:")
                            srv.env.forEach { (ek, ev) ->
                                appendLine("      ${yamlEscape(ek)}: \"${yamlEscape(ev)}\"")
                            }
                        }
                    }
                }
            }
        }
        File(hermesHome, "config.yaml").writeText(yaml)
    }

    fun buildAcpProcessBuilder(projectRoot: File?): ProcessBuilder {
        val proxy = LocalAgentLlmProxy.getInstance(appContext)
        val openAiBaseUrl = proxy.getOpenAiBaseUrl()
        val localToken = proxy.localToken
        val reg = ProviderRegistryManager.getInstance(appContext)
        val profile = reg.getActiveProfile()
        val modelId = Agents(appContext).getAgent().ifBlank { profile.selectedModelId }.ifBlank { "gpt-4o-mini" }
        val hermesHome = getHermesHomeDir()
        val workDir = resolveEffectiveProjectRoot(projectRoot)
        val buildMode = runCatching { SharedBuildOrchestrator.getCurrentBuildMode() }.getOrDefault(BuildMode.GRADLE)
        val activeNdk = runCatching { NdkResolver.findActiveNdkDir(workDir, buildMode) }.getOrNull()
        val ndkEnv = runCatching { NdkResolver.getNdkEnvironment(activeNdk) }.getOrDefault(emptyMap())
        val androidHome = try { Environment.ANDROID_HOME?.takeIf { it.exists() } } catch (_: Throwable) { null }
        val usrBinHost = BuiltInMcpServerBridge.resolveUsrBinDir(appContext).absolutePath
        val prefixDir = runCatching { Environment.PREFIX?.takeIf { it.isDirectory } }.getOrNull()
        val acsBinHost = File(getHomeDir(), ".acs/bin").also { it.mkdirs() }.absolutePath
        val hostSystemPath = listOf(
            "/data/user/0/com.tom.rv2ide/files/usr/bin",
            usrBinHost,
            acsBinHost,
            System.getenv("PATH").orEmpty(),
            "/system/bin",
            "/system/xbin"
        ).flatMap { it.split(':') }.filter { it.isNotBlank() }.distinct().joinToString(":")
        val quotedWorkDir = shellSingleQuote(workDir.absolutePath)

        val pb = if (isCustomCommandEnabled()) {
            val hostSh = File("/data/user/0/com.tom.rv2ide/files/usr/bin/bash").takeIf { it.exists() }?.absolutePath
                ?: File(usrBinHost, "sh").takeIf { it.exists() }?.absolutePath
                ?: "/system/bin/sh"
            val quotedHostPath = shellSingleQuote(hostSystemPath)
            ProcessBuilder(
                listOf(
                    hostSh,
                    "-c",
                    "cd $quotedWorkDir 2>/dev/null || true; " +
                        "export PWD=$quotedWorkDir PATH=$quotedHostPath RISH_APPLICATION_ID='com.tom.rv2ide'; " +
                        "exec ${getCustomAcpCommand()}"
                )
            )
        } else {
            val proot = resolveProotBinaryPath()
                ?: throw IllegalStateException("Static PRoot binary not found. Run Hermes setup in Packages Configurations.")
            val rootfs = getRootfsDir()
            val home = getHomeDir()
            val cmd = mutableListOf(proot)
            cmd.addAll(resolveSupportedProotFlags(proot))
            cmd.addAll(
                listOf(
                    "-r", rootfs.absolutePath,
                    "-b", "/dev",
                    "-b", "/proc",
                    "-b", "/sys",
                    "-b", "${home.absolutePath}:${home.absolutePath}",
                    "-b", "${hermesHome.absolutePath}:${hermesHome.absolutePath}"
                )
            )
            if (prefixDir != null && !prefixDir.absolutePath.startsWith(home.absolutePath)) {
                cmd.add("-b")
                cmd.add("${prefixDir.absolutePath}:${prefixDir.absolutePath}")
            }
            val canonicalUsrDir = File("/data/user/0/com.tom.rv2ide/files/usr")
            if (canonicalUsrDir.exists() && canonicalUsrDir.absolutePath != prefixDir?.absolutePath) {
                cmd.add("-b")
                cmd.add("${canonicalUsrDir.absolutePath}:${canonicalUsrDir.absolutePath}")
            }
            if (androidHome != null && !androidHome.absolutePath.startsWith(home.absolutePath)) {
                cmd.add("-b")
                cmd.add("${androidHome.absolutePath}:${androidHome.absolutePath}")
            }
            val sdcard = File("/storage/emulated/0")
            if (sdcard.exists()) {
                cmd.add("-b")
                cmd.add("/storage/emulated/0:/storage/emulated/0")
            }
            if (workDir.exists()) {
                cmd.add("-b")
                cmd.add("${workDir.absolutePath}:${workDir.absolutePath}")
            }
            val prootPath = listOf(
                "/opt/hermes-venv/bin",
                "/usr/local/sbin",
                "/usr/local/bin",
                "/usr/sbin",
                "/usr/bin",
                "/sbin",
                "/bin",
                "/data/user/0/com.tom.rv2ide/files/usr/bin",
                usrBinHost,
                acsBinHost,
                "/system/bin",
                "/system/xbin"
            ).distinct().joinToString(":")
            val envArgs = mutableListOf(
                "-w", workDir.absolutePath,
                "/usr/bin/env", "-i",
                "HOME=${home.absolutePath}",
                "PWD=${workDir.absolutePath}",
                "CURSED_PROJECT_ROOT=${workDir.absolutePath}",
                "HERMES_HOME=${hermesHome.absolutePath}",
                "OPENAI_BASE_URL=$openAiBaseUrl",
                "HERMES_BASE_URL=$openAiBaseUrl",
                "OPENAI_API_KEY=$localToken",
                "OPENROUTER_API_KEY=$localToken",
                "HERMES_MODEL=$modelId",
                "CURSED_BUILD_MODE=${buildMode.name}",
                "RISH_APPLICATION_ID=com.tom.rv2ide",
                "PYTHONUNBUFFERED=1",
                "HERMES_VERIFY_ON_STOP=0",
                "TERM=xterm-256color",
                "PATH=$prootPath"
            )
            if (androidHome != null) {
                envArgs.add("ANDROID_HOME=${androidHome.absolutePath}")
                envArgs.add("ANDROID_SDK_ROOT=${androidHome.absolutePath}")
            }
            ndkEnv.forEach { (k, v) ->
                if (k != "PATH" && v.isNotBlank()) envArgs.add("$k=$v")
            }
            envArgs.add("/bin/sh")
            envArgs.add("-c")
            envArgs.add(
                "cd $quotedWorkDir 2>/dev/null || true; " +
                    "export PWD=$quotedWorkDir RISH_APPLICATION_ID='com.tom.rv2ide'; " +
                    "exec /opt/hermes-venv/bin/hermes acp"
            )
            cmd.addAll(envArgs)
            ProcessBuilder(cmd)
        }

        val env = pb.environment()
        try { Environment.putEnvironment(env, false) } catch (_: Throwable) {}
        applyProotEnvironment(env)
        env["PATH"] = hostSystemPath
        env["PWD"] = workDir.absolutePath
        env["CURSED_PROJECT_ROOT"] = workDir.absolutePath
        env["RISH_APPLICATION_ID"] = "com.tom.rv2ide"
        env["HERMES_HOME"] = hermesHome.absolutePath
        env["OPENAI_BASE_URL"] = openAiBaseUrl
        env["HERMES_BASE_URL"] = openAiBaseUrl
        env["OPENAI_API_KEY"] = localToken
        env["OPENROUTER_API_KEY"] = localToken
        env["HERMES_MODEL"] = modelId
        env["CURSED_BUILD_MODE"] = buildMode.name
        if (androidHome != null) {
            env["ANDROID_HOME"] = androidHome.absolutePath
            env["ANDROID_SDK_ROOT"] = androidHome.absolutePath
        }
        ndkEnv.forEach { (k, v) -> if (v.isNotBlank()) env[k] = v }
        env["PYTHONUNBUFFERED"] = "1"
        env["HERMES_VERIFY_ON_STOP"] = "0"
        pb.directory(workDir)
        pb.redirectErrorStream(false)
        return pb
    }

    private fun runInProot(
        shellScript: String,
        timeoutSec: Long,
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onLine: (String) -> Unit = {}
    ): Pair<Int, String> {
        val proot = resolveProotBinaryPath() ?: return -1 to "static proot binary missing"
        val rootfs = getRootfsDir()
        val home = getHomeDir()
        val acsBin = File(home, ".acs/bin").also { it.mkdirs() }.absolutePath
        val cmd = mutableListOf(proot)
        cmd.addAll(resolveSupportedProotFlags(proot))
        cmd.addAll(
            listOf(
                "-r", rootfs.absolutePath,
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-b", "${home.absolutePath}:${home.absolutePath}",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "PATH=/opt/hermes-venv/bin:$acsBin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "/bin/sh", "-c", shellScript
            )
        )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        applyProotEnvironment(pb.environment())
        val proc = pb.start()
        val output = StringBuilder()
        val readerThread = Thread {
            try {
                proc.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        output.appendLine(line)
                        if (output.length > 16_000) output.delete(0, output.length - 12_000)
                        onLine(line)
                    }
                }
            } catch (_: Throwable) {}
        }.apply {
            isDaemon = true
            start()
        }

        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (proc.isAlive) {
            if (cancelSignal.get() || System.currentTimeMillis() >= deadline) {
                com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(proc)
                return -1 to (if (cancelSignal.get()) "Cancelled" else "Timed out after ${timeoutSec}s\n$output")
            }
            Thread.sleep(200L)
        }
        runCatching { readerThread.join(1500L) }
        return proc.exitValue() to output.toString()
    }

    private fun resolveDeviceUbuntuArch(): Pair<String, String> {
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT) }
        return when {
            abis.any { it.contains("arm64") || it.contains("aarch64") } -> "arm64" to "aarch64"
            abis.any { it.contains("x86_64") || it.contains("amd64") } -> "amd64" to "x86_64"
            abis.any { it.contains("armeabi") || it == "arm" } -> "armhf" to "arm"
            else -> "arm64" to "aarch64"
        }
    }

    private fun resolveUbuntuBaseUrl(ubuntuArch: String): String {
        val indexUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/"
        val fallback = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-$ubuntuArch.tar.gz"
        return try {
            val req = Request.Builder().url(indexUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return fallback
                val html = resp.body?.string().orEmpty()
                val rx = Regex("""ubuntu-base-24\.04(?:\.\d+)?-base-${Regex.escape(ubuntuArch)}\.tar\.gz""")
                val match = rx.findAll(html).lastOrNull()?.value
                if (!match.isNullOrBlank()) "$indexUrl$match" else fallback
            }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun downloadFileWithResumeAndProgress(
        url: String,
        partFile: File,
        destFile: File,
        cancelSignal: AtomicBoolean,
        minExistingBytes: Long = 5_000_000L,
        onProgress: (percent: Int, mbDone: Double, mbTotal: Double) -> Unit
    ) {
        if (destFile.exists() && destFile.length() > minExistingBytes) {
            return
        }
        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(url).get()
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) {
                if (resp.code == 416 && partFile.exists()) partFile.delete()
                throw IllegalStateException("HTTP ${resp.code} downloading $url")
            }
            val isPartial = resp.code == 206
            val body = resp.body ?: throw IllegalStateException("Empty download body")
            val contentLen = body.contentLength()
            val totalBytes = if (contentLen > 0L) (if (isPartial) existingBytes + contentLen else contentLen) else -1L
            var downloaded = if (isPartial) existingBytes else 0L

            FileOutputStream(partFile, isPartial).use { fos ->
                val buf = ByteArray(16 * 1024)
                val stream = body.byteStream()
                var lastEmitMs = 0L
                while (!cancelSignal.get()) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmitMs >= 250L) {
                        lastEmitMs = now
                        val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 50
                        onProgress(pct, downloaded / (1024.0 * 1024.0), if (totalBytes > 0L) totalBytes / (1024.0 * 1024.0) else -1.0)
                    }
                }
            }
        }
        if (cancelSignal.get()) return
        if (destFile.exists()) destFile.delete()
        if (!partFile.renameTo(destFile)) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun verifyGzipTarball(file: File) {
        if (!file.exists() || file.length() < 1_000_000L) {
            throw IllegalStateException("Downloaded rootfs archive is incomplete (${file.length()} bytes).")
        }
        file.inputStream().use { ins ->
            val b0 = ins.read()
            val b1 = ins.read()
            if (b0 != 0x1F || b1 != 0x8B) {
                throw IllegalStateException("Downloaded rootfs failed gzip header verification.")
            }
        }
    }

    /**
     * Pure Kotlin SELinux-safe `.tar.gz` extractor:
     * NEVER invokes `link(2)` (blocked by Android 10-15 SELinux `Permission denied`);
     * converts every tar hard-link entry (`isLink`) into a relative symlink (`Os.symlink`),
     * with byte-copy fallback if symlink creation fails.
     */
    private fun extractTarGzSafely(
        tarGz: File,
        destDir: File,
        cancelSignal: AtomicBoolean = AtomicBoolean(false)
    ) {
        val destPath = destDir.toPath().normalize()
        val buf = ByteArray(32 * 1024)
        val deferredDirModes = mutableListOf<Pair<File, Int>>()

        TarArchiveInputStream(
            GzipCompressorInputStream(BufferedInputStream(FileInputStream(tarGz), 64 * 1024))
        ).use { tarIn ->
            var entry: TarArchiveEntry? = tarIn.nextTarEntry
            while (entry != null) {
                if (cancelSignal.get()) return
                val rawName = entry.name.replace('\\', '/').trimStart('/')
                if (rawName.isNotBlank() && rawName != ".") {
                    val outPath = destPath.resolve(rawName).normalize()
                    if (!outPath.startsWith(destPath)) {
                        throw SecurityException("Blocked unsafe TAR entry path: ${entry.name}")
                    }
                    val outFile = outPath.toFile()
                    val modeBits = entry.mode and 0x1FF

                    when {
                        entry.isDirectory -> {
                            outFile.mkdirs()
                            // Defer strict directory permissions until extraction finishes; keep owner rwx during extract
                            runCatching { Os.chmod(outFile.absolutePath, (modeBits or 0x1C0)) }
                            deferredDirModes.add(outFile to (modeBits or 0x1C0))
                        }

                        entry.isSymbolicLink -> {
                            outFile.parentFile?.mkdirs()
                            deleteIfPresentOrSymlink(outFile)
                            Os.symlink(entry.linkName, outFile.absolutePath)
                        }

                        entry.isLink -> {
                            // Hard-link entry (e.g. usr/bin/perl5.38.2 -> usr/bin/perl): NEVER call Os.link() on Android SELinux!
                            val cleanTargetRel = entry.linkName.replace('\\', '/').trimStart('/')
                            val targetPath = destPath.resolve(cleanTargetRel).normalize()
                            if (!targetPath.startsWith(destPath)) {
                                throw SecurityException("Blocked unsafe TAR hardlink target: ${entry.linkName}")
                            }
                            outFile.parentFile?.mkdirs()
                            deleteIfPresentOrSymlink(outFile)
                            val relTarget = runCatching {
                                outFile.parentFile!!.toPath().normalize().relativize(targetPath).toString()
                            }.getOrElse { targetPath.toString() }
                            try {
                                Os.symlink(relTarget, outFile.absolutePath)
                            } catch (symErr: Throwable) {
                                val targetFile = targetPath.toFile()
                                if (targetFile.isFile) {
                                    targetFile.copyTo(outFile, overwrite = true)
                                    runCatching { Os.chmod(outFile.absolutePath, (modeBits or 0x180)) }
                                } else {
                                    throw symErr
                                }
                            }
                        }

                        entry.isFile -> {
                            outFile.parentFile?.mkdirs()
                            deleteIfPresentOrSymlink(outFile)
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = tarIn.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                            runCatching { Os.chmod(outFile.absolutePath, (modeBits or 0x180)) }
                        }
                    }
                }
                entry = tarIn.nextTarEntry
            }
        }

        // Apply directory permissions bottom-up
        for ((dir, mode) in deferredDirModes.asReversed()) {
            runCatching { Os.chmod(dir.absolutePath, mode) }
        }
    }

    private fun deleteIfPresentOrSymlink(file: File) {
        if (file.exists()) {
            if (file.isDirectory) file.deleteRecursively() else file.delete()
        } else {
            runCatching { Os.remove(file.absolutePath) }
        }
    }

    private fun ensureRootfsDirectoriesAndDns(rootfsDir: File, etcResolv: File) {
        etcResolv.parentFile?.mkdirs()
        etcResolv.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\n")
        File(rootfsDir, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
        val tmpDir = File(rootfsDir, "tmp").apply { mkdirs() }
        runCatching { Os.chmod(tmpDir.absolutePath, 0x1FF) }
        for (sub in listOf("root", "dev", "proc", "sys")) {
            val d = File(rootfsDir, sub).apply { mkdirs() }
            runCatching { Os.chmod(d.absolutePath, 0x1ED) }
        }
    }

    @Volatile
    private var cachedProotFlags: Pair<String, List<String>>? = null

    private fun resolveSupportedProotFlags(prootPath: String): List<String> {
        cachedProotFlags?.let { (path, flags) ->
            if (path == prootPath) return flags
        }
        val helpOut = runCatching {
            val pb = ProcessBuilder(listOf(prootPath, "--help")).redirectErrorStream(true)
            applyProotEnvironment(pb.environment())
            val p = pb.start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(5L, TimeUnit.SECONDS)
            com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(p)
            text
        }.getOrDefault("")
        val flags = mutableListOf<String>()
        when {
            helpOut.contains("--link2symlink") || helpOut.isBlank() -> flags.add("--link2symlink")
            helpOut.contains("-L") -> flags.add("-L")
            else -> flags.add("--link2symlink")
        }
        flags.add("-0")
        if (helpOut.contains("--kill-on-exit")) {
            flags.add("--kill-on-exit")
        }
        cachedProotFlags = prootPath to flags
        return flags
    }

    private fun resolveStaticProotArch(): String {
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase(Locale.ROOT) }
        return when {
            abis.any { it.contains("arm64") || it.contains("aarch64") } -> "aarch64"
            abis.any { it.contains("x86_64") || it.contains("amd64") } -> "x86_64"
            abis.any { it.contains("armeabi") || it == "arm" } -> "arm"
            abis.any { it == "x86" } -> "x86"
            else -> "aarch64"
        }
    }

    private fun resolveProotBinaryPath(): String? {
        val localProot = File(getBinDir(), "proot")
        if (localProot.exists() && localProot.isFile) {
            runCatching { localProot.setExecutable(true, false) }
            return localProot.absolutePath
        }
        return findPrefixBinary("proot")
    }

    private fun resolveProotLoaderFile(binDir: File, fileName: String): File? {
        return listOf(
            File(binDir, fileName),
            File(binDir, "loader/$fileName")
        ).firstOrNull { it.exists() && it.isFile }?.also {
            runCatching { it.setExecutable(true, false) }
        }
    }

    private fun applyProotEnvironment(env: MutableMap<String, String>) {
        val binDir = getBinDir()
        val tmpDir = getTmpDir()
        resolveProotLoaderFile(binDir, "loader")?.let { env["PROOT_LOADER"] = it.absolutePath }
        resolveProotLoaderFile(binDir, "loader-m32")?.let { env["PROOT_LOADER_32"] = it.absolutePath }
        env["PROOT_TMP_DIR"] = tmpDir.absolutePath
        env["PROOT_NO_SECCOMP"] = "1"
    }

    private fun smokeTestProotVersion(prootPath: String): Pair<Boolean, String> {
        return try {
            val pb = ProcessBuilder(listOf(prootPath, "--version")).redirectErrorStream(true)
            applyProotEnvironment(pb.environment())
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            val finished = proc.waitFor(10L, TimeUnit.SECONDS)
            if (!finished) {
                com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(proc)
                false to "proot --version timed out"
            } else {
                val ok = proc.exitValue() == 0
                ok to (out.lines().firstOrNull { it.isNotBlank() } ?: "exit=${proc.exitValue()}")
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    suspend fun ensureStaticProotInstalled(
        cancelSignal: AtomicBoolean = AtomicBoolean(false),
        onProgress: (HermesInstallProgress) -> Unit = {}
    ): HermesActionResult = withContext(Dispatchers.IO) {
        val binDir = getBinDir()
        val prootFile = File(binDir, "proot")
        val existingPath = if (prootFile.exists() && prootFile.isFile) {
            runCatching { prootFile.setExecutable(true, false) }
            prootFile.absolutePath
        } else {
            findPrefixBinary("proot")
        }

        if (existingPath != null) {
            val (ok, _) = smokeTestProotVersion(existingPath)
            if (ok) {
                return@withContext HermesActionResult(true, message = "Static PRoot ready at $existingPath")
            }
        }

        val arch = resolveStaticProotArch()
        val url = "$STATIC_PROOT_RELEASE_BASE/proot-$arch.zip"
        val zipFile = File(getCacheDir(), "proot-$arch.zip")
        val partFile = File(getCacheDir(), "proot-$arch.zip.part")

        onProgress(HermesInstallProgress(8, "Downloading static Android PRoot ($arch)", url))
        try {
            downloadFileWithResumeAndProgress(
                url = url,
                partFile = partFile,
                destFile = zipFile,
                cancelSignal = cancelSignal,
                minExistingBytes = 20_000L
            ) { pct, _, _ ->
                onProgress(HermesInstallProgress(8 + (pct * 0.08).toInt(), "Downloading static PRoot ($arch)", "$pct%"))
            }
            if (cancelSignal.get()) {
                return@withContext HermesActionResult(false, message = "Installation cancelled.")
            }

            if (!zipFile.exists() || zipFile.length() < 20_000L) {
                return@withContext HermesActionResult(false, message = "Downloaded PRoot archive incomplete (${zipFile.length()} bytes).")
            }

            // Verify PK zip magic header
            zipFile.inputStream().use { ins ->
                val b0 = ins.read()
                val b1 = ins.read()
                if (b0 != 0x50 || b1 != 0x4B) {
                    zipFile.delete()
                    return@withContext HermesActionResult(false, message = "Downloaded PRoot package failed ZIP magic header check.")
                }
            }

            onProgress(HermesInstallProgress(17, "Extracting static PRoot & loader", binDir.absolutePath))
            val canonDest = binDir.canonicalFile
            val canonDestPrefix = canonDest.path + File.separator
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                val buf = ByteArray(16 * 1024)
                var entry = zis.nextEntry
                while (entry != null) {
                    val entryName = entry.name.trimStart('/', '\\')
                    if (entryName.isNotBlank()) {
                        val outFile = File(binDir, entryName)
                        val canonOut = outFile.canonicalFile
                        if (!canonOut.path.startsWith(canonDestPrefix) && canonOut != canonDest) {
                            throw SecurityException("Blocked unsafe ZIP entry path: $entryName")
                        }
                        if (entry.isDirectory) {
                            canonOut.mkdirs()
                        } else {
                            canonOut.parentFile?.mkdirs()
                            FileOutputStream(canonOut).use { fos ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                            runCatching { canonOut.setExecutable(true, false) }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            if (!prootFile.exists() || !prootFile.isFile) {
                return@withContext HermesActionResult(false, message = "Static PRoot archive missing 'proot' binary after extraction.")
            }
            runCatching { prootFile.setExecutable(true, false) }
            resolveProotLoaderFile(binDir, "loader")
            resolveProotLoaderFile(binDir, "loader-m32")

            val (ok, detail) = smokeTestProotVersion(prootFile.absolutePath)
            if (!ok) {
                return@withContext HermesActionResult(false, message = "PRoot --version smoke test failed: $detail")
            }
            HermesActionResult(true, version = detail, message = "Static PRoot installed ($detail)")
        } catch (t: Throwable) {
            HermesActionResult(false, message = "Static PRoot setup error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun findPrefixBinary(name: String): String? {
        val binDir = try { Environment.BIN_DIR } catch (_: Throwable) { null }
        val prefix = try { Environment.PREFIX } catch (_: Throwable) { null }
        return listOfNotNull(
            binDir?.let { File(it, name) },
            prefix?.let { File(it, "bin/$name") }
        ).firstOrNull { it.exists() && it.isFile }?.also {
            runCatching { it.setExecutable(true) }
        }?.absolutePath
    }

    private fun yamlEscape(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    companion object {
        private const val TAG = "HermesEngineManager"
        private const val STATIC_PROOT_RELEASE_BASE = "https://github.com/ahmed-alnassif/proot/releases/download/v26.10.08-a179d3e"
        private const val PREF_INSTALLED_VERSION = "pref_hermes_installed_version"
        private const val PREF_USE_CUSTOM_CMD = "pref_hermes_use_custom_cmd"
        private const val PREF_CUSTOM_CMD = "pref_hermes_custom_cmd"

        @Volatile
        private var instance: HermesEngineManager? = null

        fun getInstance(context: Context): HermesEngineManager {
            return instance ?: synchronized(this) {
                instance ?: HermesEngineManager(context).also { instance = it }
            }
        }
    }
}
