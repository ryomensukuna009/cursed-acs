/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.builder.gradle

import com.tom.rv2ide.builder.common.BuildLogBus
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.toolchain.ProjectToolchainResolver
import com.tom.rv2ide.utils.Environment
import java.io.File
import org.slf4j.LoggerFactory

/**
 * Isolated Gradle build lifecycle coordinator.
 *
 * Handles Gradle-only distribution selection, AGP <-> Gradle compatibility enforcement, malformed
 * wrapper cache healing, stale `jars-9` lock cleanup, and Gradle-specific error diagnosis without
 * touching Offline NDK toolchains.
 */
object GradleBuildCoordinator {

  private val log = LoggerFactory.getLogger(GradleBuildCoordinator::class.java)

  data class PreFlightReport(
      val repairedWrapperDirs: List<String> = emptyList(),
      val clearedLockFiles: List<String> = emptyList(),
      val resolvedGradleHome: File? = null,
      val resolvedGradleVersion: String? = null,
      val autoSwitchedReason: String? = null,
  )

  /**
   * Maps AGP version (e.g. `8.13.0`) to the minimum Gradle version required so classpath JAR
   * instrumentation (such as multi-release `bcprov-jdk18on-1.79.jar`) succeeds cleanly under JDK 17.
   */
  fun minimumGradleForAgp(agpVersion: String?): String? {
    if (agpVersion.isNullOrBlank()) return null
    val parts = agpVersion.trim().split('.')
    val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return when {
      major > 8 -> "8.13"
      major == 8 && minor >= 13 -> "8.13"
      major == 8 && minor >= 11 -> "8.11.1"
      major == 8 && minor >= 9 -> "8.10.2"
      major == 8 && minor >= 7 -> "8.9"
      major == 8 && minor >= 5 -> "8.7"
      major == 8 -> "8.0"
      else -> null
    }
  }

  fun compareVersions(a: String?, b: String?): Int {
    if (a.isNullOrBlank() && b.isNullOrBlank()) return 0
    if (a.isNullOrBlank()) return -1
    if (b.isNullOrBlank()) return 1
    val pa = a.trim().split('.', '-').mapNotNull { it.toIntOrNull() }
    val pb = b.trim().split('.', '-').mapNotNull { it.toIntOrNull() }
    val max = maxOf(pa.size, pb.size)
    for (i in 0 until max) {
      val va = pa.getOrElse(i) { 0 }
      val vb = pb.getOrElse(i) { 0 }
      if (va != vb) return va.compareTo(vb)
    }
    return 0
  }

  /**
   * Repairs broken wrapper extract directories (e.g. `wrapper/dists/gradle-8.13-bin/gradle-8.13`
   * missing its random hash parent dir, which causes Gradle Tooling API to fail with
   * "A Gradle distribution must contain exactly one subdirectory") and cleans stale `jars-9.lock` /
   * truncated cache artifacts left by crashed JAR instrumentation runs.
   */
  fun runPreFlightHousekeeping(
      projectRoot: File?,
      gradleUserHome: File = Environment.GRADLE_USER_HOME ?: File(Environment.HOME ?: File("/"), ".gradle"),
  ): PreFlightReport {
    val repairedWrappers = repairFlattenedWrapperDistributions(gradleUserHome)
    val clearedLocks = clearStaleJarCacheLocks(gradleUserHome)

    var selectedHome = runCatching { MultiVersionToolchainManager.getActiveGradleHome() }.getOrNull()
    var selectedVersion = selectedHome?.name
    var switchReason: String? = null

    if (projectRoot != null && projectRoot.isDirectory) {
      val req = ProjectToolchainResolver.resolveForProject(projectRoot).requirements
      val agpVersion = parseAgpVersion(projectRoot)
      val requiredMinGradle = minimumGradleForAgp(agpVersion) ?: req.requiredGradleVersion
      val currentVer = selectedVersion
      val isTooOldForAgp =
          requiredMinGradle != null &&
              (currentVer == null || compareVersions(currentVer, requiredMinGradle) < 0)

      if (isTooOldForAgp) {
        val candidate = findCompatibleInstalledGradle(requiredMinGradle!!)
        if (candidate != null) {
          selectedHome = candidate.second
          selectedVersion = candidate.first
          switchReason =
              "Auto-selected compatible Gradle ${candidate.first} for AGP ${agpVersion ?: "project"} (active $currentVer was < $requiredMinGradle)"
          BuildLogBus.emit("gradle", switchReason)
          log.info(switchReason)
        }
      }
    }

    return PreFlightReport(
        repairedWrapperDirs = repairedWrappers,
        clearedLockFiles = clearedLocks,
        resolvedGradleHome = selectedHome,
        resolvedGradleVersion = selectedVersion,
        autoSwitchedReason = switchReason,
    )
  }

