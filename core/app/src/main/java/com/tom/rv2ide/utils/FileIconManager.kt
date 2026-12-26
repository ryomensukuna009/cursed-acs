package com.tom.rv2ide.utils

import android.graphics.Color
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import com.tom.rv2ide.R
import java.io.File
import java.util.Locale

/**
 * Color-coded file-type icon resolver tuned cleanly for both Dark (#0E1013) and Light (#F7F8FA) themes,
 * blending language-specific vector badges with unified Lucide 1.75px rounded-line icons.
 */
object FileIconManager {

  data class FileIconSpec(
      @DrawableRes val iconRes: Int,
      @ColorInt val tintColor: Int,
  )

  private val DIMMED_DIR_NAMES =
      setOf("build", ".gradle", ".git", ".cxx", ".idea", ".kotlin", "node_modules")

  private val COLOR_FOLDER = Color.parseColor("#6B768A")
  private val COLOR_FOLDER_OPEN = Color.parseColor("#8B5CF6")
  private val COLOR_FOLDER_DIM = Color.parseColor("#7D8798")

  private val COLOR_KOTLIN = Color.parseColor("#9333EA")
  private val COLOR_KTS = Color.parseColor("#6366F1")
  private val COLOR_JAVA = Color.parseColor("#EA580C")
  private val COLOR_XML = Color.parseColor("#D97706")
  private val COLOR_MANIFEST = Color.parseColor("#DB2777")
  private val COLOR_CPP = Color.parseColor("#2563EB")
  private val COLOR_C = Color.parseColor("#0284C7")
  private val COLOR_H = Color.parseColor("#6366F1")
  private val COLOR_GRADLE = Color.parseColor("#0E9F6E")
  private val COLOR_JSON = Color.parseColor("#CA8A04")
  private val COLOR_JS = Color.parseColor("#D97706")
  private val COLOR_TS = Color.parseColor("#0284C7")
  private val COLOR_SHELL = Color.parseColor("#16A34A")
  private val COLOR_MD = Color.parseColor("#64748B")
  private val COLOR_PYTHON = Color.parseColor("#2563EB")
  private val COLOR_PROPS = Color.parseColor("#65A30D")
  private val COLOR_APK = Color.parseColor("#0E9F6E")
  private val COLOR_MEDIA = Color.parseColor("#9333EA")
  private val COLOR_ARCHIVE = Color.parseColor("#EA580C")
  private val COLOR_DEFAULT = Color.parseColor("#6E7787")

  private val iconMap =
      mapOf(
          // Config
          "properties" to R.drawable.ic_file_properties,
          "prop" to R.drawable.ic_file_properties,
          "toml" to R.drawable.ic_file_properties,
          "yaml" to R.drawable.ic_file_properties,
          "yml" to R.drawable.ic_file_properties,
          "mk" to R.drawable.ic_file_properties,
          "cmake" to R.drawable.ic_file_properties,
          "pro" to R.drawable.ic_file_properties,
          "gitignore" to R.drawable.ic_file_properties,

          // Code files
          "xml" to R.drawable.ic_file_xml,
          "html" to R.drawable.ic_file_xml,
          "htm" to R.drawable.ic_file_xml,
          "json" to R.drawable.ic_lucide_file_json,
          "kt" to R.drawable.ic_file_kotlin,
          "kts" to R.drawable.ic_file_kts,
          "java" to R.drawable.ic_file_java,
          "py" to R.drawable.ic_file_python,
          "cpp" to R.drawable.ic_file_cpp,
          "cc" to R.drawable.ic_file_cpp,
          "cxx" to R.drawable.ic_file_cpp,
          "hpp" to R.drawable.ic_file_h,
          "hh" to R.drawable.ic_file_h,
          "hxx" to R.drawable.ic_file_h,
          "c" to R.drawable.ic_file_c,
          "h" to R.drawable.ic_file_h,
          "gradle" to R.drawable.ic_file_gradle,
          "js" to R.drawable.ic_file_js_ts,
          "jsx" to R.drawable.ic_file_js_ts,
          "mjs" to R.drawable.ic_file_js_ts,
          "ts" to R.drawable.ic_file_ts,
          "tsx" to R.drawable.ic_file_ts,
          "md" to R.drawable.ic_lucide_file_text,
          "txt" to R.drawable.ic_lucide_file_text,
          "log" to R.drawable.ic_lucide_file_text,
          "sql" to R.drawable.ic_lucide_file_code_2,
          "sh" to R.drawable.ic_lucide_terminal,
          "bash" to R.drawable.ic_lucide_terminal,
          "bat" to R.drawable.ic_lucide_terminal,

          // Images
          "jpg" to R.drawable.ic_lucide_file_image,
          "jpeg" to R.drawable.ic_lucide_file_image,
          "png" to R.drawable.ic_lucide_file_image,
          "gif" to R.drawable.ic_lucide_file_image,
          "bmp" to R.drawable.ic_lucide_file_image,
          "webp" to R.drawable.ic_lucide_file_image,
          "svg" to R.drawable.ic_lucide_file_image,
          "ico" to R.drawable.ic_lucide_file_image,

          // Video & Audio
          "mp4" to R.drawable.ic_file_video,
          "mkv" to R.drawable.ic_file_video,
          "avi" to R.drawable.ic_file_video,
          "mov" to R.drawable.ic_file_video,
          "wmv" to R.drawable.ic_file_video,
          "flv" to R.drawable.ic_file_video,
          "webm" to R.drawable.ic_file_video,
          "m4v" to R.drawable.ic_file_video,
          "mp3" to R.drawable.ic_file_audio,
          "wav" to R.drawable.ic_file_audio,
          "m4a" to R.drawable.ic_file_audio,
          "flac" to R.drawable.ic_file_audio,
          "aac" to R.drawable.ic_file_audio,
          "ogg" to R.drawable.ic_file_audio,
          "wma" to R.drawable.ic_file_audio,

          // Archives
          "zip" to R.drawable.ic_lucide_file_archive,
          "rar" to R.drawable.ic_lucide_file_archive,
          "7z" to R.drawable.ic_lucide_file_archive,
          "tar" to R.drawable.ic_lucide_file_archive,
          "gz" to R.drawable.ic_lucide_file_archive,
          "bz2" to R.drawable.ic_lucide_file_archive,
          "jar" to R.drawable.ic_lucide_file_archive,

          // Android
          "apk" to R.drawable.ic_file_apk,
          "aab" to R.drawable.ic_file_apk,
          "dex" to R.drawable.ic_file_dex,
      )

