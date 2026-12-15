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

import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.SafeNdkDeleter
import com.tom.rv2ide.preferences.internal.BuildPreferences
import java.io.File
import java.io.FileInputStream
import java.util.Properties

data class ProjectToolchainRequirements(
    val requiredGradleVersion: String? = null,
    val requiredJdkMajor: Int? = null,
    val requiredJdkMinimumOnly: Boolean = true,
    val requiredOnlineNdkVersion: String? = null,
)

data class ToolchainMismatch(
    val kind: ToolchainKind,
    val requiredVersion: String,
    val activeVersion: String,
    val reason: String,
)

data class ProjectToolchainResolution(
    val requirements: ProjectToolchainRequirements,
    val policyAutoMatch: Boolean,
    val forcedGlobalForProject: Boolean,
    val effectiveGradleHome: File?,
    val effectiveGradleVersion: String?,
    val gradleMatchedProject: Boolean,
    val effectiveJdkHome: File?,
    val effectiveJdkMajor: String?,
    val jdkMatchedProject: Boolean,
    val effectiveOnlineNdkDir: File?,
    val effectiveOnlineNdkVersion: String?,
    val onlineNdkMatchedProject: Boolean,
    val mismatches: List<ToolchainMismatch>,
) {
  fun formatBuildSummaryLines(): List<String> = buildList {
    if (effectiveGradleVersion != null) {
      val tag = if (gradleMatchedProject) "project-required" else "global active"
      add("Gradle: $effectiveGradleVersion ($tag)")
    }
    if (effectiveJdkMajor != null) {
      val tag = if (jdkMatchedProject) "project-required" else "global active"
      add("JDK: $effectiveJdkMajor ($tag)")
    }
    if (effectiveOnlineNdkVersion != null) {
      val tag = if (onlineNdkMatchedProject) "project-required" else "global active"
      add("Online NDK: $effectiveOnlineNdkVersion ($tag)")
    }
  }
}

/**
 * Inspects project build configuration files (gradle-wrapper.properties, build.gradle(.kts),
 * libs.versions.toml) to detect required Gradle, JDK, and Online NDK versions, and resolves them
 * cleanly against the Multi-Version Toolchain Store without overwriting global active settings.
 */
object ProjectToolchainResolver {

  fun detectRequirements(projectRoot: File?): ProjectToolchainRequirements {
    if (projectRoot == null || !projectRoot.isDirectory) {
      return ProjectToolchainRequirements()
    }

    val gradleVer = parseWrapperGradleVersion(projectRoot)
    val buildFiles = collectInspectableFiles(projectRoot)
    val ndkVer = parseRequiredNdkVersion(buildFiles)
    val (jdkMajor, isMinimumOnly) = parseRequiredJdk(buildFiles)

    return ProjectToolchainRequirements(
        requiredGradleVersion = gradleVer,
        requiredJdkMajor = jdkMajor,
        requiredJdkMinimumOnly = isMinimumOnly,
        requiredOnlineNdkVersion = ndkVer,
    )
  }

