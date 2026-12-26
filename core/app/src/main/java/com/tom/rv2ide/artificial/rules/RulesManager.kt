package com.tom.rv2ide.artificial.rules

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.tom.rv2ide.artificial.dialogs.ObsidianDialogHelper
import com.tom.rv2ide.utils.Environment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ScopedRuleFile(
    val file: File,
    val fileName: String,
    val description: String,
    val globs: List<String>,
    val alwaysApply: Boolean,
    val body: String,
    val lastModified: Long
)

data class LoadedRulesBundle(
    val promptBlock: String,
    val activeSources: List<String>,
    val matchedScopedFiles: List<String>
)

class RulesManager private constructor(private val appContext: Context) {

    companion object {
        const val MAX_TOTAL_RULES_CHARS = 8000
        private const val PREFS_NAME = "ai_preferences"
        private const val KEY_GLOBAL_ENABLED = "pref_rules_layer_global_enabled"
        private const val KEY_PROJECT_ENABLED = "pref_rules_layer_project_enabled"
        private const val KEY_SCOPED_ENABLED = "pref_rules_layer_scoped_enabled"

        @Volatile
        private var instance: RulesManager? = null

        fun getInstance(context: Context): RulesManager {
            return instance ?: synchronized(this) {
                instance ?: RulesManager(context.applicationContext ?: context).also { instance = it }
            }
        }
    }

    private data class CachedText(val lastModified: Long, val content: String)
    private data class CachedScoped(val lastModified: Long, val parsed: ScopedRuleFile)

    private val fileCache = ConcurrentHashMap<String, CachedText>()
    private val scopedCache = ConcurrentHashMap<String, CachedScoped>()

    fun isGlobalLayerEnabled(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_GLOBAL_ENABLED, true)

