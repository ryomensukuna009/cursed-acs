package com.tom.rv2ide.artificial.diagnostics

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Environment as AndroidEnv
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.blankj.utilcode.util.ClipboardUtils
import com.tom.rv2ide.artificial.auth.OAuthAccountRegistry
import com.tom.rv2ide.artificial.auth.OAuthAccountStatus
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.artificial.hermes.HermesEngineManager
import com.tom.rv2ide.artificial.hermes.HermesInstallStatus
import com.tom.rv2ide.artificial.hermes.LocalAgentLlmProxy
import com.tom.rv2ide.artificial.mcp.BuiltInMcpServerBridge
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.opencode.OpenCodeEngineManager
import com.tom.rv2ide.artificial.opencode.OpenCodeInstallStatus
import com.tom.rv2ide.artificial.providers.KeyEntryStatus
import com.tom.rv2ide.artificial.providers.ProviderKeyPoolManager
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import com.tom.rv2ide.artificial.tools.RipgrepBinaryManager
import com.tom.rv2ide.builder.SharedBuildOrchestrator
import com.tom.rv2ide.crash.CrashReportScrubber
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class DiagnosticStatus {
    OK,
    WARN,
    ERROR
}

data class DiagnosticCheckResult(
    val id: String,
    val title: String,
    val status: DiagnosticStatus,
    val summary: String,
    val remediation: String = "",
    val canInstallRipgrep: Boolean = false
)

data class DiagnosticsReport(
    val durationMs: Long,
    val checks: List<DiagnosticCheckResult>
) {
    fun formatText(context: Context): String {
        val raw = buildString {
            appendLine("CURSED ACS 5-Second Self-Diagnostics (${durationMs}ms)")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine()
            for (c in checks) {
                val badge = when (c.status) {
                    DiagnosticStatus.OK -> "[OK]"
                    DiagnosticStatus.WARN -> "[WARN]"
                    DiagnosticStatus.ERROR -> "[ERR]"
                }
                appendLine("$badge ${c.title}: ${c.summary}")
                if (c.remediation.isNotBlank()) {
                    appendLine("  Hint: ${c.remediation}")
                }
            }
        }.trim()
        return CrashReportScrubber.scrub(context, raw)
    }
}

/**
 * 5-second parallel self-troubleshooter running 7 local health checks on `Dispatchers.IO`
 * (zero remote quota spam!) with an Obsidian live checklist modal and scrubbed report export.
 */
object SelfDiagnosticsDoctor {

    suspend fun runAllChecks(context: Context): DiagnosticsReport = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext ?: context
        val startMs = System.currentTimeMillis()
        val projectRoot = runCatching { SharedBuildOrchestrator.getActiveProjectDir() }.getOrNull()

        val checks = coroutineScope {
            listOf(
                async { timedCheck("storage", "Storage & Workspace") { checkStorageAndWorkspace(appCtx, projectRoot) } },
                async { timedCheck("toolchains", "Offline NDK & Gradle") { checkToolchains(appCtx, projectRoot) } },
                async { timedCheck("proxy", "Local Proxy & /mcp") { checkProxyAndMcp(appCtx, projectRoot) } },
                async { timedCheck("hermes", "Hermes ACP Engine") { checkHermes(appCtx) } },
                async { timedCheck("opencode", "OpenCode Native Engine") { checkOpenCode(appCtx) } },
                async { timedCheck("accounts", "OAuth & Key Pools") { checkAccountsAndKeys(appCtx) } },
                async { timedCheck("ripgrep", "Native ripgrep (rg)") { checkRipgrep(appCtx) } }
            ).awaitAll()
        }

