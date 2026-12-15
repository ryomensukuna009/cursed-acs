/*
 *  This file is part of AndroidIDE / ROXUM-ACS.
 *  Separated toolchain component managers for Android SDK, Gradle, JDK, Git, and OpenSSH.
 */

package com.tom.rv2ide.toolchain

import android.graphics.Color
import com.tom.rv2ide.utils.Environment
import java.io.File

/**
 * UI representation model for package status display.
 */
data class ToolchainStatusUi(
    val title: String,
    val textColor: Int,
    val isInstalled: Boolean,
    val diskSize: Long
)

/**
 * Shared disk calculation utilities.
 */
object ToolchainDiskUtils {
  private val sizeCache = java.util.concurrent.ConcurrentHashMap<String, Long>()
  private val calculating = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

  fun formatDiskSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    val value = bytes / Math.pow(1024.0, digitGroups.toDouble())
    return String.format(java.util.Locale.US, "%.1f %s", value, units[digitGroups])
  }

  fun getDirectorySize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var total = 0L
    try {
      val files = dir.listFiles() ?: return 0L
      for (f in files) {
        total += if (f.isDirectory) getDirectorySize(f) else f.length()
      }
    } catch (_: Throwable) {}
    return total
  }

  fun getCachedDirectorySize(dir: File?, defaultEstimate: Long = 0L): Long {
    if (dir == null || !dir.exists()) return 0L
    val key = dir.absolutePath
    val cached = sizeCache[key]
    if (cached != null) return cached

    triggerBackgroundCalculation(dir)
    return defaultEstimate
  }

  fun triggerBackgroundCalculation(dir: File?) {
    if (dir == null || !dir.exists()) return
    val key = dir.absolutePath
    if (calculating.putIfAbsent(key, true) == null) {
      kotlin.concurrent.thread(name = "DiskCalc-${dir.name}", isDaemon = true) {
        try {
          val sz = getDirectorySize(dir)
          sizeCache[key] = sz
        } finally {
          calculating.remove(key)
        }
      }
    }
  }

  fun invalidate(dir: File?) {
    if (dir != null) {
      sizeCache.remove(dir.absolutePath)
    }
  }

  fun clearCache() {
    sizeCache.clear()
  }
}

/**
 * 1. Dedicated Android SDK Platform Manager
 */
object AndroidSdkToolchainManager {
  val GREEN = Color.parseColor("#10B981")
  val AMBER = Color.parseColor("#F59E0B")

  val supportedPlatforms = arrayOf("34", "33", "35", "31", "30", "28", "all", "skip")

  fun getPlatformDisplayName(v: String): String = when (v) {
    "34" -> "SDK Platform 34 (Android 14) [Recommended]"
    "33" -> "SDK Platform 33 (Android 13)"
    "35" -> "SDK Platform 35 (Android 15)"
    "31" -> "SDK Platform 31 (Android 12)"
    "30" -> "SDK Platform 30 (Android 11)"
    "28" -> "SDK Platform 28 (Android 9.0)"
    "all" -> "Download All SDK Platforms"
    "skip" -> "Skip SDK (Do not install / change)"
    else -> "SDK Platform $v"
  }

  private fun getAlternatePlatformNames(platform: String): List<String> = when (platform) {
    "35" -> listOf("android-35", "android-15")
    "34" -> listOf("android-34", "android-14")
    "33" -> listOf("android-33", "android-13")
    "32" -> listOf("android-32", "android-12L")
    "31" -> listOf("android-31", "android-12")
    "30" -> listOf("android-30", "android-11")
    "29" -> listOf("android-29", "android-10")
    "28" -> listOf("android-28", "android-9")
    else -> listOf("android-$platform")
  }

  private fun hasAndroidJar(dir: File): Boolean {
    return dir.exists() && File(dir, "android.jar").exists()
  }

