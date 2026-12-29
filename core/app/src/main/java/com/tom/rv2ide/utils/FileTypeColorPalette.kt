package com.tom.rv2ide.utils

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import java.io.File
import java.util.Locale

/**
 * Unified per-extension accent color palette (theme-aware dark & light variants)
 * used across chat inline file chips, timeline tool rows, and file tree icons.
 */
object FileTypeColorPalette {

    private val DARK_AMBER = Color.parseColor("#F59E0B")
    private val LIGHT_AMBER = Color.parseColor("#B45309")

    private val DARK_VIOLET = Color.parseColor("#A78BFA")
    private val LIGHT_VIOLET = Color.parseColor("#6D28D9")

    private val DARK_CORAL = Color.parseColor("#FB7185")
    private val LIGHT_CORAL = Color.parseColor("#BE123C")

    private val DARK_ORANGE = Color.parseColor("#FB923C")
    private val LIGHT_ORANGE = Color.parseColor("#C2410C")

    private val DARK_EMERALD = Color.parseColor("#34D399")
    private val LIGHT_EMERALD = Color.parseColor("#047857")

    private val DARK_GOLD = Color.parseColor("#FACC15")
    private val LIGHT_GOLD = Color.parseColor("#A16207")

    private val DARK_TEAL = Color.parseColor("#2DD4BF")
    private val LIGHT_TEAL = Color.parseColor("#0F766E")

    private val DARK_LIME = Color.parseColor("#4ADE80")
    private val LIGHT_LIME = Color.parseColor("#15803D")

    private val DARK_SLATE = Color.parseColor("#C4B5FD")
    private val LIGHT_SLATE = Color.parseColor("#475569")

    @JvmStatic
    fun isDarkMode(context: Context?): Boolean {
        val uiMode = context?.resources?.configuration?.uiMode ?: return true
        return (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    @JvmStatic
    fun colorForPath(context: Context?, pathOrName: String?): Int {
        return colorForExtension(context, extractExtensionOrSpecialName(pathOrName))
    }

    @JvmStatic
    fun colorForExtension(context: Context?, rawExtension: String?): Int {
        val dark = isDarkMode(context)
        val ext = rawExtension?.trim()?.trimStart('.')?.lowercase(Locale.ROOT).orEmpty()
        return when (ext) {
            "java" -> if (dark) DARK_AMBER else LIGHT_AMBER
            "kt", "kts" -> if (dark) DARK_VIOLET else LIGHT_VIOLET
            "cpp", "cc", "cxx", "c", "h", "hpp", "hh", "hxx" -> if (dark) DARK_CORAL else LIGHT_CORAL
            "xml", "html", "htm", "xhtml", "svg" -> if (dark) DARK_ORANGE else LIGHT_ORANGE
            "gradle", "mk", "cmake", "cmakelists" -> if (dark) DARK_EMERALD else LIGHT_EMERALD
            "json", "json5", "yaml", "yml", "toml", "properties", "pro", "cfg", "ini" ->
                if (dark) DARK_GOLD else LIGHT_GOLD
            "txt", "log", "md", "markdown", "rst", "csv" -> if (dark) DARK_TEAL else LIGHT_TEAL
            "sh", "bash", "zsh", "py", "pyw" -> if (dark) DARK_LIME else LIGHT_LIME
            else -> if (dark) DARK_SLATE else LIGHT_SLATE
        }
    }

    private fun extractExtensionOrSpecialName(pathOrName: String?): String {
        val raw = pathOrName?.trim().orEmpty()
        if (raw.isEmpty()) return ""
        val noLineSuffix = raw
            .replace(Regex(""":\d+(?::\d+)?(?:-\d+)?$"""), "")
            .replace(Regex("""#L\d+(?:-L?\d+)?$"""), "")
        val name = File(noLineSuffix).name.ifBlank { noLineSuffix }
        val lower = name.lowercase(Locale.ROOT)
        if (lower == "cmakelists.txt") return "cmake"
        if (lower == "android.mk" || lower == "application.mk") return "mk"
        val dotIdx = lower.lastIndexOf('.')
        return if (dotIdx in 0 until lower.length - 1) lower.substring(dotIdx + 1) else ""
    }
}