  fun resolveForProject(projectRoot: File?): ProjectToolchainResolution {
    val reqs = detectRequirements(projectRoot)
    val autoMatch =
        try {
          BuildPreferences.projectToolchainAutoMatch
        } catch (_: Throwable) {
          true
        }
    val forcedGlobal =
        if (projectRoot != null) {
          try {
            BuildPreferences.isProjectForcedGlobalActive(projectRoot.absolutePath)
          } catch (_: Throwable) {
            false
          }
        } else {
          false
        }

    val shouldMatch = autoMatch && !forcedGlobal
    val mismatches = mutableListOf<ToolchainMismatch>()

    // 1. Resolve Gradle
    val globalGradleVer = MultiVersionToolchainManager.getActiveGradleVersion()
    val globalGradleHome =
        globalGradleVer?.let { MultiVersionToolchainManager.resolveGradleHome(it) }
            ?: MultiVersionToolchainManager.listInstalledGradle(false).firstOrNull()?.installDir?.let {
              MultiVersionToolchainManager.findGradleRootInDir(it)
            }

    var effectiveGradleHome = globalGradleHome
    var effectiveGradleVer = globalGradleVer
    var gradleMatched = false

    val reqGradle = reqs.requiredGradleVersion
    if (shouldMatch && !reqGradle.isNullOrBlank()) {
      val matchedHome = MultiVersionToolchainManager.resolveGradleHome(reqGradle)
      if (matchedHome != null) {
        effectiveGradleHome = matchedHome
        effectiveGradleVer = reqGradle
        gradleMatched = reqGradle != globalGradleVer
      } else if (reqGradle != globalGradleVer) {
        mismatches.add(
            ToolchainMismatch(
                kind = ToolchainKind.GRADLE,
                requiredVersion = reqGradle,
                activeVersion = globalGradleVer ?: "Wrapper / None",
                reason = "gradle-wrapper.properties specifies Gradle $reqGradle",
            )
        )
      }
    }

    // 2. Resolve JDK
    val globalJdkHome = MultiVersionToolchainManager.getActiveJdkHome()
    val installedJdks = MultiVersionToolchainManager.listInstalledJdks(includeSizes = false)
    val globalJdkMajor =
        installedJdks
            .firstOrNull { sameDir(it.installDir, globalJdkHome) }
            ?.let { MultiVersionToolchainManager.extractMajorJavaVersion(it.version) }
            ?: globalJdkHome?.name?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1) }

    var effectiveJdkHome = globalJdkHome
    var effectiveJdkMajor = globalJdkMajor
    var jdkMatched = false

    val reqJdk = reqs.requiredJdkMajor
    if (shouldMatch && reqJdk != null) {
      val exactMatch =
          installedJdks.firstOrNull {
            MultiVersionToolchainManager.extractMajorJavaVersion(it.version).toIntOrNull() == reqJdk
          }
      val activeMajorInt = globalJdkMajor?.toIntOrNull()

      if (!reqs.requiredJdkMinimumOnly) {
        if (exactMatch != null) {
          effectiveJdkHome = exactMatch.installDir
          effectiveJdkMajor = reqJdk.toString()
          jdkMatched = !sameDir(exactMatch.installDir, globalJdkHome)
        } else if (activeMajorInt != reqJdk) {
          mismatches.add(
              ToolchainMismatch(
                  kind = ToolchainKind.JDK,
                  requiredVersion = reqJdk.toString(),
                  activeVersion = globalJdkMajor ?: "None",
                  reason = "Project toolchain requires JDK $reqJdk",
              )
          )
        }
      } else {
        // Minimum JDK (e.g. AGP 8+ requires >= 17)
        if (activeMajorInt != null && activeMajorInt >= reqJdk) {
          // Global active already satisfies minimum
        } else {
          val compatible =
              installedJdks.firstOrNull {
                (MultiVersionToolchainManager.extractMajorJavaVersion(it.version).toIntOrNull() ?: 0) >= reqJdk
              }
          if (compatible != null) {
            val compatMajor = MultiVersionToolchainManager.extractMajorJavaVersion(compatible.version)
            effectiveJdkHome = compatible.installDir
            effectiveJdkMajor = compatMajor
            jdkMatched = true
          } else {
            mismatches.add(
                ToolchainMismatch(
                    kind = ToolchainKind.JDK,
                    requiredVersion = reqJdk.toString(),
                    activeVersion = globalJdkMajor ?: "None",
                    reason = "Project configuration requires JDK $reqJdk+",
                )
            )
          }
        }
      }
    }

    // 3. Resolve Online NDK (STRICTLY inside $ANDROID_HOME/ndk — NEVER $HOME/offline-ndk)
    val onlineNdkBase = NdkResolver.getOnlineSdkNdkBaseDir()
    val globalOnlineNdkVer = MultiVersionToolchainManager.getActiveOnlineNdkVersion()
    val globalOnlineNdkDir =
        globalOnlineNdkVer?.let { File(onlineNdkBase, it) }?.takeIf { SafeNdkDeleter.isValidNdkDir(it) }

    var effectiveOnlineNdkDir = globalOnlineNdkDir
    var effectiveOnlineNdkVer = globalOnlineNdkVer
    var ndkMatched = false

    val reqNdk = reqs.requiredOnlineNdkVersion
    if (shouldMatch && !reqNdk.isNullOrBlank()) {
      val exactNdkDir = File(onlineNdkBase, reqNdk)
      if (SafeNdkDeleter.isValidNdkDir(exactNdkDir)) {
        effectiveOnlineNdkDir = exactNdkDir
        effectiveOnlineNdkVer = reqNdk
        ndkMatched = !reqNdk.equals(globalOnlineNdkVer, ignoreCase = true)
      } else if (!reqNdk.equals(globalOnlineNdkVer, ignoreCase = true)) {
        mismatches.add(
            ToolchainMismatch(
                kind = ToolchainKind.ONLINE_NDK,
                requiredVersion = reqNdk,
                activeVersion = globalOnlineNdkVer ?: "None",
                reason = "build.gradle specifies ndkVersion \"$reqNdk\"",
            )
        )
      }
    }

    return ProjectToolchainResolution(
        requirements = reqs,
        policyAutoMatch = autoMatch,
        forcedGlobalForProject = forcedGlobal,
        effectiveGradleHome = effectiveGradleHome,
        effectiveGradleVersion = effectiveGradleVer,
        gradleMatchedProject = gradleMatched,
        effectiveJdkHome = effectiveJdkHome,
        effectiveJdkMajor = effectiveJdkMajor,
        jdkMatchedProject = jdkMatched,
        effectiveOnlineNdkDir = effectiveOnlineNdkDir,
        effectiveOnlineNdkVersion = effectiveOnlineNdkVer,
        onlineNdkMatchedProject = ndkMatched,
        mismatches = mismatches,
    )
  }

  fun resolveEffectiveGradleHome(projectRoot: File?): File? =
      resolveForProject(projectRoot).effectiveGradleHome

  fun resolveEffectiveJdkHome(projectRoot: File?): File? =
      resolveForProject(projectRoot).effectiveJdkHome

  fun resolveEffectiveOnlineNdkDir(projectRoot: File?): File? =
      resolveForProject(projectRoot).effectiveOnlineNdkDir

  fun findMismatches(projectRoot: File?): List<ToolchainMismatch> =
      resolveForProject(projectRoot).mismatches

  // ---------------------------------------------------------------------------
  // Parsing Helpers
  // ---------------------------------------------------------------------------

  private fun parseWrapperGradleVersion(projectRoot: File): String? {
    val propsFile = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
    if (!propsFile.isFile) return null
    return try {
      val props = Properties()
      FileInputStream(propsFile).use { props.load(it) }
      val distUrl = props.getProperty("distributionUrl")?.trim() ?: return null
      Regex("""gradle-([0-9]+(?:\.[0-9]+)+(?:-[a-zA-Z0-9.]+)?)-(?:bin|all)""")
          .find(distUrl)
          ?.groupValues
          ?.get(1)
    } catch (_: Throwable) {
      null
    }
  }

  private fun collectInspectableFiles(projectRoot: File): List<File> {
    val files = linkedSetOf<File>()
    val direct = listOf(
        "build.gradle",
        "build.gradle.kts",
        "app/build.gradle",
        "app/build.gradle.kts",
        "core/app/build.gradle",
        "core/app/build.gradle.kts",
        "gradle/libs.versions.toml",
    )
    direct.forEach { rel ->
      val f = File(projectRoot, rel)
      if (f.isFile) files.add(f)
    }

    // First-level submodules
    projectRoot.listFiles()?.forEach { sub ->
      if (sub.isDirectory && !sub.name.startsWith(".") && sub.name != "build") {
        listOf("build.gradle", "build.gradle.kts").forEach { name ->
          val bf = File(sub, name)
          if (bf.isFile && files.size < 20) files.add(bf)
        }
      }
    }
    return files.toList()
  }

  private fun parseRequiredNdkVersion(files: List<File>): String? {
    val regex = Regex("""ndkVersion\s*(?:=|\s)\s*["']([0-9]+(?:\.[0-9]+)+)["']""")
    for (file in files) {
      if (file.name.endsWith(".toml")) continue
      try {
        val content = file.readText()
        val match = regex.find(content)
        if (match != null) return match.groupValues[1].trim()
      } catch (_: Throwable) {}
    }
    return null
  }

  private fun parseRequiredJdk(files: List<File>): Pair<Int?, Boolean> {
    var explicitToolchain: Int? = null
    var maxCompatJava: Int? = null
    var agpMajor: Int? = null

    val toolchainRegex = Regex("""(?:jvmToolchain|JavaLanguageVersion\.of)\s*\(\s*(\d+)\s*\)""")
    val javaVerRegex = Regex("""JavaVersion\.VERSION_(\d+(?:_\d+)?)""")
    val jvmTargetRegex = Regex("""jvmTarget\s*(?:=|\s)\s*["'](?:1\.)?(\d+)["']""")
    val agpRegex1 = Regex("""com\.android\.(?:application|library)["']?\s*(?:version\s*["']|:)\s*(\d+)\.\d+""")
    val agpRegex2 = Regex("""com\.android\.tools\.build:gradle:(\d+)\.\d+""")
    val agpTomlRegex = Regex("""agp\s*=\s*["'](\d+)\.\d+""")

    for (file in files) {
      try {
        val text = file.readText()

        toolchainRegex.findAll(text).forEach { m ->
          val v = m.groupValues[1].toIntOrNull()
          if (v != null && (explicitToolchain == null || v > explicitToolchain!!)) {
            explicitToolchain = v
          }
        }

        javaVerRegex.findAll(text).forEach { m ->
          val raw = m.groupValues[1].removePrefix("1_")
          val v = raw.toIntOrNull()
          if (v != null && (maxCompatJava == null || v > maxCompatJava!!)) {
            maxCompatJava = v
          }
        }

        jvmTargetRegex.findAll(text).forEach { m ->
          val v = m.groupValues[1].toIntOrNull()
          if (v != null && (maxCompatJava == null || v > maxCompatJava!!)) {
            maxCompatJava = v
          }
        }

        listOf(agpRegex1, agpRegex2, agpTomlRegex).forEach { r ->
          r.findAll(text).forEach { m ->
            val v = m.groupValues[1].toIntOrNull()
            if (v != null && (agpMajor == null || v > agpMajor!!)) {
              agpMajor = v
            }
          }
        }
      } catch (_: Throwable) {}
    }

    if (explicitToolchain != null) {
      return explicitToolchain to false
    }

    val agpMinJdk = when {
      agpMajor != null && agpMajor!! >= 9 -> 17
      agpMajor != null && agpMajor!! >= 8 -> 17
      else -> null
    }

    val resolvedMin = listOfNotNull(agpMinJdk, maxCompatJava).maxOrNull()
    return resolvedMin to true
  }

  private fun sameDir(a: File?, b: File?): Boolean {
    if (a == null || b == null) return false
    return try {
      a.canonicalPath == b.canonicalPath
    } catch (_: Throwable) {
      a.absolutePath == b.absolutePath
    }
  }
}