  fun isInstalled(platform: String): Boolean {
    if (platform == "skip") return false
    val platformsDir = File(Environment.ANDROID_HOME, "platforms")
    if (!platformsDir.exists()) return false
    if (platform == "all") {
      return (platformsDir.listFiles()?.count { it.isDirectory && hasAndroidJar(it) } ?: 0) > 0
    }

    val candidates = getAlternatePlatformNames(platform)
    val directTarget = File(platformsDir, "android-$platform")
    if (hasAndroidJar(directTarget)) return true

    for (name in candidates) {
      val dir = File(platformsDir, name)
      if (hasAndroidJar(dir)) {
        // Ensure standard directory exists
        try {
          if (!directTarget.exists()) {
            java.nio.file.Files.createSymbolicLink(directTarget.toPath(), dir.toPath())
          }
        } catch (_: Throwable) {}
        return true
      }
    }

    // Also match any extension directories, e.g. android-34-ext*
    val matchingExtDir = platformsDir.listFiles()?.firstOrNull { it.isDirectory && it.name.startsWith("android-$platform") && hasAndroidJar(it) }
    if (matchingExtDir != null) {
      try {
        if (!directTarget.exists()) {
          java.nio.file.Files.createSymbolicLink(directTarget.toPath(), matchingExtDir.toPath())
        }
      } catch (_: Throwable) {}
      return true
    }
    return false
  }

  fun getInstalledPlatforms(): List<String> {
    val platformsDir = File(Environment.ANDROID_HOME, "platforms")
    if (!platformsDir.exists()) return emptyList()
    return platformsDir.listFiles()?.filter { it.isDirectory && hasAndroidJar(it) }?.map { it.name }?.sorted() ?: emptyList()
  }

  fun getSize(platform: String): Long {
    val totalSdk = ToolchainDiskUtils.getCachedDirectorySize(Environment.ANDROID_HOME, 500L * 1024 * 1024)
    if (platform == "all" || platform == "skip") return totalSdk
    val platformsDir = File(Environment.ANDROID_HOME, "platforms")
    val candidates = getAlternatePlatformNames(platform)
    val targetDir = candidates.map { File(platformsDir, it) }.firstOrNull { hasAndroidJar(it) }
      ?: platformsDir.listFiles()?.firstOrNull { it.isDirectory && it.name.startsWith("android-$platform") && hasAndroidJar(it) }
      ?: File(platformsDir, "android-$platform")
    if (!targetDir.exists()) return 0L
    val installed = getInstalledPlatforms()
    return if (installed.size <= 1) totalSdk else {
      val platSize = ToolchainDiskUtils.getCachedDirectorySize(targetDir, 75L * 1024 * 1024)
      val buildTools = ToolchainDiskUtils.getCachedDirectorySize(File(Environment.ANDROID_HOME, "build-tools"), 120L * 1024 * 1024)
      val platformTools = ToolchainDiskUtils.getCachedDirectorySize(File(Environment.ANDROID_HOME, "platform-tools"), 20L * 1024 * 1024)
      platSize + buildTools + platformTools
    }
  }

  fun getStatusUi(selectedPlatform: String): ToolchainStatusUi {
    if (selectedPlatform == "skip") {
      val installed = getInstalledPlatforms()
      val msg = if (installed.isNotEmpty()) "○ Skipped (Keep installed ${installed.joinToString(", ")})" else "○ Skipped (Do not install SDK)"
      return ToolchainStatusUi(msg, AMBER, false, 0L)
    }
    val installed = isInstalled(selectedPlatform)
    val size = getSize(selectedPlatform)
    val sizeStr = ToolchainDiskUtils.formatDiskSize(size)
    return if (installed) {
      val label = if (selectedPlatform == "all") getInstalledPlatforms().joinToString(", ") else "android-$selectedPlatform"
      ToolchainStatusUi("● Installed & Ready: $label • $sizeStr Installed (Selected: SDK $selectedPlatform)", GREEN, true, size)
    } else {
      ToolchainStatusUi("● Selected: SDK $selectedPlatform (Ready to install on Download)", AMBER, false, 0L)
    }
  }

