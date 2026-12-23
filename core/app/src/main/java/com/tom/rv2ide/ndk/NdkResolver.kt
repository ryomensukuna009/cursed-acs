/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *  Dynamic NDK Resolver and Project Toolchain Configurator.
 */

package com.tom.rv2ide.ndk

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.builder.BuildMode
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Properties
import org.slf4j.LoggerFactory

enum class NdkSourceKind {
  OFFLINE_STANDALONE,
  GRADLE_SDK,
  PROJECT_LOCAL_PROPERTIES
}

data class ResolvedNdk(
    val dir: File,
    val sourceKind: NdkSourceKind,
    val isFallback: Boolean
)

object NdkResolver {

  private val log = LoggerFactory.getLogger(NdkResolver::class.java)
  private val activeBuildModeOverride = ThreadLocal<BuildMode?>()

  @PublishedApi
  internal fun pushBuildMode(mode: BuildMode): BuildMode? {
    val prev = activeBuildModeOverride.get()
    activeBuildModeOverride.set(mode)
    return prev
  }

  @PublishedApi
  internal fun popBuildMode(previous: BuildMode?) {
    if (previous == null) {
      activeBuildModeOverride.remove()
    } else {
      activeBuildModeOverride.set(previous)
    }
  }

  inline fun <T> withBuildMode(mode: BuildMode, block: () -> T): T {
    val prev = pushBuildMode(mode)
    return try {
      block()
    } finally {
      popBuildMode(prev)
    }
  }

  fun getOfflineNdkBaseDir(): File = File(Environment.HOME, "offline-ndk")

  fun getOnlineSdkNdkBaseDir(): File {
    val sdkRoot = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    return File(sdkRoot, "ndk")
  }

  private fun isOfflinePreferenceEnabled(): Boolean {
    return try {
      com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineNdkBuild
    } catch (_: Throwable) {
      false
    }
  }

  private fun getSelectedOfflineNdkVersion(): String? {
    return try {
      val prefMgr = BaseApplication.getBaseInstance()?.prefManager
      prefMgr?.getString("pref_active_offline_ndk_version", null)?.takeIf { it.isNotBlank() }
          ?: IBuildSystemUtils.getNdkVersion()?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
      try {
        IBuildSystemUtils.getNdkVersion()?.takeIf { it.isNotBlank() }
      } catch (_: Throwable) {
        null
      }
    }
  }

  private fun getSelectedOnlineNdkVersion(): String? {
    return try {
      BaseApplication.getBaseInstance()?.prefManager
          ?.getString("pref_active_online_ndk_version", null)
          ?.takeIf { it.isNotBlank() }
    } catch (_: Throwable) {
      null
    }
  }

  private fun isInsideBaseDir(candidate: File, baseDir: File): Boolean {
    return try {
      val candPath = candidate.canonicalPath.trimEnd(File.separatorChar)
      val basePath = baseDir.canonicalPath.trimEnd(File.separatorChar)
      candPath == basePath || candPath.startsWith(basePath + File.separatorChar)
    } catch (_: Throwable) {
      val candPath = candidate.absolutePath.trimEnd(File.separatorChar)
      val basePath = baseDir.absolutePath.trimEnd(File.separatorChar)
      candPath == basePath || candPath.startsWith(basePath + File.separatorChar)
    }
  }

  private fun readLocalPropertiesNdkDir(projectRoot: File?): File? {
    if (projectRoot == null || !projectRoot.exists()) return null
    val localPropsFile = File(projectRoot, "local.properties")
    if (!localPropsFile.exists() || !localPropsFile.isFile) return null
    return try {
      val props = Properties()
      FileInputStream(localPropsFile).use { props.load(it) }
      val ndkDirProp = props.getProperty("ndk.dir")?.trim()
      if (!ndkDirProp.isNullOrBlank()) File(ndkDirProp) else null
    } catch (e: Exception) {
      log.warn("Failed to parse local.properties in {}: {}", projectRoot.name, e.message)
      null
    }
  }

