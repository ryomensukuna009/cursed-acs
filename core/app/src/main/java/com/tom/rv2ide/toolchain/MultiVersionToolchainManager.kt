/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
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
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.toolchain

import android.os.Build
import com.google.gson.JsonParser
import com.tom.rv2ide.activities.IdeConfigurations.AcsProvider
import com.tom.rv2ide.activities.IdeConfigurations.getCpuArchitecture
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.app.configuration.IJdkDistributionProvider
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.ndk.NdkArchiveImporter
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.SafeNdkDeleteResult
import com.tom.rv2ide.ndk.SafeNdkDeleter
import com.tom.rv2ide.ndk.ToolchainDoctor
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory

/**
 * Unified multi-version toolchain manager for:
 * - Gradle distributions ($HOME/.androidide/gradle/<ver> + $GRADLE_USER_HOME/wrapper/dists)
 * - JDK installations ($PREFIX/lib/jvm/<ver>)
 * - Online Gradle NDK ($ANDROID_HOME/ndk/<ver>, strictly isolated from $HOME/offline-ndk)
 * - Android SDK Platforms ($ANDROID_HOME/platforms/android-<api>)
 * - Android SDK Build-Tools ($ANDROID_HOME/build-tools/<ver>)
 * - CMake ($ANDROID_HOME/cmake/<ver>)
 */
object MultiVersionToolchainManager {

  private val log = LoggerFactory.getLogger(MultiVersionToolchainManager::class.java)

  private const val ANDROIDIDE_TOOLS_MANIFEST_URL =
      "https://raw.githubusercontent.com/AndroidIDEOfficial/androidide-tools/main/manifest.json"

  val CURATED_GRADLE_VERSIONS =
      listOf("8.13", "8.11.1", "8.10.2", "8.9", "8.7", "8.6", "8.5", "8.2.1", "7.6.4")

  val CURATED_JDK_VERSIONS = listOf("17", "21")

  val CURATED_SDK_PLATFORMS = listOf("36", "35", "34", "33", "32", "31", "30", "29", "28")

  // ---------------------------------------------------------------------------
  // Base Directories
  // ---------------------------------------------------------------------------

  fun getManagedGradleBaseDir(): File {
    val ideHome = Environment.ANDROIDIDE_HOME ?: File(Environment.HOME, ".androidide")
    return File(ideHome, "gradle")
  }

  fun getWrapperDistsDir(): File {
    val gradleHome = Environment.GRADLE_USER_HOME ?: File(Environment.HOME, ".gradle")
    return File(gradleHome, "wrapper/dists")
  }

  fun getJvmBaseDir(): File {
    val prefix = Environment.PREFIX ?: File("/data/data/com.tom.rv2ide/files/usr")
    return File(prefix, "lib/jvm")
  }

  fun getSdkPlatformsDir(): File {
    val sdk = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    return File(sdk, "platforms")
  }

  fun getSdkBuildToolsDir(): File {
    val sdk = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    return File(sdk, "build-tools")
  }

  fun getSdkCmakeDir(): File {
    val sdk = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    return File(sdk, "cmake")
  }

  private fun getPrefManager() =
      try {
        BaseApplication.getBaseInstance()?.prefManager
      } catch (_: Throwable) {
        null
      }