  fun deletePlatform(platformName: String): Boolean {
    val target = File(Environment.ANDROID_HOME, "platforms/$platformName")
    return target.deleteRecursively()
  }

  fun deleteAllSdk(): Boolean {
    return Environment.ANDROID_HOME.deleteRecursively()
  }
}

/**
 * 2. Dedicated Gradle Distribution Manager
 */
object GradleToolchainManager {
  val GREEN = Color.parseColor("#10B981")
  val AMBER = Color.parseColor("#F59E0B")

  val supportedVersions = arrayOf("8.13", "8.11.1", "8.7", "8.6", "8.5", "7.6.4", "all", "skip")

  fun getDisplayName(v: String): String = when (v) {
    "8.13" -> "Gradle 8.13 [Recommended for AGP 8.x]"
    "8.11.1" -> "Gradle 8.11.1"
    "8.7" -> "Gradle 8.7 (Compatible with JDK 17 & AGP 8.5)"
    "8.6" -> "Gradle 8.6"
    "8.5" -> "Gradle 8.5"
    "7.6.4" -> "Gradle 7.6.4 (Legacy AGP 7.x)"
    "all" -> "Download All Gradle Distributions"
    "skip" -> "Skip Gradle (Do not install / change)"
    else -> "Gradle $v"
  }

  fun getDistsDir(): File = File(Environment.HOME, ".gradle/wrapper/dists")

  fun isInstalled(version: String): Boolean {
    if (version == "skip") return false
    val dists = getDistsDir()
    if (!dists.exists()) return false
    if (version == "all") {
      return dists.listFiles()?.any { it.isDirectory && (it.listFiles()?.isNotEmpty() == true) } == true
    }
    val specificDir = File(dists, "gradle-$version-bin")
    if (specificDir.exists() && (specificDir.listFiles()?.isNotEmpty() == true)) return true
    return dists.listFiles()?.any { it.name.contains(version) && (it.listFiles()?.isNotEmpty() == true) } == true
  }

  fun getInstalledDists(): List<String> {
    val dists = getDistsDir()
    if (!dists.exists()) return emptyList()
    return dists.listFiles()?.filter { it.isDirectory }?.map {
      it.name.replace("-bin", "").replace("gradle-", "Gradle ")
    }?.sorted() ?: emptyList()
  }

  fun getSize(version: String): Long {
    val dists = getDistsDir()
    val gradleHome = File(Environment.HOME, ".gradle")
    val gradleDir = File(Environment.HOME, "gradle")
    if (version == "all" || version == "skip") {
      return ToolchainDiskUtils.getCachedDirectorySize(gradleHome, 250L * 1024 * 1024) +
             ToolchainDiskUtils.getCachedDirectorySize(gradleDir, 0L)
    }
    val specificDir = File(dists, "gradle-$version-bin")
    if (specificDir.exists()) {
      val sz = ToolchainDiskUtils.getCachedDirectorySize(specificDir, 180L * 1024 * 1024)
      if (sz > 0) return sz
    }
    dists.listFiles()?.firstOrNull { it.name.contains(version) }?.let {
      val sz = ToolchainDiskUtils.getCachedDirectorySize(it, 180L * 1024 * 1024)
      if (sz > 0) return sz
    }
    return ToolchainDiskUtils.getCachedDirectorySize(gradleHome, 250L * 1024 * 1024)
  }

  fun getStatusUi(selectedVersion: String): ToolchainStatusUi {
    if (selectedVersion == "skip") {
      val dists = getInstalledDists()
      val msg = if (dists.isNotEmpty()) "○ Skipped (Keep existing Gradle)" else "○ Skipped (Do not install Gradle)"
      return ToolchainStatusUi(msg, AMBER, false, 0L)
    }
    val installed = isInstalled(selectedVersion)
    val size = getSize(selectedVersion)
    val sizeStr = ToolchainDiskUtils.formatDiskSize(size)
    return if (installed) {
      val label = if (selectedVersion == "all") getInstalledDists().joinToString(", ") else "Gradle $selectedVersion"
      ToolchainStatusUi("● Installed & Ready: $label • $sizeStr Installed (Selected: Gradle $selectedVersion)", GREEN, true, size)
    } else {
      ToolchainStatusUi("● Selected: Gradle $selectedVersion (Ready to install on Download)", AMBER, false, 0L)
    }
  }