  fun resolveForBuildMode(buildMode: BuildMode, projectRoot: File? = null): ResolvedNdk? {
    return when (buildMode) {
      BuildMode.OFFLINE_NDK -> resolveOfflineNdk(projectRoot)
      BuildMode.GRADLE -> resolveGradleSdkNdk(projectRoot)
    }
  }

  /**
   * Returns true if a valid standalone Offline NDK (ndk-build + clang++ + ld.lld) is installed
   * strictly inside $HOME/offline-ndk.
   */
  fun isOfflineNdkInstalled(): Boolean {
    val offlineBase = getOfflineNdkBaseDir()
    if (!offlineBase.exists() || !offlineBase.isDirectory) return false
    return offlineBase.listFiles()?.any { it.isDirectory && isValidNdkDirectory(it) } == true
  }

  /**
   * Returns true if a valid online SDK NDK (ndk-build + compiler + linker) is installed
   * strictly inside $ANDROID_HOME/ndk.
   */
  fun isGradleSdkNdkInstalled(): Boolean {
    val onlineBase = getOnlineSdkNdkBaseDir()
    if (!onlineBase.exists() || !onlineBase.isDirectory) return false
    return onlineBase.listFiles()?.any { it.isDirectory && isValidNdkDirectory(it) } == true
  }

  /**
   * Resolves NDK STRICTLY for OFFLINE_NDK builds from $HOME/offline-ndk ONLY.
   * Zero fallback to local.properties or $ANDROID_HOME/ndk.
   */
  fun resolveOfflineNdk(projectRoot: File? = null): ResolvedNdk? {
    val selectedOffline = getSelectedOfflineNdkVersion()
    if (selectedOffline == "skip") {
      log.info("Offline NDK is configured as 'skip' by user. Skipping NDK resolution.")
      return null
    }

    val offlineBase = getOfflineNdkBaseDir()
    if (!selectedOffline.isNullOrBlank()) {
      val candidate = File(offlineBase, selectedOffline)
      if (isInsideBaseDir(candidate, offlineBase) && isValidNdkDirectory(candidate)) {
        return ResolvedNdk(resolveEffectiveNdkRoot(candidate), NdkSourceKind.OFFLINE_STANDALONE, isFallback = false)
      }
    }

    if (offlineBase.exists() && offlineBase.isDirectory) {
      val candidates = offlineBase.listFiles()?.filter { it.isDirectory && isValidNdkDirectory(it) } ?: emptyList()
      if (candidates.isNotEmpty()) {
        val preferred = candidates.find {
          it.name == "aide_ndk_arm64" || it.name == "android-ndk-aide" || it.name.startsWith("aide_ndk")
        }
        val chosen = preferred ?: candidates.sortedBy { it.name }.last()
        return ResolvedNdk(resolveEffectiveNdkRoot(chosen), NdkSourceKind.OFFLINE_STANDALONE, isFallback = false)
      }
    }

    return null
  }

  /**
   * Resolves NDK strictly for GRADLE builds from android-sdk/ndk so an offline .tar.gz NDK
   * never breaks or pollutes Gradle's ndkVersion / local.properties.
   */
  fun resolveGradleSdkNdk(projectRoot: File? = null): ResolvedNdk? {
    val selectedOnline = getSelectedOnlineNdkVersion()
    if (selectedOnline == "skip") {
      log.info("Online Gradle NDK is configured as 'skip' by user.")
      return null
    }

    val onlineBase = getOnlineSdkNdkBaseDir()

    // 1. Per-project auto-matched or active Online NDK strictly inside $ANDROID_HOME/ndk
    val projectResolved =
        try {
          com.tom.rv2ide.toolchain.ProjectToolchainResolver.resolveEffectiveOnlineNdkDir(projectRoot)
        } catch (_: Throwable) {
          null
        }
    if (projectResolved != null && isInsideBaseDir(projectResolved, onlineBase) && isValidNdkDirectory(projectResolved)) {
      return ResolvedNdk(projectResolved, NdkSourceKind.GRADLE_SDK, isFallback = false)
    }

    val localPropNdk = readLocalPropertiesNdkDir(projectRoot)
    if (localPropNdk != null && isInsideBaseDir(localPropNdk, onlineBase) && isValidNdkDirectory(localPropNdk)) {
      return ResolvedNdk(localPropNdk, NdkSourceKind.GRADLE_SDK, isFallback = false)
    }

    if (!selectedOnline.isNullOrBlank()) {
      val candidate = File(onlineBase, selectedOnline)
      if (isInsideBaseDir(candidate, onlineBase) && isValidNdkDirectory(candidate)) {
        return ResolvedNdk(candidate, NdkSourceKind.GRADLE_SDK, isFallback = false)
      }
    }

    if (onlineBase.exists() && onlineBase.isDirectory) {
      val candidates = onlineBase.listFiles()?.filter { it.isDirectory && isValidNdkDirectory(it) } ?: emptyList()
      if (candidates.isNotEmpty()) {
        return ResolvedNdk(candidates.sortedBy { it.name }.last(), NdkSourceKind.GRADLE_SDK, isFallback = false)
      }
    }

    return null
  }

