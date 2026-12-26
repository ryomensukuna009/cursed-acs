package com.tom.rv2ide.fragments.sidebar

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tom.rv2ide.artificial.agents.AIAgentManager
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.artificial.dialogs.ProviderProfileDialogs
import com.tom.rv2ide.artificial.providers.ApiProtocol
import com.tom.rv2ide.artificial.providers.AuthStyle
import com.tom.rv2ide.artificial.providers.ProviderRegistryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Self-contained controller for the 321-provider catalog browser dialog:
 * search bar, filter chips, `★` Favorites pin-to-top toggles, configured/free/local badges,
 * and `+ Custom Endpoint` creation flow.
 */
internal class AiProvidersCatalogTabController(
    private val registryManager: ProviderRegistryManager,
    private val aiAgent: AIAgentManager,
    private val onRefreshProviderDropdown: () -> Unit,
    private val onProviderChanged: (providerId: String, displayName: String) -> Unit
) {
    private var activeDialog: AlertDialog? = null

    fun showProviderCatalogBrowserDialog(
        ctx: Context,
        scope: LifecycleCoroutineScope,
        isHostAttached: () -> Boolean
    ) {
        activeDialog?.dismiss()
        val d = ctx.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        val helper = ObsidianDialogHelper

        var dialog: AlertDialog? = null
        val shell = helper.createDialogShell(ctx, 14)
        shell.addView(
            helper.createHeader(
                ctx = ctx,
                title = "AI Providers Catalog",
                subtitle = "★ Favorites pinned first · Tap any row to add/configure",
                onClose = { dialog?.dismiss() }
            )
        )

        val searchInput = helper.createInput(ctx, "Search 300+ providers (name, id, url)...").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(8) }
        }
        shell.addView(searchInput)

        val chips = listOf("All 300+", "★ Favorites", "Configured", "Free Tier", "OpenAI-Compat", "Local/Self-Host")
        var activeFilter = "All 300+"
        val chipViews = mutableMapOf<String, TextView>()
        val chipScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        val chipRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        chipScroll.addView(chipRow)
        shell.addView(chipScroll)

        val loadingTv = TextView(ctx).apply {
            text = "Loading providers catalog..."
            textSize = 12f
            setTextColor(helper.TEXT_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, px(18), 0, px(18))
        }
        shell.addView(loadingTv)

        val recycler = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(360)
            )
            visibility = View.GONE
        }
        shell.addView(recycler)

        val footerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(8) }
        }
        footerRow.addView(helper.createButton(ctx, "+ Custom Endpoint", primary = false, heightDp = 34) {
            dialog?.dismiss()
            ProviderProfileDialogs.showAddFromTemplateDialog(
                context = ctx,
                scope = scope
            ) { created ->
                aiAgent.refreshRegisteredProfiles()
                onRefreshProviderDropdown()
                onProviderChanged(created.id, created.displayName)
            }
        })
        shell.addView(footerRow)

        var allCatalog: List<ProviderRegistryManager.CatalogProviderEntry> = emptyList()
        var displayed: List<ProviderRegistryManager.CatalogProviderEntry> = emptyList()
        var applyFilterFn: () -> Unit = {}

        val rvAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = displayed.size
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val row = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(px(10), px(9), px(8), px(9))
                    background = helper.rippleSurface(parent.context, helper.BG_SURFACE, helper.STROKE_HAIRLINE, 8)
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(6) }
                }
                val star = TextView(parent.context).apply {
                    tag = "star"
                    textSize = 18f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(px(34), px(34)).apply { marginEnd = px(4) }
                    isClickable = true
                    isFocusable = true
                }
                val col = LinearLayout(parent.context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val title = TextView(parent.context).apply {
                    tag = "title"
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(helper.TEXT_PRIMARY)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val sub = TextView(parent.context).apply {
                    tag = "sub"
                    textSize = 10.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(helper.TEXT_MUTED)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                }
                val badge = TextView(parent.context).apply {
                    tag = "badge"
                    textSize = 10f
                    setPadding(px(6), px(2), px(6), px(2))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = px(6) }
                }
                col.addView(title)
                col.addView(sub)
                row.addView(star)
                row.addView(col)
                row.addView(badge)
                return object : RecyclerView.ViewHolder(row) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val entry = displayed[position]
                val row = holder.itemView as LinearLayout
                val star = row.findViewWithTag<TextView>("star")
                val title = row.findViewWithTag<TextView>("title")
                val sub = row.findViewWithTag<TextView>("sub")
                val badge = row.findViewWithTag<TextView>("badge")

                val isFav = registryManager.isFavoriteProvider(entry.id)
                val existing = registryManager.getProfile(entry.id)
                val isConfigured = existing != null && (registryManager.hasValidCredentials(existing) || existing.authStyle == AuthStyle.NONE)

                star.text = if (isFav) "★" else "☆"
                star.setTextColor(
                    if (isFav) com.tom.rv2ide.ui.design.DesignTokens.accentSecondary(row.context)
                    else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(row.context)
                )
                title.text = entry.name
                sub.text = entry.baseUrl

                badge.text = when {
                    isConfigured -> "ACTIVE"
                    entry.freeTier -> "FREE"
                    entry.category == "Local/Self-Host" -> "LOCAL"
                    else -> entry.category.take(10).uppercase()
                }
                badge.setTextColor(
                    when {
                        isConfigured -> com.tom.rv2ide.ui.design.DesignTokens.success(row.context)
                        entry.freeTier -> com.tom.rv2ide.ui.design.DesignTokens.info(row.context)
                        else -> com.tom.rv2ide.ui.design.DesignTokens.textSecondary(row.context)
                    }
                )
                badge.background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    row.context,
                    if (isConfigured) com.tom.rv2ide.ui.design.DesignTokens.successTint(row.context)
                    else com.tom.rv2ide.ui.design.DesignTokens.surfaceRaised(row.context),
                    if (isConfigured) com.tom.rv2ide.ui.design.DesignTokens.success(row.context)
                    else com.tom.rv2ide.ui.design.DesignTokens.border(row.context),
                    1
                )

                star.setOnClickListener {
                    registryManager.toggleFavoriteProvider(entry.id)
                    onRefreshProviderDropdown()
                    applyFilterFn()
                }
                row.setOnClickListener {
                    val (prof, isNew) = registryManager.createOrGetProfileFromCatalog(entry)
                    dialog?.dismiss()
                    ProviderProfileDialogs.showEditProfileDialog(
                        context = ctx,
                        scope = scope,
                        profile = prof,
                        isNew = isNew,
                        onProfileSaved = { saved ->
                            aiAgent.refreshRegisteredProfiles()
                            onRefreshProviderDropdown()
                            onProviderChanged(saved.id, saved.displayName)
                        },
                        onProfileDeleted = {
                            aiAgent.refreshRegisteredProfiles()
                            onRefreshProviderDropdown()
                        }
                    )
                }
            }
        }
        recycler.adapter = rvAdapter

        fun styleChips() {
            for ((label, tv) in chipViews) {
                val on = label == activeFilter
                tv.setTextColor(if (on) Color.WHITE else helper.TEXT_SECONDARY)
                tv.background = helper.roundedSurface(
                    ctx,
                    if (on) helper.BG_INDIGO_FILL else helper.BG_CHIP,
                    if (on) helper.STROKE_INDIGO else helper.STROKE_HAIRLINE,
                    6
                )
            }
        }

        fun applyFilter() {
            val q = searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
            val favs = registryManager.getFavoriteProviderIds()
            val configuredIds = registryManager.getAllProfiles()
                .filter { registryManager.hasValidCredentials(it) || it.authStyle == AuthStyle.NONE }
                .map { it.id.lowercase() }.toSet()

            displayed = allCatalog.filter { entry ->
                val matchesCat = when (activeFilter) {
                    "★ Favorites" -> entry.id.lowercase() in favs
                    "Configured" -> entry.id.lowercase() in configuredIds
                    "Free Tier" -> entry.freeTier
                    "OpenAI-Compat" -> entry.protocol == ApiProtocol.OPENAI_COMPATIBLE
                    "Local/Self-Host" -> entry.category == "Local/Self-Host"
                    else -> true
                }
                val matchesQuery = q.isEmpty() ||
                    entry.name.lowercase().contains(q) ||
                    entry.id.lowercase().contains(q) ||
                    entry.baseUrl.lowercase().contains(q) ||
                    entry.category.lowercase().contains(q)
                matchesCat && matchesQuery
            }.sortedWith(
                compareByDescending<ProviderRegistryManager.CatalogProviderEntry> { it.id.lowercase() in favs }
                    .thenByDescending { it.id.lowercase() in configuredIds }
                    .thenBy { it.name.lowercase() }
            )
            rvAdapter.notifyDataSetChanged()
            loadingTv.visibility = if (displayed.isEmpty()) View.VISIBLE else View.GONE
            recycler.visibility = if (displayed.isEmpty()) View.GONE else View.VISIBLE
            if (displayed.isEmpty()) {
                loadingTv.text = "No providers match '$activeFilter'" + if (q.isNotEmpty()) " / '$q'" else ""
            }
        }

        applyFilterFn = ::applyFilter

        for (label in chips) {
            val tv = TextView(ctx).apply {
                text = label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(px(10), px(5), px(10), px(5))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = px(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    activeFilter = label
                    styleChips()
                    applyFilter()
                }
            }
            chipViews[label] = tv
            chipRow.addView(tv)
        }
        styleChips()

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { applyFilter() }
            override fun afterTextChanged(s: Editable?) {}
        })

        dialog = helper.showCustomDialog(ctx, shell, 0.94f, softInputAdjustResize = true)
        activeDialog = dialog

        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val fromAsset = registryManager.loadCatalogEntries(ctx)
                val existingExtras = registryManager.getAllProfiles()
                    .filter { p -> fromAsset.none { it.id.equals(p.id, ignoreCase = true) } }
                    .map { p ->
                        ProviderRegistryManager.CatalogProviderEntry(
                            id = p.id,
                            name = p.displayName,
                            category = if (p.isBuiltInPreset) "Built-in" else "Custom",
                            protocol = p.protocol,
                            baseUrl = p.baseUrl,
                            authStyle = p.authStyle,
                            freeTier = false,
                            modelsEndpointPath = p.modelsEndpointPath,
                            chatEndpointPath = p.chatEndpointPath,
                            defaultModels = listOfNotNull(p.selectedModelId.takeIf { it.isNotBlank() }),
                            docUrl = ""
                        )
                    }
                existingExtras + fromAsset
            }
            if (!isHostAttached() || dialog?.isShowing != true) return@launch
            allCatalog = loaded
            applyFilter()
        }
    }

    fun release() {
        activeDialog?.dismiss()
        activeDialog = null
    }
}