  fun deleteDist(distDirName: String): Boolean {
    val dir = File(getDistsDir(), distDirName)
    val ok = dir.deleteRecursively()
    val remaining = getDistsDir().listFiles()?.filter { it.isDirectory } ?: emptyList()
    if (remaining.isEmpty()) {
      File(Environment.PREFIX, "bin/gradle").delete()
    }
    return ok
  }

  fun deleteAllGradle(): Boolean {
    File(Environment.HOME, ".gradle").deleteRecursively()
    File(Environment.HOME, "gradle").deleteRecursively()
    File(Environment.PREFIX, "bin/gradle").delete()
    return true
  }
}

/**
 * 3. Dedicated Java Development Kit (JDK) Manager
 */
object JdkToolchainManager {
  val GREEN = Color.parseColor("#10B981")
  val AMBER = Color.parseColor("#F59E0B")

  val supportedVersions = arrayOf("17", "21", "both", "skip")

  fun getDisplayName(v: String): String = when (v) {
    "17" -> "OpenJDK 17 [Recommended for Android builds]"
    "21" -> "OpenJDK 21 (Modern Java LTS)"
    "both" -> "Download Both OpenJDK 17 and OpenJDK 21"
    "skip" -> "Skip JDK (Do not install / change)"
    else -> "OpenJDK $v"
  }

  fun getInstalledJdkDirs(): List<File> {
    val result = mutableListOf<File>()
    val libJvm = File(Environment.PREFIX, "lib/jvm")
    if (libJvm.exists()) {
      libJvm.listFiles()?.filter { it.isDirectory && hasJavaBinary(it) }?.let { result.addAll(it) }
    }
    val optDir = File(Environment.PREFIX, "opt")
    if (optDir.exists()) {
      optDir.listFiles()?.filter { it.isDirectory && it.name.contains("openjdk", ignoreCase = true) && hasJavaBinary(it) }?.let { result.addAll(it) }
    }
    val altPrefix = File("/data/user/0/com.tom.rv2ide/files/usr")
    if (altPrefix.exists() && altPrefix.canonicalPath != Environment.PREFIX.canonicalPath) {
      val altLib = File(altPrefix, "lib/jvm")
      if (altLib.exists()) {
        altLib.listFiles()?.filter { it.isDirectory && hasJavaBinary(it) }?.let { result.addAll(it) }
      }
    }
    return result.distinctBy { it.canonicalPath }
  }

  private fun hasJavaBinary(dir: File): Boolean {
    val b1 = File(dir, "bin/java")
    val b2 = File(dir, "bin/javac")
    return b1.exists() || b2.exists()
  }

  fun isInstalled(version: String): Boolean {
    if (version == "skip") return false
    val dirs = getInstalledJdkDirs()
    val hasSystemJava = File(Environment.PREFIX, "bin/java").exists() || File(Environment.BIN_DIR, "java").exists()
    return when (version) {
      "both" -> {
        val has17 = dirs.any { it.name.contains("17") }
        val has21 = dirs.any { it.name.contains("21") }
        (has17 && has21) || (dirs.size >= 2)
      }
      "17" -> {
        dirs.any { it.name.contains("17") } || (hasSystemJava && !dirs.any { it.name.contains("21") })
      }
      "21" -> {
        dirs.any { it.name.contains("21") }
      }
      else -> {
        dirs.any { it.name.contains(version) } || hasSystemJava
      }
    }
  }