  /**
   * Resolves the active NDK directory for a given project, strictly respecting build mode separation:
   * - OFFLINE_NDK: strictly from $HOME/offline-ndk (zero fallback).
   * - GRADLE: strictly from $ANDROID_HOME/ndk (never from $HOME/offline-ndk).
   */
  fun findActiveNdkDir(projectRoot: File? = null, buildMode: BuildMode? = null): File? {
    val effectiveMode = buildMode
        ?: activeBuildModeOverride.get()
        ?: if (isOfflinePreferenceEnabled()) BuildMode.OFFLINE_NDK else BuildMode.GRADLE
    return resolveForBuildMode(effectiveMode, projectRoot)?.dir
  }

  private fun hasNdkBuildScript(dir: File): Boolean {
    return File(dir, "ndk-build").exists() || File(dir, "build/ndk-build").exists()
  }

  /**
   * Resolves the effective NDK root directory, supporting archives extracted one level deep.
   */
  fun resolveEffectiveNdkRoot(dir: File): File {
    if (hasNdkBuildScript(dir)) return dir
    val children = dir.listFiles { f -> f.isDirectory } ?: return dir
    return children.firstOrNull { hasNdkBuildScript(it) } ?: dir
  }

  /**
   * Verifies that a directory contains a usable NDK layout:
   * - ndk-build (at root or build/ndk-build, including one-level-deep extracted root)
   * - C++ compiler (clang++, *-clang++, or *-g++ across bin/ or toolchains/<tc>/prebuilt/<host>/bin)
   * - Linker (ld.lld, lld, ld.gold, ld.bfd, *-ld, or *-ld.gold / *-ld.bfd)
   */
  fun isValidNdkDirectory(dir: File): Boolean {
    if (!dir.exists() || !dir.isDirectory) return false

    val root = resolveEffectiveNdkRoot(dir)
    if (!hasNdkBuildScript(root)) return false

    val binDirs = mutableListOf<File>()
    File(root, "bin").takeIf { it.isDirectory }?.let { binDirs.add(it) }

    val toolchainsDir = File(root, "toolchains")
    if (toolchainsDir.isDirectory) {
      toolchainsDir.listFiles()?.forEach { tcDir ->
        if (tcDir.isDirectory) {
          val prebuiltDir = File(tcDir, "prebuilt")
          if (prebuiltDir.isDirectory) {
            prebuiltDir.listFiles()?.forEach { hostDir ->
              if (hostDir.isDirectory) {
                File(hostDir, "bin").takeIf { it.isDirectory }?.let { binDirs.add(it) }
              }
            }
          }
        }
      }
    }

    val prebuiltRoot = File(root, "prebuilt")
    if (prebuiltRoot.isDirectory) {
      prebuiltRoot.listFiles()?.forEach { hostDir ->
        if (hostDir.isDirectory) {
          File(hostDir, "bin").takeIf { it.isDirectory }?.let { binDirs.add(it) }
        }
      }
    }

    var hasCompiler = false
    var hasLinker = false

    for (binDir in binDirs) {
      val files = binDir.listFiles() ?: continue
      for (f in files) {
        if (!f.isFile || f.length() <= 0L) continue
        val name = f.name
        if (!hasCompiler && (
                name == "clang++" ||
                name == "clang++.exe" ||
                name.endsWith("-clang++") ||
                name.startsWith("clang++-") ||
                name == "g++" ||
                name == "g++.exe" ||
                name.endsWith("-g++")
            )) {
          hasCompiler = true
        }
        if (!hasLinker && (
                name == "ld.lld" ||
                name == "ld.lld.exe" ||
                name == "lld" ||
                name == "lld.exe" ||
                name == "ld.gold" ||
                name == "ld.bfd" ||
                name == "ld" ||
                name.endsWith("-ld") ||
                name.endsWith("-ld.gold") ||
                name.endsWith("-ld.bfd") ||
                name.endsWith("-ld.lld")
            )) {
          hasLinker = true
        }
        if (hasCompiler && hasLinker) return true
      }
    }

    return hasCompiler && hasLinker
  }