    fun setGlobalLayerEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_GLOBAL_ENABLED, enabled).apply()
    }

    fun isProjectLayerEnabled(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_PROJECT_ENABLED, true)

    fun setProjectLayerEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_PROJECT_ENABLED, enabled).apply()
    }

    fun isScopedLayerEnabled(): Boolean =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_SCOPED_ENABLED, true)

    fun setScopedLayerEnabled(enabled: Boolean) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_SCOPED_ENABLED, enabled).apply()
    }

    fun getGlobalRulesFile(): File {
        val homeDir = try {
            Environment.HOME?.takeIf { it.absolutePath.isNotBlank() }
        } catch (_: Throwable) {
            null
        } ?: File(appContext.filesDir, "home")
        return File(File(homeDir, ".acs"), "global_rules.md")
    }

    fun invalidateCache(file: File? = null) {
        if (file == null) {
            fileCache.clear()
            scopedCache.clear()
        } else {
            fileCache.remove(file.absolutePath)
            scopedCache.remove(file.absolutePath)
            runCatching { file.canonicalPath }.getOrNull()?.let { canon ->
                fileCache.remove(canon)
                scopedCache.remove(canon)
            }
        }
    }

    fun resolveProjectAgentMdFile(projectDir: File): File {
        val exactLower = File(projectDir, "agent.md")
        if (exactLower.exists() && exactLower.isFile) return exactLower
        val existingMatch = projectDir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals("agent.md", ignoreCase = true)
        }
        return existingMatch ?: exactLower
    }

    fun resolveProjectCoreRulesFile(projectDir: File?): File? {
        if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory) return null
        val files = resolveProjectCoreRulesFiles(projectDir)
        return files.firstOrNull() ?: File(projectDir, ".acsrules")
    }

    fun resolveProjectCoreRulesFiles(projectDir: File?): List<File> {
        if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory) return emptyList()
        val orderedNames = listOf(
            ".acsrules",
            "agent.md",
            "AGENT.md",
            "AGENTS.md",
            "agents.md",
            "PROJECT_RULES.md",
            ".agentrules",
            ".cursorrules"
        )
        val rootFiles = projectDir.listFiles()?.filter { it.isFile && it.length() > 0L }.orEmpty()
        val candidates = mutableListOf<File>()
        for (name in orderedNames) {
            val exact = File(projectDir, name)
            if (exact.exists() && exact.isFile && exact.length() > 0L) {
                candidates.add(exact)
            }
            rootFiles.filter { it.name.equals(name, ignoreCase = true) }.forEach { candidates.add(it) }
        }
        val acsRulesMd = File(projectDir, ".acs/rules.md")
        if (acsRulesMd.exists() && acsRulesMd.isFile && acsRulesMd.length() > 0L) {
            candidates.add(acsRulesMd)
        }
        val seen = LinkedHashSet<String>()
        val found = mutableListOf<File>()
        for (file in candidates) {
            if (file.exists() && file.isFile && file.length() > 0L) {
                val canon = try { file.canonicalPath } catch (_: Throwable) { file.absolutePath }
                if (seen.add(canon)) {
                    found.add(file)
                }
            }
        }
        return found
    }

    fun resolveActiveRules(
        projectDir: File?,
        activeAndReferencedPaths: List<String> = emptyList()
    ): LoadedRulesBundle = buildCompositeRulesPrompt(projectDir, activeAndReferencedPaths)

    fun getScopedRulesDir(projectDir: File?): File? {
        if (projectDir == null || !projectDir.exists() || !projectDir.isDirectory) return null
        return File(projectDir, ".acs/rules")
    }

    private fun readCachedText(file: File): String? {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val key = file.absolutePath
        val mtime = file.lastModified()
        val cached = fileCache[key]
        if (cached != null && cached.lastModified == mtime) {
            return cached.content
        }
        return try {
            val raw = file.readText(Charsets.UTF_8).trim()
            if (raw.isEmpty()) return null
            fileCache[key] = CachedText(mtime, raw)
            raw
        } catch (_: Throwable) {
            null
        }
    }

    fun listScopedRuleFiles(projectDir: File?): List<ScopedRuleFile> {
        val dir = getScopedRulesDir(projectDir) ?: return emptyList()
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        val files = dir.listFiles { f -> f.isFile && f.extension.equals("md", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
            ?: return emptyList()
        return files.mapNotNull { loadScopedRuleFile(it) }
    }

    private fun loadScopedRuleFile(file: File): ScopedRuleFile? {
        if (!file.exists() || !file.isFile) return null
        val key = file.absolutePath
        val mtime = file.lastModified()
        val cached = scopedCache[key]
        if (cached != null && cached.lastModified == mtime) {
            return cached.parsed
        }
        return try {
            val raw = file.readText(Charsets.UTF_8).replace("\r\n", "\n")
            val parsed = parseFrontmatterRule(file, raw, mtime)
            scopedCache[key] = CachedScoped(mtime, parsed)
            parsed
        } catch (_: Throwable) {
            null
        }
    }

    internal fun parseFrontmatterRule(file: File, raw: String, mtime: Long): ScopedRuleFile {
        val trimmed = raw.trimStart()
        var description = ""
        val globs = mutableListOf<String>()
        var alwaysApply = false
        var body = raw.trim()

        if (trimmed.startsWith("---\n")) {
            val endIdx = trimmed.indexOf("\n---", startIndex = 4)
            if (endIdx > 4) {
                val yamlBlock = trimmed.substring(4, endIdx)
                body = trimmed.substring(endIdx + 4).trim()
                val lines = yamlBlock.lines()
                var inGlobsList = false
                for (line in lines) {
                    val t = line.trim()
                    if (t.isEmpty() || t.startsWith("#")) continue
                    if (inGlobsList && t.startsWith("-")) {
                        val item = t.removePrefix("-").trim().trim('"', '\'')
                        if (item.isNotEmpty()) globs.add(item)
                        continue
                    }
                    inGlobsList = false
                    val colon = t.indexOf(':')
                    if (colon > 0) {
                        val k = t.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val v = t.substring(colon + 1).trim()
                        when (k) {
                            "description" -> description = v.trim('"', '\'')
                            "alwaysapply", "always_apply" -> alwaysApply = v.equals("true", ignoreCase = true)
                            "globs", "glob" -> {
                                if (v.isEmpty()) {
                                    inGlobsList = true
                                } else if (v.startsWith("[") && v.endsWith("]")) {
                                    v.substring(1, v.length - 1).split(",").forEach { part ->
                                        val clean = part.trim().trim('"', '\'')
                                        if (clean.isNotEmpty()) globs.add(clean)
                                    }
                                } else {
                                    v.split(",").forEach { part ->
                                        val clean = part.trim().trim('"', '\'')
                                        if (clean.isNotEmpty()) globs.add(clean)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return ScopedRuleFile(
            file = file,
            fileName = file.name,
            description = description,
            globs = globs,
            alwaysApply = alwaysApply,
            body = body,
            lastModified = mtime
        )
    }

    internal fun matchesAnyGlob(relativePath: String, globs: List<String>): Boolean {
        if (globs.isEmpty()) return true
        val normPath = relativePath.replace('\\', '/').trimStart('/')
        val fileName = File(normPath).name
        for (rawGlob in globs) {
            val glob = rawGlob.trim().replace('\\', '/').trimStart('/')
            if (glob.isEmpty()) continue
            val regex = globToRegex(glob)
            if (regex.matches(normPath) || (!glob.contains('/') && regex.matches(fileName))) {
                return true
            }
        }
        return false
    }

    private fun globToRegex(glob: String): Regex {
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
                    sb.append("[^/]*")
                    i++
                }
                c == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                c in ".+()[]{}^$|\\" -> {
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
        return try {
            Regex(sb.toString(), RegexOption.IGNORE_CASE)
        } catch (_: Throwable) {
            Regex("^" + Regex.escape(glob) + "$", RegexOption.IGNORE_CASE)
        }
    }

    fun buildCompositeRulesPrompt(
        projectDir: File?,
        activeAndReferencedPaths: List<String> = emptyList()
    ): LoadedRulesBundle {
        val activeSources = mutableListOf<String>()
        val matchedScoped = mutableListOf<String>()
        val sections = mutableListOf<String>()

        // Layer 1: Global User Rules
        if (isGlobalLayerEnabled()) {
            val globalFile = getGlobalRulesFile()
            val globalText = readCachedText(globalFile)
            if (!globalText.isNullOrBlank()) {
                activeSources.add("Global (~/.acs/global_rules.md)")
                sections.add("[Layer 1 · Global User Rules]\n$globalText")
            }
        }

        // Layer 2: Project Core Rules (.acsrules, AGENT.md, AGENTS.md, etc.)
        if (isProjectLayerEnabled() && projectDir != null && projectDir.exists()) {
            val coreFiles = resolveProjectCoreRulesFiles(projectDir)
            for (coreFile in coreFiles) {
                val coreText = readCachedText(coreFile) ?: continue
                if (coreText.isBlank()) continue
                val relLabel = if (coreFile.parentFile?.name == ".acs") ".acs/${coreFile.name}" else coreFile.name
                activeSources.add("Project ($relLabel)")
                sections.add("[Layer 2 · Project Core Rules ($relLabel)]\n$coreText")
            }
        }

        // Layer 3: Scoped / Conditional Rules (.acs/rules/*.md)
        if (isScopedLayerEnabled() && projectDir != null && projectDir.exists()) {
            val normTargets = activeAndReferencedPaths
                .map { it.replace('\\', '/').trimStart('/') }
                .filter { it.isNotBlank() }
                .distinct()

            for (scoped in listScopedRuleFiles(projectDir)) {
                if (scoped.body.isBlank()) continue
                val shouldApply = scoped.alwaysApply ||
                    scoped.globs.isEmpty() ||
                    normTargets.any { path -> matchesAnyGlob(path, scoped.globs) }
                if (shouldApply) {
                    matchedScoped.add(scoped.fileName)
                    val descLine = if (scoped.description.isNotBlank()) " — ${scoped.description}" else ""
                    val scopeTag = if (scoped.alwaysApply || scoped.globs.isEmpty()) "always" else scoped.globs.joinToString(", ")
                    sections.add("[Layer 3 · Scoped Rule (${scoped.fileName} · $scopeTag)$descLine]\n${scoped.body}")
                }
            }
            if (matchedScoped.isNotEmpty()) {
                activeSources.add("Scoped (${matchedScoped.size})")
            }
        }

        // Layer 4: Enabled Plugin Rules
        try {
            val pluginRules = com.tom.rv2ide.artificial.plugins.PluginManager.getInstance(appContext)
                .buildEnabledPluginRulesBlock()
            if (pluginRules.isNotBlank()) {
                activeSources.add("Plugins")
                sections.add("[Layer 4 · Enabled Plugin Rules]\n$pluginRules")
            }
        } catch (_: Throwable) {}

        if (sections.isEmpty()) {
            return LoadedRulesBundle("", emptyList(), emptyList())
        }

        val combined = buildString {
            appendLine("=== MANDATORY USER & PROJECT RULES (HIGHEST PRIORITY — STRICT COMPLIANCE REQUIRED) ===")
            appendLine("CRITICAL DIRECTIVE: Every rule below is BINDING and NON-NEGOTIABLE. These rules STRICTLY OVERRIDE all default assistant behaviors, greetings, brevity defaults, and style habits.")
            appendLine("You MUST follow every single instruction in Global Rules, agent.md/AGENT.md/AGENTS.md, and .acsrules verbatim on EVERY turn, including short replies and tool loops. Never ignore, summarize away, or drift from any rule below.")
            appendLine()
            append(sections.joinToString("\n\n"))
            appendLine()
            append("=== END MANDATORY USER & PROJECT RULES ===")
        }.trim()

        val capped = if (combined.length <= MAX_TOTAL_RULES_CHARS) {
            combined
        } else {
            val keep = (MAX_TOTAL_RULES_CHARS - 72).coerceAtLeast(256)
            combined.take(keep) + "\n...[rules truncated at ${MAX_TOTAL_RULES_CHARS} chars]"
        }
        return LoadedRulesBundle(capped, activeSources, matchedScoped)
    }

    fun getTemplateContent(templateId: String): Pair<String, String> {
        return when (templateId) {
            "ndk" -> "Android Native NDK / JNI C++" to """
# Android Native NDK / JNI C++ Rules
- Target Offline NDK (`ndk-build` / `Android.mk` / `Application.mk`) when Offline NDK mode is active; keep `APP_ABI` consistent (`arm64-v8a` / `armeabi-v7a`).
- Always pair JNI `GetStringUTFChars` / `GetByteArrayElements` with `Release*` and delete local refs inside loops (`DeleteLocalRef`).
- Guard all pointer dereferences, `dlopen`/`dlsym` lookups, and ELF/memory offsets with null and bounds checks.
- Do not introduce Kotlin or Jetpack Compose into Offline NDK projects; keep Android Java + C/C++17 clean and warning-free.
            """.trimIndent()
            "gradle" -> "Android Gradle / Kotlin & Java" to """
# Android Gradle / Kotlin & Java Rules
- Preserve existing package names, `minSdk`/`targetSdk`, ViewBinding IDs, and Material 3 Obsidian styling.
- Avoid blocking I/O on the main thread; run disk and network work on `Dispatchers.IO`.
- Reuse existing project helpers, preferences, and adapters rather than duplicating logic.
- Verify imports, null-safety, and resource XML validity after every edit.
            """.trimIndent()
            else -> "Strict Surgical Mode" to """
# Strict Surgical Mode
- Read the target file around the exact edit site before modifying anything.
- Apply minimal, targeted search/replace patches instead of rewriting entire files.
- Never alter unrelated comments, formatting, or build scripts unless explicitly asked.
- Ask before building and stop immediately if the user chooses Skip Build.
            """.trimIndent()
        }
    }

    fun showObsidianRulesManagerDialog(
        context: Context,
        projectDir: File?,
        onOpenFileInIde: ((File) -> Unit)? = null,
        onRulesUpdated: (() -> Unit)? = null,
        onRequestImportFile: (((importedText: String, fileName: String) -> Unit) -> Unit)? = null
    ) {
        val d = context.resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()

        var dialog: AlertDialog? = null
        val shell = ObsidianDialogHelper.createDialogShell(context, 16)
        shell.addView(
            ObsidianDialogHelper.createHeader(
                context,
                "Rules Engine (.acsrules)",
                "3-layer global, project & glob-scoped agent directives"
            ) { dialog?.dismiss() }
        )

        val scrollBody = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = px(10) }
        }
        val bodyCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollBody.addView(bodyCol)
        shell.addView(scrollBody)

        // Layer toggle switches card
        val togglesCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = ObsidianDialogHelper.roundedSurface(
                context,
                ObsidianDialogHelper.BG_SURFACE,
                ObsidianDialogHelper.STROKE_HAIRLINE,
                8,
                1
            )
        }
        fun addLayerToggle(title: String, sub: String, initial: Boolean, onChanged: (Boolean) -> Unit) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(4), 0, px(4))
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = px(8)
                }
            }
            textCol.addView(TextView(context).apply {
                text = title
                textSize = 13f
                typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(context))
            })
            textCol.addView(TextView(context).apply {
                text = sub
                textSize = 11f
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            val sw = MaterialSwitch(context).apply {
                isChecked = initial
                setOnCheckedChangeListener { _, checked ->
                    onChanged(checked)
                    onRulesUpdated?.invoke()
                }
            }
            row.addView(textCol)
            row.addView(sw)
            togglesCard.addView(row)
        }

        addLayerToggle(
            "Layer 1 · Global User Rules",
            getGlobalRulesFile().absolutePath,
            isGlobalLayerEnabled()
        ) { setGlobalLayerEnabled(it) }
        addLayerToggle(
            "Layer 2 · Project Core Rules",
            projectDir?.let { resolveProjectCoreRulesFile(it)?.name ?: ".acsrules" } ?: "No project open",
            isProjectLayerEnabled()
        ) { setProjectLayerEnabled(it) }
        addLayerToggle(
            "Layer 3 · Scoped Rules (.acs/rules/*.md)",
            "${listScopedRuleFiles(projectDir).size} rule file(s)",
            isScopedLayerEnabled()
        ) { setScopedLayerEnabled(it) }
        bodyCol.addView(togglesCard)

        // Target file selector header + Import File button
        val editorHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(12); bottomMargin = px(6) }
        }
        val editorTitle = TextView(context).apply {
            text = "Edit Rule File"
            textSize = 12.5f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        editorHeaderRow.addView(editorTitle)

        val importBtn = TextView(context).apply {
            text = "Import File"
            textSize = 12f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.accent(context))
            setPadding(px(12), px(5), px(12), px(5))
            background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                context,
                com.tom.rv2ide.ui.design.DesignTokens.accentTint(context),
                com.tom.rv2ide.ui.design.DesignTokens.accent(context),
                1
            )
            isClickable = true
            isFocusable = true
        }
        editorHeaderRow.addView(importBtn)
        bodyCol.addView(editorHeaderRow)

        val tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val tabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        tabsScroll.addView(tabsRow)
        bodyCol.addView(tabsScroll)

        var selectedFile: File = resolveProjectCoreRulesFile(projectDir) ?: getGlobalRulesFile()
        val editorInput = ObsidianDialogHelper.createInput(
            context,
            "Write markdown rules or YAML frontmatter (globs, alwaysApply)...",
            "",
            minLines = 6,
            maxLines = 12
        ).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(8) }
        }

        val statusTv = TextView(context).apply {
            textSize = 11.5f
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(6) }
        }

        fun loadTargetIntoEditor(target: File) {
            selectedFile = target
            val text = if (target.exists() && target.isFile) {
                try { target.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
            } else ""
            editorInput.setText(text)
            statusTv.text = "Target: ${target.absolutePath}"
            statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
        }

        fun applyImportedRuleText(importedRaw: String, sourceFileName: String) {
            val cleanImported = importedRaw.replace("\r\n", "\n").trim()
            if (cleanImported.isEmpty()) {
                statusTv.text = "Selected file '$sourceFileName' is empty."
                statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.warning(context))
                return
            }
            fun commitImported(finalContent: String) {
                editorInput.setText(finalContent)
                editorInput.setSelection(finalContent.length)
                val targetFile = selectedFile
                CoroutineScope(Dispatchers.IO).launch {
                    val savedOk = try {
                        targetFile.parentFile?.mkdirs()
                        targetFile.writeText(finalContent, Charsets.UTF_8)
                        fileCache.remove(targetFile.absolutePath)
                        scopedCache.remove(targetFile.absolutePath)
                        true
                    } catch (_: Throwable) {
                        false
                    }
                    withContext(Dispatchers.Main) {
                        if (savedOk) {
                            statusTv.text = "Imported '$sourceFileName' → ${targetFile.name}"
                            statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(context))
                            onRulesUpdated?.invoke()
                        } else {
                            statusTv.text = "Loaded '$sourceFileName' into editor (tap Save Rules)"
                            statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.warning(context))
                        }
                    }
                }
            }

            val currentText = editorInput.text?.toString().orEmpty().trim()
            if (currentText.isEmpty()) {
                commitImported(cleanImported)
                return
            }
            var choiceDlg: AlertDialog? = null
            val choiceShell = ObsidianDialogHelper.createDialogShell(context, 16)
            choiceShell.addView(
                ObsidianDialogHelper.createHeader(
                    context,
                    "Import '$sourceFileName'",
                    "${selectedFile.name} already has rules. Replace or append?"
                ) { choiceDlg?.dismiss() }
            )
            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(14) }
            }
            val cancelChoice = ObsidianDialogHelper.createButton(context, "Cancel", primary = false) {
                choiceDlg?.dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(6) }
            }
            val appendBtn = ObsidianDialogHelper.createButton(context, "Append", indigo = true, heightDp = 36) {
                choiceDlg?.dismiss()
                commitImported("$currentText\n\n$cleanImported")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(6) }
            }
            val replaceBtn = ObsidianDialogHelper.createButton(context, "Replace", primary = true, heightDp = 36) {
                choiceDlg?.dismiss()
                commitImported(cleanImported)
            }
            btnRow.addView(cancelChoice)
            btnRow.addView(appendBtn)
            btnRow.addView(replaceBtn)
            choiceShell.addView(btnRow)
            choiceDlg = ObsidianDialogHelper.showCustomDialog(context, choiceShell, 0.88f)
        }

        importBtn.setOnClickListener {
            if (onRequestImportFile != null) {
                onRequestImportFile.invoke { text, name ->
                    applyImportedRuleText(text, name)
                }
            } else {
                // Fallback path/file import when caller doesn't supply an ActivityResult SAF launcher
                var pathDlg: AlertDialog? = null
                val pathShell = ObsidianDialogHelper.createDialogShell(context, 16)
                pathShell.addView(
                    ObsidianDialogHelper.createHeader(
                        context,
                        "Import Rule File",
                        "Enter path to a .md, .txt, or .acsrules file"
                    ) { pathDlg?.dismiss() }
                )
                val pathInput = ObsidianDialogHelper.createInput(
                    context,
                    projectDir?.let { File(it, "AGENT.md").absolutePath } ?: "/sdcard/Download/AGENT.md",
                    ""
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = px(10) }
                }
                pathShell.addView(pathInput)
                val pFooter = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = px(12) }
                }
                pFooter.addView(ObsidianDialogHelper.createButton(context, "Cancel", primary = false) {
                    pathDlg?.dismiss()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(36)).apply { marginEnd = px(8) }
                })
                pFooter.addView(ObsidianDialogHelper.createButton(context, "Load", primary = true) {
                    val p = pathInput.text?.toString()?.trim().orEmpty()
                    val f = if (p.isNotBlank()) File(p) else null
                    if (f == null || !f.exists() || !f.isFile) {
                        statusTv.text = "File not found: $p"
                        statusTv.setTextColor(ObsidianDialogHelper.STATUS_ERROR)
                    } else {
                        pathDlg?.dismiss()
                        CoroutineScope(Dispatchers.IO).launch {
                            val txt = try { f.readText(Charsets.UTF_8) } catch (_: Throwable) { "" }
                            withContext(Dispatchers.Main) {
                                applyImportedRuleText(txt, f.name)
                            }
                        }
                    }
                })
                pathShell.addView(pFooter)
                pathDlg = ObsidianDialogHelper.showCustomDialog(context, pathShell, 0.90f, softInputAdjustResize = true)
            }
        }

        fun rebuildTargetChips() {
            tabsRow.removeAllViews()
            val targets = mutableListOf<Pair<String, File>>()
            targets.add("Global" to getGlobalRulesFile())
            if (projectDir != null && projectDir.exists()) {
                val coreFiles = resolveProjectCoreRulesFiles(projectDir)
                if (coreFiles.isEmpty()) {
                    targets.add(".acsrules" to File(projectDir, ".acsrules"))
                } else {
                    coreFiles.forEach { core ->
                        val label = if (core.parentFile?.name == ".acs") ".acs/${core.name}" else core.name
                        targets.add(label to core)
                    }
                    if (coreFiles.none { it.name.equals("AGENT.md", ignoreCase = true) }) {
                        targets.add("AGENT.md" to File(projectDir, "AGENT.md"))
                    }
                }
                listScopedRuleFiles(projectDir).forEach { sf ->
                    targets.add("rules/${sf.fileName}" to sf.file)
                }
            }
            targets.forEach { (label, file) ->
                val isSelected = selectedFile.absolutePath == file.absolutePath
                val chip = TextView(context).apply {
                    text = label
                    textSize = 11.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.jetbrainsMonoRegular(context)
                    setTextColor(
                        if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accent(context)
                        else com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context)
                    )
                    setPadding(px(12), px(5), px(12), px(5))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        context,
                        if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accentTint(context)
                        else com.tom.rv2ide.ui.design.DesignTokens.surface(context),
                        if (isSelected) com.tom.rv2ide.ui.design.DesignTokens.accent(context)
                        else com.tom.rv2ide.ui.design.DesignTokens.border(context),
                        1
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = px(6) }
                    setOnClickListener {
                        loadTargetIntoEditor(file)
                        rebuildTargetChips()
                    }
                }
                tabsRow.addView(chip)
            }
            if (projectDir != null && projectDir.exists()) {
                val addScoped = TextView(context).apply {
                    text = "+ Scoped Rule"
                    textSize = 11.5f
                    typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
                    setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(context))
                    setPadding(px(12), px(5), px(12), px(5))
                    background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                        context,
                        com.tom.rv2ide.ui.design.DesignTokens.successTint(context),
                        com.tom.rv2ide.ui.design.DesignTokens.success(context),
                        1
                    )
                    setOnClickListener {
                        val rulesDir = getScopedRulesDir(projectDir) ?: return@setOnClickListener
                        rulesDir.mkdirs()
                        val idx = (listScopedRuleFiles(projectDir).size + 1)
                        val newFile = File(rulesDir, "cpp-ndk-$idx.md")
                        if (!newFile.exists()) {
                            newFile.writeText(
                                "---\ndescription: Native C/C++ & Android.mk rules\nglobs: [\"**/*.cpp\", \"**/*.h\", \"**/Android.mk\"]\nalwaysApply: false\n---\n\n- Keep JNI error handling and bounds checks strict.\n",
                                Charsets.UTF_8
                            )
                        }
                        loadTargetIntoEditor(newFile)
                        rebuildTargetChips()
                    }
                }
                tabsRow.addView(addScoped)
            }
        }

        loadTargetIntoEditor(selectedFile)
        rebuildTargetChips()
        bodyCol.addView(editorInput)
        bodyCol.addView(statusTv)

        // Starter Templates row
        val tplLabel = TextView(context).apply {
            text = "1-Tap Starter Templates"
            textSize = 12f
            typeface = com.tom.rv2ide.ui.design.DesignTokens.figtreeMedium(context)
            setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textSecondary(context))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10); bottomMargin = px(6) }
        }
        bodyCol.addView(tplLabel)

        val tplScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val tplRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("ndk", "gradle", "surgical").forEach { tplKey ->
            val (tplTitle, tplContent) = getTemplateContent(tplKey)
            tplRow.addView(TextView(context).apply {
                text = tplTitle
                textSize = 11.5f
                setTextColor(com.tom.rv2ide.ui.design.DesignTokens.textPrimary(context))
                setPadding(px(12), px(5), px(12), px(5))
                background = com.tom.rv2ide.ui.design.DesignTokens.pillDrawable(
                    context,
                    com.tom.rv2ide.ui.design.DesignTokens.surface(context),
                    com.tom.rv2ide.ui.design.DesignTokens.border(context),
                    1
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = px(6) }
                setOnClickListener {
                    val cur = editorInput.text?.toString().orEmpty().trim()
                    val next = if (cur.isEmpty()) tplContent else "$cur\n\n$tplContent"
                    editorInput.setText(next)
                    editorInput.setSelection(next.length)
                }
            })
        }
        tplScroll.addView(tplRow)
        bodyCol.addView(tplScroll)

        // Footer buttons
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(14) }
        }
        if (onOpenFileInIde != null) {
            val openBtn = ObsidianDialogHelper.createButton(context, "Open in IDE", primary = false) {
                selectedFile.parentFile?.mkdirs()
                if (!selectedFile.exists()) {
                    selectedFile.writeText(editorInput.text?.toString().orEmpty(), Charsets.UTF_8)
                }
                dialog?.dismiss()
                onOpenFileInIde.invoke(selectedFile)
            }
            openBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
                marginEnd = px(8)
            }
            footer.addView(openBtn)
        }
        val closeBtn = ObsidianDialogHelper.createButton(context, "Close", primary = false) {
            dialog?.dismiss()
        }
        closeBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(38)).apply {
            marginEnd = px(8)
        }
        footer.addView(closeBtn)

        val saveBtn = ObsidianDialogHelper.createButton(context, "Save Rules", primary = true) {
            try {
                selectedFile.parentFile?.mkdirs()
                val newText = editorInput.text?.toString().orEmpty()
                selectedFile.writeText(newText, Charsets.UTF_8)
                fileCache.remove(selectedFile.absolutePath)
                scopedCache.remove(selectedFile.absolutePath)
                statusTv.text = "Saved: ${selectedFile.name}"
                statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.success(context))
                onRulesUpdated?.invoke()
                dialog?.dismiss()
            } catch (t: Throwable) {
                statusTv.text = "Save failed: ${t.message}"
                statusTv.setTextColor(com.tom.rv2ide.ui.design.DesignTokens.error(context))
            }
        }
        footer.addView(saveBtn)
        shell.addView(footer)

        dialog = ObsidianDialogHelper.showCustomDialog(context, shell, 0.94f, softInputAdjustResize = true)
    }
}