  fun getSize(version: String): Long {
    val dirs = getInstalledJdkDirs()
    val matching = when (version) {
      "both", "all", "skip" -> dirs
      else -> dirs.filter { it.name.contains(version) }
    }
    val sz = matching.sumOf { ToolchainDiskUtils.getCachedDirectorySize(it, 160L * 1024 * 1024) }
    return if (sz > 0) sz else if (isInstalled(version)) 160L * 1024 * 1024 else 0L
  }

  fun getStatusUi(selectedVersion: String): ToolchainStatusUi {
    if (selectedVersion == "skip") {
      val dirs = getInstalledJdkDirs()
      val msg = if (dirs.isNotEmpty()) "○ Skipped (Keep installed JDK)" else "○ Skipped (Do not install JDK)"
      return ToolchainStatusUi(msg, AMBER, false, 0L)
    }
    val installed = isInstalled(selectedVersion)
    val size = getSize(selectedVersion)
    val sizeStr = ToolchainDiskUtils.formatDiskSize(size)
    return if (installed) {
      val label = if (selectedVersion == "both") "OpenJDK 17, OpenJDK 21" else "OpenJDK $selectedVersion"
      ToolchainStatusUi("● Installed & Ready: $label • $sizeStr Installed (Selected: OpenJDK $selectedVersion)", GREEN, true, size)
    } else {
      ToolchainStatusUi("● Selected: OpenJDK $selectedVersion (Ready to install on Download)", AMBER, false, 0L)
    }
  }

  fun deleteJdkDir(dir: File): Boolean {
    val ok = dir.deleteRecursively()
    val remaining = getInstalledJdkDirs()
    if (remaining.isEmpty()) {
      File(Environment.BIN_DIR, "java").delete()
      File(Environment.BIN_DIR, "javac").delete()
      File(Environment.PREFIX, "opt/openjdk").deleteRecursively()
    }
    return ok
  }

  fun deleteAllJdk(): Boolean {
    File(Environment.PREFIX, "lib/jvm").deleteRecursively()
    File(Environment.PREFIX, "opt/openjdk").deleteRecursively()
    File(Environment.BIN_DIR, "java").delete()
    File(Environment.BIN_DIR, "javac").delete()
    DpkgStatusManager.purgePackageStatus("openjdk-17", "openjdk-21", "openjdk-17-jdk", "openjdk-21-jdk", "java-17-openjdk", "java-21-openjdk")
    return true
  }
}

/**
 * 4. Dedicated Git Version Control Manager
 */
object GitToolchainManager {
  val GREEN = Color.parseColor("#10B981")
  val GREY = Color.parseColor("#8A939E")
  val AMBER = Color.parseColor("#F59E0B")

  fun isInstalled(): Boolean {
    val candidates = listOf(
      File(Environment.BIN_DIR, "git"),
      File(Environment.PREFIX, "bin/git"),
      File("/data/data/com.tom.rv2ide/files/usr/bin/git"),
      File("/data/user/0/com.tom.rv2ide/files/usr/bin/git")
    )
    return candidates.any { it.exists() && (it.canExecute() || it.length() > 0) }
  }

  fun getSize(): Long {
    if (!isInstalled()) return 0L
    val bin = File(Environment.PREFIX, "bin/git")
    val share = File(Environment.PREFIX, "share/git-core")
    val libexec = File(Environment.PREFIX, "libexec/git-core")
    val sz = (if (bin.exists()) bin.length() else 0L) +
             ToolchainDiskUtils.getCachedDirectorySize(share, 15L * 1024 * 1024) +
             ToolchainDiskUtils.getCachedDirectorySize(libexec, 20L * 1024 * 1024)
    return if (sz > 0) sz else 35L * 1024 * 1024
  }