  @JvmStatic
  fun isDimmedDirectoryName(name: String): Boolean = DIMMED_DIR_NAMES.contains(name)

  @JvmStatic
  fun isDimmedPath(file: File?): Boolean {
    if (file == null) return false
    var cursor: File? = file
    var depth = 0
    while (cursor != null && depth < 12) {
      if (isDimmedDirectoryName(cursor.name)) return true
      cursor = cursor.parentFile
      depth++
    }
    return false
  }

  @JvmStatic
  @JvmOverloads
  fun getIconSpec(file: File?, isExpanded: Boolean = false): FileIconSpec {
    if (file == null) return FileIconSpec(R.drawable.ic_lucide_file, COLOR_DEFAULT)
    return getIconSpec(file.name, file.isDirectory, isExpanded)
  }

  @JvmStatic
  @JvmOverloads
  fun getIconSpec(
      fileName: String,
      isDirectory: Boolean,
      isExpanded: Boolean = false,
  ): FileIconSpec {
    if (isDirectory) {
      val icon = if (isExpanded) R.drawable.ic_lucide_folder_open else R.drawable.ic_lucide_folder
      val tint =
          when {
            isDimmedDirectoryName(fileName) -> COLOR_FOLDER_DIM
            isExpanded -> COLOR_FOLDER_OPEN
            else -> COLOR_FOLDER
          }
      return FileIconSpec(icon, tint)
    }

    val lower = fileName.lowercase(Locale.ROOT)
    if (lower == "gradlew" || lower == "gradlew.bat") {
      return FileIconSpec(R.drawable.ic_lucide_terminal, COLOR_SHELL)
    }
    if (lower == "cmakelists.txt" || lower == "android.mk" || lower == "application.mk") {
      return FileIconSpec(R.drawable.ic_file_properties, COLOR_PROPS)
    }
    if (lower == "androidmanifest.xml") {
      return FileIconSpec(R.drawable.ic_file_xml, COLOR_MANIFEST)
    }
    if (lower.endsWith(".gradle.kts")) {
      return FileIconSpec(R.drawable.ic_file_kts, COLOR_GRADLE)
    }

    val ext = lower.substringAfterLast('.', "")
    val iconRes = iconMap[ext] ?: R.drawable.ic_lucide_file
    val tint =
        when (ext) {
          "kt" -> COLOR_KOTLIN
          "kts" -> COLOR_KTS
          "java" -> COLOR_JAVA
          "xml", "html", "htm" -> COLOR_XML
          "cpp", "cc", "cxx" -> COLOR_CPP
          "h", "hpp", "hh", "hxx" -> COLOR_H
          "c" -> COLOR_C
          "gradle" -> COLOR_GRADLE
          "json" -> COLOR_JSON
          "js", "jsx", "mjs" -> COLOR_JS
          "ts", "tsx" -> COLOR_TS
          "sh", "bash", "bat" -> COLOR_SHELL
          "md", "txt", "log" -> COLOR_MD
          "py" -> COLOR_PYTHON
          "properties", "prop", "toml", "yaml", "yml", "mk", "cmake", "pro", "gitignore" ->
              COLOR_PROPS
          "apk", "aab", "dex" -> COLOR_APK
          "jpg", "jpeg", "png", "gif", "bmp", "webp", "svg", "ico", "mp4", "mkv", "avi", "mov",
          "webm", "mp3", "wav", "ogg" -> COLOR_MEDIA
          "zip", "rar", "7z", "tar", "gz", "bz2", "jar" -> COLOR_ARCHIVE
          else -> COLOR_DEFAULT
        }
    return FileIconSpec(iconRes, tint)
  }

  fun getIconForFile(fileName: String, isDirectory: Boolean): Int =
      getIconSpec(fileName, isDirectory, false).iconRes

  fun hasCustomIcon(extension: String): Boolean =
      iconMap.containsKey(extension.lowercase(Locale.ROOT))

  fun getSupportedExtensions(): Set<String> = iconMap.keys
}