  /**
   * Finds the best installed Gradle in `MultiVersionToolchainManager` satisfying `>= minVersion`,
   * preferring exact match first and otherwise the closest newer compatible version.
   */
  fun findCompatibleInstalledGradle(minVersion: String): Pair<String, File>? {
    val installed =
        runCatching { MultiVersionToolchainManager.listInstalledGradle(includeSizes = false) }
            .getOrDefault(emptyList())
    val valid =
        installed
            .filter {
              it.isValid &&
                  File(it.installDir, "bin/gradle").exists() &&
                  compareVersions(it.version, minVersion) >= 0
            }
            .sortedWith { a, b -> compareVersions(a.version, b.version) }
    val match = valid.firstOrNull() ?: return null
    return match.version to match.installDir
  }

  /** Extracts AGP version from `gradle/libs.versions.toml` or top-level `build.gradle(.kts)`. */
  fun parseAgpVersion(projectRoot: File): String? {
    val toml = File(projectRoot, "gradle/libs.versions.toml")
    if (toml.isFile) {
      runCatching {
        val text = toml.readText()
        Regex("""^\s*agp\s*=\s*"([0-9]+\.[0-9]+(?:\.[0-9]+)?[^"]*)"""", RegexOption.MULTILINE)
            .find(text)?.groupValues?.getOrNull(1)?.let { return it }
      }
    }
    listOf("build.gradle.kts", "build.gradle").forEach { name ->
      val f = File(projectRoot, name)
      if (f.isFile) {
        runCatching {
          val text = f.readText()
          Regex("""com\.android\.application["']?\s*(?:version\s*)?["']([0-9]+\.[0-9]+(?:\.[0-9]+)?[^"']*)["']""")
              .find(text)?.groupValues?.getOrNull(1)?.let { return it }
          Regex("""com\.android\.tools\.build:gradle:([0-9]+\.[0-9]+(?:\.[0-9]+)?[^"'\s]*)""")
              .find(text)?.groupValues?.getOrNull(1)?.let { return it }
        }
      }
    }
    return null
  }

  /**
   * Fixes malformed wrapper distributions under `<gradleUserHome>/wrapper/dists/gradle-*-bin` where
   * a folder like `gradle-8.13` sits directly inside `gradle-8.13-bin/` instead of inside a hash
   * directory `<hash>/gradle-8.13/`. If it has no hash wrapper and no `.ok` marker, moves it or
   * removes the broken shell folder so Gradle wrapper / Tooling API doesn't abort.
   */
  fun repairFlattenedWrapperDistributions(gradleUserHome: File): List<String> {
    val distsDir = File(gradleUserHome, "wrapper/dists")
    if (!distsDir.isDirectory) return emptyList()
    val fixed = mutableListOf<String>()
    val distGroups = distsDir.listFiles()?.filter { it.isDirectory } ?: return emptyList()
    for (groupDir in distGroups) {
      val children = groupDir.listFiles() ?: continue
      for (child in children) {
        if (!child.isDirectory) continue
        // Normal Gradle wrapper hash directories are 20-32 alphanumeric chars and never start with "gradle-"
        if (child.name.startsWith("gradle-")) {
          // A direct "gradle-X.Y" folder inside "gradle-X.Y-bin/" breaks Gradle wrapper checksum layout!
          val hashSub = File(groupDir, "local_${child.name.hashCode().toUInt().toString(16)}")
          val destHome = File(hashSub, child.name)
          if (!hashSub.exists() && File(child, "bin/gradle").isFile && File(child, "lib").isDirectory) {
            val oldPath = child.absolutePath
            if (hashSub.mkdirs() && child.renameTo(destHome)) {
              runCatching {
                val okFile = File(hashSub, "${child.name}-bin.zip.ok")
                if (!okFile.exists()) okFile.createNewFile()
              }
              runCatching {
                val configured = BuildPreferences.gradleInstallationDir.trim()
                if (configured == oldPath) {
                  BuildPreferences.gradleInstallationDir = destHome.absolutePath
                }
              }
              fixed.add("Wrapped flattened dist into ${hashSub.name}/${child.name}")
              continue
            }
          }
          // Otherwise remove invalid direct folder so wrapper does not fail immediately
          if (child.deleteRecursively()) {
            fixed.add("Removed malformed wrapper dir ${groupDir.name}/${child.name}")
          }
        }
      }
    }
    return fixed
  }

  /**
   * Clears orphaned `jars-9.lock` / zero-byte `.jar` files in `<gradleUserHome>/caches/jars-9` when
   * no active Gradle daemon holds them, preventing sticky `Failed to create Jar file` errors.
   */
  fun clearStaleJarCacheLocks(gradleUserHome: File): List<String> {
    val jarsDir = File(gradleUserHome, "caches/jars-9")
    if (!jarsDir.isDirectory) return emptyList()
    val cleared = mutableListOf<String>()
    val lockFile = File(jarsDir, "jars-9.lock")
    // Only remove lock if stale (> 30s untouched) or empty leftover
    if (lockFile.isFile && System.currentTimeMillis() - lockFile.lastModified() > 30_000L) {
      if (lockFile.delete()) {
        cleared.add(lockFile.name)
      }
    }
    // Remove empty 0-byte instrumented jar directories left by aborted Gradle runs,
    // plus incomplete remapped init-script caches (e.g. init.receipt with missing closure classes)
    jarsDir.listFiles()?.forEach { sub ->
      if (sub.isDirectory) {
        val entries = sub.listFiles()
        if (entries != null && entries.any { it.isFile && it.extension == "jar" && it.length() == 0L }) {
          if (sub.deleteRecursively()) {
            cleared.add("0-byte-jar:${sub.name}")
          }
          return@forEach
        }
        val initSub = File(sub, "init")
        val initReceipt = File(sub, "init.receipt")
        if (initSub.isDirectory && initReceipt.isFile) {
          val initClasses = initSub.listFiles()?.map { it.name }.orEmpty()
          val hasRootLoggerInit = initClasses.any { it.startsWith("ide_logger_init_") && !it.contains('$') && it.endsWith(".class") }
          val hasClosure1 = initClasses.any { it.startsWith("ide_logger_init_") && it.contains("\$_run_closure1.class") }
          if (initClasses.isEmpty() || (hasRootLoggerInit && !hasClosure1)) {
            if (sub.deleteRecursively()) {
              cleared.add("corrupt-init-cache:${sub.name}")
            }
          }
        }
      }
    }
    return cleared
  }

  /** Diagnoses common Gradle failure messages into actionable fix hints without mutating files. */
  fun diagnoseBuildFailure(errorOutput: String): String? {
    val text = errorOutput
    return when {
      text.contains("Failed to create Jar file") && text.contains("bcprov") ->
          "AGP 8.13+ requires Gradle 8.13+ (older Gradle fails instrumenting bcprov-jdk18on). Switch active Gradle to 8.13 via Packages Configurations."
      text.contains("ide_logger_init_") && (text.contains("NoClassDefFoundError") || text.contains("ClassNotFoundException")) ->
          "Corrupt Gradle init-script cache detected in ~/.gradle/caches/jars-9. Rebuild or Clear Build Cache to regenerate cleanly."
      text.contains("A Gradle distribution must contain exactly one subdirectory") ->
          "Corrupt Gradle wrapper distribution directory detected in ~/.gradle/wrapper/dists. Retry build to clean automatically."
      text.contains("[CXX1104]") ->
          "NDK source.properties Pkg.Revision disagrees with android.ndkVersion in build.gradle. Sync NDK version or remove mismatched ndkVersion."
      else -> null
    }
  }
}