        DiagnosticsReport(
            durationMs = System.currentTimeMillis() - startMs,
            checks = checks
        )
    }

    private suspend fun timedCheck(
        id: String,
        title: String,
        block: () -> DiagnosticCheckResult
    ): DiagnosticCheckResult {
        return withTimeoutOrNull(4_500L) {
            runCatching(block).getOrElse { err ->
                DiagnosticCheckResult(
                    id = id,
                    title = title,
                    status = DiagnosticStatus.ERROR,
                    summary = "Check failed: ${err.message ?: err.javaClass.simpleName}",
                    remediation = "Re-run diagnostics or inspect app logs."
                )
            }
        } ?: DiagnosticCheckResult(
            id = id,
            title = title,
            status = DiagnosticStatus.WARN,
            summary = "Timed out (>4.5s)",
            remediation = "Device I/O may be busy; try re-running."
        )
    }

    private fun checkStorageAndWorkspace(ctx: Context, projectRoot: File?): DiagnosticCheckResult {
        val mb = 1024L * 1024L
        val freeMb = ctx.filesDir.usableSpace / mb
        val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AndroidEnv.isExternalStorageManager()
        } else true

        val wsStatus = when {
            projectRoot == null -> "No project open"
            !projectRoot.exists() -> "Project path missing"
            !projectRoot.canWrite() -> "Read-only workspace"
            else -> "Writable (${projectRoot.name})"
        }

        val status = when {
            freeMb < 150L || !hasAllFiles -> DiagnosticStatus.ERROR
            freeMb < 500L || (projectRoot != null && !projectRoot.canWrite()) -> DiagnosticStatus.WARN
            else -> DiagnosticStatus.OK
        }
        val hint = when {
            !hasAllFiles -> "Grant 'All files access' in Android Settings so builds & AI tools can edit projects."
            freeMb < 500L -> "Low internal storage (${freeMb} MB free). Clean Gradle or Hermes caches in Packages Configurations."
            projectRoot == null -> "Open a project to verify workspace write access."
            else -> ""
        }
        return DiagnosticCheckResult(
            id = "storage",
            title = "Storage & Workspace Permissions",
            status = status,
            summary = "${freeMb} MB free · Storage perm: ${if (hasAllFiles) "Granted" else "Missing"} · $wsStatus",
            remediation = hint
        )
    }

    private fun checkToolchains(ctx: Context, projectRoot: File?): DiagnosticCheckResult {
        val isOfflineMode = com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild
        val offlineNdk = runCatching { NdkResolver.resolveOfflineNdk(projectRoot) }.getOrNull()
        val onlineNdk = runCatching { NdkResolver.resolveGradleSdkNdk(projectRoot) }.getOrNull()
        val jdk = runCatching { MultiVersionToolchainManager.getActiveJdkHome() }.getOrNull()
        val gradle = runCatching { MultiVersionToolchainManager.getActiveGradleHome() }.getOrNull()

        return if (isOfflineMode) {
            if (offlineNdk != null) {
                DiagnosticCheckResult(
                    id = "toolchains",
                    title = "Offline NDK & Gradle Toolchains",
                    status = DiagnosticStatus.OK,
                    summary = "Mode: Offline NDK · ${offlineNdk.dir.name} Ready" +
                        (if (gradle != null) " · Gradle (${gradle.name})" else "")
                )
            } else {
                DiagnosticCheckResult(
                    id = "toolchains",
                    title = "Offline NDK & Gradle Toolchains",
                    status = DiagnosticStatus.ERROR,
                    summary = "Offline NDK missing (required in Offline NDK mode)",
                    remediation = "Install Offline NDK (aide_ndk_arm64) in Packages Configurations → Offline NDK."
                )
            }
        } else {
            val missing = mutableListOf<String>()
            if (jdk == null) missing.add("JDK 17 missing")
            if (gradle == null) missing.add("Gradle missing")

            when {
                jdk != null && gradle != null -> {
                    val ndkNote = when {
                        onlineNdk != null -> "Online NDK (${onlineNdk.dir.name}) OK"
                        offlineNdk != null -> "Offline NDK (${offlineNdk.dir.name}) Ready"
                        else -> "NDK optional (pure Java/Kotlin ready)"
                    }
                    DiagnosticCheckResult(
                        id = "toolchains",
                        title = "Offline NDK & Gradle Toolchains",
                        status = DiagnosticStatus.OK,
                        summary = "JDK (${jdk.name}) OK · Gradle (${gradle.name}) OK · $ndkNote"
                    )
                }
                missing.size == 2 -> DiagnosticCheckResult(
                    id = "toolchains",
                    title = "Offline NDK & Gradle Toolchains",
                    status = DiagnosticStatus.ERROR,
                    summary = "Missing JDK and Gradle for Gradle builds",
                    remediation = "Install JDK 17 and Gradle 8.13 in Packages Configurations → Toolchains."
                )
                else -> DiagnosticCheckResult(
                    id = "toolchains",
                    title = "Offline NDK & Gradle Toolchains",
                    status = DiagnosticStatus.WARN,
                    summary = "Degraded: ${missing.joinToString(", ")}",
                    remediation = "Install missing ${missing.joinToString(" / ")} in Packages Configurations → Toolchains."
                )
            }
        }
    }

    private fun checkProxyAndMcp(ctx: Context, projectRoot: File?): DiagnosticCheckResult {
        val proxy = LocalAgentLlmProxy.getInstance(ctx)
        val port = proxy.ensureStarted()
        val httpOk = runCatching {
            val client = OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/v1/models")
                .header("Authorization", "Bearer ${proxy.localToken}")
                .get()
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)

        val mcpMgr = McpClientManager.getInstance(ctx)
        val servers = mcpMgr.getServers(projectRoot).filter { it.enabled }
        var toolCount = 2 // android_host_build + get_ide_diagnostics
        for (srv in servers) {
            val disabled = mcpMgr.getDisabledTools(srv.id)
            toolCount += if (BuiltInMcpServerBridge.isBuiltInServer(srv)) {
                BuiltInMcpServerBridge.listTools(srv).count { it.name !in disabled }
            } else {
                mcpMgr.getToolsForServer(srv.id).count { it.name !in disabled }
            }
        }

        val status = if (httpOk) DiagnosticStatus.OK else DiagnosticStatus.ERROR
        return DiagnosticCheckResult(
            id = "proxy",
            title = "Local Proxy & /mcp Bridge",
            status = status,
            summary = if (httpOk) "127.0.0.1:$port healthy · $toolCount MCP tool(s) active" else "127.0.0.1:$port unreachable",
            remediation = if (!httpOk) "Restart the app if local loopback binding was blocked." else ""
        )
    }

    private fun checkHermes(ctx: Context): DiagnosticCheckResult {
        val mgr = HermesEngineManager.getInstance(ctx)
        val statusEnum = mgr.getStatus()
        val ver = mgr.getInstalledVersion().ifBlank { "unknown" }
        val hasMcp = mgr.isMcpSdkInstalled()
        return when (statusEnum) {
            HermesInstallStatus.INSTALLED_READY -> DiagnosticCheckResult(
                id = "hermes",
                title = "Hermes ACP Engine",
                status = if (hasMcp) DiagnosticStatus.OK else DiagnosticStatus.WARN,
                summary = "Installed ($ver) · MCP SDK: ${if (hasMcp) "Ready" else "Missing"}",
                remediation = if (!hasMcp) "Run Update / Repair in Packages Configurations → Misc to install mcp SDK." else ""
            )
            HermesInstallStatus.CUSTOM_COMMAND -> DiagnosticCheckResult(
                id = "hermes",
                title = "Hermes ACP Engine",
                status = DiagnosticStatus.OK,
                summary = "Custom ACP (${mgr.getCustomAcpCommand()})"
            )
            HermesInstallStatus.DOWNLOADING -> DiagnosticCheckResult(
                id = "hermes",
                title = "Hermes ACP Engine",
                status = DiagnosticStatus.WARN,
                summary = "Installation currently in progress..."
            )
            HermesInstallStatus.NOT_INSTALLED -> DiagnosticCheckResult(
                id = "hermes",
                title = "Hermes ACP Engine",
                status = DiagnosticStatus.OK,
                summary = "Optional add-on · Not installed (0 MB in APK)"
            )
        }
    }

    private fun checkOpenCode(ctx: Context): DiagnosticCheckResult {
        val mgr = OpenCodeEngineManager.getInstance(ctx)
        return when (mgr.getStatus()) {
            OpenCodeInstallStatus.INSTALLED_READY -> {
                val ver = mgr.getInstalledVersion().ifBlank { "installed" }
                val variant = mgr.getInstalledVariant()
                val glibcOk = mgr.hasGlibcMinLoader()
                val (liveOk, liveDesc) = mgr.pingRunningServerInfo()
                DiagnosticCheckResult(
                    id = "opencode",
                    title = "OpenCode Native Engine",
                    status = if (glibcOk) DiagnosticStatus.OK else DiagnosticStatus.WARN,
                    summary = "v$ver ($variant) · glibc-min: ${if (glibcOk) "OK" else "Missing"} · $liveDesc",
                    remediation = if (!glibcOk) "Reinstall OpenCode in Packages Configurations → Misc to extract glibc-min." else ""
                )
            }
            OpenCodeInstallStatus.DOWNLOADING -> DiagnosticCheckResult(
                id = "opencode",
                title = "OpenCode Native Engine",
                status = DiagnosticStatus.WARN,
                summary = "Installation currently in progress..."
            )
            OpenCodeInstallStatus.NOT_INSTALLED -> DiagnosticCheckResult(
                id = "opencode",
                title = "OpenCode Native Engine",
                status = DiagnosticStatus.OK,
                summary = "Optional add-on · Not installed (0 MB in APK)"
            )
        }
    }

    private fun checkAccountsAndKeys(ctx: Context): DiagnosticCheckResult {
        // Pure local inspection — ZERO remote polling / Antigravity spam!
        val oauthReg = OAuthAccountRegistry.getInstance(ctx)
        val accounts = runCatching { oauthReg.getAllAccounts() }.getOrDefault(emptyList())
        val now = System.currentTimeMillis()
        var activeOAuth = 0
        val issueDetails = mutableListOf<String>()
        for (acc in accounts) {
            val accLabel = acc.email.ifBlank { acc.id.take(8) }
            val isTokenExpired = acc.status == OAuthAccountStatus.EXPIRED ||
                (acc.expiresAt > 0L && acc.expiresAt <= now && acc.refreshToken.isBlank())
            val stateLabel = when {
                isTokenExpired -> "expired (re-auth)"
                acc.isQuotaExhausted || acc.status == OAuthAccountStatus.EXHAUSTED -> "quota exhausted"
                acc.status == OAuthAccountStatus.RATE_LIMITED && acc.cooldownUntilMs > now -> "rate-limited cooldown"
                acc.status == OAuthAccountStatus.HEALTHY -> null
                else -> acc.status.name.lowercase(Locale.US)
            }
            if (stateLabel == null) {
                activeOAuth++
            } else {
                issueDetails.add("${acc.provider} ($accLabel): $stateLabel")
            }
        }

        val keyPool = ProviderKeyPoolManager.getInstance(ctx)
        val profiles = runCatching { ProviderRegistryManager.getInstance(ctx).getAllProfiles() }.getOrDefault(emptyList())
        var activeKeys = 0
        for (p in profiles) {
            val keys = keyPool.getKeys(p.id)
            keys.forEachIndexed { idx, k ->
                val stateLabel = when {
                    k.status == KeyEntryStatus.HEALTHY -> null
                    k.status == KeyEntryStatus.EXHAUSTED -> "exhausted"
                    k.status == KeyEntryStatus.RATE_LIMITED && k.cooldownUntilMs > now -> "rate-limited"
                    else -> k.status.name.lowercase(Locale.US)
                }
                if (stateLabel == null) {
                    activeKeys++
                } else {
                    issueDetails.add("${p.displayName} key #${idx + 1}: $stateLabel")
                }
            }
        }

        val totalActive = activeOAuth + activeKeys
        val totalIssues = issueDetails.size
        val status = when {
            totalActive > 0 && totalIssues == 0 -> DiagnosticStatus.OK
            else -> DiagnosticStatus.WARN
        }
        val issuePreview =
            if (issueDetails.isNotEmpty()) {
                val shown = issueDetails.take(3).joinToString("; ")
                val extra = if (issueDetails.size > 3) " (+${issueDetails.size - 3} more)" else ""
                " · Issues: $shown$extra"
            } else ""
        val hint = when {
            totalActive == 0 -> "No active credentials. Add an API key in AI Settings → API or sign in under Accounts."
            totalIssues > 0 -> "Re-auth/refresh expired OAuth accounts under Accounts, or remove/replace exhausted keys under AI Settings → API."
            else -> ""
        }
        return DiagnosticCheckResult(
            id = "accounts",
            title = "OAuth Accounts & API Key Pools",
            status = status,
            summary = "Active: $activeOAuth OAuth, $activeKeys key(s) · Unhealthy: $totalIssues$issuePreview",
            remediation = hint
        )
    }

    private fun checkRipgrep(ctx: Context): DiagnosticCheckResult {
        val mgr = RipgrepBinaryManager.getInstance(ctx)
        val bin = mgr.resolveEffectiveBinary()
        return if (bin != null) {
            val ver = mgr.getInstalledVersion().ifBlank { "ready" }
            val mb = String.format(Locale.US, "%.2f MB", mgr.getBinarySizeMb())
            DiagnosticCheckResult(
                id = "ripgrep",
                title = "Native ripgrep (rg) Binary",
                status = DiagnosticStatus.OK,
                summary = "Installed ($ver, $mb) at ${if (mgr.isManagedInstalled()) "~/.acs/bin/rg" else "\$PREFIX/bin/rg"}"
            )
        } else {
            DiagnosticCheckResult(
                id = "ripgrep",
                title = "Native ripgrep (rg) Binary",
                status = DiagnosticStatus.OK,
                summary = "Optional · Using pruned Kotlin scanner (install rg ~2 MB for <30ms search)",
                canInstallRipgrep = true
            )
        }
    }

    fun showDoctorModal(context: Context, scope: CoroutineScope) {
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = ObsidianDialogHelper.createDialogShell(context, 16)
        shell.addView(
            ObsidianDialogHelper.createHeader(
                context,
                "Self-Diagnostics Doctor",
                "7 parallel health checks (< 5s, zero remote spam)"
            ) { dialog?.dismiss() }
        )

        val progressRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(10), 0, px(8))
        }
        val spinner = ProgressBar(context).apply {
            layoutParams = LinearLayout.LayoutParams(px(20), px(20)).apply { marginEnd = px(10) }
            isIndeterminate = true
        }
        val statusHeaderTv = TextView(context).apply {
            text = "Running live system checks..."
            textSize = 12.5f
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
        }
        progressRow.addView(spinner)
        progressRow.addView(statusHeaderTv)
        shell.addView(progressRow)

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                px(360)
            )
        }
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listCol)
        shell.addView(scroll)

        var latestReport: DiagnosticsReport? = null

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12) }
        }
        val copyBtn = ObsidianDialogHelper.createButton(context, "Copy Diagnostic Report", primary = false) {
            val rep = latestReport ?: return@createButton
            ClipboardUtils.copyText("CURSED ACS Diagnostics", rep.formatText(context))
            Toast.makeText(context, "Scrubbed diagnostic report copied", Toast.LENGTH_SHORT).show()
        }.apply {
            isEnabled = false
            alpha = 0.5f
            layoutParams = LinearLayout.LayoutParams(0, px(38), 1f).apply { marginEnd = px(6) }
        }
        lateinit var rerunBtn: com.google.android.material.button.MaterialButton

        fun runAndRender() {
            spinner.visibility = View.VISIBLE
            statusHeaderTv.text = "Running 7 parallel checks..."
            copyBtn.isEnabled = false
            copyBtn.alpha = 0.5f
            rerunBtn.isEnabled = false
            listCol.removeAllViews()

            scope.launch {
                val report = runAllChecks(context)
                withContext(Dispatchers.Main) {
                    latestReport = report
                    spinner.visibility = View.GONE
                    val okCount = report.checks.count { it.status == DiagnosticStatus.OK }
                    statusHeaderTv.text = "Completed in ${report.durationMs}ms · $okCount/${report.checks.size} optimal"
                    copyBtn.isEnabled = true
                    copyBtn.alpha = 1f
                    rerunBtn.isEnabled = true

                    listCol.removeAllViews()
                    for (item in report.checks) {
                        val rowCard = LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(px(12), px(10), px(12), px(10))
                            background = ObsidianDialogHelper.roundedSurface(
                                context,
                                ObsidianDialogHelper.BG_SURFACE,
                                ObsidianDialogHelper.STROKE_HAIRLINE,
                                8,
                                1
                            )
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = px(8) }
                        }

                        val top = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                        }
                        val (iconRes, iconColor) = when (item.status) {
                            DiagnosticStatus.OK ->
                                com.tom.rv2ide.resources.R.drawable.ic_lucide_check_circle_2 to com.tom.rv2ide.ui.design.DesignTokens.success(context)
                            DiagnosticStatus.WARN ->
                                com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_triangle to com.tom.rv2ide.ui.design.DesignTokens.warning(context)
                            DiagnosticStatus.ERROR ->
                                com.tom.rv2ide.resources.R.drawable.ic_lucide_alert_circle to com.tom.rv2ide.ui.design.DesignTokens.error(context)
                        }
                        val badgeIv = android.widget.ImageView(context).apply {
                            layoutParams = LinearLayout.LayoutParams(px(16), px(16)).apply {
                                marginEnd = px(8)
                            }
                            setImageResource(iconRes)
                            imageTintList = android.content.res.ColorStateList.valueOf(iconColor)
                        }
                        val titleTv = TextView(context).apply {
                            text = item.title
                            textSize = 13.5f
                            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(context))
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        top.addView(badgeIv)
                        top.addView(titleTv)
                        rowCard.addView(top)

                        rowCard.addView(TextView(context).apply {
                            text = item.summary
                            textSize = 12f
                            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
                            setPadding(px(24), px(3), 0, 0)
                        })

                        if (item.remediation.isNotBlank()) {
                            rowCard.addView(TextView(context).apply {
                                text = item.remediation
                                textSize = 11.5f
                                setTextColor(iconColor)
                                setPadding(px(24), px(3), 0, 0)
                            })
                        }

                        if (item.canInstallRipgrep) {
                            val rgInstallBtn = ObsidianDialogHelper.createButton(
                                context,
                                "Install ripgrep (rg)",
                                primary = true
                            ) {
                                Toast.makeText(context, "Downloading static ripgrep...", Toast.LENGTH_SHORT).show()
                                scope.launch {
                                    val res = RipgrepBinaryManager.getInstance(context).install()
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                        runAndRender()
                                    }
                                }
                            }.apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    px(34)
                                ).apply {
                                    topMargin = px(8)
                                    marginStart = px(20)
                                }
                            }
                            rowCard.addView(rgInstallBtn)
                        }

                        listCol.addView(rowCard)
                    }
                }
            }
        }

        rerunBtn = ObsidianDialogHelper.createButton(context, "Re-run", primary = true) {
            runAndRender()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38))
        }

        btnRow.addView(copyBtn)
        btnRow.addView(rerunBtn)
        shell.addView(btnRow)

        dialog = ObsidianDialogHelper.showCustomDialog(context, shell, 0.94f)
        runAndRender()
    }
}
