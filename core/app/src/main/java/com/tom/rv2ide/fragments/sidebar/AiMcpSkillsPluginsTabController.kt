package com.tom.rv2ide.fragments.sidebar

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.tom.rv2ide.artificial.mcp.McpClientManager
import com.tom.rv2ide.artificial.mcp.McpServerConfig
import com.tom.rv2ide.artificial.mcp.McpTransportType
import com.tom.rv2ide.artificial.skills.InstalledPlugin
import com.tom.rv2ide.artificial.skills.MarketplacePluginItem
import com.tom.rv2ide.artificial.skills.SkillManager
import com.tom.rv2ide.artificial.skills.SkillRecord
import com.tom.rv2ide.artificial.skills.SkillScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Self-contained tab controller for MCP servers (live latency, per-tool switch drawer,
 * mcp_config.json editor & import), Skills (SKILL.md editor, file/GitHub/URL installer),
 * and Plugins (permission preview & hook execution log viewer).
 *
 * Call [release] in `Fragment.onDestroyView()` to prevent view/context leaks.
 */
internal class AiMcpSkillsPluginsTabController(
    private val contextProvider: () -> Context?,
    private val lifecycleScopeProvider: () -> LifecycleCoroutineScope,
    private val isAddedProvider: () -> Boolean,
    private val resolveActiveProjectRoot: () -> File?,
    private val showSnackbar: (String) -> Unit,
    private val resolveThemeColor: (Context, Int, Int) -> Int,
    private val onSetAddSkillVisible: (Boolean) -> Unit,
    private val onOpenLiveTestInChat: (String) -> Unit
) {
    private var mcpServersListContainer: LinearLayout? = null
    private var skillsListContainer: LinearLayout? = null
    private var selectedSkillScope: SkillScope? = null
    private var selectedSkillsSubTab: Int = 0 // 0 = Skills, 1 = Plugins
    private var templatesExpanded: Boolean = false

    private val context: Context? get() = contextProvider()
    private val isAdded: Boolean get() = isAddedProvider()
    private val lifecycleScope: LifecycleCoroutineScope get() = lifecycleScopeProvider()
    private val resources get() = contextProvider()!!.resources

    fun bindContainers(mcpContainer: LinearLayout, skillsContainer: LinearLayout) {
        mcpServersListContainer = mcpContainer
        skillsListContainer = skillsContainer
    }

    fun release() {
        mcpServersListContainer = null
        skillsListContainer = null
    }

    fun renderMcpServers() {
        val ctx = context ?: return
        mcpServersListContainer?.removeAllViews()
        val density = resources.displayMetrics.density
        val projectRoot = resolveActiveProjectRoot()
        val mcpManager = McpClientManager.getInstance(ctx)
        mcpManager.setActiveProjectRoot(projectRoot)
        val servers = mcpManager.getServers(projectRoot)

        val cfgPathTv = TextView(ctx).apply {
            text = "Config: ${mcpManager.getMcpConfigFile().absolutePath}"
            textSize = 10.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED)
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        mcpServersListContainer?.addView(cfgPathTv)

        val sec1Header = TextView(ctx).apply {
            text = "Configured MCP Servers (${servers.size})"
            textSize = 14f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
            setPadding(0, (2 * density).toInt(), 0, (8 * density).toInt())
        }
        mcpServersListContainer?.addView(sec1Header)

        if (servers.isEmpty()) {
            val emptyTv = TextView(ctx).apply {
                text = "No MCP servers configured yet. Tap 'Add Server', edit JSON, or install from presets below."
                textSize = 12.5f
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                setPadding(0, 0, 0, (12 * density).toInt())
            }
            mcpServersListContainer?.addView(emptyTv)
        } else {
            for (srv in servers) {
                val state = mcpManager.getServerState(srv.id)
                val tools = mcpManager.getToolsForServer(srv.id)

                val card = MaterialCardView(ctx).apply {
                    radius = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP * density
                    strokeWidth = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 1)
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                    setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                }

                val outerCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }

                val topRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleLine = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }

                val statusDot = View(ctx).apply {
                    val dotColor = when (state.status) {
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_WARNING
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.DISABLED,
                        com.tom.rv2ide.artificial.mcp.McpServerStatus.DISCONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                    }
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = 6 * density
                        setColor(dotColor)
                    }
                    layoutParams = LinearLayout.LayoutParams((8 * density).toInt(), (8 * density).toInt()).apply {
                        marginEnd = (6 * density).toInt()
                    }
                }
                titleLine.addView(statusDot)

                val titleTv = TextView(ctx).apply {
                    text = srv.name + if (srv.isProjectScoped) " (Project)" else ""
                    textSize = 13.5f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                titleLine.addView(titleTv)
                infoCol.addView(titleLine)

                val detail = if (srv.transportType == McpTransportType.STDIO) {
                    "STDIO: ${srv.command} ${srv.args.joinToString(" ")}".trim()
                } else {
                    "HTTP/SSE: ${srv.endpointUrl}"
                }
                val subTv = TextView(ctx).apply {
                    text = detail
                    textSize = 11f
                    typeface = android.graphics.Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                }
                infoCol.addView(subTv)

                val statusTextStr = when (state.status) {
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> {
                        val lat = if (state.latencyMs > 0L) " · ${state.latencyMs}ms" else ""
                        "Connected · ${state.toolCount} tool${if (state.toolCount == 1) "" else "s"}$lat"
                    }
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> "Connecting..."
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> "Error: ${state.lastError ?: "Connection failed"}"
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.DISABLED -> "Disabled"
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.DISCONNECTED -> "Disconnected · tap Test to connect"
                }
                val statusColor = when (state.status) {
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTED -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.CONNECTING -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_WARNING
                    com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_ERROR
                    else -> com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_MUTED
                }
                val statusTv = TextView(ctx).apply {
                    text = statusTextStr
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(statusColor)
                }
                infoCol.addView(statusTv)
                topRow.addView(infoCol)

                val toggle = com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = srv.enabled
                    isEnabled = !srv.isProjectScoped
                    setOnCheckedChangeListener { _, isChecked ->
                        mcpManager.saveServer(srv.copy(enabled = isChecked))
                        renderMcpServers()
                        showSnackbar("MCP server ${srv.name} ${if (isChecked) "enabled" else "disabled"}")
                    }
                }
                topRow.addView(toggle)
                outerCol.addView(topRow)

                // Action Row: Test/Connect, Tools drawer, Edit, Delete
                val actionsRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (8 * density).toInt(), 0, 0)
                }

                val testBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                    ctx,
                    "Test MCP",
                    indigo = true,
                    heightDp = 30
                ) {
                    lifecycleScope.launch {
                        showSnackbar("Running live MCP diagnostic on ${srv.name}...")
                        val res = mcpManager.testAndConnectServer(srv.id, projectRoot)
                        if (!isAdded) return@launch
                        renderMcpServers()
                        showMcpDiagnosticDialog(srv, res, mcpManager.getServerState(srv.id))
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (30 * density).toInt()
                    ).apply { marginEnd = (6 * density).toInt() }
                }
                actionsRow.addView(testBtn)

                val allRawTools = mcpManager.getAllRawToolsForServer(srv.id)
                val enabledToolCount = allRawTools.count { mcpManager.isToolEnabled(srv.id, it.name) }
                val toolsBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                    ctx,
                    "Tools ($enabledToolCount/${allRawTools.size})",
                    heightDp = 30
                ) {
                    showMcpServerToolsDrawer(srv, allRawTools, state)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (30 * density).toInt()
                    ).apply { marginEnd = (6 * density).toInt() }
                }
                actionsRow.addView(toolsBtn)

                if (!srv.isProjectScoped) {
                    val editBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                        ctx,
                        "Edit",
                        heightDp = 30
                    ) {
                        showManualMcpServerDialog(existing = srv)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (30 * density).toInt()
                        ).apply { marginEnd = (6 * density).toInt() }
                    }
                    actionsRow.addView(editBtn)

                    val delBtn = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                        ctx,
                        "Delete",
                        danger = true,
                        heightDp = 30
                    ) {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Remove MCP Server")
                            .setMessage("Remove '${srv.name}' from mcp_config.json?")
                            .setPositiveButton("Remove") { _, _ ->
                                mcpManager.deleteServer(srv.id)
                                renderMcpServers()
                                showSnackbar("Removed server ${srv.name}")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    actionsRow.addView(delBtn)
                }

                outerCol.addView(actionsRow)
                card.addView(outerCol)
                mcpServersListContainer?.addView(card)
            }
        }

        // Section 2: Recommended Curated MCP Servers (1-Click Install)
        val sec2Header = TextView(ctx).apply {
            text = "⭐ Recommended MCP Tool Servers (1-Click Install)"
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(resolveThemeColor(ctx, android.R.attr.colorPrimary, android.graphics.Color.WHITE))
            setPadding(0, (14 * density).toInt(), 0, (8 * density).toInt())
        }
        mcpServersListContainer?.addView(sec2Header)

        data class RecommendedMcp(
            val id: String,
            val name: String,
            val description: String,
            val transportType: McpTransportType,
            val command: String,
            val endpointUrl: String,
            val icon: String
        )

        val recommended = listOf(
            RecommendedMcp(
                "rec-git-diff",
                "Git & Diff",
                "Workspace git status, diff, and recent commit history.",
                McpTransportType.STDIO,
                "builtin://git-diff",
                "",
                "🐙"
            ),
            RecommendedMcp(
                "rec-web-fetch",
                "Web Fetch & Docs",
                "Fetch online docs & pages cleanly (use + Add Server for Context7).",
                McpTransportType.SSE_HTTP,
                "",
                "builtin://web-fetch",
                "🌐"
            ),
            RecommendedMcp(
                "rec-memory",
                "Persistent Memory",
                "Cross-session project notes stored in ~/.acs/mcp_memory.json.",
                McpTransportType.STDIO,
                "builtin://memory",
                "",
                "🧠"
            ),
            RecommendedMcp(
                "rec-sqlite",
                "SQLite Inspector",
                "Read-only .db/.sqlite schema & SQL query inspector.",
                McpTransportType.STDIO,
                "builtin://sqlite",
                "",
                "🗄️"
            ),
            RecommendedMcp(
                "rec-apk-inspector",
                "APK & DEX Inspector",
                "Inspect APKs, decode binary AndroidManifest.xml, and search DEX strings in pure Kotlin.",
                McpTransportType.STDIO,
                "builtin://apk-inspector",
                "",
                "📦"
            ),
            RecommendedMcp(
                "rec-elf-inspector",
                "ELF & Native .so Inspector",
                "Parse ELF32/ELF64 headers, DT_NEEDED, .dynsym exports, and strings in native .so binaries.",
                McpTransportType.STDIO,
                "builtin://elf-inspector",
                "",
                "⚙️"
            ),
            RecommendedMcp(
                "rec-il2cpp-helper",
                "IL2CPP & Offset Helper",
                "Stream-search dump.cs / il2cpp.h offsets and compute ARM64/ARMv7 patch hex.",
                McpTransportType.STDIO,
                "builtin://il2cpp-helper",
                "",
                "🧬"
            )
        )

        for (rec in recommended) {
            val installedCfg = servers.firstOrNull { it.name.equals(rec.name, ignoreCase = true) || it.id == rec.id }
            val installedState = installedCfg?.let { mcpManager.getServerState(it.id) }
            val hasError = installedState?.status == com.tom.rv2ide.artificial.mcp.McpServerStatus.ERROR

            val card = MaterialCardView(ctx).apply {
                radius = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP * density
                strokeWidth = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 1)
                strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
                cardElevation = 0f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * density).toInt()
                }
            }

            val cardContent = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
            }

            cardContent.addView(android.widget.ImageView(ctx).apply {
                setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_layers)
                imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                layoutParams = LinearLayout.LayoutParams(com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 20), com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 20)).apply {
                    marginEnd = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 12)
                }
            })

            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val titleTv = TextView(ctx).apply {
                text = rec.name
                textSize = 14f
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
            }

            val descTv = TextView(ctx).apply {
                text = rec.description
                textSize = 12f
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
            }

            infoCol.addView(titleTv)
            infoCol.addView(descTv)
            cardContent.addView(infoCol)

            if (installedCfg != null && !hasError) {
                val installedBadge = TextView(ctx).apply {
                    val tc = mcpManager.getServerState(installedCfg.id).toolCount
                    text = if (tc > 0) "Ready ($tc)" else "Ready"
                    textSize = 11.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(ctx))
                    setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
                }
                cardContent.addView(installedBadge)
            } else {
                val installBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonTonalStyle).apply {
                    text = if (hasError) "Repair" else "Install"
                    textSize = 11.5f
                    insetTop = 0
                    insetBottom = 0
                    cornerRadius = (8 * density).toInt()
                    setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                    setOnClickListener {
                        isEnabled = false
                        text = "..."
                        val cfg = McpServerConfig(
                            id = rec.id,
                            name = rec.name,
                            transportType = rec.transportType,
                            command = rec.command,
                            endpointUrl = rec.endpointUrl,
                            enabled = true
                        )
                        mcpManager.saveServer(cfg)
                        lifecycleScope.launch {
                            val res = mcpManager.testAndConnectServer(cfg.id, projectRoot)
                            if (!isAdded) return@launch
                            if (!res.success) {
                                mcpManager.deleteServer(cfg.id)
                                renderMcpServers()
                                showSnackbar("❌ ${rec.name} failed verification: ${res.errorMessage}")
                            } else {
                                renderMcpServers()
                                showSnackbar("✅ ${rec.name}: Working · ${res.tools.size} tools verified (${res.latencyMs}ms)")
                            }
                        }
                    }
                }
                cardContent.addView(installBtn)
            }

            card.addView(cardContent)
            mcpServersListContainer?.addView(card)
        }
    }

    private fun showMcpDiagnosticDialog(
        server: McpServerConfig,
        res: com.tom.rv2ide.artificial.mcp.McpConnectionTestResult,
        state: com.tom.rv2ide.artificial.mcp.McpServerRuntimeState
    ) {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
        val shell = helper.createDialogShell(ctx)
        var dialogRef: androidx.appcompat.app.AlertDialog? = null

        shell.addView(
            helper.createHeader(
                ctx = ctx,
                title = "Test MCP · ${server.name}",
                subtitle = if (res.success) "Working · ${res.tools.size} tool(s) verified · ${res.latencyMs}ms" else "Verification Failed · ${res.latencyMs}ms",
                onClose = { dialogRef?.dismiss() }
            )
        )

        val badge = TextView(ctx).apply {
            text = if (res.success) {
                "✅ Working · ${res.tools.size} tools verified in ${res.latencyMs}ms"
            } else {
                "❌ ${res.errorMessage ?: "Connection failed"}"
            }
            textSize = 13f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(
                if (res.success) android.graphics.Color.parseColor("#10B981")
                else helper.STATUS_ERROR
            )
            setPadding(0, (10 * density).toInt(), 0, (6 * density).toInt())
        }
        shell.addView(badge)

        val meta = TextView(ctx).apply {
            val info = state.serverNameInfo ?: server.command.ifBlank { server.endpointUrl }
            val proto = state.protocolVersion ?: McpServerConfig.PROTOCOL_VERSION
            text = "Target: $info\nProtocol: $proto" +
                (if (!res.probeToolName.isNullOrBlank()) "\nSmoke Probe (${res.probeToolName}): ${res.probeSummary.orEmpty()}" else "")
            textSize = 11.5f
            setTextColor(helper.TEXT_SECONDARY)
            setPadding(0, 0, 0, (10 * density).toInt())
        }
        shell.addView(meta)

        if (res.tools.isNotEmpty() || res.stderrTail.isNotBlank()) {
            val scroll = android.widget.ScrollView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (240 * density).toInt()
                )
            }
            val listTv = TextView(ctx).apply {
                text = if (res.tools.isNotEmpty()) {
                    res.tools.joinToString("\n\n") { "• ${it.name}\n  ${it.description}" }
                } else {
                    res.stderrTail
                }
                textSize = 11.5f
                setTextColor(if (res.tools.isNotEmpty()) helper.TEXT_PRIMARY else android.graphics.Color.parseColor("#FCA5A5"))
                background = helper.roundedSurface(ctx, helper.BG_SURFACE, helper.STROKE_HAIRLINE, 6, 1)
                setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
            }
            scroll.addView(listTv)
            shell.addView(scroll)
        }

        val footer = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        footer.addView(helper.createButton(ctx, "Close", primary = true, heightDp = 34) {
            dialogRef?.dismiss()
        })
        shell.addView(footer)

        dialogRef = helper.showCustomDialog(ctx, shell)
    }

    private fun showMcpServerToolsDrawer(
        server: McpServerConfig,
        tools: List<com.tom.rv2ide.artificial.mcp.McpDiscoveredTool>,
        state: com.tom.rv2ide.artificial.mcp.McpServerRuntimeState
    ) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        val latSuffix = if (state.latencyMs > 0L) " · ${state.latencyMs}ms" else ""
        val headerSub = (state.serverNameInfo ?: if (server.transportType == McpTransportType.STDIO) server.command else server.endpointUrl) + latSuffix
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "${server.name} · Tools (${tools.size})",
                headerSub,
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(320)
            ).apply { topMargin = px(10) }
        }
        val listCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (tools.isEmpty()) {
            listCol.addView(TextView(ctx).apply {
                text = if (!state.lastError.isNullOrBlank()) {
                    "Last error:\n${state.lastError}" +
                        if (state.stderrLog.isNotBlank()) "\n\nStderr:\n${state.stderrLog}" else ""
                } else {
                    "No tools discovered yet. Tap 'Test / Connect' first."
                }
                textSize = 12f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
            })
        } else {
            for (t in tools) {
                val exposed = com.tom.rv2ide.artificial.tools.AgentToolRegistry.getExposedNameForMcpTool(server.id, t.name)
                    ?: com.tom.rv2ide.artificial.tools.AgentToolRegistry.sanitizeMcpToolName(server.id, server.name, t.name)
                val itemBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(10), px(8), px(10), px(8))
                    background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(ctx)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                }
                val headRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                headRow.addView(TextView(ctx).apply {
                    text = t.name
                    textSize = 12.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_PRIMARY)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (t.readOnlyHint) {
                    headRow.addView(TextView(ctx).apply {
                        text = "READ-ONLY"
                        textSize = 9.5f
                        setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.STATUS_SUCCESS)
                        setPadding(px(6), px(2), px(6), px(2))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = px(6) }
                        background = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.roundedSurface(
                            ctx,
                            android.graphics.Color.parseColor("#112419"),
                            android.graphics.Color.parseColor("#1F4A2E"),
                            4
                        )
                    })
                }
                headRow.addView(com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = McpClientManager.getInstance(ctx).isToolEnabled(server.id, t.name)
                    scaleX = 0.8f
                    scaleY = 0.8f
                    setOnCheckedChangeListener { _, checked ->
                        McpClientManager.getInstance(ctx).setToolEnabled(server.id, t.name, checked)
                        renderMcpServers()
                    }
                })
                itemBox.addView(headRow)
                itemBox.addView(TextView(ctx).apply {
                    text = "ID: $exposed"
                    textSize = 10.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.ACCENT_INDIGO)
                })
                if (t.description.isNotBlank()) {
                    itemBox.addView(TextView(ctx).apply {
                        text = t.description
                        textSize = 11.5f
                        setTextColor(com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.TEXT_SECONDARY)
                        setPadding(0, px(3), 0, 0)
                    })
                }
                listCol.addView(itemBox)
            }
        }
        scroll.addView(listCol)
        root.addView(scroll)

        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root)
    }

    fun showEditMcpConfigJsonDialog() {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val mgr = McpClientManager.getInstance(ctx)

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                "Edit mcp_config.json",
                mgr.getMcpConfigFile().absolutePath,
                onClose = { dialog?.dismiss() }
            )
        )

        val editor = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "{\n  \"mcpServers\": {}\n}",
            mgr.readRawMcpConfigJson(),
            minLines = 10,
            maxLines = 16
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        root.addView(editor)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save JSON", primary = true) {
                val raw = editor.text.toString().trim()
                try {
                    val saved = mgr.writeRawMcpConfigJson(raw)
                    dialog?.dismiss()
                    renderMcpServers()
                    showSnackbar("✅ Saved ${saved.size} MCP server(s) to mcp_config.json")
                } catch (e: Exception) {
                    showSnackbar("❌ Invalid JSON: ${e.message}")
                }
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    fun showAddMcpServerDialog() {
        val ctx = context ?: return
        val options = arrayOf(
            "📚 Context7 Docs MCP (https://mcp.context7.com/mcp)",
            "⚙️ Configure Manually (Remote HTTP/SSE or Local Stdio)",
            "📋 Import JSON (mcpServers format)",
            "📝 Edit Raw mcp_config.json"
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Add MCP Tool Server")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val mcpManager = McpClientManager.getInstance(ctx)
                        val existing = mcpManager.getServers().firstOrNull {
                            it.id == "rec-context7" || it.endpointUrl == "https://mcp.context7.com/mcp"
                        }
                        val cfg = existing?.copy(enabled = true) ?: McpServerConfig(
                            id = "rec-context7",
                            name = "Context7 Docs",
                            transportType = McpTransportType.SSE_HTTP,
                            endpointUrl = "https://mcp.context7.com/mcp",
                            enabled = true
                        )
                        mcpManager.saveServer(cfg)
                        val projectRoot = resolveActiveProjectRoot()
                        lifecycleScope.launch {
                            val res = mcpManager.testAndConnectServer(cfg.id, projectRoot)
                            if (!isAdded) return@launch
                            renderMcpServers()
                            if (res.success) {
                                showSnackbar("✅ Context7 Docs: Working · ${res.tools.size} tools")
                            } else {
                                showSnackbar("Context7 Docs saved (${res.errorMessage ?: "check network"})")
                            }
                        }
                    }
                    1 -> showManualMcpServerDialog(existing = null)
                    2 -> showImportMcpJsonDialog()
                    3 -> showEditMcpConfigJsonDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualMcpServerDialog(existing: McpServerConfig? = null) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                if (existing != null) "Edit MCP Server" else "Add MCP Server",
                "Local Termux Stdio or Remote Streamable-HTTP / SSE",
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val nameInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Server Name (e.g. filesystem, context7)",
            existing?.name.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(nameInput)

        val typeSpinner = android.widget.Spinner(ctx).apply {
            adapter = android.widget.ArrayAdapter(
                ctx,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("Local STDIO Process (Termux/PREFIX)", "Remote HTTP / SSE Endpoint")
            )
            setSelection(if (existing?.transportType == McpTransportType.SSE_HTTP) 1 else 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(typeSpinner)

        val cmdInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Command (e.g. npx, node, python3)",
            existing?.command.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(cmdInput)

        val argsInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Arguments (space-separated, e.g. -y @modelcontextprotocol/server-filesystem /path)",
            existing?.args?.joinToString(" ").orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(argsInput)

        val envInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Environment Variables (KEY=VALUE, one per line)",
            existing?.env?.entries?.joinToString("\n") { "${it.key}=${it.value}" }.orEmpty(),
            minLines = 2,
            maxLines = 4
        )
        form.addView(envInput)

        val urlInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Endpoint URL (https://... or http://127.0.0.1:3000/sse)",
            existing?.endpointUrl.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(urlInput)

        val headersInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Custom Headers (Authorization: Bearer ..., one per line)",
            existing?.headers?.entries?.joinToString("\n") { "${it.key}: ${it.value}" }.orEmpty(),
            minLines = 2,
            maxLines = 4
        )
        form.addView(headersInput)

        fun syncTransportVisibility(isStdio: Boolean) {
            cmdInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            argsInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            envInput.visibility = if (isStdio) View.VISIBLE else View.GONE
            urlInput.visibility = if (isStdio) View.GONE else View.VISIBLE
            headersInput.visibility = if (isStdio) View.GONE else View.VISIBLE
        }
        syncTransportVisibility(typeSpinner.selectedItemPosition == 0)

        typeSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p0: android.widget.AdapterView<*>?, p1: View?, position: Int, p3: Long) {
                syncTransportVisibility(position == 0)
            }
            override fun onNothingSelected(p0: android.widget.AdapterView<*>?) {}
        }

        scroll.addView(form)
        root.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save Server", primary = true) {
                val name = nameInput.text.toString().trim()
                if (name.isBlank()) {
                    showSnackbar("Server name cannot be blank")
                    return@createButton
                }
                val isStdio = typeSpinner.selectedItemPosition == 0
                val cmd = cmdInput.text.toString().trim()
                val argsRaw = argsInput.text.toString().trim()
                val argsList = if (argsRaw.isNotEmpty()) argsRaw.split(Regex("\\s+")).filter { it.isNotBlank() } else emptyList()
                val url = urlInput.text.toString().trim()

                val envMap = mutableMapOf<String, String>()
                envInput.text.toString().lines().forEach { line ->
                    if (line.contains("=")) {
                        val k = line.substringBefore("=").trim()
                        val v = line.substringAfter("=").trim()
                        if (k.isNotEmpty()) envMap[k] = v
                    }
                }

                val headersMap = mutableMapOf<String, String>()
                headersInput.text.toString().lines().forEach { line ->
                    if (line.contains(":")) {
                        val k = line.substringBefore(":").trim()
                        val v = line.substringAfter(":").trim()
                        if (k.isNotEmpty()) headersMap[k] = v
                    }
                }

                val cfg = McpServerConfig(
                    id = existing?.id ?: McpServerConfig.stableIdForName(name),
                    name = name,
                    transportType = if (isStdio) McpTransportType.STDIO else McpTransportType.SSE_HTTP,
                    command = if (isStdio) cmd else "",
                    args = if (isStdio) argsList else emptyList(),
                    env = if (isStdio) envMap else emptyMap(),
                    headers = if (!isStdio) headersMap else emptyMap(),
                    endpointUrl = if (!isStdio) url else "",
                    enabled = existing?.enabled ?: true
                )
                McpClientManager.getInstance(ctx).saveServer(cfg)
                dialog?.dismiss()
                renderMcpServers()
                showSnackbar("✅ Saved MCP server: $name")
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    private fun showImportMcpJsonDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val hintTv = TextView(ctx).apply {
            text = "Paste standard MCP configuration JSON (Claude Desktop, Cursor, or Kelivo format):\n"
            textSize = 12f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(hintTv)

        val jsonInput = EditText(ctx).apply {
            hint = "{\n  \"mcpServers\": {\n    \"sqlite\": {\n      \"command\": \"npx\",\n      \"args\": [\"-y\", \"@modelcontextprotocol/server-sqlite\"]\n    }\n  }\n}"
            minLines = 6
            maxLines = 12
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11.5f
        }
        root.addView(jsonInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste from Clipboard"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    jsonInput.setText(text)
                    showSnackbar("Pasted configuration from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import MCP Configuration JSON")
            .setView(root)
            .setPositiveButton("Import") { _, _ ->
                val raw = jsonInput.text.toString().trim()
                if (raw.isBlank()) return@setPositiveButton
                try {
                    val parsed = com.tom.rv2ide.artificial.mcp.McpConfigImporter.parseMcpConfig(raw)
                    if (parsed.isEmpty()) {
                        showSnackbar("⚠️ No valid MCP servers found in JSON")
                        return@setPositiveButton
                    }
                    val mgr = McpClientManager.getInstance(ctx)
                    mgr.importMcpConfigJsonMerge(raw)
                    renderMcpServers()
                    showSnackbar("✅ Merged ${parsed.size} MCP server(s) (synced to CURSED & Hermes)!")
                } catch (e: Exception) {
                    showSnackbar("❌ JSON parse error: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun renderSkills() {
        val ctx = context ?: return
        skillsListContainer?.removeAllViews()
        val density = resources.displayMetrics.density
        val projectRoot = resolveActiveProjectRoot()
        val skillManager = SkillManager.getInstance(ctx)
        val allSkills = skillManager.discoverSkills(projectRoot)
        val pluginManager = com.tom.rv2ide.artificial.plugins.PluginManager.getInstance(ctx)
        val pluginPacks = pluginManager.getAllPlugins()

        onSetAddSkillVisible(selectedSkillsSubTab == 0)

        // Crisp 2-pill switcher: Skills | Plugins
        val pillRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 8 * density
                setColor(android.graphics.Color.parseColor("#11141B"))
                setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#282E3A"))
            }
            setPadding((3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt(), (3 * density).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (10 * density).toInt()
            }
        }

        val tabs = listOf(
            0 to "Skills (${allSkills.count { it.enabled }}/${allSkills.size})",
            1 to "Plugins (${pluginPacks.count { it.enabled }}/${pluginPacks.size})"
        )
        for ((idx, label) in tabs) {
            val active = selectedSkillsSubTab == idx
            pillRow.addView(
                TextView(ctx).apply {
                    text = label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    typeface = if (active) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                    setTextColor(if (active) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#94A3B8"))
                    background = if (active) {
                        android.graphics.drawable.GradientDrawable().apply {
                            cornerRadius = 6 * density
                            setColor(android.graphics.Color.parseColor("#1E293B"))
                            setStroke((1 * density).toInt(), android.graphics.Color.parseColor("#3B82F6"))
                        }
                    } else null
                    setPadding(0, (7 * density).toInt(), 0, (7 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        if (selectedSkillsSubTab != idx) {
                            selectedSkillsSubTab = idx
                            renderSkills()
                        }
                    }
                }
            )
        }
        skillsListContainer?.addView(pillRow)

        if (selectedSkillsSubTab == 1) {
            // -------------------------------------------------------------
            // PLUGINS VIEW: Permission Preview, URL Install, Hook Log
            // -------------------------------------------------------------
            val topActions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
            }
            topActions.addView(
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "+ Install URL", indigo = true, heightDp = 30) {
                    showInstallPluginFromUrlDialog()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, (30 * density).toInt()).apply {
                        marginEnd = (6 * density).toInt()
                    }
                }
            )
            val hookLogCount = pluginManager.getHookExecutionLog().size
            topActions.addView(
                com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Hook Log ($hookLogCount)", heightDp = 30) {
                    showPluginHookLogDialog()
                }
            )
            skillsListContainer?.addView(topActions)

            for (pack in pluginPacks) {
                val card = MaterialCardView(ctx).apply {
                    radius = 8 * density
                    strokeWidth = (1 * density).toInt()
                    strokeColor = android.graphics.Color.parseColor(if (pack.enabled) "#1F4A2E" else "#282E3A")
                    setCardBackgroundColor(android.graphics.Color.parseColor(if (pack.enabled) "#112419" else "#16191F"))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                }
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }
                val top = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(TextView(ctx).apply {
                    text = pack.icon
                    textSize = 18f
                    setPadding(0, 0, (8 * density).toInt(), 0)
                })
                val info = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                info.addView(TextView(ctx).apply {
                    text = pack.displayName
                    textSize = 13f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.WHITE)
                })
                info.addView(TextView(ctx).apply {
                    text = pack.description
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(android.graphics.Color.parseColor("#CBD5E1"))
                })
                top.addView(info)
                top.addView(com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = pack.enabled
                    setOnCheckedChangeListener { buttonView, checked ->
                        if (checked && !pack.enabled) {
                            buttonView.isChecked = false
                            val preview = pluginManager.buildPermissionPreview(pack)
                            MaterialAlertDialogBuilder(ctx)
                                .setTitle("Enable ${pack.displayName}?")
                                .setMessage(preview)
                                .setPositiveButton("Enable") { _, _ ->
                                    pluginManager.setPluginEnabled(pack.id, true)
                                    renderSkills()
                                    renderMcpServers()
                                    showSnackbar("Plugin '${pack.displayName}' enabled")
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        } else if (!checked) {
                            pluginManager.setPluginEnabled(pack.id, false)
                            renderSkills()
                            renderMcpServers()
                            showSnackbar("Plugin '${pack.displayName}' disabled")
                        }
                    }
                })
                col.addView(top)

                val metaRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (6 * density).toInt(), 0, 0)
                }
                metaRow.addView(TextView(ctx).apply {
                    text = "Rules: ${if (pack.rulesMarkdown.isNotBlank()) "✓" else "–"} · Skills: ${pack.skills.size} · MCP: ${pack.mcpServerIds.size}"
                    textSize = 10.5f
                    setTextColor(android.graphics.Color.parseColor("#94A3B8"))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                metaRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Test Plugin", indigo = true, heightDp = 28) {
                        val diag = pluginManager.testPlugin(pack.id, projectRoot)
                        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
                        val shell = helper.createDialogShell(ctx)
                        var dRef: androidx.appcompat.app.AlertDialog? = null
                        shell.addView(
                            helper.createHeader(
                                ctx = ctx,
                                title = "Test Plugin · ${pack.displayName}",
                                subtitle = if (diag.passed) "All Checks Passed" else "Diagnostic Issues Found",
                                onClose = { dRef?.dismiss() }
                            )
                        )
                        shell.addView(TextView(ctx).apply {
                            text = (if (diag.passed) "✅ PASS\n\n" else "⚠️ ISSUES\n\n") + diag.summary
                            textSize = 11.5f
                            setTextColor(if (diag.passed) android.graphics.Color.parseColor("#10B981") else helper.STATUS_WARNING)
                            setPadding(0, (10 * density).toInt(), 0, (12 * density).toInt())
                        })
                        shell.addView(helper.createButton(ctx, "Close", primary = true, heightDp = 34) { dRef?.dismiss() })
                        dRef = helper.showCustomDialog(ctx, shell)
                    }
                )
                if (!pack.isBuiltInPack) {
                    metaRow.addView(
                        com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Remove", danger = true, heightDp = 28) {
                            MaterialAlertDialogBuilder(ctx)
                                .setTitle("Remove Plugin")
                                .setMessage("Remove '${pack.displayName}' and clean up bundled skills/hooks?")
                                .setPositiveButton("Remove") { _, _ ->
                                    pluginManager.deletePlugin(pack.id)
                                    renderSkills()
                                    renderMcpServers()
                                    showSnackbar("Removed plugin '${pack.displayName}'")
                                }
                                .setNegativeButton(android.R.string.cancel, null)
                                .show()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                (28 * density).toInt()
                            ).apply { marginStart = (6 * density).toInt() }
                        }
                    )
                }
                col.addView(metaRow)
                card.addView(col)
                skillsListContainer?.addView(card)
            }
            return
        }

        // -------------------------------------------------------------
        // SKILLS VIEW: GitHub URL Pack Installer + Installed Skills + Templates
        // -------------------------------------------------------------
        val skillActionBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * density).toInt() }
        }
        skillActionBar.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Install from GitHub / URL", indigo = true, heightDp = 30) {
                showInstallSkillFromUrlDialog()
            }
        )
        skillsListContainer?.addView(skillActionBar)

        if (allSkills.isNotEmpty()) {
            val filterScrollView = android.widget.HorizontalScrollView(ctx).apply {
                isFillViewport = true
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * density).toInt() }
            }
            val filterRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val filterOptions = listOf(
                Triple<SkillScope?, String, Int>(null, "All", allSkills.size),
                Triple<SkillScope?, String, Int>(SkillScope.GLOBAL, "Global", allSkills.count { it.scope == SkillScope.GLOBAL }),
                Triple<SkillScope?, String, Int>(SkillScope.WORKSPACE, "Workspace", allSkills.count { it.scope == SkillScope.WORKSPACE })
            )
            for ((scope, label, count) in filterOptions) {
                val isSelected = selectedSkillScope == scope
                filterRow.addView(
                    TextView(ctx).apply {
                        text = "$label ($count)"
                        textSize = 11.5f
                        typeface = if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                        else com.tom.rv2ide.ui.design.DesignTokens.figtreeRegular(ctx)
                        setTextColor(
                            if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                            else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx)
                        )
                        background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                            ctx,
                            if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accentTint(ctx)
                            else com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(ctx),
                            if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accent(ctx)
                            else com.tom.rv2ide.ui.design.DesignTokens.border(ctx),
                            1
                        )
                        setPadding((10 * density).toInt(), (5 * density).toInt(), (10 * density).toInt(), (5 * density).toInt())
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = (8 * density).toInt() }
                        setOnClickListener {
                            selectedSkillScope = scope
                            renderSkills()
                        }
                    }
                )
            }
            filterScrollView.addView(filterRow)
            skillsListContainer?.addView(filterScrollView)
        }

        val filteredSkills = if (selectedSkillScope == null) allSkills else allSkills.filter { it.scope == selectedSkillScope }

        if (filteredSkills.isEmpty()) {
            skillsListContainer?.addView(
                TextView(ctx).apply {
                    text = "No skills installed yet. All skills stay OFF by default until you install or add one."
                    textSize = 12f
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                    setPadding(0, (2 * density).toInt(), 0, (10 * density).toInt())
                }
            )
        } else {
            for (sk in filteredSkills) {
                val card = MaterialCardView(ctx).apply {
                    radius = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP * density
                    strokeWidth = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 1)
                    strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                    setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                }

                val cardContent = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((14 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }

                cardContent.addView(android.widget.ImageView(ctx).apply {
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_sparkles)
                    imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                    layoutParams = LinearLayout.LayoutParams(com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 18), com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 18)).apply {
                        marginEnd = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 10)
                    }
                })

                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                infoCol.addView(TextView(ctx).apply {
                    text = "/${sk.id} · ${sk.name}"
                    textSize = 13f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurface, android.graphics.Color.WHITE))
                })

                infoCol.addView(TextView(ctx).apply {
                    text = sk.description.ifBlank { "Custom Agent Workflow Skill" }
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
                })
                cardContent.addView(infoCol)

                cardContent.addView(com.google.android.material.materialswitch.MaterialSwitch(ctx).apply {
                    isChecked = sk.enabled
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { leftMargin = (6 * density).toInt() }
                    setOnCheckedChangeListener { _, isChecked ->
                        skillManager.setSkillEnabled(sk.id, isChecked)
                        renderSkills()
                        showSnackbar("Skill /${sk.id} ${if (isChecked) "enabled" else "disabled"}")
                    }
                })

                val outerSkillCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                outerSkillCol.addView(cardContent)

                val skillBtnRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding((12 * density).toInt(), 0, (12 * density).toInt(), (8 * density).toInt())
                }
                skillBtnRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Test Skill", indigo = true, heightDp = 28) {
                        val validation = try {
                            skillManager.validateAndPreviewSkill(sk, projectRoot)
                        } catch (t: Throwable) {
                            SkillManager.SkillValidationResult(
                                valid = false,
                                checksSummary = "Validation error: ${t.message ?: t.javaClass.simpleName}",
                                issues = listOf(t.message ?: t.javaClass.simpleName),
                                renderedPromptPreview = "Unable to validate /${sk.id}: ${t.message ?: t.javaClass.simpleName}",
                                liveTestChatPrompt = "/${sk.id}"
                            )
                        }
                        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
                        val shell = helper.createDialogShell(ctx)
                        var testDialog: androidx.appcompat.app.AlertDialog? = null

                        shell.addView(
                            helper.createHeader(
                                ctx = ctx,
                                title = "Test Skill · /${sk.id}",
                                subtitle = if (validation.valid) "Syntax Valid · Live Prompt Preview" else "Validation Issues Found",
                                onClose = { testDialog?.dismiss() }
                            )
                        )
                        shell.addView(TextView(ctx).apply {
                            text = (if (validation.valid) "✅ Skill Valid\n" else "⚠️ Issues: ${validation.issues.joinToString("; ")}\n") +
                                validation.checksSummary
                            textSize = 12f
                            setTextColor(
                                if (validation.valid) android.graphics.Color.parseColor("#10B981")
                                else helper.STATUS_WARNING
                            )
                            setPadding(0, (10 * density).toInt(), 0, (8 * density).toInt())
                        })
                        val scroll = android.widget.ScrollView(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                (220 * density).toInt()
                            )
                        }
                        scroll.addView(TextView(ctx).apply {
                            text = validation.renderedPromptPreview
                            textSize = 11f
                            setTextColor(helper.TEXT_PRIMARY)
                            background = helper.roundedSurface(ctx, helper.BG_SURFACE, helper.STROKE_HAIRLINE, 6, 1)
                            setPadding((10 * density).toInt(), (8 * density).toInt(), (10 * density).toInt(), (8 * density).toInt())
                        })
                        shell.addView(scroll)
                        val btnBar = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.END
                            setPadding(0, (12 * density).toInt(), 0, 0)
                        }
                        btnBar.addView(helper.createButton(ctx, "Close", heightDp = 34) {
                            testDialog?.dismiss()
                        }.apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                (34 * density).toInt()
                            ).apply { marginEnd = (8 * density).toInt() }
                        })
                        btnBar.addView(helper.createButton(ctx, "Run Live Test in Chat", primary = true, heightDp = 34) {
                            testDialog?.dismiss()
                            onOpenLiveTestInChat(validation.liveTestChatPrompt)
                        })
                        shell.addView(btnBar)
                        testDialog = helper.showCustomDialog(ctx, shell)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (28 * density).toInt()
                        ).apply { marginEnd = (6 * density).toInt() }
                    }
                )
                skillBtnRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Edit", heightDp = 28) {
                        showSkillEditorDialog(existing = sk)
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            (28 * density).toInt()
                        ).apply { marginEnd = (6 * density).toInt() }
                    }
                )
                skillBtnRow.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Delete", danger = true, heightDp = 28) {
                        MaterialAlertDialogBuilder(ctx)
                            .setTitle("Delete Skill")
                            .setMessage("Delete '/${sk.id}' (${sk.skillMdPath})?")
                            .setPositiveButton("Delete") { _, _ ->
                                skillManager.deleteSkill(sk)
                                renderSkills()
                                showSnackbar("Deleted skill /${sk.id}")
                            }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                )
                outerSkillCol.addView(skillBtnRow)
                card.addView(outerSkillCol)
                skillsListContainer?.addView(card)
            }
        }

        // Collapsible Pre-Coded Skill Templates (5 focused coding skills)
        val preCodedTemplates = skillManager.getPreCodedSkillTemplates()
        val tplHeaderCard = MaterialCardView(ctx).apply {
            radius = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP * density
            strokeWidth = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 1)
            strokeColor = com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
            setCardBackgroundColor(com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
            cardElevation = 0f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * density).toInt(); bottomMargin = (8 * density).toInt() }
            setOnClickListener {
                templatesExpanded = !templatesExpanded
                renderSkills()
            }
        }
        val tplHeaderRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * density).toInt(), (12 * density).toInt(), (14 * density).toInt(), (12 * density).toInt())
        }
        tplHeaderRow.addView(TextView(ctx).apply {
            text = "Templates (${preCodedTemplates.size})"
            textSize = 14f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        tplHeaderRow.addView(TextView(ctx).apply {
            text = if (templatesExpanded) "Hide" else "Browse"
            textSize = 12f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(ctx)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
        })
        tplHeaderCard.addView(tplHeaderRow)
        skillsListContainer?.addView(tplHeaderCard)

        if (templatesExpanded) {
            for (tpl in preCodedTemplates) {
                val isTplInstalled = allSkills.any { it.id == tpl.id }
                val tplCard = MaterialCardView(ctx).apply {
                    radius = com.tom.rv2ide.ui.design.DesignTokens.RADIUS_CARD_DP * density
                    strokeWidth = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 1)
                    strokeColor = if (isTplInstalled) com.tom.rv2ide.ui.design.DesignTokens.success(ctx) else com.tom.rv2ide.ui.design.DesignTokens.border(ctx)
                    setCardBackgroundColor(if (isTplInstalled) com.tom.rv2ide.ui.design.DesignTokens.successTint(ctx) else com.tom.rv2ide.ui.design.DesignTokens.surface(ctx))
                    cardElevation = 0f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (8 * density).toInt() }
                }
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding((14 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                }
                row.addView(android.widget.ImageView(ctx).apply {
                    setImageResource(com.tom.rv2ide.resources.R.drawable.ic_lucide_sparkles)
                    imageTintList = android.content.res.ColorStateList.valueOf(com.tom.rv2ide.ui.design.DesignTokens.accent(ctx))
                    layoutParams = LinearLayout.LayoutParams(com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 18), com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 18)).apply {
                        marginEnd = com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 10)
                    }
                })
                val col = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(ctx).apply {
                    text = "/${tpl.id} · ${tpl.name}"
                    textSize = 13.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeSemibold(ctx)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(ctx))
                })
                col.addView(TextView(ctx).apply {
                    text = tpl.description
                    textSize = 12f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(ctx))
                })
                row.addView(col)
                row.addView(
                    com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(
                        ctx,
                        if (isTplInstalled) "Added" else "Install",
                        primary = !isTplInstalled,
                        heightDp = 32
                    ) {
                        skillManager.installPreCodedTemplate(tpl.id, projectRoot)
                        renderSkills()
                        showSnackbar("Installed skill /${tpl.id}")
                    }.apply {
                        isEnabled = !isTplInstalled
                        alpha = if (isTplInstalled) 0.65f else 1f
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            com.tom.rv2ide.ui.design.DesignTokens.dp(ctx, 32)
                        ).apply { leftMargin = (6 * density).toInt() }
                    }
                )
                tplCard.addView(row)
                skillsListContainer?.addView(tplCard)
            }
        }
    }

    fun showAddSkillDialog() {
        val ctx = context ?: return
        val options = arrayOf(
            "✨ Create New Skill (SKILL.md Editor)",
            "📋 Paste Markdown (SKILL.md)",
            "📁 Import from File (.md or .zip)",
            "🐙 Import from GitHub (Repository or Raw URL)"
        )

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Add / Import Agent Skill")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showSkillEditorDialog(existing = null)
                    1 -> showPasteMarkdownSkillDialog()
                    2 -> showImportSkillFromFileDialog()
                    3 -> showImportSkillFromGitHubDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSkillEditorDialog(existing: SkillRecord? = null) {
        val ctx = context ?: return
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val skillMgr = SkillManager.getInstance(ctx)
        val projectRoot = resolveActiveProjectRoot()

        val existingFm = existing?.let {
            com.tom.rv2ide.artificial.skills.SkillFrontmatter.parse(skillMgr.readSkillMarkdown(it))
        }

        var dialog: androidx.appcompat.app.AlertDialog? = null
        val root = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createDialogShell(ctx)
        root.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createHeader(
                ctx,
                if (existing != null) "Edit /${existing.id}" else "Create New Skill",
                "Saved as SKILL.md for /slash invocation",
                onClose = { dialog?.dismiss() }
            )
        )

        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        val form = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val idInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "Slash Name (e.g. api-audit)",
            existing?.id.orEmpty()
        ).apply {
            setSingleLine()
            isEnabled = existing == null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(idInput)

        val descInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "1-line description (shown in / popup & catalog)",
            existing?.description.orEmpty()
        ).apply {
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(descInput)

        val scopeSpinner = android.widget.Spinner(ctx).apply {
            val scopes = if (projectRoot != null) {
                listOf("Global (\$HOME/.acs/skills)", "Project (.acs/skills)")
            } else {
                listOf("Global (\$HOME/.acs/skills)")
            }
            adapter = android.widget.ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, scopes)
            if (existing?.scope == SkillScope.WORKSPACE && projectRoot != null) {
                setSelection(1)
            }
            isEnabled = existing == null
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(8)
            }
        }
        form.addView(scopeSpinner)

        val bodyInput = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createInput(
            ctx,
            "# Skill Instructions\n\n1. Inspect relevant files...\n2. Execute checks...",
            existingFm?.body?.trim().orEmpty(),
            minLines = 8,
            maxLines = 14
        ).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        form.addView(bodyInput)

        scroll.addView(form)
        root.addView(scroll)

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Cancel") {
                dialog?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply {
                    marginEnd = px(8)
                }
            }
        )
        btnRow.addView(
            com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.createButton(ctx, "Save SKILL.md", primary = true) {
                val rawId = idInput.text.toString().trim()
                val desc = descInput.text.toString().trim()
                val body = bodyInput.text.toString().trim()
                if (rawId.isBlank() || body.isBlank()) {
                    showSnackbar("Skill name and instructions cannot be empty")
                    return@createButton
                }
                val chosenScope = if (scopeSpinner.selectedItemPosition == 1 && projectRoot != null) {
                    SkillScope.WORKSPACE
                } else {
                    SkillScope.GLOBAL
                }
                val saved = skillMgr.saveSkill(
                    id = existing?.id ?: rawId,
                    name = existing?.name ?: rawId,
                    description = desc.ifBlank { "Custom skill $rawId" },
                    body = body,
                    scope = existing?.scope ?: chosenScope,
                    projectRoot = projectRoot,
                    aliases = existing?.aliases ?: emptyList(),
                    allowedTools = existing?.allowedTools ?: emptyList(),
                    enabled = existing?.enabled ?: true
                )
                dialog?.dismiss()
                renderSkills()
                showSnackbar("✅ Saved /${saved.id}")
            }
        )
        root.addView(btnRow)
        dialog = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper.showCustomDialog(ctx, root, softInputAdjustResize = true)
    }

    private fun showPasteMarkdownSkillDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val nameInput = EditText(ctx).apply {
            hint = "Skill Name (optional, detected from markdown)"
            setSingleLine()
        }
        root.addView(nameInput)

        val mdInput = EditText(ctx).apply {
            hint = "---\nname: my-skill\ndescription: Instructions for coding task\n---\n# My Skill\n\nFollow these guidelines..."
            minLines = 8
            maxLines = 14
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        root.addView(mdInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste from Clipboard"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    mdInput.setText(text)
                    showSnackbar("Pasted markdown from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Paste Skill Markdown")
            .setView(root)
            .setPositiveButton("Install") { _, _ ->
                val md = mdInput.text.toString().trim()
                if (md.isBlank()) {
                    showSnackbar("Skill markdown cannot be empty")
                    return@setPositiveButton
                }
                val overrideName = nameInput.text.toString().trim()
                try {
                    val skill = SkillManager.getInstance(ctx).importFromMarkdown(md, overrideName)
                    renderSkills()
                    showSnackbar("✅ Installed skill: ${skill.name}")
                } catch (e: Exception) {
                    showSnackbar("❌ Failed to install skill: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showImportSkillFromFileDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val infoTv = TextView(ctx).apply {
            text = "Enter local path to a skill .md or .zip archive (e.g. /sdcard/Download/my-skill.zip):"
            textSize = 12f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(infoTv)

        val pathInput = EditText(ctx).apply {
            hint = "/sdcard/Download/skill.zip or /path/to/SKILL.md"
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        root.addView(pathInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste Path"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    pathInput.setText(text)
                    showSnackbar("Pasted path from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import Skill from File")
            .setView(root)
            .setPositiveButton("Import") { _, _ ->
                val path = pathInput.text.toString().trim().trim('"', '\'')
                if (path.isBlank()) return@setPositiveButton
                val file = java.io.File(path)
                if (!file.exists()) {
                    showSnackbar("❌ File does not exist: $path")
                    return@setPositiveButton
                }
                try {
                    val skill = SkillManager.getInstance(ctx).importFromFile(file)
                    if (skill != null) {
                        renderSkills()
                        showSnackbar("✅ Imported skill: ${skill.name}")
                    } else {
                        showSnackbar("❌ Unsupported file or SKILL.md not found in archive")
                    }
                } catch (e: Exception) {
                    showSnackbar("❌ Import error: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showImportSkillFromGitHubDialog() {
        val ctx = context ?: return
        val density = resources.displayMetrics.density
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (16 * density).toInt())
        }

        val infoTv = TextView(ctx).apply {
            text = "Enter GitHub repository or skill URL:\n• https://github.com/owner/repo\n• https://github.com/owner/repo/tree/main/skills/subpath\n• https://raw.githubusercontent.com/.../SKILL.md"
            textSize = 11.5f
            setTextColor(resolveThemeColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.LTGRAY))
        }
        root.addView(infoTv)

        val urlInput = EditText(ctx).apply {
            hint = "https://github.com/owner/repo"
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * density).toInt()
                bottomMargin = (8 * density).toInt()
            }
        }
        root.addView(urlInput)

        val pasteBtn = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "📋 Paste URL"
            textSize = 11.5f
            setOnClickListener {
                val clipMgr = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                val text = clipMgr?.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                if (!text.isNullOrBlank()) {
                    urlInput.setText(text)
                    showSnackbar("Pasted URL from clipboard")
                } else {
                    showSnackbar("Clipboard is empty")
                }
            }
        }
        root.addView(pasteBtn)

        val progressTv = TextView(ctx).apply {
            text = ""
            textSize = 11.5f
            setTextColor(android.graphics.Color.parseColor("#3B82F6"))
            visibility = View.GONE
            setPadding(0, (6 * density).toInt(), 0, 0)
        }
        root.addView(progressTv)

        MaterialAlertDialogBuilder(ctx)
            .setTitle("Import Skill from GitHub")
            .setView(root)
            .setPositiveButton("Download & Install") { _, _ ->
                val url = urlInput.text.toString().trim()
                if (url.isBlank()) return@setPositiveButton
                showSnackbar("⏳ Downloading skill from GitHub...")
                lifecycleScope.launch {
                    try {
                        val skill = SkillManager.getInstance(ctx).importFromGitHub(url) { status ->
                            progressTv.visibility = View.VISIBLE
                            progressTv.text = status
                        }
                        if (skill != null) {
                            renderSkills()
                            showSnackbar("✅ Successfully installed skill: ${skill.name}")
                        } else {
                            showSnackbar("❌ Could not locate SKILL.md in repository archive")
                        }
                    } catch (e: Exception) {
                        showSnackbar("❌ Download error: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showInstallSkillFromUrlDialog() {
        val ctx = context ?: return
        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = helper.createDialogShell(ctx)
        shell.addView(helper.createHeader(ctx, "Install Skill / Pack", "GitHub repo URL, blob URL, or raw SKILL.md URL") { dialog?.dismiss() })
        val urlInput = helper.createInput(ctx, "https://github.com/owner/repo or raw SKILL.md URL").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        shell.addView(urlInput)
        val statusTv = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(helper.TEXT_SECONDARY)
            visibility = View.GONE
            setPadding(0, 0, 0, px(8))
        }
        shell.addView(statusTv)
        shell.addView(helper.createButton(ctx, "Install", primary = true, heightDp = 36) {
            val url = urlInput.text?.toString()?.trim().orEmpty()
            if (url.isBlank()) return@createButton
            statusTv.visibility = View.VISIBLE
            statusTv.text = "Fetching..."
            lifecycleScope.launch {
                try {
                    val installed = SkillManager.getInstance(ctx).importSkillsFromGitHubPack(url) { msg ->
                        lifecycleScope.launch(Dispatchers.Main) { statusTv.text = msg }
                    }
                    if (!isAdded) return@launch
                    renderSkills()
                    if (installed.isNotEmpty()) {
                        dialog?.dismiss()
                        showSnackbar("✅ Installed ${installed.size} skill(s) (synced to CURSED & Hermes)")
                    } else {
                        statusTv.text = "No SKILL.md found at that URL."
                    }
                } catch (e: Exception) {
                    statusTv.text = "❌ ${e.message}"
                }
            }
        })
        dialog = helper.showCustomDialog(ctx, shell, softInputAdjustResize = true)
    }

    private fun showInstallPluginFromUrlDialog() {
        val ctx = context ?: return
        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = helper.createDialogShell(ctx)
        shell.addView(helper.createHeader(ctx, "Install Plugin from URL", "plugin.json, .zip archive, or GitHub repo URL") { dialog?.dismiss() })
        val urlInput = helper.createInput(ctx, "https://... (plugin.json / .zip / GitHub repo)").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(10) }
        }
        shell.addView(urlInput)
        val statusTv = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(helper.TEXT_SECONDARY)
            visibility = View.GONE
            setPadding(0, 0, 0, px(8))
        }
        shell.addView(statusTv)
        shell.addView(helper.createButton(ctx, "Download & Inspect", primary = true, heightDp = 36) {
            val url = urlInput.text?.toString()?.trim().orEmpty()
            if (url.isBlank()) return@createButton
            statusTv.visibility = View.VISIBLE
            statusTv.text = "Downloading plugin..."
            lifecycleScope.launch {
                try {
                    val installed = com.tom.rv2ide.artificial.plugins.PluginManager.getInstance(ctx).installPluginFromUrl(url)
                    if (!isAdded) return@launch
                    dialog?.dismiss()
                    renderSkills()
                    showSnackbar("✅ Installed '${installed.displayName}' (disabled until you approve)")
                } catch (e: Exception) {
                    statusTv.text = "❌ ${e.message}"
                }
            }
        })
        dialog = helper.showCustomDialog(ctx, shell, softInputAdjustResize = true)
    }

    private fun showPluginHookLogDialog() {
        val ctx = context ?: return
        val helper = com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val pluginMgr = com.tom.rv2ide.artificial.plugins.PluginManager.getInstance(ctx)
        val entries = pluginMgr.getHookExecutionLog()
        var dialog: androidx.appcompat.app.AlertDialog? = null
        val shell = helper.createDialogShell(ctx)
        shell.addView(helper.createHeader(ctx, "Plugin Hook Log (${entries.size})", "Last 50 deterministic hook executions") { dialog?.dismiss() })
        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(280)).apply {
                topMargin = px(8); bottomMargin = px(10)
            }
        }
        val body = TextView(ctx).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(helper.TEXT_SECONDARY)
            text = if (entries.isEmpty()) {
                "No hooks executed yet in this session."
            } else {
                val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                entries.joinToString("\n\n") { e ->
                    "[${fmt.format(java.util.Date(e.timestampMs))}] ${if (e.passed) "✅" else "⚠️"} ${e.pluginName} · ${e.hookName} (${e.event.name})\n${e.message}"
                }
            }
        }
        scroll.addView(body)
        shell.addView(scroll)
        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(helper.createButton(ctx, "Clear Log", danger = true, heightDp = 32) {
            pluginMgr.clearHookExecutionLog()
            dialog?.dismiss()
            renderSkills()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(32)).apply { marginEnd = px(8) }
        })
        btnRow.addView(helper.createButton(ctx, "Close", primary = true, heightDp = 32) { dialog?.dismiss() })
        shell.addView(btnRow)
        dialog = helper.showCustomDialog(ctx, shell)
    }
}