  private fun getManifestArchKey(): String {
    return when (getCpuArchitecture()) {
      "arm64-v8a" -> "aarch64"
      "armeabi-v7a" -> "arm"
      "x86_64" -> "x86_64"
      else -> if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) "aarch64" else "arm"
    }
  }

  private fun getAcsArchValue(): String {
    return when (getCpuArchitecture()) {
      "armeabi-v7a" -> "armeabi-v7a"
      "x86_64" -> "x86_64"
      else -> "arm64-v8a"
    }
  }

  // ---------------------------------------------------------------------------
  // 1. GRADLE DISTRIBUTIONS (MULTI-VERSION)
  // ---------------------------------------------------------------------------

  private data class ScannedGradle(
      val version: String,
      val rootToManage: File,
      val gradleHome: File,
  )

  private fun isValidGradleHome(dir: File?): Boolean {
    return dir != null && dir.exists() && dir.isDirectory && File(dir, "bin/gradle").isFile
  }

  /**
   * Pure disk scanner for installed Gradle distributions. Never calls getActiveGradle*().
   * Real non-symlink directories are preferred over symlinks and deduplicated by canonical path.
   */
  private fun scanInstalledGradleDirs(): List<ScannedGradle> {
    val entries = linkedMapOf<String, ScannedGradle>() // version -> ScannedGradle
    val seenCanonicalHomes = mutableSetOf<String>()

    fun recordCandidate(root: File) {
      if (!root.exists() || !root.isDirectory || root.name.startsWith(".")) return
      val home = findGradleRootInDir(root) ?: return
      if (!isValidGradleHome(home)) return
      val homeKey = canonicalDedupKey(home)
      if (!seenCanonicalHomes.add(homeKey)) return
      val ver = extractGradleVersionFromName(root.name)
          ?: extractGradleVersionFromName(home.name)
          ?: root.name
      if (!entries.containsKey(ver)) {
        val canonicalRoot = try {
          root.canonicalFile
        } catch (_: Throwable) {
          root
        }
        val canonicalHome = try {
          home.canonicalFile
        } catch (_: Throwable) {
          home
        }
        entries[ver] = ScannedGradle(ver, canonicalRoot, canonicalHome)
      }
    }

    // 1. App-managed Gradle store: $HOME/.androidide/gradle/<version>
    val managedDir = getManagedGradleBaseDir()
    if (managedDir.isDirectory) {
      val children = managedDir.listFiles() ?: emptyArray()
      children.filter { !isSymlink(it) }.forEach(::recordCandidate)
      children.filter { isSymlink(it) }.forEach(::recordCandidate)
    }

    // 2. Gradle wrapper dists: $GRADLE_USER_HOME/wrapper/dists/gradle-<ver>-bin/<hash>/gradle-<ver>
    val distsDir = getWrapperDistsDir()
    if (distsDir.isDirectory) {
      val dists = distsDir.listFiles() ?: emptyArray()
      dists.filter { !isSymlink(it) }.forEach(::recordCandidate)
      dists.filter { isSymlink(it) }.forEach(::recordCandidate)
    }

    return entries.values.sortedWith { a, b ->
      ToolchainFormatters.compareVersions(b.version, a.version)
    }
  }

  fun getActiveGradleHome(): File? {
    val customDir = BuildPreferences.gradleInstallationDir.trim()
    if (customDir.isNotEmpty()) {
      val customFile = File(customDir)
      val customHome = findGradleRootInDir(customFile)
      if (isValidGradleHome(customHome)) {
        return customHome
      }
    }

    val scanned = scanInstalledGradleDirs()
    val prefVer = try {
      IBuildSystemUtils.getActiveGradleVersion()?.takeIf { it.isNotBlank() && it != "skip" && it != "all" }
    } catch (_: Throwable) {
      null
    }

    if (!prefVer.isNullOrBlank()) {
      scanned.firstOrNull { it.version == prefVer }?.let { return it.gradleHome }
    }

    val fallback = scanned.firstOrNull()
    if (fallback != null) {
      BuildPreferences.gradleInstallationDir = fallback.gradleHome.absolutePath
      try {
        IBuildSystemUtils.setActiveGradleVersion(fallback.version)
      } catch (_: Throwable) {}
      return fallback.gradleHome
    }

    // Nothing installed — clear stale preferences cleanly
    if (customDir.isNotEmpty()) {
      BuildPreferences.gradleInstallationDir = ""
    }
    if (!prefVer.isNullOrBlank()) {
      try {
        IBuildSystemUtils.setActiveGradleVersion("")
      } catch (_: Throwable) {}
    }
    return null
  }

  fun getActiveGradleVersion(): String? {
    val customDir = BuildPreferences.gradleInstallationDir.trim()
    if (customDir.isNotEmpty()) {
      val customFile = File(customDir)
      val customHome = findGradleRootInDir(customFile)
      if (isValidGradleHome(customHome)) {
        return extractGradleVersionFromName(customFile.name)
            ?: extractGradleVersionFromName(customHome!!.name)
            ?: customFile.name
      }
    }

    val scanned = scanInstalledGradleDirs()
    val prefVer = try {
      IBuildSystemUtils.getActiveGradleVersion()?.takeIf { it.isNotBlank() && it != "skip" && it != "all" }
    } catch (_: Throwable) {
      null
    }

    if (!prefVer.isNullOrBlank() && scanned.any { it.version == prefVer }) {
      return prefVer
    }

    val fallback = scanned.firstOrNull()
    if (fallback != null) {
      BuildPreferences.gradleInstallationDir = fallback.gradleHome.absolutePath
      try {
        IBuildSystemUtils.setActiveGradleVersion(fallback.version)
      } catch (_: Throwable) {}
      return fallback.version
    }

    if (customDir.isNotEmpty()) {
      BuildPreferences.gradleInstallationDir = ""
    }
    if (!prefVer.isNullOrBlank()) {
      try {
        IBuildSystemUtils.setActiveGradleVersion("")
      } catch (_: Throwable) {}
    }
    return null
  }

  fun listInstalledGradle(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val scanned = scanInstalledGradleDirs()
    if (scanned.isEmpty()) return emptyList()

    val customDir = BuildPreferences.gradleInstallationDir.trim()
    val prefVer = try {
      IBuildSystemUtils.getActiveGradleVersion()?.takeIf { it.isNotBlank() && it != "skip" && it != "all" }
    } catch (_: Throwable) {
      null
    }

    val resolvedActiveVersion =
        when {
          customDir.isNotEmpty() -> {
            val customFile = File(customDir)
            scanned.firstOrNull {
              sameCanonicalPath(it.rootToManage, customFile) || sameCanonicalPath(it.gradleHome, customFile)
            }?.version
          }
          !prefVer.isNullOrBlank() && scanned.any { it.version == prefVer } -> prefVer
          else -> null
        } ?: scanned.first().version

    return scanned.map { item ->
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(item.rootToManage) else 0L
      InstalledToolchainVersion(
          kind = ToolchainKind.GRADLE,
          version = item.version,
          installDir = item.rootToManage,
          sizeBytes = size,
          isActive = item.version == resolvedActiveVersion,
          detail = item.gradleHome.absolutePath,
      )
    }
  }

  fun resolveGradleHome(version: String): File? {
    val clean = version.trim()
    if (clean.isEmpty()) return null
    return scanInstalledGradleDirs().firstOrNull { it.version == clean }?.gradleHome
  }

  fun setActiveGradle(version: String): Boolean {
    val gradleHome = resolveGradleHome(version) ?: return false
    BuildPreferences.gradleInstallationDir = gradleHome.absolutePath
    IBuildSystemUtils.setActiveGradleVersion(version)
    updateGradleBinSymlink(gradleHome)
    return true
  }

  fun downloadGradle(
      version: String,
      cancelSignal: AtomicBoolean,
      activateOnSuccess: Boolean = true,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanVer = version.trim()
    if (!cleanVer.matches(Regex("""^\d+(\.\d+)+(-[a-zA-Z0-9.]+)?$"""))) {
      return ToolchainActionResult(false, cleanVer, message = "Invalid Gradle version format: '$cleanVer'")
    }

    val managedBase = getManagedGradleBaseDir().apply { mkdirs() }
    val targetDir = File(managedBase, cleanVer)
    val existing = findGradleRootInDir(targetDir)
    if (existing != null) {
      if (activateOnSuccess) setActiveGradle(cleanVer)
      return ToolchainActionResult(true, cleanVer, existing, "Gradle $cleanVer is already installed.")
    }

    val tmpZip = File(Environment.TMP_DIR ?: managedBase, "gradle-$cleanVer-bin-${System.currentTimeMillis()}.zip")
    val stagingDir = File(managedBase, ".tmp-$cleanVer-${System.currentTimeMillis()}")
    val url = "https://services.gradle.org/distributions/gradle-$cleanVer-bin.zip"

    return try {
      onProgress(DownloadProgress(0L, 0L, 0, "Checking Gradle $cleanVer checksum..."))
      val expectedSha256 =
          runCatching {
                ToolchainDownloadClient.fetchText("$url.sha256", cancelSignal)
                    .trim()
                    .takeIf { it.matches(Regex("^[0-9a-fA-F]{64}$")) }
              }
              .getOrNull()

      ToolchainDownloadClient.downloadToFile(
          url = url,
          destFile = tmpZip,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading Gradle $cleanVer",
          expectedSha256 = expectedSha256,
          onProgress = onProgress,
      )

      onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, "Extracting Gradle $cleanVer"))
      ToolchainDownloadClient.extractZipSafely(tmpZip, stagingDir, cancelSignal) { msg ->
        onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, msg))
      }

      val extractedRoot =
          findGradleRootInDir(stagingDir)
              ?: throw IOException("Extracted Gradle archive did not contain bin/gradle")
      val libDir = File(extractedRoot, "lib")
      val hasLauncherJar =
          libDir.isDirectory &&
              (libDir.listFiles()?.any { it.name.startsWith("gradle-launcher") && it.extension == "jar" } == true)
      if (!hasLauncherJar) {
        throw IOException("Extracted Gradle $cleanVer is incomplete (missing lib/gradle-launcher*.jar)")
      }

      val finalStage = if (extractedRoot != stagingDir) extractedRoot else stagingDir
      ToolchainDownloadClient.moveAtomically(finalStage, targetDir)

      val gradleBin = File(targetDir, "bin/gradle")
      gradleBin.setExecutable(true, false)

      // Clean any corrupt flattened wrapper directories & stale jars-9 locks before activating
      runCatching {
        com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.runPreFlightHousekeeping(projectRoot = null)
      }

      val shouldActivate = activateOnSuccess || getActiveGradleHome() == null || scanInstalledGradleDirs().size == 1
      if (shouldActivate) {
        setActiveGradle(cleanVer)
      }

      ToolchainActionResult(true, cleanVer, targetDir, "Gradle $cleanVer installed & activated.")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanVer, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install Gradle $cleanVer", t)
      ToolchainActionResult(false, cleanVer, message = "Failed to install Gradle $cleanVer: ${t.message}")
    } finally {
      tmpZip.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun downloadCustomGradle(
      versionOrUrl: String,
      cancelSignal: AtomicBoolean,
      activateOnSuccess: Boolean = true,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val clean = versionOrUrl.trim()
    if (!isHttpUrl(clean)) {
      return downloadGradle(clean, cancelSignal, activateOnSuccess, onProgress)
    }

    val managedBase = getManagedGradleBaseDir().apply { mkdirs() }
    val tmpZip = File(Environment.TMP_DIR ?: managedBase, "gradle-custom-${System.currentTimeMillis()}.zip")
    val stagingDir = File(managedBase, ".tmp-custom-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = clean,
          destFile = tmpZip,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading custom Gradle",
          onProgress = onProgress,
      )
      onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, "Extracting custom Gradle"))
      extractArchiveAuto(tmpZip, clean, stagingDir, cancelSignal) { msg ->
        onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, msg))
      }

      val extractedRoot =
          findGradleRootInDir(stagingDir)
              ?: throw IOException("Extracted Gradle archive did not contain bin/gradle")
      val libDir = File(extractedRoot, "lib")
      val launcherJar =
          libDir.listFiles()?.firstOrNull { it.name.startsWith("gradle-launcher") && it.extension == "jar" }
              ?: throw IOException("Extracted Gradle archive is incomplete (missing lib/gradle-launcher*.jar)")

      val detectedVer =
          extractGradleVersionFromName(extractedRoot.name)
              ?: Regex("""gradle-launcher-([0-9]+(?:\.[0-9]+)+(?:-[a-zA-Z0-9.]+)?)\.jar""")
                  .find(launcherJar.name)?.groupValues?.getOrNull(1)
              ?: extractGradleVersionFromName(clean.substringAfterLast('/'))
              ?: "custom-${System.currentTimeMillis()}"

      val targetDir = File(managedBase, detectedVer)
      val finalStage = if (extractedRoot != stagingDir) extractedRoot else stagingDir
      ToolchainDownloadClient.moveAtomically(finalStage, targetDir)
      File(targetDir, "bin/gradle").setExecutable(true, false)
      ToolchainDownloadClient.invalidateDirectorySizeCache(targetDir)

      runCatching {
        com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.runPreFlightHousekeeping(projectRoot = null)
      }

      val shouldActivate = activateOnSuccess || getActiveGradleHome() == null || scanInstalledGradleDirs().size == 1
      if (shouldActivate) {
        setActiveGradle(detectedVer)
      }

      ToolchainActionResult(true, detectedVer, targetDir, "Gradle $detectedVer installed & activated.")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, clean, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install custom Gradle from $clean", t)
      ToolchainActionResult(false, clean, message = "Failed to install custom Gradle: ${t.message}")
    } finally {
      tmpZip.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun deleteGradle(installed: InstalledToolchainVersion): ToolchainActionResult {
    val allowedParent =
        if (sameCanonicalPath(installed.installDir.parentFile, getManagedGradleBaseDir())) {
          getManagedGradleBaseDir()
        } else {
          getWrapperDistsDir()
        }

    val ok = ToolchainDownloadClient.deleteDirectorySafely(installed.installDir, allowedParent)
    if (!ok) {
      return ToolchainActionResult(false, installed.version, message = "Failed to delete Gradle ${installed.version}")
    }

    val remaining = scanInstalledGradleDirs()
    val customDir = BuildPreferences.gradleInstallationDir.trim()
    val customMatchesDeleted =
        customDir.isNotEmpty() &&
            (sameCanonicalPath(File(customDir), installed.installDir) || !isValidGradleHome(findGradleRootInDir(File(customDir))))

    if (installed.isActive || customMatchesDeleted) {
      val fallback = remaining.firstOrNull()
      if (fallback != null) {
        setActiveGradle(fallback.version)
      } else {
        BuildPreferences.gradleInstallationDir = ""
        IBuildSystemUtils.setActiveGradleVersion("")
        Environment.BIN_DIR?.let { cleanupBrokenSymlinks(it) }
      }
    }

    return ToolchainActionResult(true, installed.version, message = "Removed Gradle ${installed.version}")
  }

  private fun updateGradleBinSymlink(gradleHome: File) {
    val binDir = Environment.BIN_DIR ?: return
    val gradleBin = File(gradleHome, "bin/gradle")
    if (!gradleBin.exists()) return
    gradleBin.setExecutable(true, false)
    try {
      binDir.mkdirs()
      val link = File(binDir, "gradle")
      if (link.exists() || Files.isSymbolicLink(link.toPath())) {
        Files.deleteIfExists(link.toPath())
      }
      Files.createSymbolicLink(link.toPath(), gradleBin.toPath())
    } catch (_: Throwable) {
      try {
        ProcessBuilder("ln", "-sf", gradleBin.absolutePath, File(binDir, "gradle").absolutePath).start().waitFor()
      } catch (_: Throwable) {}
    }
  }

  fun findGradleRootInDir(dir: File?): File? {
    if (dir == null || !dir.exists() || !dir.isDirectory) return null
    if (File(dir, "bin/gradle").exists()) return dir
    val children = dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return null
    for (child in children) {
      if (File(child, "bin/gradle").exists()) return child
      val grandChildren = child.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: continue
      for (gc in grandChildren) {
        if (File(gc, "bin/gradle").exists()) return gc
      }
    }
    return null
  }

  fun extractGradleVersionFromName(name: String): String? {
    val match = Regex("""gradle-([0-9]+(?:\.[0-9]+)+(?:-[a-zA-Z0-9.]+)?)(?:-(?:bin|all))?""").find(name)
    if (match != null) return match.groupValues[1]
    return if (name.matches(Regex("""^\d+(\.\d+)+.*"""))) name else null
  }

  // ---------------------------------------------------------------------------
  // 2. JDK INSTALLATIONS (MULTI-VERSION)
  // ---------------------------------------------------------------------------

  private fun isValidJdkDir(dir: File?): Boolean {
    if (dir == null || !dir.exists() || !dir.isDirectory) return false
    val javaBin = File(dir, "bin/java")
    return javaBin.exists() && javaBin.isFile
  }

  /**
   * Pure disk scanner for installed JDKs. Never calls getActiveJdkHome() or listInstalledJdks().
   * Prefers real non-symlink directories, skips broken symlinks, and deduplicates by normalized
   * canonical path (/data/user/0 -> /data/data) so symlinked aliases (java-17-openjdk <-> openjdk-17)
   * never appear as duplicate entries.
   */
  private fun scanInstalledJdkDirs(): List<Pair<File, String>> {
    val jvmBase = getJvmBaseDir()
    if (!jvmBase.isDirectory) return emptyList()

    val entries = jvmBase.listFiles()?.filter { !it.name.startsWith(".") } ?: return emptyList()
    val orderedCandidates = entries.filter { !isSymlink(it) } + entries.filter { isSymlink(it) }

    val seenCanonical = mutableSetOf<String>()
    val found = mutableListOf<Pair<File, String>>()

    for (dir in orderedCandidates) {
      if (!isValidJdkDir(dir)) continue
      val dedupKey = canonicalDedupKey(dir)
      if (!seenCanonical.add(dedupKey)) continue

      val resolvedDir = try {
        dir.canonicalFile
      } catch (_: Throwable) {
        dir
      }
      val version = parseJdkReleaseVersion(resolvedDir)
          ?: extractJdkMajorFromDirName(resolvedDir.name)
          ?: extractJdkMajorFromDirName(dir.name)
          ?: resolvedDir.name
      found.add(resolvedDir to version)
    }

    return found.sortedWith { a, b -> ToolchainFormatters.compareVersions(b.second, a.second) }
  }

  fun listInstalledJdks(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val scanned = scanInstalledJdkDirs()
    if (scanned.isEmpty()) return emptyList()

    // Resolve active JDK once against the already-scanned list (zero recursion)
    val prefHome = BuildPreferences.javaHome.trim()
    val prefFile = if (prefHome.isNotEmpty()) File(prefHome) else null
    val envHome = Environment.JAVA_HOME

    val activeHome =
        when {
          isValidJdkDir(prefFile) -> prefFile
          isValidJdkDir(envHome) -> envHome
          else -> scanned.first().first
        }

    return scanned.map { (dir, fullVersion) ->
      val isActive = sameCanonicalPath(dir, activeHome)
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(dir) else 0L
      val major = extractMajorJavaVersion(fullVersion)
      InstalledToolchainVersion(
          kind = ToolchainKind.JDK,
          version = fullVersion,
          installDir = dir,
          sizeBytes = size,
          isActive = isActive,
          detail = "JDK $major · ${dir.name}",
      )
    }
  }

  fun getActiveJdkHome(): File? {
    val prefHome = BuildPreferences.javaHome.trim()
    if (prefHome.isNotEmpty()) {
      val f = File(prefHome)
      if (isValidJdkDir(f)) return f
    }

    val envHome = Environment.JAVA_HOME
    if (isValidJdkDir(envHome)) {
      return envHome
    }

    // Pure disk fallback — NEVER calls listInstalledJdks()
    val fallback = scanInstalledJdkDirs().firstOrNull()?.first
    if (fallback != null) {
      BuildPreferences.javaHome = fallback.absolutePath
      Environment.updateJavaHome(fallback)
      return fallback
    }

    if (prefHome.isNotEmpty()) {
      BuildPreferences.javaHome = ""
    }
    return null
  }

  fun resolveJdkForMajorVersion(major: Int): File? {
    val scanned = scanInstalledJdkDirs()
    return scanned.firstOrNull { extractMajorJavaVersion(it.second).toIntOrNull() == major }?.first
  }

  fun setActiveJdk(jdkDir: File): Boolean {
    if (!isValidJdkDir(jdkDir)) return false
    val canonicalDir = try {
      jdkDir.canonicalFile
    } catch (_: Throwable) {
      jdkDir
    }
    val ver = parseJdkReleaseVersion(canonicalDir) ?: extractJdkMajorFromDirName(canonicalDir.name) ?: "17"
    val major = extractMajorJavaVersion(ver)

    BuildPreferences.javaHome = canonicalDir.absolutePath
    IBuildSystemUtils.setActiveJdkVersion(major)
    Environment.updateJavaHome(canonicalDir)

    // Update $PREFIX/bin/java, javac and ide-environment.properties
    val binDir = Environment.BIN_DIR
    if (binDir != null) {
      binDir.mkdirs()
      listOf("java", "javac", "keytool", "jar").forEach { tool ->
        val src = File(canonicalDir, "bin/$tool")
        if (src.exists()) {
          src.setExecutable(true, false)
          val dst = File(binDir, tool)
          try {
            if (dst.exists() || Files.isSymbolicLink(dst.toPath())) {
              Files.deleteIfExists(dst.toPath())
            }
            Files.createSymbolicLink(dst.toPath(), src.toPath())
          } catch (_: Throwable) {
            try {
              ProcessBuilder("ln", "-sf", src.absolutePath, dst.absolutePath).start().waitFor()
            } catch (_: Throwable) {}
          }
        }
      }
    }

    try {
      val etcDir = File(Environment.PREFIX, "etc").apply { mkdirs() }
      File(etcDir, "ide-environment.properties").writeText("JAVA_HOME=${canonicalDir.absolutePath}\n")
    } catch (_: Throwable) {}

    try {
      IJdkDistributionProvider.getInstance().loadDistributions()
    } catch (_: Throwable) {}

    return true
  }

  fun deleteJdk(installed: InstalledToolchainVersion): ToolchainActionResult {
    val jvmBase = getJvmBaseDir()
    val deletedKey = canonicalDedupKey(installed.installDir)

    val ok =
        try {
          val major =
              extractJdkMajorFromDirName(installed.installDir.name)
                  ?: extractMajorJavaVersion(installed.version)
          val dpkgBin = File(Environment.BIN_DIR, "dpkg")
          val aptBin = File(Environment.BIN_DIR, "apt-get")
          if (major.isNotBlank() && dpkgBin.exists()) {
            clearAptLocks()
            val pkgsToPurge =
                listOf(
                    "openjdk-$major-x",
                    "openjdk-$major-jdk",
                    "openjdk-$major",
                    "java-$major-openjdk",
                )
            for (pkg in pkgsToPurge) {
              runPrefixCommand(
                  listOf(dpkgBin.absolutePath, "--remove", "--force-depends", pkg),
                  timeoutSeconds = 25L,
              )
              runPrefixCommand(
                  listOf(dpkgBin.absolutePath, "--purge", "--force-all", pkg),
                  timeoutSeconds = 25L,
              )
            }
            if (aptBin.exists()) {
              runPrefixCommand(
                  listOf(aptBin.absolutePath, "purge", "-y", "openjdk-$major-x", "openjdk-$major"),
                  timeoutSeconds = 40L,
              )
            }
          }
          if (!installed.installDir.exists() ||
              ToolchainDownloadClient.deleteDirectorySafely(installed.installDir, jvmBase)) {
            true
          } else {
            false
          }
        } catch (t: Throwable) {
          log.warn("JDK delete encountered error: {}", t.message)
          false
        }

    if (!ok) {
      return ToolchainActionResult(false, installed.version, message = "Failed to delete JDK ${installed.version}")
    }

    // Remove dangling symlinks and any sibling alias symlinks pointing to the deleted canonical target
    cleanupSymlinksTargetingOrBroken(jvmBase, deletedKey)
    Environment.PREFIX?.let { prefix ->
      cleanupSymlinksTargetingOrBroken(File(prefix, "opt"), deletedKey)
      cleanupBrokenSymlinks(File(prefix, "bin"))
    }
    File(Environment.BIN_DIR, "dpkg").takeIf { it.exists() }?.let { dpkg ->
      runPrefixCommand(dpkgConfigureCmd(dpkg), timeoutSeconds = 45L)
    }

    val remaining = scanInstalledJdkDirs()
    val currentPref = BuildPreferences.javaHome.trim()
    val prefMatchesDeleted =
        currentPref.isNotEmpty() &&
            (canonicalDedupKey(File(currentPref)) == deletedKey || !isValidJdkDir(File(currentPref)))

    if (installed.isActive || prefMatchesDeleted) {
      val fallback = remaining.firstOrNull()
      if (fallback != null) {
        setActiveJdk(fallback.first)
      } else {
        BuildPreferences.javaHome = ""
        IBuildSystemUtils.setActiveJdkVersion("")
        try {
          val props = File(Environment.PREFIX, "etc/ide-environment.properties")
          if (props.exists()) props.delete()
        } catch (_: Throwable) {}
      }
    }

    try {
      IJdkDistributionProvider.getInstance().loadDistributions()
    } catch (_: Throwable) {}

    return ToolchainActionResult(true, installed.version, message = "Removed JDK ${installed.version}")
  }

  private val dpkgForceOptions =
      listOf("-o", "Dpkg::Options::=--force-overwrite", "-o", "Dpkg::Options::=--force-confold")

  private fun aptFixBrokenCmd(aptGet: File): List<String> =
      listOf(aptGet.absolutePath, "--fix-broken", "install", "-y") + dpkgForceOptions

  private fun aptInstallCmd(aptGet: File, pkg: String, reinstall: Boolean = false): List<String> =
      buildList {
        add(aptGet.absolutePath)
        add("install")
        add("-y")
        if (reinstall) add("--reinstall")
        addAll(dpkgForceOptions)
        add(pkg)
      }

  private fun dpkgConfigureCmd(dpkg: File): List<String> =
      listOf(dpkg.absolutePath, "--configure", "-a", "--force-overwrite", "--force-confold")

  private fun isRecoverableAptError(output: String): Boolean {
    val lower = output.lowercase()
    return lower.contains("unmet dependencies") ||
        lower.contains("trying to overwrite") ||
        lower.contains("dpkg was interrupted") ||
        lower.contains("not configured yet") ||
        lower.contains("returned an error code") ||
        lower.contains("could not get lock") ||
        lower.contains("broken pipe") ||
        lower.contains("lzma write error") ||
        lower.contains("error processing archive") ||
        lower.contains("is not a debian format archive") ||
        lower.contains("corrupt")
  }

  private fun hasOverwriteConflict(output: String): Boolean {
    val lower = output.lowercase()
    return lower.contains("trying to overwrite") || lower.contains("error processing archive")
  }

  private fun hasCorruptArchiveError(output: String): Boolean {
    val lower = output.lowercase()
    return lower.contains("lzma write error") ||
        lower.contains("broken pipe") ||
        lower.contains("is not a debian format archive") ||
        lower.contains("corrupt")
  }

  /**
   * Shared in-app APT package installer with automatic self-healing + `--force-overwrite` retry.
   */
  private fun installAptPackageWithSelfHeal(
      pkg: String,
      displayLabel: String,
      cancelSignal: AtomicBoolean,
      reinstallFirst: Boolean = true,
      onProgress: (DownloadProgress) -> Unit,
  ): Pair<Boolean, CapturedCmdResult> {
    val binDir = Environment.BIN_DIR
    val aptGet = File(binDir, "apt-get")
    clearAptLocks()
    clearPartialAptDownloads()

    if (cancelSignal.get()) throw CancellationException("Cancelled")
    onProgress(DownloadProgress(15L, 100L, 15, "Updating package repositories"))
    val updateRes =
        runPrefixCommandCaptured(
            listOf(aptGet.absolutePath, "update", "-y"),
            timeoutSeconds = 120L,
            cancelSignal = cancelSignal,
        )
    if (cancelSignal.get()) throw CancellationException("Cancelled")

    onProgress(DownloadProgress(35L, 100L, 35, "Installing $displayLabel via APT"))
    var installPct = 40
    val installRes =
        runPrefixCommandCaptured(
            aptInstallCmd(aptGet, pkg, reinstall = reinstallFirst),
            timeoutSeconds = 600L,
            cancelSignal = cancelSignal,
        ) { line ->
          val trimmed = line.trim()
          if (trimmed.isNotEmpty()) {
            installPct =
                when {
                  trimmed.contains("Get:", ignoreCase = true) -> (installPct + 3).coerceAtMost(65)
                  trimmed.contains("Unpacking", ignoreCase = true) -> 72
                  trimmed.contains("Setting up", ignoreCase = true) -> 85
                  else -> installPct
                }
            onProgress(DownloadProgress(installPct.toLong(), 100L, installPct, trimmed.take(72)))
          }
        }

    if (cancelSignal.get()) throw CancellationException("Cancelled")

    if (installRes.exitCode == 0) {
      return true to installRes
    }

    if (!isRecoverableAptError(installRes.output) && updateRes.exitCode != 0) {
      return false to installRes
    }

    // Zero-touch automatic self-heal + retry cycle on any recoverable APT/DPKG error
    onProgress(
        DownloadProgress(
            80L,
            100L,
            80,
            "Package conflict detected — auto-repairing APT/DPKG...",
        )
    )
    repairPackageDatabaseDetailed(cancelSignal = cancelSignal) { line ->
      val trimmed = line.trim()
      if (trimmed.isNotEmpty()) {
        onProgress(DownloadProgress(84L, 100L, 84, trimmed.take(72)))
      }
    }
    if (cancelSignal.get()) throw CancellationException("Cancelled")

    onProgress(DownloadProgress(88L, 100L, 88, "Retrying $displayLabel installation..."))
    val retryRes =
        runPrefixCommandCaptured(
            aptInstallCmd(aptGet, pkg, reinstall = false),
            timeoutSeconds = 600L,
            cancelSignal = cancelSignal,
        ) { line ->
          val trimmed = line.trim()
          if (trimmed.isNotEmpty()) {
            onProgress(DownloadProgress(90L, 100L, 90, trimmed.take(72)))
          }
        }
    return (retryRes.exitCode == 0) to retryRes
  }

  /**
   * Installs an OpenJDK major version (`17`, `21`, etc.) in-app via APT with automatic
   * DPKG/APT self-healing (`--force-overwrite`) and strict post-install `bin/java -version` verification.
   */
  fun installJdk(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val major = extractMajorJavaVersion(version).trim().ifEmpty { "17" }
    val prefix = Environment.PREFIX
    val binDir = Environment.BIN_DIR
    if (prefix == null || !prefix.isDirectory || binDir == null || !binDir.isDirectory) {
      return ToolchainActionResult(
          false,
          major,
          message = "Terminal prefix is not initialized yet. Open Terminal once or run Setup.",
      )
    }

    val aptGet = File(binDir, "apt-get")
    val dpkg = File(binDir, "dpkg")
    if (!aptGet.exists() || !dpkg.exists()) {
      return ToolchainActionResult(
          false,
          major,
          message = "APT/DPKG binaries are missing in ${binDir.absolutePath}.",
      )
    }

    return try {
      val (aptOk, finalInstallRes) =
          installAptPackageWithSelfHeal(
              pkg = "openjdk-$major",
              displayLabel = "JDK $major",
              cancelSignal = cancelSignal,
              reinstallFirst = true,
              onProgress = onProgress,
          )

      if (cancelSignal.get()) throw CancellationException("Cancelled")

      onProgress(DownloadProgress(94L, 100L, 94, "Verifying JDK $major binaries"))
      val majorInt = major.toIntOrNull()
      val jdkDir =
          (if (majorInt != null) resolveJdkForMajorVersion(majorInt) else null)
              ?: scanInstalledJdkDirs().firstOrNull {
                extractMajorJavaVersion(it.second) == major || it.first.name.contains(major)
              }?.first

      val javaBin = jdkDir?.let { File(it, "bin/java") }
      if (jdkDir == null || javaBin == null || !javaBin.isFile) {
        val exactErr =
            extractAptErrorLine(finalInstallRes.output)
                ?: "openjdk-$major installed with exit=${finalInstallRes.exitCode}, but bin/java was not found."
        return ToolchainActionResult(false, major, message = exactErr)
      }

      javaBin.setExecutable(true, false)
      val verCheck =
          runPrefixCommandCaptured(
              listOf(javaBin.absolutePath, "-version"),
              timeoutSeconds = 20L,
              cancelSignal = cancelSignal,
          )
      if (verCheck.exitCode != 0) {
        val exactErr =
            extractAptErrorLine(verCheck.output)
                ?: extractAptErrorLine(finalInstallRes.output)
                ?: "JDK $major bin/java failed verification (exit ${verCheck.exitCode})."
        return ToolchainActionResult(false, major, message = exactErr)
      }

      if (!aptOk) {
        log.warn("openjdk-{} APT exited non-zero but bin/java -version verified successfully", major)
      }

      setActiveJdk(jdkDir)
      val resolvedVer = parseJdkReleaseVersion(jdkDir) ?: major
      onProgress(DownloadProgress(100L, 100L, 100, "Verified JDK $resolvedVer"))
      ToolchainActionResult(
          success = true,
          version = resolvedVer,
          installDir = jdkDir,
          message = "JDK $major installed & verified (${jdkDir.name}).",
      )
    } catch (c: CancellationException) {
      ToolchainActionResult(false, major, message = "JDK $major installation cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install JDK $major", t)
      ToolchainActionResult(false, major, message = "Failed to install JDK $major: ${t.message}")
    }
  }

  /**
   * Installs a custom OpenJDK version (e.g. `17`, `21`, `11`, `25` via APT) OR downloads,
   * validates (`bin/java -version`), extracts, and activates a custom JDK archive from a direct URL.
   */
  fun installCustomJdk(
      versionOrUrl: String,
      customName: String? = null,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanInput = versionOrUrl.trim()
    if (cleanInput.isEmpty()) {
      return ToolchainActionResult(false, "", message = "Enter a JDK version or archive URL.")
    }

    if (!isHttpUrl(cleanInput)) {
      val cleanedVer = cleanInput.removePrefix("openjdk-").removePrefix("java-").trim()
      val major = extractMajorJavaVersion(cleanedVer)
      if (!major.matches(Regex("""^\d+$"""))) {
        return ToolchainActionResult(
            false,
            cleanInput,
            message = "Invalid JDK version '$cleanInput'. Enter a major version (e.g. 17, 21) or an https:// archive URL.",
        )
      }
      return installJdk(major, cancelSignal, onProgress)
    }

    val jvmBase = getJvmBaseDir().apply { mkdirs() }
    val ext = guessArchiveExtension(cleanInput)
    val tmpArchive = File(Environment.TMP_DIR ?: jvmBase, "custom-jdk-${System.currentTimeMillis()}$ext")
    val stagingDir = File(jvmBase, ".tmp-jdk-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = cleanInput,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading custom JDK",
          onProgress = onProgress,
      )

      if (cancelSignal.get()) throw CancellationException("Download cancelled")
      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting custom JDK"))
      extractArchiveAuto(tmpArchive, cleanInput, stagingDir, cancelSignal) { msg ->
        onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, msg))
      }

      if (cancelSignal.get()) throw CancellationException("Extraction cancelled")
      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Validating custom JDK"))
      val extractedRoot =
          findJdkRootInDir(stagingDir)
              ?: throw IOException("Extracted archive does not contain a valid JDK (missing bin/java)")

      ToolchainDownloadClient.markBinariesExecutable(extractedRoot)
      val javaBin = File(extractedRoot, "bin/java")
      javaBin.setExecutable(true, false)
      File(extractedRoot, "bin/javac").takeIf { it.exists() }?.setExecutable(true, false)

      val verCheck =
          runPrefixCommandCaptured(
              listOf(javaBin.absolutePath, "-version"),
              timeoutSeconds = 20L,
              cancelSignal = cancelSignal,
          )
      if (verCheck.exitCode != 0) {
        val detail = verCheck.output.trim().take(240).ifEmpty { "exit ${verCheck.exitCode}" }
        throw IOException("Custom JDK failed `bin/java -version` check ($detail). Ensure the archive targets Android ARM64/Bionic.")
      }

      val parsedVer =
          parseJdkReleaseVersion(extractedRoot)
              ?: Regex("""version\s+"([^"]+)"""").find(verCheck.output)?.groupValues?.getOrNull(1)
      val major = parsedVer?.let { extractMajorJavaVersion(it) }?.takeIf { it.isNotBlank() } ?: "custom"

      val desiredName =
          customName?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeFolderName)
              ?: extractedRoot.takeIf { it != stagingDir }?.name?.let(::sanitizeFolderName)
              ?: "java-$major-custom"
      val targetDir = resolveUniqueTargetDir(jvmBase, desiredName)

      val finalStage = if (extractedRoot != stagingDir) extractedRoot else stagingDir
      ToolchainDownloadClient.moveAtomically(finalStage, targetDir)
      ToolchainDownloadClient.invalidateDirectorySizeCache(targetDir)

      if (!setActiveJdk(targetDir)) {
        throw IOException("Custom JDK extracted to ${targetDir.name}, but activation failed.")
      }

      val displayVer = parsedVer ?: targetDir.name
      onProgress(DownloadProgress(100L, 100L, 100, "Activated JDK $displayVer"))
      ToolchainActionResult(
          success = true,
          version = displayVer,
          installDir = targetDir,
          message = "Custom JDK $displayVer installed in ${targetDir.name} & activated.",
      )
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanInput, message = "Custom JDK download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install custom JDK from {}", cleanInput, t)
      ToolchainActionResult(false, cleanInput, message = "Failed to install custom JDK: ${t.message}")
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  /**
   * Installs Git in-app via APT with automatic DPKG/APT self-healing (`--force-overwrite`)
   * and strict `git --version` verification.
   */
  fun installGit(
      cancelSignal: AtomicBoolean = AtomicBoolean(false),
      onProgress: (DownloadProgress) -> Unit = {},
  ): ToolchainActionResult {
    return installTerminalUtilityViaApt(
        pkg = "git",
        displayName = "Git",
        binaryName = "git",
        versionArgs = listOf("--version"),
        cancelSignal = cancelSignal,
        onProgress = onProgress,
    )
  }

  /**
   * Installs OpenSSH in-app via APT with automatic DPKG/APT self-healing (`--force-overwrite`)
   * and strict `ssh -V` verification.
   */
  fun installOpenSsh(
      cancelSignal: AtomicBoolean = AtomicBoolean(false),
      onProgress: (DownloadProgress) -> Unit = {},
  ): ToolchainActionResult {
    return installTerminalUtilityViaApt(
        pkg = "openssh",
        displayName = "OpenSSH",
        binaryName = "ssh",
        versionArgs = listOf("-V"),
        cancelSignal = cancelSignal,
        onProgress = onProgress,
    )
  }

  fun installAptUtility(
      pkg: String,
      displayName: String,
      binaryName: String,
      versionArgs: List<String> = listOf("--version"),
      cancelSignal: AtomicBoolean = AtomicBoolean(false),
      onProgress: (DownloadProgress) -> Unit = {},
  ): ToolchainActionResult {
    return installTerminalUtilityViaApt(
        pkg = pkg,
        displayName = displayName,
        binaryName = binaryName,
        versionArgs = versionArgs,
        cancelSignal = cancelSignal,
        onProgress = onProgress,
    )
  }

  private fun installTerminalUtilityViaApt(
      pkg: String,
      displayName: String,
      binaryName: String,
      versionArgs: List<String>,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val prefix = Environment.PREFIX
    val binDir = Environment.BIN_DIR
    if (prefix == null || !prefix.isDirectory || binDir == null || !binDir.isDirectory) {
      return ToolchainActionResult(
          false,
          displayName,
          message = "Terminal prefix is not initialized yet. Open Terminal once or run Setup.",
      )
    }
    val aptGet = File(binDir, "apt-get")
    val dpkg = File(binDir, "dpkg")
    if (!aptGet.exists() || !dpkg.exists()) {
      return ToolchainActionResult(
          false,
          displayName,
          message = "APT/DPKG binaries are missing in ${binDir.absolutePath}.",
      )
    }

    return try {
      val (aptOk, finalRes) =
          installAptPackageWithSelfHeal(
              pkg = pkg,
              displayLabel = displayName,
              cancelSignal = cancelSignal,
              reinstallFirst = true,
              onProgress = onProgress,
          )
      if (cancelSignal.get()) throw CancellationException("Cancelled")

      onProgress(DownloadProgress(95L, 100L, 95, "Verifying $displayName binary"))
      val bin = File(binDir, binaryName)
      if (!bin.isFile) {
        val err =
            extractAptErrorLine(finalRes.output)
                ?: "$displayName install finished (exit=${finalRes.exitCode}), but ${bin.absolutePath} was not found."
        return ToolchainActionResult(false, displayName, message = err)
      }
      bin.setExecutable(true, false)
      val verRes =
          runPrefixCommandCaptured(
              listOf(bin.absolutePath) + versionArgs,
              timeoutSeconds = 20L,
              cancelSignal = cancelSignal,
          )
      if (verRes.exitCode != 0 && !aptOk) {
        val err =
            extractAptErrorLine(verRes.output)
                ?: extractAptErrorLine(finalRes.output)
                ?: "$displayName binary verification failed (exit ${verRes.exitCode})."
        return ToolchainActionResult(false, displayName, message = err)
      }
      val verLine = verRes.output.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
      onProgress(DownloadProgress(100L, 100L, 100, "$displayName ready"))
      ToolchainActionResult(
          success = true,
          version = verLine.ifEmpty { displayName },
          installDir = binDir,
          message = if (verLine.isNotEmpty()) "$displayName ready ($verLine)" else "$displayName installed & verified.",
      )
    } catch (c: CancellationException) {
      ToolchainActionResult(false, displayName, message = "$displayName installation cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install {}", displayName, t)
      ToolchainActionResult(false, displayName, message = "Failed to install $displayName: ${t.message}")
    }
  }

  /**
   * Public helper to repair broken APT/DPKG package states in-app (locks, partial downloads,
   * overwrite conflicts such as `ndk-sysroot` vs `openssl`, corrupt archives, and orphan stubs).
   */
  fun repairPackageDatabase(
      cancelSignal: AtomicBoolean? = null,
      onProgress: ((String) -> Unit)? = null,
  ): ToolchainActionResult {
    val (ok, summary, fullLog) = repairPackageDatabaseDetailed(cancelSignal, onProgress)
    val msg = if (ok) summary else "$summary\n\n$fullLog".trim()
    return ToolchainActionResult(success = ok, version = "apt", message = msg)
  }

  fun repairPackageDatabaseDetailed(
      cancelSignal: AtomicBoolean? = null,
      onProgress: ((String) -> Unit)? = null,
  ): Triple<Boolean, String, String> {
    val prefix = Environment.PREFIX
    val binDir = Environment.BIN_DIR
    if (prefix == null || !prefix.isDirectory || binDir == null || !binDir.isDirectory) {
      return Triple(false, "PREFIX is not initialized", "PREFIX or BIN_DIR is missing.")
    }

    val dpkg = File(binDir, "dpkg")
    val dpkgQuery = File(binDir, "dpkg-query")
    val aptGet = File(binDir, "apt-get")
    if (!dpkg.exists() || !aptGet.exists()) {
      return Triple(false, "dpkg/apt-get missing", "Could not find dpkg or apt-get in ${binDir.absolutePath}")
    }

    val logBuf = StringBuilder()
    fun emit(msg: String) {
      logBuf.appendLine(msg)
      onProgress?.invoke(msg)
    }

    // Step A: Stale Locks & Partial Downloads
    emit("1/5 Clearing stale dpkg/apt locks & partial downloads...")
    clearAptLocks()
    clearPartialAptDownloads()

    // Step B: Unblock Overwrite Conflicts First
    emit("2/5 Auditing & unblocking overwrite conflicts (--force-overwrite)...")
    val auditRes =
        runPrefixCommandCaptured(
            listOf(dpkg.absolutePath, "--audit"),
            timeoutSeconds = 30L,
            cancelSignal = cancelSignal,
        )
    if (auditRes.output.isNotBlank()) logBuf.appendLine(auditRes.output.trim().takeLast(600))

    val fix1 =
        runPrefixCommandCaptured(
            aptFixBrokenCmd(aptGet),
            timeoutSeconds = 240L,
            cancelSignal = cancelSignal,
        )
    if (fix1.output.isNotBlank()) logBuf.appendLine(fix1.output.trim().takeLast(1200))

    var combinedOutput = "${auditRes.output}\n${fix1.output}"
    if (fix1.exitCode != 0 && hasOverwriteConflict(combinedOutput)) {
      emit("Detected file-overwrite conflict — forcing cached .deb unpack...")
      unblockOverwriteConflicts(dpkg, prefix, combinedOutput, cancelSignal, ::emit)
      val fixAfterOverwrite =
          runPrefixCommandCaptured(
              aptFixBrokenCmd(aptGet),
              timeoutSeconds = 240L,
              cancelSignal = cancelSignal,
          )
      if (fixAfterOverwrite.output.isNotBlank()) {
        logBuf.appendLine(fixAfterOverwrite.output.trim().takeLast(1000))
      }
      combinedOutput += "\n${fixAfterOverwrite.output}"
    }

    // Step C: Corrupt Archive / Broken Pipe Fallback
    if (hasCorruptArchiveError(combinedOutput)) {
      emit("3/5 Corrupt archive detected — cleaning cache, refreshing & retrying...")
      runPrefixCommand(listOf(aptGet.absolutePath, "clean"), 30L)
      clearPartialAptDownloads()
      runPrefixCommandCaptured(
          listOf(aptGet.absolutePath, "update", "-y"),
          timeoutSeconds = 120L,
          cancelSignal = cancelSignal,
      )
      val fixClean =
          runPrefixCommandCaptured(
              aptFixBrokenCmd(aptGet),
              timeoutSeconds = 240L,
              cancelSignal = cancelSignal,
          )
      if (fixClean.output.isNotBlank()) logBuf.appendLine(fixClean.output.trim().takeLast(1000))
      if (fixClean.exitCode != 0 && hasOverwriteConflict(fixClean.output)) {
        unblockOverwriteConflicts(dpkg, prefix, fixClean.output, cancelSignal, ::emit)
      }
      combinedOutput += "\n${fixClean.output}"
    } else {
      emit("3/5 Configuring pending packages (--force-overwrite --force-confold)...")
      val confRes =
          runPrefixCommandCaptured(
              dpkgConfigureCmd(dpkg),
              timeoutSeconds = 90L,
              cancelSignal = cancelSignal,
          )
      if (confRes.output.isNotBlank()) logBuf.appendLine(confRes.output.trim().takeLast(800))
    }

    // Step D: Orphan / Unrecoverable Broken Stubs & Residual Dependency Recovery
    emit("4/5 Cleaning orphan JDK stubs & verifying broken dependencies...")
    if (dpkgQuery.exists()) {
      val queryRes =
          runPrefixCommandCaptured(
              listOf(dpkgQuery.absolutePath, "-W", "-f=\${Package}\t\${Status}\n"),
              timeoutSeconds = 25L,
              cancelSignal = cancelSignal,
          )
      val installedSet = mutableSetOf<String>()
      val brokenPkgs = mutableListOf<String>()
      val allRows = mutableListOf<Pair<String, String>>()
      for (line in queryRes.output.lineSequence()) {
        val parts = line.split('\t')
        if (parts.size < 2) continue
        val pkg = parts[0].trim()
        val status = parts[1].trim()
        allRows.add(pkg to status)
        if (status == "install ok installed") {
          installedSet.add(pkg)
        } else if (status.contains("half-installed") ||
            status.contains("half-configured") ||
            status.contains("reinstreq") ||
            status.contains("unpacked") ||
            status.contains("deinstall ok config-files")) {
          brokenPkgs.add(pkg)
        }
      }

      val orphanStubs =
          allRows.mapNotNull { (pkg, _) ->
            val m = Regex("""^openjdk-(\d+)-x$""").matchEntire(pkg)
            if (m != null) {
              val major = m.groupValues[1]
              val baseOk = installedSet.contains("openjdk-$major") &&
                  resolveJdkForMajorVersion(major.toIntOrNull() ?: -1) != null
              if (!baseOk) pkg else null
            } else {
              null
            }
          }

      for (stub in (orphanStubs + brokenPkgs.filter { it.startsWith("openjdk-") }).distinct()) {
        emit("Purging broken JDK stub: $stub")
        runPrefixCommand(listOf(dpkg.absolutePath, "--remove", "--force-depends", stub), 25L)
        runPrefixCommand(listOf(dpkg.absolutePath, "--purge", "--force-all", stub), 25L)
      }
    }

    val midCheck =
        runPrefixCommandCaptured(
            listOf(aptGet.absolutePath, "check"),
            timeoutSeconds = 45L,
            cancelSignal = cancelSignal,
        )
    if (midCheck.exitCode != 0) {
      if (midCheck.output.contains("ndk-sysroot", ignoreCase = true) ||
          midCheck.output.contains("clang", ignoreCase = true) ||
          combinedOutput.contains("ndk-sysroot", ignoreCase = true)) {
        emit("Repairing clang / ndk-sysroot dependency (--force-overwrite)...")
        runPrefixCommand(listOf(aptGet.absolutePath, "update", "-y"), 90L)
        val ndkSys =
            runPrefixCommandCaptured(
                aptInstallCmd(aptGet, "ndk-sysroot"),
                timeoutSeconds = 120L,
                cancelSignal = cancelSignal,
            )
        if (ndkSys.exitCode != 0 && hasOverwriteConflict(ndkSys.output)) {
          unblockOverwriteConflicts(dpkg, prefix, "${ndkSys.output}\nndk-sysroot", cancelSignal, ::emit)
        } else if (ndkSys.exitCode != 0) {
          runPrefixCommand(listOf(dpkg.absolutePath, "--remove", "--force-depends", "clang"), 25L)
          runPrefixCommand(listOf(dpkg.absolutePath, "--purge", "--force-all", "clang"), 25L)
        }
      }
      val fixFinal =
          runPrefixCommandCaptured(
              aptFixBrokenCmd(aptGet),
              timeoutSeconds = 240L,
              cancelSignal = cancelSignal,
          )
      if (fixFinal.output.isNotBlank()) logBuf.appendLine(fixFinal.output.trim().takeLast(1000))
      if (fixFinal.exitCode != 0 && hasOverwriteConflict(fixFinal.output)) {
        unblockOverwriteConflicts(dpkg, prefix, fixFinal.output, cancelSignal, ::emit)
        runPrefixCommandCaptured(aptFixBrokenCmd(aptGet), 240L, cancelSignal)
      }
    }

    runPrefixCommand(dpkgConfigureCmd(dpkg), 60L)

    // Step E: Verify Clean DB
    emit("5/5 Verifying package database integrity (apt-get check)...")
    val checkRes =
        runPrefixCommandCaptured(
            listOf(aptGet.absolutePath, "check"),
            timeoutSeconds = 45L,
            cancelSignal = cancelSignal,
        )
    if (checkRes.output.isNotBlank()) logBuf.appendLine(checkRes.output.trim().takeLast(800))

    return if (checkRes.exitCode == 0) {
      Triple(true, "APT/DPKG package database is healthy (0 broken dependencies).", logBuf.toString())
    } else {
      val exactErr = extractAptErrorLine(checkRes.output) ?: extractAptErrorLine(fix1.output) ?: "apt-get check failed (exit ${checkRes.exitCode})"
      Triple(false, exactErr, logBuf.toString())
    }
  }

  private fun unblockOverwriteConflicts(
      dpkg: File,
      prefix: File,
      errorOutput: String,
      cancelSignal: AtomicBoolean?,
      emit: (String) -> Unit,
  ) {
    val archiveDirs =
        listOfNotNull(
            File(prefix, "var/cache/apt/archives"),
            File("/data/data/com.tom.rv2ide/cache/apt/archives"),
            prefix.parentFile?.let { File(it, "cache/apt/archives") },
        ).distinctBy { it.absolutePath }

    val debTargets = LinkedHashSet<File>()
    Regex("""(/[^\s:'")]+\.deb)""").findAll(errorOutput).forEach { m ->
      val f = File(m.groupValues[1])
      if (f.isFile) debTargets.add(f)
    }

    if (errorOutput.contains("ndk-sysroot", ignoreCase = true)) {
      for (dir in archiveDirs) {
        if (!dir.isDirectory) continue
        dir.listFiles { f -> f.isFile && f.name.startsWith("ndk-sysroot") && f.name.endsWith(".deb") }
            ?.forEach { debTargets.add(it) }
      }
    }

    for (deb in debTargets) {
      emit("Force-installing conflicting archive: ${deb.name}")
      val res =
          runPrefixCommandCaptured(
              listOf(dpkg.absolutePath, "--force-overwrite", "--force-confold", "-i", deb.absolutePath),
              timeoutSeconds = 120L,
              cancelSignal = cancelSignal,
          )
      if (res.output.isNotBlank()) emit(res.output.trim().takeLast(400))
    }
    runPrefixCommandCaptured(dpkgConfigureCmd(dpkg), timeoutSeconds = 90L, cancelSignal = cancelSignal)
  }

  private fun isAptOrDpkgProcessActive(): Boolean {
    return try {
      val procDir = File("/proc")
      if (!procDir.isDirectory) return false
      val myPid = android.os.Process.myPid().toString()
      val pidDirs = procDir.listFiles { f -> f.isDirectory && f.name.all { ch -> ch.isDigit() } } ?: return false
      pidDirs.any { dir ->
        if (dir.name == myPid) return@any false
        try {
          val cmdlineFile = File(dir, "cmdline")
          if (!cmdlineFile.canRead()) return@any false
          val raw = cmdlineFile.readText().replace('\u0000', ' ').trim()
          val exe = raw.substringBefore(' ').substringAfterLast('/')
          exe == "dpkg" || exe == "apt-get" || exe == "apt"
        } catch (_: Throwable) {
          false
        }
      }
    } catch (_: Throwable) {
      false
    }
  }

  private fun clearPartialAptDownloads() {
    val prefix = Environment.PREFIX ?: return
    val partialDirs =
        listOfNotNull(
            File(prefix, "var/cache/apt/archives/partial"),
            File("/data/data/com.tom.rv2ide/cache/apt/archives/partial"),
            prefix.parentFile?.let { File(it, "cache/apt/archives/partial") },
        ).distinctBy { it.absolutePath }
    partialDirs.forEach { dir ->
      try {
        if (dir.isDirectory) {
          dir.listFiles()?.forEach { child ->
            try {
              if (child.isDirectory) child.deleteRecursively() else child.delete()
            } catch (_: Throwable) {}
          }
        }
      } catch (_: Throwable) {}
    }
  }

  private fun clearAptLocks() {
    if (isAptOrDpkgProcessActive()) {
      log.info("Skipping APT lock removal because an active dpkg/apt process is running")
      return
    }
    val prefix = Environment.PREFIX ?: return
    val locks =
        listOf(
            File(prefix, "var/lib/dpkg/lock"),
            File(prefix, "var/lib/dpkg/lock-frontend"),
            File(prefix, "var/cache/apt/archives/lock"),
            File(prefix, "var/lib/apt/lists/lock"),
        )
    locks.forEach {
      try {
        if (it.exists()) it.delete()
      } catch (_: Throwable) {}
    }
  }

  private fun extractAptErrorLine(output: String): String? {
    val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    return lines.firstOrNull { it.startsWith("E:") }
        ?: lines.firstOrNull { it.contains("trying to overwrite", ignoreCase = true) }
        ?: lines.firstOrNull { it.contains("Depends:", ignoreCase = true) }
        ?: lines.lastOrNull { it.contains("error", ignoreCase = true) || it.contains("fail", ignoreCase = true) }
  }

  private fun parseJdkReleaseVersion(jdkDir: File): String? {
    val release = File(jdkDir, "release")
    if (!release.isFile) return null
    return try {
      val props = Properties()
      FileInputStream(release).use { props.load(it) }
      props.getProperty("JAVA_VERSION")?.replace("\"", "")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
      null
    }
  }

  private fun extractJdkMajorFromDirName(name: String): String? {
    return Regex("""(?:java-|openjdk-)(\d+)""").find(name)?.groupValues?.get(1)
  }

  fun extractMajorJavaVersion(version: String): String {
    val clean = version.trim().removePrefix("1.")
    return clean.substringBefore('.').substringBefore('-').substringBefore('+').ifEmpty { version }
  }

  // ---------------------------------------------------------------------------
  // 3. ONLINE GRADLE NDK ($ANDROID_HOME/ndk/<ver>, STRICT ISOLATION)
  // ---------------------------------------------------------------------------

  private fun scanInstalledOnlineNdkDirs(): List<File> {
    val base = NdkResolver.getOnlineSdkNdkBaseDir()
    val dirs = scanDirsDeduplicated(base) { SafeNdkDeleter.isValidNdkDir(it) }
    return dirs.sortedWith { a, b -> ToolchainFormatters.compareVersions(b.name, a.name) }
  }

  fun getActiveOnlineNdkVersion(): String? {
    val pref = getPrefManager()?.getString(BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION, null)
        ?.takeIf { it.isNotBlank() && it != "skip" }
    val base = NdkResolver.getOnlineSdkNdkBaseDir()
    if (!pref.isNullOrBlank() && SafeNdkDeleter.isValidNdkDir(File(base, pref))) {
      return pref
    }
    val fallback = scanInstalledOnlineNdkDirs().firstOrNull()?.name
    if (fallback != null) {
      getPrefManager()?.putString(BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION, fallback)
      return fallback
    }
    if (!pref.isNullOrBlank()) {
      getPrefManager()?.remove(BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION)
    }
    return null
  }

  fun listInstalledOnlineNdks(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val sorted = scanInstalledOnlineNdkDirs()
    if (sorted.isEmpty()) return emptyList()

    val configured = getPrefManager()?.getString(BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION, null)
    val activeName =
        sorted.firstOrNull { it.name.equals(configured, ignoreCase = true) }?.name
            ?: sorted.first().name

    return sorted.map { dir ->
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(dir) else 0L
      InstalledToolchainVersion(
          kind = ToolchainKind.ONLINE_NDK,
          version = dir.name,
          installDir = dir,
          sizeBytes = size,
          isActive = dir.name == activeName,
          detail = dir.absolutePath,
      )
    }
  }

  fun setActiveOnlineNdk(version: String): Boolean {
    val target = File(NdkResolver.getOnlineSdkNdkBaseDir(), version)
    if (!SafeNdkDeleter.isValidNdkDir(target)) return false
    getPrefManager()?.putString(BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION, version)
    return true
  }

  fun fetchAvailableOnlineNdkVersions(cancelSignal: AtomicBoolean? = null): List<String> {
    return fetchAcsVersions("android-native-kit", cancelSignal)
  }

  fun downloadOnlineNdk(
      version: String,
      cancelSignal: AtomicBoolean,
      activateOnSuccess: Boolean = true,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanVer = version.trim()
    val onlineBase = NdkResolver.getOnlineSdkNdkBaseDir().apply { mkdirs() }
    val targetDir = File(onlineBase, cleanVer)
    if (SafeNdkDeleter.isValidNdkDir(targetDir)) {
      if (activateOnSuccess) setActiveOnlineNdk(cleanVer)
      return ToolchainActionResult(true, cleanVer, targetDir, "Online NDK $cleanVer is already installed.")
    }

    val entry =
        findAcsPackageEntry("android-native-kit", cleanVer, cancelSignal)
            ?: return ToolchainActionResult(false, cleanVer, message = "NDK $cleanVer not found for ${getAcsArchValue()} in ACS manifest.")

    val tmpArchive = File(Environment.TMP_DIR ?: onlineBase, "acs-${entry.filename}")
    val stagingDir = File(onlineBase, ".tmp-$cleanVer-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = entry.url,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading NDK $cleanVer",
          onProgress = onProgress,
      )

      if (!entry.sha256.isNullOrBlank()) {
        onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Verifying SHA-256"))
        if (!ToolchainDownloadClient.verifySha256(tmpArchive, entry.sha256)) {
          throw IOException("SHA-256 verification failed for NDK $cleanVer")
        }
      }

      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting NDK $cleanVer"))
      if (tmpArchive.name.endsWith(".zip", ignoreCase = true)) {
        ToolchainDownloadClient.extractZipSafely(tmpArchive, stagingDir, cancelSignal)
      } else {
        ToolchainDownloadClient.extractTarSafely(tmpArchive, stagingDir, cancelSignal)
      }

      val extractedRoot = NdkResolver.resolveEffectiveNdkRoot(stagingDir)
      val sourceRoot =
          if (SafeNdkDeleter.isValidNdkDir(extractedRoot)) {
            extractedRoot
          } else {
            stagingDir.listFiles()?.firstOrNull { it.isDirectory && SafeNdkDeleter.isValidNdkDir(it) }
                ?: throw IOException("Extracted NDK archive is missing valid NDK markers")
          }

      ToolchainDownloadClient.moveAtomically(sourceRoot, targetDir)
      ensureNdkBuildWrapper(targetDir)

      val shouldActivate = activateOnSuccess || getActiveOnlineNdkVersion().isNullOrBlank()
      if (shouldActivate) setActiveOnlineNdk(cleanVer)

      ToolchainActionResult(true, cleanVer, targetDir, "Online NDK $cleanVer installed in android-sdk/ndk/$cleanVer")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanVer, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install Online NDK $cleanVer", t)
      ToolchainActionResult(false, cleanVer, message = "Failed to install Online NDK $cleanVer: ${t.message}")
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  /**
   * Downloads, validates, extracts, and activates a custom Online NDK from either an ACS manifest
   * version OR a direct `.zip` / `.tar.gz` / `.tgz` / `.tar.xz` / `.txz` URL into `$ANDROID_HOME/ndk/`.
   */
  fun downloadCustomOnlineNdk(
      versionOrUrl: String,
      customName: String? = null,
      cancelSignal: AtomicBoolean,
      activateOnSuccess: Boolean = true,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanInput = versionOrUrl.trim()
    if (cleanInput.isEmpty()) {
      return ToolchainActionResult(false, "", message = "Enter an NDK version or archive URL.")
    }

    if (!isHttpUrl(cleanInput)) {
      return downloadOnlineNdk(cleanInput, cancelSignal, activateOnSuccess, onProgress)
    }

    val onlineBase = NdkResolver.getOnlineSdkNdkBaseDir().apply { mkdirs() }
    val ext = guessArchiveExtension(cleanInput)
    val tmpArchive = File(Environment.TMP_DIR ?: onlineBase, "custom-ndk-${System.currentTimeMillis()}$ext")
    val stagingDir = File(onlineBase, ".tmp-custom-ndk-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = cleanInput,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading custom NDK",
          onProgress = onProgress,
      )

      if (cancelSignal.get()) throw CancellationException("Download cancelled")
      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting custom NDK"))
      extractArchiveAuto(tmpArchive, cleanInput, stagingDir, cancelSignal) { msg ->
        onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, msg))
      }

      if (cancelSignal.get()) throw CancellationException("Extraction cancelled")
      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Validating custom NDK"))
      val resolvedRoot = NdkResolver.resolveEffectiveNdkRoot(stagingDir)
      val sourceRoot =
          when {
            SafeNdkDeleter.isValidNdkDir(resolvedRoot) -> resolvedRoot
            else ->
                stagingDir.walkTopDown().maxDepth(2).firstOrNull {
                  it != stagingDir && it.isDirectory && SafeNdkDeleter.isValidNdkDir(it)
                }
                    ?: throw IOException("Extracted archive is missing valid Android NDK markers (source.properties, ndk-build, or toolchains)")
          }

      val pkgRevision = readNdkRevisionFromProperties(sourceRoot)
      val urlStem =
          cleanInput
              .substringBefore('?')
              .substringAfterLast('/')
              .replace(Regex("""\.(tar\.gz|tar\.xz|tar\.bz2|tgz|txz|zip)$""", RegexOption.IGNORE_CASE), "")
      val desiredName =
          customName?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeFolderName)
              ?: pkgRevision?.let(::sanitizeFolderName)
              ?: sourceRoot.takeIf { it != stagingDir }?.name?.let(::sanitizeFolderName)
              ?: urlStem.takeIf { it.isNotBlank() }?.let(::sanitizeFolderName)
              ?: "custom-ndk"
      val targetDir = resolveUniqueTargetDir(onlineBase, desiredName)

      ToolchainDownloadClient.moveAtomically(sourceRoot, targetDir)
      ensureNdkBuildWrapper(targetDir)
      runCatching { NdkArchiveImporter().ensureExecutablePermissions(targetDir) }
      ToolchainDownloadClient.invalidateDirectorySizeCache(targetDir)

      val shouldActivate = activateOnSuccess || getActiveOnlineNdkVersion().isNullOrBlank()
      if (shouldActivate) {
        setActiveOnlineNdk(targetDir.name)
      }

      ToolchainActionResult(
          success = true,
          version = targetDir.name,
          installDir = targetDir,
          message = "Custom Online NDK ${targetDir.name} installed in android-sdk/ndk/${targetDir.name} & activated.",
      )
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanInput, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install custom Online NDK from {}", cleanInput, t)
      ToolchainActionResult(false, cleanInput, message = "Failed to install custom NDK: ${t.message}")
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun deleteOnlineNdk(version: String): SafeNdkDeleteResult {
    val deleter =
        SafeNdkDeleter(
            baseNdkDir = NdkResolver.getOnlineSdkNdkBaseDir(),
            prefManager = getPrefManager(),
            prefKey = BuildPreferences.PREF_ACTIVE_ONLINE_NDK_VERSION,
        )
    return deleter.deleteNdkSafely(version = version, forceDeleteActive = true, allowDeleteLast = true)
  }

  private fun ensureNdkBuildWrapper(ndkDir: File) {
    val buildScript = File(ndkDir, "ndk-build")
    val innerBuildScript = File(ndkDir, "build/ndk-build")
    if (innerBuildScript.exists() && !buildScript.exists()) {
      val bashPath = File(Environment.BIN_DIR, "bash").takeIf { it.exists() }?.absolutePath ?: "/system/bin/sh"
      buildScript.writeText(
          """
          #!/bin/sh
          DIR=${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)
          "$bashPath" "${'$'}DIR/build/ndk-build" "${'$'}@"
          """.trimIndent()
      )
      buildScript.setExecutable(true, false)
    } else if (buildScript.exists()) {
      buildScript.setExecutable(true, false)
    }
  }

  // ---------------------------------------------------------------------------
  // 4. ANDROID SDK PLATFORMS ($ANDROID_HOME/platforms/android-<api>)
  // ---------------------------------------------------------------------------

  fun listInstalledSdkPlatforms(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val dirs = scanDirsDeduplicated(getSdkPlatformsDir()) { File(it, "android.jar").isFile }
    val sorted = dirs.sortedWith { a, b -> ToolchainFormatters.compareVersions(b.name, a.name) }
    return sorted.map { dir ->
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(dir) else 0L
      val api = dir.name.removePrefix("android-")
      InstalledToolchainVersion(
          kind = ToolchainKind.SDK_PLATFORM,
          version = dir.name,
          installDir = dir,
          sizeBytes = size,
          isActive = false,
          detail = "API $api · android.jar ready",
      )
    }
  }

  fun downloadSdkPlatform(
      apiLevel: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanApi = apiLevel.trim().removePrefix("android-")
    val base = getSdkPlatformsDir().apply { mkdirs() }
    val targetDir = File(base, "android-$cleanApi")
    if (File(targetDir, "android.jar").isFile) {
      return ToolchainActionResult(true, "android-$cleanApi", targetDir, "SDK Platform android-$cleanApi is already installed.")
    }

    val urls = sdkPlatformCandidateUrls(cleanApi)
    val tmpZip = File(Environment.TMP_DIR ?: base, "platform-$cleanApi-${System.currentTimeMillis()}.zip")
    val stagingDir = File(base, ".tmp-android-$cleanApi-${System.currentTimeMillis()}")

    return try {
      var downloaded = false
      var lastError: Throwable? = null
      for (url in urls) {
        if (cancelSignal.get()) throw CancellationException("Download cancelled")
        try {
          ToolchainDownloadClient.downloadToFile(
              url = url,
              destFile = tmpZip,
              cancelSignal = cancelSignal,
              phaseLabel = "Downloading SDK $cleanApi",
              onProgress = onProgress,
          )
          downloaded = true
          break
        } catch (c: CancellationException) {
          throw c
        } catch (t: Throwable) {
          lastError = t
          tmpZip.delete()
        }
      }
      if (!downloaded) {
        throw IOException(lastError?.message ?: "No valid platform-$cleanApi download URL succeeded")
      }

      onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, "Extracting SDK Platform $cleanApi"))
      ToolchainDownloadClient.extractZipSafely(tmpZip, stagingDir, cancelSignal) { msg ->
        onProgress(DownloadProgress(tmpZip.length(), tmpZip.length(), 100, msg))
      }

      val jarDir =
          if (File(stagingDir, "android.jar").isFile) {
            stagingDir
          } else {
            stagingDir.walkTopDown().maxDepth(2).firstOrNull { it.isFile && it.name == "android.jar" }?.parentFile
                ?: throw IOException("Extracted platform archive does not contain android.jar")
          }

      ToolchainDownloadClient.moveAtomically(jarDir, targetDir)
      ToolchainActionResult(true, "android-$cleanApi", targetDir, "SDK Platform android-$cleanApi installed.")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, "android-$cleanApi", message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install SDK Platform $cleanApi", t)
      ToolchainActionResult(false, "android-$cleanApi", message = "Failed to install SDK $cleanApi: ${t.message}")
    } finally {
      tmpZip.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun deleteSdkPlatform(installed: InstalledToolchainVersion): ToolchainActionResult {
    val ok = ToolchainDownloadClient.deleteDirectorySafely(installed.installDir, getSdkPlatformsDir())
    return if (ok) {
      ToolchainActionResult(true, installed.version, message = "Removed ${installed.version}")
    } else {
      ToolchainActionResult(false, installed.version, message = "Failed to remove ${installed.version}")
    }
  }

  private fun sdkPlatformCandidateUrls(api: String): List<String> =
      when (api) {
        "36" -> listOf(
            "https://dl.google.com/android/repository/platform-36_r01.zip",
            "https://dl.google.com/android/repository/platform-36_r02.zip",
        )
        "35" -> listOf(
            "https://dl.google.com/android/repository/platform-35_r01.zip",
            "https://dl.google.com/android/repository/platform-35-ext15_r01.zip",
        )
        "34" -> listOf(
            "https://dl.google.com/android/repository/platform-34-ext7_r03.zip",
            "https://dl.google.com/android/repository/platform-34-ext12_r01.zip",
            "https://dl.google.com/android/repository/platform-34-ext8_r01.zip",
        )
        "33" -> listOf(
            "https://dl.google.com/android/repository/platform-33_r02.zip",
            "https://dl.google.com/android/repository/platform-33-ext5_r01.zip",
        )
        "32" -> listOf("https://dl.google.com/android/repository/platform-32_r01.zip")
        "31" -> listOf("https://dl.google.com/android/repository/platform-31_r01.zip")
        "30" -> listOf("https://dl.google.com/android/repository/platform-30_r03.zip")
        "29" -> listOf(
            "https://dl.google.com/android/repository/platform-29_r05.zip",
            "https://dl.google.com/android/repository/platform-29_r04.zip",
        )
        "28" -> listOf("https://dl.google.com/android/repository/platform-28_r06.zip")
        else -> listOf("https://dl.google.com/android/repository/platform-${api}_r01.zip")
      }

  // ---------------------------------------------------------------------------
  // 5. ANDROID SDK BUILD-TOOLS ($ANDROID_HOME/build-tools/<ver>)
  // ---------------------------------------------------------------------------

  fun listInstalledBuildTools(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val dirs = scanDirsDeduplicated(getSdkBuildToolsDir()) { true }
    val sorted = dirs.sortedWith { a, b -> ToolchainFormatters.compareVersions(b.name, a.name) }
    return sorted.map { dir ->
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(dir) else 0L
      val hasAapt2 = File(dir, "aapt2").exists() || File(dir, "aapt").exists()
      InstalledToolchainVersion(
          kind = ToolchainKind.SDK_BUILD_TOOLS,
          version = dir.name,
          installDir = dir,
          sizeBytes = size,
          isActive = false,
          detail = if (hasAapt2) "aapt2 / d8 ready" else dir.absolutePath,
      )
    }
  }

  fun fetchAvailableBuildToolsVersions(cancelSignal: AtomicBoolean? = null): Map<String, String> {
    val arch = getManifestArchKey()
    val result = linkedMapOf<String, String>()
    try {
      val jsonText = ToolchainDownloadClient.fetchText(ANDROIDIDE_TOOLS_MANIFEST_URL, cancelSignal)
      val root = JsonParser.parseString(jsonText).asJsonObject
      val btObj = root.getAsJsonObject("build_tools")?.getAsJsonObject(arch)
      if (btObj != null) {
        for ((key, value) in btObj.entrySet()) {
          if (value.isJsonPrimitive) {
            val ver = key.removePrefix("_").replace('_', '.')
            result[ver] = value.asString
          }
        }
      }
    } catch (e: Exception) {
      if (e is CancellationException) throw e
      log.warn("Could not fetch build-tools manifest: {}", e.message)
    }
    if (result.isEmpty()) {
      result["34.0.4"] =
          "https://github.com/AndroidIDEOfficial/androidide-tools/releases/download/v34.0.4/build-tools-34.0.4-$arch.tar.xz"
    }
    return result.entries
        .sortedWith { a, b -> ToolchainFormatters.compareVersions(b.key, a.key) }
        .associate { it.key to it.value }
  }

  fun downloadBuildTools(
      version: String,
      urlOverride: String?,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanVer = version.trim()
    val base = getSdkBuildToolsDir().apply { mkdirs() }
    val targetDir = File(base, cleanVer)
    if (targetDir.isDirectory && (File(targetDir, "aapt2").exists() || File(targetDir, "d8").exists())) {
      return ToolchainActionResult(true, cleanVer, targetDir, "Build-Tools $cleanVer is already installed.")
    }

    val url = urlOverride ?: fetchAvailableBuildToolsVersions(cancelSignal)[cleanVer]
        ?: "https://github.com/AndroidIDEOfficial/androidide-tools/releases/download/v$cleanVer/build-tools-$cleanVer-${getManifestArchKey()}.tar.xz"

    val tmpArchive = File(Environment.TMP_DIR ?: base, "build-tools-$cleanVer-${System.currentTimeMillis()}.tar.xz")
    val stagingDir = File(base, ".tmp-$cleanVer-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = url,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading Build-Tools $cleanVer",
          onProgress = onProgress,
      )

      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting Build-Tools $cleanVer"))
      if (url.endsWith(".zip", ignoreCase = true)) {
        ToolchainDownloadClient.extractZipSafely(tmpArchive, stagingDir, cancelSignal)
      } else {
        ToolchainDownloadClient.extractTarSafely(tmpArchive, stagingDir, cancelSignal)
      }

      // Locate extracted build-tools root (some tarballs contain build-tools/<ver>/...)
      val extractedRoot =
          findBuildToolsRoot(stagingDir, cleanVer)
              ?: throw IOException("Extracted archive does not contain valid Build-Tools binaries")

      ToolchainDownloadClient.moveAtomically(extractedRoot, targetDir)
      ToolchainDoctor.repairBuildToolsWrappers(Environment.ANDROID_HOME)
      ToolchainActionResult(true, cleanVer, targetDir, "Build-Tools $cleanVer installed.")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanVer, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install Build-Tools $cleanVer", t)
      ToolchainActionResult(false, cleanVer, message = "Failed to install Build-Tools $cleanVer: ${t.message}")
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun deleteBuildTools(installed: InstalledToolchainVersion): ToolchainActionResult {
    val ok = ToolchainDownloadClient.deleteDirectorySafely(installed.installDir, getSdkBuildToolsDir())
    return if (ok) {
      ToolchainActionResult(true, installed.version, message = "Removed Build-Tools ${installed.version}")
    } else {
      ToolchainActionResult(false, installed.version, message = "Failed to remove Build-Tools ${installed.version}")
    }
  }

  private fun findBuildToolsRoot(stagingDir: File, version: String): File? {
    val markers = listOf("aapt2", "aapt", "d8", "aidl", "zipalign")
    if (markers.any { File(stagingDir, it).exists() }) return stagingDir
    val exact = File(stagingDir, "build-tools/$version")
    if (exact.isDirectory && markers.any { File(exact, it).exists() }) return exact
    return stagingDir.walkTopDown().maxDepth(3).firstOrNull { dir ->
      dir.isDirectory && markers.any { File(dir, it).exists() }
    }
  }

  // ---------------------------------------------------------------------------
  // 6. CMAKE ($ANDROID_HOME/cmake/<ver>)
  // ---------------------------------------------------------------------------

  fun listInstalledCmake(includeSizes: Boolean = true): List<InstalledToolchainVersion> {
    val dirs = scanDirsDeduplicated(getSdkCmakeDir()) { true }
    val sorted = dirs.sortedWith { a, b -> ToolchainFormatters.compareVersions(b.name, a.name) }
    return sorted.map { dir ->
      val size = if (includeSizes) ToolchainDownloadClient.calculateDirectorySize(dir) else 0L
      val hasBin = File(dir, "bin/cmake").exists()
      InstalledToolchainVersion(
          kind = ToolchainKind.CMAKE,
          version = dir.name,
          installDir = dir,
          sizeBytes = size,
          isActive = false,
          detail = if (hasBin) "cmake / ninja ready" else dir.absolutePath,
      )
    }
  }

  fun fetchAvailableCmakeVersions(cancelSignal: AtomicBoolean? = null): List<String> {
    return fetchAcsVersions("android-cmake", cancelSignal)
  }

  fun downloadCmake(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): ToolchainActionResult {
    val cleanVer = version.trim()
    val base = getSdkCmakeDir().apply { mkdirs() }
    val targetDir = File(base, cleanVer)
    if (File(targetDir, "bin/cmake").exists()) {
      return ToolchainActionResult(true, cleanVer, targetDir, "CMake $cleanVer is already installed.")
    }

    val entry =
        findAcsPackageEntry("android-cmake", cleanVer, cancelSignal)
            ?: return ToolchainActionResult(false, cleanVer, message = "CMake $cleanVer not found in ACS manifest.")

    val tmpArchive = File(Environment.TMP_DIR ?: base, "acs-${entry.filename}")
    val stagingDir = File(base, ".tmp-$cleanVer-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = entry.url,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading CMake $cleanVer",
          onProgress = onProgress,
      )

      if (!entry.sha256.isNullOrBlank()) {
        onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Verifying SHA-256"))
        if (!ToolchainDownloadClient.verifySha256(tmpArchive, entry.sha256)) {
          throw IOException("SHA-256 verification failed for CMake $cleanVer")
        }
      }

      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting CMake $cleanVer"))
      if (tmpArchive.name.endsWith(".zip", ignoreCase = true)) {
        ToolchainDownloadClient.extractZipSafely(tmpArchive, stagingDir, cancelSignal)
      } else {
        ToolchainDownloadClient.extractTarSafely(tmpArchive, stagingDir, cancelSignal)
      }

      val extractedRoot =
          if (File(stagingDir, "bin/cmake").exists()) {
            stagingDir
          } else {
            stagingDir.walkTopDown().maxDepth(2).firstOrNull { it.isDirectory && File(it, "bin/cmake").exists() }
                ?: throw IOException("Extracted CMake archive is missing bin/cmake")
          }

      ToolchainDownloadClient.moveAtomically(extractedRoot, targetDir)
      ToolchainActionResult(true, cleanVer, targetDir, "CMake $cleanVer installed.")
    } catch (c: CancellationException) {
      ToolchainActionResult(false, cleanVer, message = "Download cancelled.", cancelled = true)
    } catch (t: Throwable) {
      log.error("Failed to install CMake $cleanVer", t)
      ToolchainActionResult(false, cleanVer, message = "Failed to install CMake $cleanVer: ${t.message}")
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  fun deleteCmake(installed: InstalledToolchainVersion): ToolchainActionResult {
    val ok = ToolchainDownloadClient.deleteDirectorySafely(installed.installDir, getSdkCmakeDir())
    return if (ok) {
      ToolchainActionResult(true, installed.version, message = "Removed CMake ${installed.version}")
    } else {
      ToolchainActionResult(false, installed.version, message = "Failed to remove CMake ${installed.version}")
    }
  }

  // ---------------------------------------------------------------------------
  // ACS Manifest Helpers (Online NDK & CMake)
  // ---------------------------------------------------------------------------

  private data class AcsManifestPackage(
      val id: String,
      val version: String,
      val filename: String,
      val url: String,
      val sha256: String?,
  )

  private fun fetchAcsVersions(packageId: String, cancelSignal: AtomicBoolean?): List<String> {
    val arch = getAcsArchValue()
    return try {
      val json = ToolchainDownloadClient.fetchText(AcsProvider.getManifestUrl, cancelSignal)
      val root = JsonParser.parseString(json).asJsonObject
      val arr = root.getAsJsonArray("packages") ?: return emptyList()
      val versions = linkedSetOf<String>()
      for (el in arr) {
        val obj = el.asJsonObject
        val objArch = obj.get("architecture")?.asString
        val objId = obj.get("id")?.asString
        val ver = obj.get("version")?.asString
        if (objArch == arch && objId == packageId && !ver.isNullOrBlank()) {
          versions.add(ver)
        }
      }
      versions.sortedWith { a, b -> ToolchainFormatters.compareVersions(b, a) }
    } catch (e: Exception) {
      if (e is CancellationException) throw e
      log.warn("Failed to fetch ACS versions for {}: {}", packageId, e.message)
      emptyList()
    }
  }

  private fun findAcsPackageEntry(
      packageId: String,
      version: String,
      cancelSignal: AtomicBoolean?,
  ): AcsManifestPackage? {
    val arch = getAcsArchValue()
    val json = ToolchainDownloadClient.fetchText(AcsProvider.getManifestUrl, cancelSignal)
    val root = JsonParser.parseString(json).asJsonObject
    val arr = root.getAsJsonArray("packages") ?: return null
    for (el in arr) {
      val obj = el.asJsonObject
      if (obj.get("architecture")?.asString == arch &&
          obj.get("id")?.asString == packageId &&
          obj.get("version")?.asString == version) {
        return AcsManifestPackage(
            id = packageId,
            version = version,
            filename = obj.get("filename")?.asString ?: "$packageId-$version.tar.xz",
            url = obj.get("url")?.asString ?: return null,
            sha256 = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString,
        )
      }
    }
    return null
  }

  private fun isHttpUrl(value: String): Boolean =
      value.startsWith("https://", ignoreCase = true) || value.startsWith("http://", ignoreCase = true)

  private fun guessArchiveExtension(url: String): String {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
      path.endsWith(".tar.xz") -> ".tar.xz"
      path.endsWith(".txz") -> ".txz"
      path.endsWith(".tar.gz") -> ".tar.gz"
      path.endsWith(".tgz") -> ".tgz"
      path.endsWith(".tar.bz2") -> ".tar.bz2"
      path.endsWith(".zip") -> ".zip"
      else -> ".tar.gz"
    }
  }

  private fun extractArchiveAuto(
      archiveFile: File,
      sourceHint: String,
      stagingDir: File,
      cancelSignal: AtomicBoolean,
      onProgress: ((String) -> Unit)? = null,
  ) {
    val isZipMagic =
        runCatching {
          FileInputStream(archiveFile).use { fis ->
            val hdr = ByteArray(2)
            fis.read(hdr) == 2 && hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte()
          }
        }.getOrDefault(false)

    if (isZipMagic || archiveFile.name.endsWith(".zip", ignoreCase = true) || sourceHint.substringBefore('?').endsWith(".zip", ignoreCase = true)) {
      ToolchainDownloadClient.extractZipSafely(archiveFile, stagingDir, cancelSignal, onProgress)
    } else {
      ToolchainDownloadClient.extractTarSafely(archiveFile, stagingDir, cancelSignal)
    }
  }

  private fun findJdkRootInDir(dir: File): File? {
    if (isValidJdkDir(dir)) return dir
    val candidates =
        dir.walkTopDown()
            .maxDepth(3)
            .filter { it.isDirectory && isValidJdkDir(it) }
            .toList()
    return candidates.firstOrNull { File(it, "release").isFile && File(it, "bin/javac").isFile }
        ?: candidates.firstOrNull { File(it, "bin/javac").isFile }
        ?: candidates.firstOrNull()
  }

  private fun readNdkRevisionFromProperties(ndkDir: File): String? {
    val srcProps = File(ndkDir, "source.properties")
    if (!srcProps.isFile) return null
    return try {
      val props = Properties()
      FileInputStream(srcProps).use { props.load(it) }
      props.getProperty("Pkg.Revision")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) {
      null
    }
  }

  private fun sanitizeFolderName(name: String): String {
    val clean = name.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").trim('.', '_')
    return clean.ifEmpty { "custom" }
  }

  private fun resolveUniqueTargetDir(baseDir: File, desiredName: String): File {
    var candidate = File(baseDir, desiredName)
    var idx = 2
    while (candidate.exists()) {
      candidate = File(baseDir, "$desiredName-$idx")
      idx++
    }
    return candidate
  }

  // ---------------------------------------------------------------------------
  // Utilities
  // ---------------------------------------------------------------------------

  private fun scanDirsDeduplicated(baseDir: File, predicate: (File) -> Boolean): List<File> {
    if (!baseDir.isDirectory) return emptyList()
    val entries = baseDir.listFiles()?.filter { !it.name.startsWith(".") } ?: return emptyList()
    val ordered = entries.filter { !isSymlink(it) } + entries.filter { isSymlink(it) }
    val seen = mutableSetOf<String>()
    val result = mutableListOf<File>()
    for (dir in ordered) {
      if (!dir.exists() || !dir.isDirectory || !predicate(dir)) continue
      val key = canonicalDedupKey(dir)
      if (seen.add(key)) {
        result.add(dir)
      }
    }
    return result
  }

  private fun canonicalDedupKey(dir: File): String {
    val path = try {
      dir.canonicalFile.absolutePath
    } catch (_: Throwable) {
      dir.absolutePath
    }
    return path.replace("/data/user/0/", "/data/data/").trimEnd(File.separatorChar)
  }

  private fun isSymlink(file: File): Boolean =
      try {
        Files.isSymbolicLink(file.toPath())
      } catch (_: Throwable) {
        false
      }

  private fun sameCanonicalPath(a: File?, b: File?): Boolean {
    if (a == null || b == null) return false
    return canonicalDedupKey(a) == canonicalDedupKey(b)
  }

  private fun cleanupBrokenSymlinks(dir: File?) {
    if (dir == null || !dir.isDirectory) return
    dir.listFiles()?.forEach { f ->
      try {
        if (Files.isSymbolicLink(f.toPath()) && !f.exists()) {
          Files.deleteIfExists(f.toPath())
        }
      } catch (_: Throwable) {}
    }
  }

  private fun cleanupSymlinksTargetingOrBroken(dir: File?, deletedCanonicalKey: String) {
    if (dir == null || !dir.isDirectory) return
    dir.listFiles()?.forEach { f ->
      try {
        if (Files.isSymbolicLink(f.toPath())) {
          val broken = !f.exists()
          val pointsToDeleted = !broken && canonicalDedupKey(f) == deletedCanonicalKey
          if (broken || pointsToDeleted) {
            Files.deleteIfExists(f.toPath())
          }
        }
      } catch (_: Throwable) {}
    }
  }

  // ---------------------------------------------------------------------------
  // 7. TERMINAL UTILITIES UNINSTALL (Git & OpenSSH in $PREFIX)
  // ---------------------------------------------------------------------------

  fun uninstallGit(): ToolchainActionResult =
      uninstallTermuxUtility(
          displayName = "Git",
          dpkgPackages = listOf("git"),
          exclusiveRelPaths =
              listOf(
                  "bin/git",
                  "bin/git-receive-pack",
                  "bin/git-shell",
                  "bin/git-upload-archive",
                  "bin/git-upload-pack",
                  "bin/git-cvsserver",
                  "bin/gitk",
                  "bin/scalar",
                  "libexec/git-core",
                  "share/git-core",
                  "share/gitk",
                  "share/git-gui",
                  "share/gitweb",
                  "share/doc/git",
              ),
          isStillPresent = { File(Environment.BIN_DIR, "git").exists() },
      )

  fun uninstallOpenSsh(): ToolchainActionResult =
      uninstallTermuxUtility(
          displayName = "OpenSSH",
          dpkgPackages = listOf("openssh", "openssh-sftp-server"),
          exclusiveRelPaths =
              listOf(
                  "bin/ssh",
                  "bin/scp",
                  "bin/sftp",
                  "bin/ssh-add",
                  "bin/ssh-agent",
                  "bin/ssh-copy-id",
                  "bin/ssh-keygen",
                  "bin/ssh-keyscan",
                  "bin/sshd",
                  "bin/source-ssh-agent",
                  "bin/ssha",
                  "libexec/ssh-keysign",
                  "libexec/ssh-pkcs11-helper",
                  "libexec/ssh-sk-helper",
                  "libexec/sftp-server",
                  "etc/ssh",
              ),
          isStillPresent = { File(Environment.BIN_DIR, "ssh").exists() },
      )

  /**
   * Uninstalls a terminal utility package from [Environment.PREFIX] using `dpkg -P --force-depends`
   * when available, then cleans any package-exclusive binaries/subdirectories while preserving
   * shared runtime libraries in `$PREFIX/lib` and user config under `$HOME`.
   */
  private fun uninstallTermuxUtility(
      displayName: String,
      dpkgPackages: List<String>,
      exclusiveRelPaths: List<String>,
      isStillPresent: () -> Boolean,
  ): ToolchainActionResult {
    val prefix = Environment.PREFIX
    if (prefix == null || !prefix.isDirectory) {
      return ToolchainActionResult(false, displayName, message = "PREFIX directory is not initialized")
    }

    return try {
      val dpkgBin = File(Environment.BIN_DIR, "dpkg")
      if (dpkgBin.exists()) {
        clearAptLocks()
        for (pkg in dpkgPackages) {
          runPrefixCommand(
              listOf(dpkgBin.absolutePath, "--remove", "--force-depends", pkg),
              timeoutSeconds = 25L,
          )
          runPrefixCommand(
              listOf(dpkgBin.absolutePath, "--purge", "--force-all", pkg),
              timeoutSeconds = 25L,
          )
        }
        runPrefixCommand(dpkgConfigureCmd(dpkgBin), timeoutSeconds = 45L)
      }

      val prefixCanonical = canonicalDedupKey(prefix)
      for (relPath in exclusiveRelPaths) {
        val target = File(prefix, relPath)
        val targetKey = canonicalDedupKey(target)
        val insidePrefix = targetKey.startsWith("$prefixCanonical/")
        val parentInsidePrefix =
            target.parentFile?.let { canonicalDedupKey(it).startsWith(prefixCanonical) } == true
        if (!insidePrefix && !parentInsidePrefix) continue

        try {
          if (Files.isSymbolicLink(target.toPath())) {
            Files.deleteIfExists(target.toPath())
          } else if (target.isDirectory) {
            target.deleteRecursively()
          } else if (target.exists()) {
            target.delete()
          }
        } catch (t: Throwable) {
          log.warn("Could not delete {}: {}", target.absolutePath, t.message)
        }
      }

      if (isStillPresent()) {
        ToolchainActionResult(false, displayName, message = "Could not completely remove $displayName binaries")
      } else {
        ToolchainActionResult(true, displayName, message = "$displayName uninstalled")
      }
    } catch (t: Throwable) {
      log.error("Failed to uninstall {}", displayName, t)
      ToolchainActionResult(false, displayName, message = "Failed to uninstall $displayName: ${t.message}")
    }
  }

  private data class CapturedCmdResult(val exitCode: Int, val output: String)

  private fun runPrefixCommandCaptured(
      command: List<String>,
      timeoutSeconds: Long,
      cancelSignal: AtomicBoolean? = null,
      onLine: ((String) -> Unit)? = null,
  ): CapturedCmdResult {
    return try {
      val pb = ProcessBuilder(command).redirectErrorStream(true)
      val env = pb.environment()
      Environment.putEnvironment(env, true)
      val basePath = "${Environment.BIN_DIR.absolutePath}:/system/bin:/system/xbin"
      env["PATH"] = env["PATH"]?.let { "$basePath:$it" } ?: basePath
      env["PREFIX"] = Environment.PREFIX.absolutePath
      env["DEBIAN_FRONTEND"] = "noninteractive"
      val proc = ProcessTreeKiller.startIsolated(pb)
      val sb = StringBuilder()
      val readerThread =
          Thread {
            try {
              proc.inputStream.bufferedReader().use { r ->
                while (true) {
                  val line = r.readLine() ?: break
                  sb.appendLine(line)
                  onLine?.invoke(line)
                }
              }
            } catch (_: Throwable) {}
          }.apply {
            isDaemon = true
            start()
          }
      val deadlineMs = System.currentTimeMillis() + timeoutSeconds * 1000L
      while (proc.isAlive) {
        if (cancelSignal?.get() == true) {
          ProcessTreeKiller.killProcessTree(proc)
          readerThread.join(400L)
          return CapturedCmdResult(130, sb.toString())
        }
        if (System.currentTimeMillis() > deadlineMs) {
          ProcessTreeKiller.killProcessTree(proc)
          readerThread.join(400L)
          return CapturedCmdResult(-1, sb.toString())
        }
        Thread.sleep(150L)
      }
      readerThread.join(500L)
      CapturedCmdResult(proc.exitValue(), sb.toString())
    } catch (t: Throwable) {
      log.warn("Command failed ({}): {}", command.firstOrNull(), t.message)
      CapturedCmdResult(-1, t.message ?: "")
    }
  }

  private fun runPrefixCommand(command: List<String>, timeoutSeconds: Long): Int {
    return runPrefixCommandCaptured(command, timeoutSeconds).exitCode
  }
}