  fun getStatusUi(isChecked: Boolean): ToolchainStatusUi {
    if (!isChecked) {
      return ToolchainStatusUi(if (isInstalled()) "○ Skipped (Keep existing Git)" else "○ Skipped: Git (Do not install)", GREY, false, 0L)
    }
    val installed = isInstalled()
    val size = getSize()
    val sizeStr = ToolchainDiskUtils.formatDiskSize(size)
    return if (installed) {
      ToolchainStatusUi("● Installed & Ready: Git • $sizeStr Installed (Selected: Git)", GREEN, true, size)
    } else {
      ToolchainStatusUi("● Selected: Git Version Control (Ready to install on Download)", AMBER, false, 0L)
    }
  }
}

/**
 * 5. Dedicated OpenSSH Client Manager
 */
object OpenSshToolchainManager {
  val GREEN = Color.parseColor("#10B981")
  val GREY = Color.parseColor("#8A939E")
  val AMBER = Color.parseColor("#F59E0B")

  fun isInstalled(): Boolean {
    val candidates = listOf(
      File(Environment.BIN_DIR, "ssh"),
      File(Environment.PREFIX, "bin/ssh"),
      File(Environment.PREFIX, "bin/ssh-keygen"),
      File("/data/data/com.tom.rv2ide/files/usr/bin/ssh"),
      File("/data/user/0/com.tom.rv2ide/files/usr/bin/ssh")
    )
    return candidates.any { it.exists() && (it.canExecute() || it.length() > 0) }
  }

  fun getSize(): Long {
    if (!isInstalled()) return 0L
    val sshBin = File(Environment.PREFIX, "bin/ssh")
    val sshdBin = File(Environment.PREFIX, "bin/sshd")
    val etcSsh = File(Environment.PREFIX, "etc/ssh")
    val sz = (if (sshBin.exists()) sshBin.length() else 0L) +
             (if (sshdBin.exists()) sshdBin.length() else 0L) +
             ToolchainDiskUtils.getCachedDirectorySize(etcSsh, 2L * 1024 * 1024)
    return if (sz > 0) sz else 12L * 1024 * 1024
  }

  fun getStatusUi(isChecked: Boolean): ToolchainStatusUi {
    if (!isChecked) {
      return ToolchainStatusUi(if (isInstalled()) "○ Skipped (Keep existing OpenSSH)" else "○ Skipped: OpenSSH (Do not install)", GREY, false, 0L)
    }
    val installed = isInstalled()
    val size = getSize()
    val sizeStr = ToolchainDiskUtils.formatDiskSize(size)
    return if (installed) {
      ToolchainStatusUi("● Installed & Ready: OpenSSH • $sizeStr Installed (Selected: OpenSSH)", GREEN, true, size)
    } else {
      ToolchainStatusUi("● Selected: OpenSSH Shell (Ready to install on Download)", AMBER, false, 0L)
    }
  }
}

/**
 * 6. DPKG Status Manager to keep Debian package database in sync with file removals
 */
object DpkgStatusManager {
  fun purgePackageStatus(vararg pkgNames: String) {
    try {
      val statusFile = File(Environment.PREFIX, "var/lib/dpkg/status")
      if (statusFile.exists()) {
        val content = statusFile.readText(Charsets.UTF_8)
        val stanzas = content.split(Regex("\\n\\n+"))
        val pkgSet = pkgNames.toSet()
        val filtered = stanzas.filterNot { stanza ->
          stanza.lines().any { line ->
            val trimmed = line.trim()
            pkgSet.any { pkg -> trimmed == "Package: $pkg" || trimmed.startsWith("Package: $pkg:") }
          }
        }
        if (filtered.size != stanzas.size) {
          statusFile.writeText(filtered.joinToString("\n\n") + "\n\n", Charsets.UTF_8)
        }
      }
      val infoDir = File(Environment.PREFIX, "var/lib/dpkg/info")
      if (infoDir.exists()) {
        for (pkg in pkgNames) {
          infoDir.listFiles { _, name -> name.startsWith("$pkg.") || name.startsWith("$pkg:") }?.forEach {
            it.delete()
          }
        }
      }
    } catch (_: Throwable) {}
  }
}