  /**
   * Returns true if ANY usable NDK is installed.
   */
  fun isNdkInstalled(projectRoot: File? = null): Boolean {
    return findActiveNdkDir(projectRoot) != null
  }

  /**
   * Detects whether a project contains native build files.
   * Handles multi-module (app/src/main/jni), single-module (src/main/jni), legacy AIDE (jni/),
   * and standalone CMake projects.
   */
  fun hasNativeFiles(projectRoot: File): Boolean {
    if (!projectRoot.exists()) return false

    val candidatePaths = listOf(
        "app/src/main/jni/Android.mk",
        "app/src/main/jni/CMakeLists.txt",
        "src/main/jni/Android.mk",
        "src/main/jni/CMakeLists.txt",
        "jni/Android.mk",
        "jni/CMakeLists.txt",
        "CMakeLists.txt",
        "Android.mk"
    )

    for (rel in candidatePaths) {
      if (File(projectRoot, rel).exists()) {
        return true
      }
    }

    // Deep search up to 4 levels for any Android.mk or CMakeLists.txt
    return try {
      projectRoot.walkTopDown()
          .maxDepth(4)
          .any { file ->
            !file.path.contains("/.git/") &&
            !file.path.contains("/build/") &&
            !file.path.contains("/.gradle/") &&
            (file.name.equals("Android.mk", ignoreCase = true) || file.name.equals("CMakeLists.txt", ignoreCase = true))
          }
    } catch (_: Exception) {
      false
    }
  }

  /**
   * Shows a friendly, accurate dialog when a project requires NDK but none is installed.
   */
  fun showNdkNotInstalledDialog(context: Context, onDismiss: () -> Unit = {}) {
    MaterialAlertDialogBuilder(context)
        .setTitle("Android NDK Required")
        .setMessage(
            "This project contains native C/C++ source code, but no valid Android NDK was found in:\n\n" +
                "${File(Environment.ANDROID_HOME, "ndk").absolutePath}\n\n" +
                "To enable native builds, please import an NDK archive via:\n" +
                "IDE Configurations > System > Android NDK > Import."
        )
        .setPositiveButton("OK") { dialog, _ ->
          dialog.dismiss()
          onDismiss()
        }
        .setCancelable(false)
        .show()
  }

