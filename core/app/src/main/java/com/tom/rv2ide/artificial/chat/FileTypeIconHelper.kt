/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.style.DynamicDrawableSpan
import android.text.style.ImageSpan
import android.util.TypedValue
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.appcompat.content.res.AppCompatResources
import com.tom.rv2ide.R
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class ParsedFileReference(
    val cleanPath: String,
    val fileName: String,
    val lineSuffix: String?,
    val startLine: Int?,
    val endLine: Int?
) {
    val openTarget: String
        get() = if (startLine != null) "$cleanPath:$startLine" else cleanPath
}

object FileTypeIconCache {
    private val cache = ConcurrentHashMap<Long, Drawable>()

    fun get(context: Context, @DrawableRes resId: Int, sizePx: Int): Drawable? {
        val key = (resId.toLong() shl 32) or (sizePx.toLong() and 0xFFFFFFFFL)
        cache[key]?.let { return it }
        val appCtx = context.applicationContext ?: context
        val loaded = AppCompatResources.getDrawable(appCtx, resId)?.mutate() ?: return null
        loaded.setBounds(0, 0, sizePx, sizePx)
        cache.putIfAbsent(key, loaded)
        return cache[key] ?: loaded
    }

    fun clear() {
        cache.clear()
    }
}

class CenteredImageSpan(drawable: Drawable) : ImageSpan(drawable, DynamicDrawableSpan.ALIGN_BASELINE) {
    override fun getSize(
        paint: Paint,
        text: CharSequence,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?
    ): Int {
        val d = drawable
        val rect = d.bounds
        if (fm != null) {
            val pfm = paint.fontMetricsInt
            val lineHeight = pfm.descent - pfm.ascent
            val drHeight = rect.height()
            if (drHeight > lineHeight && lineHeight > 0) {
                val extra = (drHeight - lineHeight) / 2
                fm.ascent = pfm.ascent - extra
                fm.top = fm.ascent
                fm.descent = pfm.descent + extra
                fm.bottom = fm.descent
            } else {
                fm.ascent = pfm.ascent
                fm.top = pfm.top
                fm.descent = pfm.descent
                fm.bottom = pfm.bottom
            }
        }
        return rect.right
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint
    ) {
        val d = drawable
        canvas.save()
        val pfm = paint.fontMetricsInt
        val textCenterY = y + (pfm.ascent + pfm.descent) / 2f
        val transY = textCenterY - d.bounds.height() / 2f
        canvas.translate(x, transY)
        d.draw(canvas)
        canvas.restore()
    }
}

object FileTypeIconHelper {

    private val KNOWN_EXTENSIONS = setOf(
        "kt", "kts", "java",
        "cpp", "cc", "cxx", "c", "h", "hpp", "hh", "hxx",
        "xml", "html", "htm", "svg",
        "gradle", "json", "yaml", "yml", "toml",
        "md", "txt", "sh", "pro", "properties",
        "py", "rs", "go", "js", "ts", "css", "mk", "cmake"
    )

    private val LINE_SUFFIX_REGEX = Regex("""(?:#L(\d+)(?:-(?:L)?(\d+))?|:(\d+)(?:-(\d+))?)$""", RegexOption.IGNORE_CASE)

    fun isSupportedFileExtension(fileNameOrPath: String): Boolean {
        val parsed = parseFileReference(fileNameOrPath)
        val name = parsed.fileName
        if (name.equals("CMakeLists.txt", ignoreCase = true) ||
            name.equals("Android.mk", ignoreCase = true) ||
            name.equals("Application.mk", ignoreCase = true) ||
            name.equals("gradlew", ignoreCase = true) ||
            name.equals("Makefile", ignoreCase = true)
        ) {
            return true
        }
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.length - 1) return false
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return ext in KNOWN_EXTENSIONS
    }

    fun parseFileReference(rawRef: String): ParsedFileReference {
        var working = rawRef.trim()
        if (working.startsWith("file:///", ignoreCase = true)) {
            val stripped = working.substring("file:///".length)
            working = if (stripped.length >= 2 && stripped[1] == ':') stripped else "/$stripped"
        } else if (working.startsWith("file://", ignoreCase = true)) {
            working = working.substring("file://".length)
        }
        val match = LINE_SUFFIX_REGEX.find(working)
        val lineSuffix = match?.value
        val startLine = match?.let {
            it.groupValues[1].toIntOrNull() ?: it.groupValues[3].toIntOrNull()
        }
        val endLine = match?.let {
            it.groupValues[2].toIntOrNull() ?: it.groupValues[4].toIntOrNull()
        }
        val cleanPath = if (match != null) {
            working.substring(0, match.range.first)
        } else {
            working
        }.trim()
        val fileName = File(cleanPath).name.ifBlank { cleanPath }
        val normalizedLineSuffix = when {
            startLine != null && endLine != null && endLine >= startLine -> "#L$startLine-$endLine"
            startLine != null -> "#L$startLine"
            else -> lineSuffix
        }
        return ParsedFileReference(
            cleanPath = cleanPath,
            fileName = fileName,
            lineSuffix = normalizedLineSuffix,
            startLine = startLine,
            endLine = endLine
        )
    }

    @DrawableRes
    fun getIconRes(filePathOrName: String): Int {
        val clean = parseFileReference(filePathOrName).fileName.lowercase(Locale.ROOT)
        return when {
            clean.endsWith(".gradle.kts") || clean.endsWith(".gradle") -> R.drawable.ic_lang_gradle
            clean.endsWith(".kt") || clean.endsWith(".kts") -> R.drawable.ic_lang_kotlin
            clean.endsWith(".java") -> R.drawable.ic_lang_java
            clean.endsWith(".cpp") || clean.endsWith(".cc") || clean.endsWith(".cxx") -> R.drawable.ic_lang_cpp
            clean.endsWith(".hpp") || clean.endsWith(".hh") || clean.endsWith(".hxx") || clean.endsWith(".h") -> R.drawable.ic_lang_h
            clean.endsWith(".c") -> R.drawable.ic_lang_c
            clean.endsWith(".xml") || clean.endsWith(".html") || clean.endsWith(".htm") || clean.endsWith(".svg") -> R.drawable.ic_lang_xml
            clean.endsWith(".js") || clean.endsWith(".jsx") || clean.endsWith(".mjs") || clean.endsWith(".cjs") -> R.drawable.ic_lang_js
            clean.endsWith(".ts") || clean.endsWith(".tsx") -> R.drawable.ic_lang_ts
            clean.endsWith(".json") || clean.endsWith(".yaml") || clean.endsWith(".yml") || clean.endsWith(".toml") -> R.drawable.ic_lang_json
            else -> R.drawable.ic_lang_doc
        }
    }

    fun getCachedSpanDrawable(context: Context, filePathOrName: String, sizeDp: Int = 16): Drawable? {
        val sizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            sizeDp.toFloat(),
            context.resources.displayMetrics
        ).toInt().coerceAtLeast(1)
        return FileTypeIconCache.get(context, getIconRes(filePathOrName), sizePx)
    }

    fun bindIconView(imageView: ImageView, filePathOrName: String) {
        imageView.imageTintList = null
        imageView.setImageResource(getIconRes(filePathOrName))
    }
}