  /**
   * Generates or safely updates local.properties for Gradle builds with sdk.dir and a validated
   * Gradle SDK NDK path (never writing standalone offline-ndk paths into local.properties).
   */
  fun ensureLocalProperties(
      projectRoot: File,
      activeNdk: File? = resolveGradleSdkNdk(projectRoot)?.dir
  ) {
    if (!projectRoot.exists() || !projectRoot.isDirectory) return

    val localPropsFile = File(projectRoot, "local.properties")
    val props = Properties()

    if (localPropsFile.exists()) {
      try {
        FileInputStream(localPropsFile).use { props.load(it) }
      } catch (e: Exception) {
        log.warn("Could not read existing local.properties in {}: {}", projectRoot.name, e.message)
      }
    }

    var changed = false
    val sdkPath = Environment.ANDROID_HOME?.absolutePath
    if (sdkPath != null && props.getProperty("sdk.dir") != sdkPath) {
      props.setProperty("sdk.dir", sdkPath)
      changed = true
    }

    val offlineBase = getOfflineNdkBaseDir()
    val declaredNdkVersion = readDeclaredNdkVersion(projectRoot)
    var gradleNdk = activeNdk
        ?.takeIf { !isInsideBaseDir(it, offlineBase) && isValidNdkDirectory(it) }
        ?: resolveGradleSdkNdk(projectRoot)?.dir

    // Avoid [CXX1104]: ensure selected ndk.dir Pkg.Revision matches android.ndkVersion if declared
    if (declaredNdkVersion != null) {
      val currentRev = gradleNdk?.let { readNdkSourceRevision(it) }
      if (currentRev != declaredNdkVersion) {
        val matchingDir = findSdkNdkMatchingRevision(declaredNdkVersion)
        if (matchingDir != null) {
          gradleNdk = matchingDir
        } else if (currentRev != null) {
          log.warn(
              "Clearing local.properties ndk.dir because installed revision '{}' differs from build.gradle ndkVersion '{}'",
              currentRev,
              declaredNdkVersion
          )
          gradleNdk = null
        }
      }
    }

    val hasNative = hasNativeFiles(projectRoot)
    val isOnlineNdkSkipped = getSelectedOnlineNdkVersion() == "skip"
    if (hasNative && !isOnlineNdkSkipped && gradleNdk != null && gradleNdk.exists()) {
      val ndkPath = gradleNdk.absolutePath
      if (props.getProperty("ndk.dir") != ndkPath) {
        props.setProperty("ndk.dir", ndkPath)
        changed = true
      }
    } else if (props.containsKey("ndk.dir")) {
      props.remove("ndk.dir")
      changed = true
    }

    if (changed || !localPropsFile.exists()) {
      try {
        FileOutputStream(localPropsFile).use { out ->
          props.store(out, "Generated and managed by CURSED ACS")
        }
        log.info("Updated local.properties in {} with sdk.dir and Gradle ndk.dir", projectRoot.name)
      } catch (e: Exception) {
        log.error("Failed to write local.properties in {}: {}", projectRoot.name, e.message)
      }
    }
  }

  /**
   * Returns environment variables for NDK builds.
   */
  fun getNdkEnvironment(activeNdk: File? = findActiveNdkDir()): Map<String, String> {
    val env = mutableMapOf<String, String>()
    if (activeNdk != null && activeNdk.exists()) {
      env["ANDROID_NDK_ROOT"] = activeNdk.absolutePath
      env["ANDROID_NDK_HOME"] = activeNdk.absolutePath
      env["NDK_ROOT"] = activeNdk.absolutePath
      env["NDK"] = activeNdk.absolutePath
    }
    return env
  }

  private fun readDeclaredNdkVersion(projectRoot: File): String? {
    val candidates = listOf("app/build.gradle.kts", "app/build.gradle", "build.gradle.kts", "build.gradle")
    for (rel in candidates) {
      val file = File(projectRoot, rel)
      if (!file.isFile) continue
      val match =
          runCatching {
                Regex("""\bndkVersion\s*=?\s*["']([^"']+)["']""").find(file.readText())
              }
              .getOrNull()
              ?.groupValues
              ?.getOrNull(1)
              ?.trim()
      if (!match.isNullOrEmpty()) return match
    }
    return null
  }

  private fun readNdkSourceRevision(ndkDir: File): String? {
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

  private fun findSdkNdkMatchingRevision(targetRev: String): File? {
    val base = getOnlineSdkNdkBaseDir()
    if (!base.isDirectory) return null
    val dirs = base.listFiles()?.filter { it.isDirectory && isValidNdkDirectory(it) } ?: return null
    return dirs.firstOrNull { readNdkSourceRevision(it) == targetRev }
        ?: dirs.firstOrNull { it.name == targetRev }
  }
}
