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

import android.content.Context
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.utils.BuildLogErrorExtractor
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ProjectParsedRequirements(
    val hasGradleRoot: Boolean,
    val hasAndroidGradlePlugin: Boolean,
    val hasNativeSourcesOrScripts: Boolean,
    val hasExternalNativeBuild: Boolean,
    val hasAndroidMk: Boolean,
    val hasApplicationMk: Boolean,
    val hasCmakeLists: Boolean,
    val agpVersion: String? = null,
    val gradleWrapperVersion: String? = null,
    val kotlinPluginVersion: String? = null,
    val hasExplicitKotlinAndroidPlugin: Boolean = false,
    val compileSdk: Int? = null,
    val targetSdk: Int? = null,
    val minSdk: Int? = null,
    val buildToolsVersion: String? = null,
    val javaCompatibilityMajor: Int? = null,
    val ndkVersion: String? = null,
    val cmakeVersion: String? = null,
    val abiFilters: List<String> = emptyList(),
    val appAbi: List<String> = emptyList(),
    val localPropertiesSdkDir: String? = null,
    val localPropertiesNdkDir: String? = null,
    val gradlePropertiesJavaHome: String? = null,
    val gradlePropertiesJvmArgs: String? = null,
    val gradlePropertiesAapt2Override: String? = null,
    val manifestPackage: String? = null,
    val modulesMissingNamespace: List<String> = emptyList(),
    val androidMkPaths: List<String> = emptyList(),
    val applicationMkPaths: List<String> = emptyList(),
    val fingerprintHash: String = "",
    val includedModules: List<String> = emptyList(),
    val hasForeignLocalPropertiesKeys: Boolean = false,
    val needsJvmHeapOrEncodingRepair: Boolean = false,
    val needsSuppressUnsupportedCompileSdk: Boolean = false,
    val gradleFilesWithJcenterOrMissingRepos: List<String> = emptyList(),
    val unauthenticatedGithubMavenFiles: List<String> = emptyList(),
    val invalidResourceFiles: List<String> = emptyList(),
)

data class MissingPackageSpec(
    val category: String,
    val version: String,
    val displayName: String,
    val reason: String,
    val estimatedSizeMb: Int,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("category", category)
        put("version", version)
        put("displayName", displayName)
        put("reason", reason)
        put("estimatedSizeMb", estimatedSizeMb)
      }
}

data class ConfigActionSpec(
    val id: String,
    val title: String,
    val detail: String,
    val target: String,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("id", id)
        put("title", title)
        put("detail", detail)
        put("target", target)
      }
}

data class InstalledToolchainInventory(
    val installedJdkMajors: List<Int>,
    val activeJdkMajor: Int?,
    val installedGradleVersions: List<String>,
    val activeGradleVersion: String?,
    val installedOnlineNdks: List<String>,
    val activeOnlineNdk: String?,
    val installedOfflineNdks: List<String>,
    val activeOfflineNdk: String?,
    val installedSdkPlatforms: List<Int>,
    val installedBuildTools: List<String>,
    val installedCmakeVersions: List<String>,
    val aapt2Ready: Boolean,
    val aapt2Path: String?,
    val sdkLicensesAccepted: Boolean,
    val currentIdeBuildMode: String,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("currentIdeBuildMode", currentIdeBuildMode)
        put("activeJdkMajor", activeJdkMajor ?: JSONObject.NULL)
        put("installedJdkMajors", JSONArray(installedJdkMajors))
        put("activeGradleVersion", activeGradleVersion ?: JSONObject.NULL)
        put("installedGradleVersions", JSONArray(installedGradleVersions))
        put("activeOnlineNdk", activeOnlineNdk ?: JSONObject.NULL)
        put("installedOnlineNdks", JSONArray(installedOnlineNdks))
        put("activeOfflineNdk", activeOfflineNdk ?: JSONObject.NULL)
        put("installedOfflineNdks", JSONArray(installedOfflineNdks))
        put("installedSdkPlatforms", JSONArray(installedSdkPlatforms))
        put("installedBuildTools", JSONArray(installedBuildTools))
        put("installedCmakeVersions", JSONArray(installedCmakeVersions))
        put("aapt2Ready", aapt2Ready)
        put("aapt2Path", aapt2Path ?: JSONObject.NULL)
        put("sdkLicensesAccepted", sdkLicensesAccepted)
      }
}

data class SavedAutoConfigState(
    val fingerprintHash: String,
    val detectedMode: String,
    val configuredBuildMode: String,
    val jdkVersion: String?,
    val gradleVersion: String?,
    val ndkVersion: String?,
    val compileSdk: Int?,
    val dontAskAgain: Boolean,
    val configuredAtMs: Long,
)

data class ProjectToolchainPlan(
    val projectRoot: File,
    val detectedMode: DetectedBuildMode,
    val requirements: ProjectParsedRequirements,
    val targetVersions: ResolvedTargetVersions,
    val inventory: InstalledToolchainInventory,
    val missingPackages: List<MissingPackageSpec>,
    val configActions: List<ConfigActionSpec>,
    val mismatches: List<String>,
    val savedState: SavedAutoConfigState?,
    val analysisDurationMs: Long,
) {
  val totalEstimatedDownloadMb: Int
    get() = missingPackages.sumOf { it.estimatedSizeMb }

  val isBuildModeMismatch: Boolean
    get() {
      val ideOffline = inventory.currentIdeBuildMode == "OFFLINE_NDK"
      return (detectedMode == DetectedBuildMode.OFFLINE_NDK && !ideOffline) ||
          (detectedMode != DetectedBuildMode.OFFLINE_NDK && ideOffline)
    }

  val needsConfigurationOrFix: Boolean
    get() = isBuildModeMismatch || missingPackages.isNotEmpty() || configActions.isNotEmpty() || mismatches.isNotEmpty()

  val matchesVerifiedSavedState: Boolean
    get() =
        savedState != null &&
            savedState.fingerprintHash == requirements.fingerprintHash &&
            !needsConfigurationOrFix

  val shouldPromptOnOpen: Boolean
    get() {
      if (savedState?.dontAskAgain == true && savedState.fingerprintHash == requirements.fingerprintHash) {
        return false
      }
      if (matchesVerifiedSavedState) return false
      return needsConfigurationOrFix || savedState == null
    }

  fun toJson(): JSONObject =
      JSONObject().apply {
        put("projectRoot", projectRoot.absolutePath)
        put("projectName", projectRoot.name)
        put("detectedMode", detectedMode.name)
        put("detectedModeLabel", detectedMode.displayName)
        put("analysisDurationMs", analysisDurationMs)
        put("needsConfigurationOrFix", needsConfigurationOrFix)
        put("isBuildModeMismatch", isBuildModeMismatch)
        put("totalEstimatedDownloadMb", totalEstimatedDownloadMb)
        put(
            "requirements",
            JSONObject().apply {
              put("agpVersion", requirements.agpVersion ?: JSONObject.NULL)
              put("gradleWrapperVersion", requirements.gradleWrapperVersion ?: JSONObject.NULL)
              put("kotlinPluginVersion", requirements.kotlinPluginVersion ?: JSONObject.NULL)
              put("hasExplicitKotlinAndroidPlugin", requirements.hasExplicitKotlinAndroidPlugin)
              put("compileSdk", requirements.compileSdk ?: JSONObject.NULL)
              put("targetSdk", requirements.targetSdk ?: JSONObject.NULL)
              put("minSdk", requirements.minSdk ?: JSONObject.NULL)
              put("buildToolsVersion", requirements.buildToolsVersion ?: JSONObject.NULL)
              put("javaCompatibilityMajor", requirements.javaCompatibilityMajor ?: JSONObject.NULL)
              put("ndkVersion", requirements.ndkVersion ?: JSONObject.NULL)
              put("cmakeVersion", requirements.cmakeVersion ?: JSONObject.NULL)
              put("abiFilters", JSONArray(requirements.abiFilters))
              put("appAbi", JSONArray(requirements.appAbi))
              put("localPropertiesSdkDir", requirements.localPropertiesSdkDir ?: JSONObject.NULL)
              put("localPropertiesNdkDir", requirements.localPropertiesNdkDir ?: JSONObject.NULL)
              put("gradlePropertiesJavaHome", requirements.gradlePropertiesJavaHome ?: JSONObject.NULL)
              put("gradlePropertiesAapt2Override", requirements.gradlePropertiesAapt2Override ?: JSONObject.NULL)
              put("manifestPackage", requirements.manifestPackage ?: JSONObject.NULL)
              put("modulesMissingNamespace", JSONArray(requirements.modulesMissingNamespace))
              put("fingerprintHash", requirements.fingerprintHash)
            },
        )
        put(
            "recommendedTarget",
            JSONObject().apply {
              put("agpRule", targetVersions.compatibilityRule.agpRangeLabel)
              put("targetGradleVersion", targetVersions.targetGradleVersion)
              put("targetJdkMajor", targetVersions.targetJdkMajor)
              put("defaultNdkVersion", targetVersions.defaultNdkVersion ?: JSONObject.NULL)
              put("agpBuiltInKotlin", targetVersions.agpBuiltInKotlin)
            },
        )
        put("installedInventory", inventory.toJson())
        put("missingPackages", JSONArray().apply { missingPackages.forEach { put(it.toJson()) } })
        put("configActions", JSONArray().apply { configActions.forEach { put(it.toJson()) } })
        put("mismatches", JSONArray(mismatches))
      }
}

/**
 * Fast, bounded Dispatchers.IO project analyzer that fingerprints build system, DSL/TOML/NDK
 * requirements, and on-device installed packages without touching the Main Thread.
 */
object ProjectAutoConfigAnalyzer {

  private const val MAX_SCAN_DEPTH = 4
  private const val MAX_INSPECTED_FILES = 64

  private val SKIPPED_DIRS =
      setOf(
          "build",
          ".gradle",
          ".git",
          ".work",
          ".acs",
          ".cxx",
          ".externalNativeBuild",
          ".idea",
          "captures",
          "node_modules",
      )

  private fun shouldSkipDir(dir: File): Boolean {
    val name = dir.name
    if (name in SKIPPED_DIRS) return true
    if (name.startsWith("Dump", ignoreCase = true)) return true
    return false
  }

  suspend fun analyze(context: Context, projectRoot: File): ProjectToolchainPlan =
      withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val reqs = parseRequirements(projectRoot)
        val detectedMode = classifyBuildMode(projectRoot, reqs)
        val inventory = collectInventory(context)
        val targetVersions =
            ToolchainCompatibilityMatrix.resolveTargetToolchain(
                agpVersion = reqs.agpVersion,
                wrapperGradleVersion = reqs.gradleWrapperVersion,
                projectJavaMajor = reqs.javaCompatibilityMajor,
                installedGradleVersions = inventory.installedGradleVersions,
                installedJdkMajors = inventory.installedJdkMajors,
            )

        val missingPackages = mutableListOf<MissingPackageSpec>()
        val configActions = mutableListOf<ConfigActionSpec>()
        val mismatches = mutableListOf<String>()

        if (detectedMode == DetectedBuildMode.OFFLINE_NDK) {
          analyzeOfflineNdkPlan(projectRoot, reqs, inventory, missingPackages, configActions, mismatches)
        } else {
          analyzeGradlePlan(projectRoot, detectedMode, reqs, targetVersions, inventory, missingPackages, configActions, mismatches)
        }

        val savedState = loadSavedState(projectRoot)
        val durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

        ProjectToolchainPlan(
            projectRoot = projectRoot,
            detectedMode = detectedMode,
            requirements = reqs,
            targetVersions = targetVersions,
            inventory = inventory,
            missingPackages = missingPackages,
            configActions = configActions,
            mismatches = mismatches,
            savedState = savedState,
            analysisDurationMs = durationMs,
        )
      }

  fun loadSavedState(projectRoot: File): SavedAutoConfigState? {
    val stateFile = File(projectRoot, ".acs/autoconfig_state.json")
    if (!stateFile.isFile) return null
    return runCatching {
      val json = JSONObject(stateFile.readText(Charsets.UTF_8))
      SavedAutoConfigState(
          fingerprintHash = json.optString("fingerprintHash", ""),
          detectedMode = json.optString("detectedMode", ""),
          configuredBuildMode = json.optString("configuredBuildMode", ""),
          jdkVersion = json.optString("jdkVersion", "").takeIf { it.isNotBlank() },
          gradleVersion = json.optString("gradleVersion", "").takeIf { it.isNotBlank() },
          ndkVersion = json.optString("ndkVersion", "").takeIf { it.isNotBlank() },
          compileSdk = if (json.has("compileSdk") && !json.isNull("compileSdk")) json.optInt("compileSdk") else null,
          dontAskAgain = json.optBoolean("dontAskAgain", false),
          configuredAtMs = json.optLong("configuredAtMs", 0L),
      )
    }.getOrNull()
  }

  fun saveState(
      projectRoot: File,
      plan: ProjectToolchainPlan,
      configuredBuildMode: String,
      jdkVersion: String?,
      gradleVersion: String?,
      ndkVersion: String?,
      dontAskAgain: Boolean = false,
  ) {
    val acsDir = File(projectRoot, ".acs").apply { mkdirs() }
    ensureIgnoredPatterns(projectRoot)
    val obj =
        JSONObject().apply {
          put("fingerprintHash", plan.requirements.fingerprintHash)
          put("detectedMode", plan.detectedMode.name)
          put("configuredBuildMode", configuredBuildMode)
          put("jdkVersion", jdkVersion ?: JSONObject.NULL)
          put("gradleVersion", gradleVersion ?: JSONObject.NULL)
          put("ndkVersion", ndkVersion ?: JSONObject.NULL)
          put("compileSdk", plan.requirements.compileSdk ?: JSONObject.NULL)
          put("dontAskAgain", dontAskAgain)
          put("configuredAtMs", System.currentTimeMillis())
        }
    File(acsDir, "autoconfig_state.json").writeText(obj.toString(2), Charsets.UTF_8)
  }

  fun ensureIgnoredPatterns(projectRoot: File) {
    // Never add .acs/ or .acs/logs/ into .acsignore; clean up any legacy entries instead.
    BuildLogErrorExtractor.removeLogsIgnoreFromAcsIgnore(projectRoot)
    val gitIgnore = File(projectRoot, ".gitignore")
    if (gitIgnore.isFile || File(projectRoot, ".git").isDirectory) {
      runCatching {
        val current = if (gitIgnore.isFile) gitIgnore.readText() else ""
        if (!current.contains(".acs/autoconfig_backup/") && !current.contains(".acs/")) {
          val prefix = if (current.isNotBlank() && !current.endsWith("\n")) "$current\n" else current
          gitIgnore.writeText("$prefix.acs/autoconfig_backup/\n.acs/autoconfig_state.json\n.acs/logs/\n", Charsets.UTF_8)
        } else if (!current.contains(".acs/logs/") && !current.contains(".acs/")) {
          val prefix = if (current.isNotBlank() && !current.endsWith("\n")) "$current\n" else current
          gitIgnore.writeText("$prefix.acs/logs/\n", Charsets.UTF_8)
        }
      }
    }
  }

  /**
   * Parses all Gradle module directories declared via `include(...)` in `settings.gradle(.kts)`
   * (plus `project(':mod').projectDir = ...` overrides).
   */
  fun parseIncludedModuleDirs(projectRoot: File): List<File> {
    val settingsFile =
        File(projectRoot, "settings.gradle.kts").takeIf { it.isFile }
            ?: File(projectRoot, "settings.gradle").takeIf { it.isFile }
            ?: return emptyList()
    val raw = runCatching { settingsFile.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
    val stripped =
        raw.lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")

    val modulePaths = linkedSetOf<String>()
    // Single or multi-line include(...) calls
    Regex("""\binclude\s*(?:\(([\s\S]*?)\)|([^\r\n;]+))""").findAll(stripped).forEach { m ->
      val body = m.groupValues[1].ifBlank { m.groupValues[2] }
      Regex("""["'](:[^"']+|[^"':,\s][^"']*)["']""").findAll(body).forEach { qm ->
        val rawMod = qm.groupValues[1].trim()
        if (rawMod.isNotEmpty() && !rawMod.contains("http")) {
          modulePaths.add(if (rawMod.startsWith(":")) rawMod else ":$rawMod")
        }
      }
    }

    val customDirs = HashMap<String, File>()
    Regex("""project\s*\(\s*["']([^"']+)["']\s*\)\.projectDir\s*=\s*(?:File|file)\s*\(\s*["']([^"']+)["']\s*\)""")
        .findAll(stripped)
        .forEach { m ->
          val modPath = m.groupValues[1].trim()
          val rel = m.groupValues[2].trim()
          val f = File(rel)
          customDirs[modPath] = if (f.isAbsolute) f else File(projectRoot, rel)
        }

    val dirs = linkedSetOf<File>()
    for (modPath in modulePaths) {
      val resolved =
          customDirs[modPath]
              ?: File(projectRoot, modPath.removePrefix(":").replace(':', File.separatorChar))
      if (resolved.isDirectory) {
        dirs.add(resolved)
      }
    }
    return dirs.toList()
  }

  /**
   * Scans all module `src/<sourceSet>/res/` (and root `res/`) directories across the project
   * for invalid Android file-based resource filenames (double extensions like `.png.jpg`, uppercase,
   * spaces, hyphens, symbols).
   */
  fun findInvalidResourceFiles(projectRoot: File): List<File> {
    val resDirs = linkedSetOf<File>()
    val rootRes = File(projectRoot, "res")
    if (rootRes.isDirectory) resDirs.add(rootRes)

    val moduleCandidates = (listOf(projectRoot) + parseIncludedModuleDirs(projectRoot) +
        projectRoot.listFiles().orEmpty().filter { it.isDirectory && !shouldSkipDir(it) }).distinct()
    for (mod in moduleCandidates) {
      val srcDir = File(mod, "src")
      if (!srcDir.isDirectory) continue
      srcDir.listFiles()?.forEach { flavorDir ->
        if (flavorDir.isDirectory) {
          val r = File(flavorDir, "res")
          if (r.isDirectory) resDirs.add(r)
        }
      }
    }

    val invalid = ArrayList<File>()
    val maxChecked = 800
    var checked = 0
    for (resDir in resDirs) {
      val typeDirs = resDir.listFiles()?.filter { it.isDirectory } ?: continue
      for (typeDir in typeDirs) {
        val typeName = typeDir.name.lowercase(Locale.ROOT)
        if (typeName.startsWith("values")) continue
        val files = typeDir.listFiles() ?: continue
        for (f in files) {
          if (!f.isFile) continue
          if (++checked > maxChecked) return invalid
          if (!isValidAndroidResourceFileName(f.name)) {
            invalid.add(f)
          }
        }
      }
    }
    return invalid
  }

  fun isValidAndroidResourceFileName(fileName: String): Boolean {
    if (fileName.isBlank()) return false
    val lower = fileName.lowercase(Locale.ROOT)
    val stem =
        when {
          lower.endsWith(".9.png") -> fileName.dropLast(6)
          fileName.contains('.') -> fileName.substringBeforeLast('.')
          else -> fileName
        }
    val ext =
        when {
          lower.endsWith(".9.png") -> ".9.png"
          fileName.contains('.') -> "." + fileName.substringAfterLast('.')
          else -> ""
        }
    if (stem.isEmpty()) return false
    // Reject double extensions like foo.png.jpg, foo.jpg.png, etc. (except valid .9.png)
    if (stem.contains('.')) return false
    // Android resource base name must match [a-z0-9_]+ and cannot start with anything invalid
    if (!stem.matches(Regex("^[a-z0-9_]+$"))) return false
    // Extension must also be lowercase ASCII
    if (ext.isNotEmpty() && ext != ext.lowercase(Locale.ROOT)) return false
    return true
  }

  private fun parseRequirements(projectRoot: File): ProjectParsedRequirements {
    val hasSettingsGradle =
        File(projectRoot, "settings.gradle").isFile || File(projectRoot, "settings.gradle.kts").isFile

    val inspectedFiles = collectBoundedConfigFiles(projectRoot)
    val tomlFile = File(projectRoot, "gradle/libs.versions.toml").takeIf { it.isFile }
    val tomlContent = tomlFile?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
    val tomlVersions = parseTomlVersions(tomlContent)

    var hasAndroidPlugin = false
    var agpVersion: String? = tomlVersions["agp"] ?: tomlVersions["androidGradlePlugin"]
    var kotlinVersion: String? = tomlVersions["kotlin"]
    var hasExplicitKotlinAndroid = false
    var hasExternalNativeBuild = false
    var compileSdk: Int? = tomlVersions["compileSdk"]?.toIntOrNull()
    var targetSdk: Int? = tomlVersions["targetSdk"]?.toIntOrNull()
    var minSdk: Int? = tomlVersions["minSdk"]?.toIntOrNull()
    var buildToolsVersion: String? = tomlVersions["buildToolsVersion"]
    var javaCompatMajor: Int? = null
    var ndkVersion: String? = tomlVersions["ndkVersion"] ?: tomlVersions["ndk"]
    var cmakeVersion: String? = tomlVersions["cmake"]
    val abiFilters = linkedSetOf<String>()
    val appAbi = linkedSetOf<String>()
    var manifestPackage: String? = null
    val modulesMissingNamespace = mutableListOf<String>()
    val androidMkPaths = mutableListOf<String>()
    val applicationMkPaths = mutableListOf<String>()
    var hasCmakeLists = false
    var hasNativeSources = false

    // Check TOML plugin declarations for AGP/Kotlin versions
    if (tomlContent.isNotEmpty()) {
      Regex("""com\.android\.(?:application|library)[^\n]*version\.ref\s*=\s*["']([^"']+)["']""")
          .find(tomlContent)?.groupValues?.getOrNull(1)?.let { ref ->
            if (agpVersion == null) agpVersion = tomlVersions[ref]
            hasAndroidPlugin = true
          }
      Regex("""com\.android\.(?:application|library)[^\n]*version\s*=\s*["']([0-9]+[^"']+)["']""")
          .find(tomlContent)?.groupValues?.getOrNull(1)?.let { ver ->
            if (agpVersion == null) agpVersion = ver
            hasAndroidPlugin = true
          }
      Regex("""org\.jetbrains\.kotlin\.android[^\n]*version\.ref\s*=\s*["']([^"']+)["']""")
          .find(tomlContent)?.groupValues?.getOrNull(1)?.let { ref ->
            if (kotlinVersion == null) kotlinVersion = tomlVersions[ref]
          }
      Regex("""org\.jetbrains\.kotlin\.android[^\n]*version\s*=\s*["']([0-9]+[^"']+)["']""")
          .find(tomlContent)?.groupValues?.getOrNull(1)?.let { ver ->
            if (kotlinVersion == null) kotlinVersion = ver
          }
    }

    val gradleFiles = inspectedFiles.filter { it.name == "build.gradle" || it.name == "build.gradle.kts" }
    for (gf in gradleFiles) {
      val text = runCatching { gf.readText() }.getOrNull() ?: continue
      if (text.contains("com.android.application") ||
          text.contains("com.android.library") ||
          text.contains("com.android.tools.build:gradle") ||
          text.contains("libs.plugins.android")
      ) {
        hasAndroidPlugin = true
      }

      if (agpVersion == null) {
        agpVersion =
            Regex("""com\.android\.(?:application|library)["']?\s*(?:\)\s*)?(?:version\s*["']([^"']+)["']|:\s*["']?([0-9]+\.[^"'\s]+))""")
                .find(text)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }
                ?: Regex("""com\.android\.tools\.build:gradle:([0-9]+\.[0-9]+(?:\.[0-9]+)?[^"'\s)]*)""")
                    .find(text)?.groupValues?.getOrNull(1)
      }

      if (text.contains("org.jetbrains.kotlin.android") ||
          text.contains("kotlin(\"android\")") ||
          text.contains("kotlin('android')") ||
          text.contains("'kotlin-android'") ||
          text.contains("\"kotlin-android\"") ||
          text.contains("libs.plugins.kotlin.android")
      ) {
        hasExplicitKotlinAndroid = true
      }

      if (kotlinVersion == null) {
        kotlinVersion =
            Regex("""(?:org\.jetbrains\.kotlin\.android|kotlin\(["']android["']\))["']?\s*(?:\)\s*)?version\s*["']([0-9]+\.[^"']+)["']""")
                .find(text)?.groupValues?.getOrNull(1)
                ?: Regex("""kotlin-gradle-plugin:([0-9]+\.[0-9]+(?:\.[0-9]+)?[^"'\s)]*)""")
                    .find(text)?.groupValues?.getOrNull(1)
      }

      if (text.contains("externalNativeBuild") || text.contains("ndkBuild") || Regex("""cmake\s*\{""").containsMatchIn(text)) {
        hasExternalNativeBuild = true
      }

      Regex("""\bcompileSdk(?:Version)?\s*(?:=|\s|\()\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { v ->
        if (compileSdk == null || v > compileSdk!!) compileSdk = v
      }
      Regex("""\btargetSdk(?:Version)?\s*(?:=|\s|\()\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { v ->
        if (targetSdk == null || v > targetSdk!!) targetSdk = v
      }
      Regex("""\bminSdk(?:Version)?\s*(?:=|\s|\()\s*(\d+)""").find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { v ->
        if (minSdk == null) minSdk = v
      }
      Regex("""\bbuildToolsVersion\s*(?:=|\s|\()\s*["']([0-9]+\.[0-9]+\.[0-9]+[^"']*)["']""")
          .find(text)?.groupValues?.getOrNull(1)?.let { v ->
            if (buildToolsVersion == null) buildToolsVersion = v
          }

      Regex("""(?:jvmToolchain|JavaLanguageVersion\.of)\s*\(\s*(\d+)\s*\)""").findAll(text).forEach { m ->
        m.groupValues[1].toIntOrNull()?.let { v ->
          if (javaCompatMajor == null || v > javaCompatMajor!!) javaCompatMajor = v
        }
      }
      Regex("""JavaVersion\.VERSION_(?:1_)?(\d+)""").findAll(text).forEach { m ->
        m.groupValues[1].toIntOrNull()?.let { v ->
          if (javaCompatMajor == null || v > javaCompatMajor!!) javaCompatMajor = v
        }
      }
      Regex("""jvmTarget\s*(?:=|\s)\s*(?:JvmTarget\.JVM_(?:1_)?|["'](?:1\.)?)(\d+)""")
          .findAll(text).forEach { m ->
            m.groupValues[1].toIntOrNull()?.let { v ->
              if (javaCompatMajor == null || v > javaCompatMajor!!) javaCompatMajor = v
            }
          }

      if (ndkVersion == null) {
        ndkVersion =
            Regex("""\bndkVersion\s*(?:=|\s)\s*["']([0-9]+(?:\.[0-9]+)+)["']""")
                .find(text)?.groupValues?.getOrNull(1)
      }
      if (cmakeVersion == null) {
        Regex("""cmake\s*\{[\s\S]{0,200}?version\s*(?:=|\s)\s*["']([0-9]+(?:\.[0-9]+)+)["']""")
            .find(text)?.groupValues?.getOrNull(1)?.let { cmakeVersion = it }
      }
      Regex("""abiFilters\s*(?:\+?=|\()\s*([^\n)]+)""").findAll(text).forEach { m ->
        Regex("""["'](arm64-v8a|armeabi-v7a|x86_64|x86)["']""").findAll(m.groupValues[1]).forEach { abi ->
          abiFilters.add(abi.groupValues[1])
        }
      }

      // Check if an Android module lacks `namespace` (required on AGP 8+)
      val isModuleAndroid =
          gf != File(projectRoot, gf.name) &&
              (text.contains("android {") || text.contains("android{") ||
                  text.contains("com.android.application") || text.contains("com.android.library"))
      if (isModuleAndroid && !Regex("""\bnamespace\s*(?:=|\s)""").containsMatchIn(text)) {
        val relPath = runCatching { gf.relativeTo(projectRoot).path }.getOrDefault(gf.name).replace('\\', '/')
        modulesMissingNamespace.add(relPath)
      }
    }

    val wrapperGradleVersion = parseWrapperGradleVersion(projectRoot)
    val localProps = loadPropertiesFile(File(projectRoot, "local.properties"))
    val gradleProps = loadPropertiesFile(File(projectRoot, "gradle.properties"))
    val includedModules = parseIncludedModuleDirs(projectRoot).map {
      runCatching { it.relativeTo(projectRoot).path }.getOrDefault(it.name).replace('\\', '/')
    }

    val hasForeignLocalProps =
        localProps != null &&
            localProps.stringPropertyNames().any { key ->
              val v = localProps.getProperty(key).orEmpty()
              key == "org.gradle.java.home" ||
                  key == "java.home" ||
                  v.contains("com.itsaky.androidide", ignoreCase = true) ||
                  ((v.contains("/data/data/") || v.contains("/data/user/")) &&
                      !v.contains("com.tom.rv2ide", ignoreCase = true))
            }

    val rawJvmArgs = gradleProps?.getProperty("org.gradle.jvmargs")?.trim().orEmpty()
    val parsedHeapMb =
        Regex("""-Xmx(\d+)([mgMG])""").find(rawJvmArgs)?.let { m ->
          val num = m.groupValues[1].toIntOrNull() ?: 0
          val unit = m.groupValues[2].lowercase(Locale.ROOT)
          if (unit == "g") num * 1024 else num
        }
    val needsJvmHeapOrEncodingRepair =
        rawJvmArgs.isBlank() ||
            parsedHeapMb == null ||
            parsedHeapMb < 768 ||
            parsedHeapMb >= 1536 ||
            !rawJvmArgs.contains("-Dfile.encoding=", ignoreCase = true)

    val maxTestedSdk = ToolchainPackageManager.maxTestedCompileSdkForAgp(agpVersion)
    val currentSuppress = gradleProps?.getProperty("android.suppressUnsupportedCompileSdk")?.trim().orEmpty()
    val needsSuppressUnsupportedCompileSdk =
        compileSdk != null &&
            compileSdk > maxTestedSdk &&
            !currentSuppress.split(',').map { it.trim() }.contains(compileSdk.toString())

    val filesNeedingRepoFix = mutableListOf<String>()
    val unauthGithubFiles = mutableListOf<String>()
    val settingsAndBuildFiles =
        (listOf("settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts")
            .map { File(projectRoot, it) } + gradleFiles)
            .distinct()
            .filter { it.isFile }
    for (sf in settingsAndBuildFiles) {
      val text = runCatching { sf.readText(Charsets.UTF_8) }.getOrNull() ?: continue
      val rel = runCatching { sf.relativeTo(projectRoot).path }.getOrDefault(sf.name).replace('\\', '/')
      if (text.contains("jcenter()")) {
        filesNeedingRepoFix.add(rel)
      } else if ((sf.name.startsWith("settings.gradle") &&
              (text.contains("pluginManagement") || text.contains("dependencyResolutionManagement"))) ||
          (sf == File(projectRoot, "build.gradle") || sf == File(projectRoot, "build.gradle.kts"))) {
        if (text.contains("repositories") && (!text.contains("google()") || !text.contains("mavenCentral()"))) {
          filesNeedingRepoFix.add(rel)
        }
      }
      if (text.contains("maven.pkg.github.com", ignoreCase = true) &&
          !text.lineSequence().filter { it.contains("maven.pkg.github.com", ignoreCase = true) }.all { it.trimStart().startsWith("//") }
      ) {
        unauthGithubFiles.add(rel)
      }
    }

    val invalidResFiles =
        findInvalidResourceFiles(projectRoot)
            .map { runCatching { it.relativeTo(projectRoot).path }.getOrDefault(it.name).replace('\\', '/') }

    for (f in inspectedFiles) {
      val rel = runCatching { f.relativeTo(projectRoot).path }.getOrDefault(f.name).replace('\\', '/')
      when {
        f.name.equals("Android.mk", ignoreCase = true) -> {
          androidMkPaths.add(rel)
          hasNativeSources = true
        }
        f.name.equals("Application.mk", ignoreCase = true) -> {
          applicationMkPaths.add(rel)
          hasNativeSources = true
          runCatching { f.readText() }.getOrNull()?.let { mkText ->
            Regex("""^\s*APP_ABI\s*:?=\s*(.+)$""", RegexOption.MULTILINE).find(mkText)?.groupValues?.getOrNull(1)?.let { line ->
              line.trim().split(Regex("""\s+""")).filter { it.isNotBlank() && !it.startsWith("#") }.forEach {
                appAbi.add(it)
              }
            }
          }
        }
        f.name.equals("CMakeLists.txt", ignoreCase = true) -> {
          hasCmakeLists = true
          hasNativeSources = true
        }
        f.name == "AndroidManifest.xml" && manifestPackage == null -> {
          runCatching { f.readText() }.getOrNull()?.let { xml ->
            Regex("""package\s*=\s*["']([^"']+)["']""").find(xml)?.groupValues?.getOrNull(1)?.let { pkg ->
              manifestPackage = pkg.trim()
            }
          }
        }
      }
    }

    if (!hasNativeSources) {
      hasNativeSources =
          listOf("jni", "src/main/jni", "src/main/cpp", "app/src/main/jni", "app/src/main/cpp").any { rel ->
            val d = File(projectRoot, rel)
            d.isDirectory &&
                (d.listFiles()?.any {
                  it.extension.lowercase(Locale.ROOT) in setOf("c", "cpp", "cc", "cxx", "h", "hpp", "mk")
                } == true)
          }
    }

    val fingerprintHash = computeFingerprint(inspectedFiles)

    return ProjectParsedRequirements(
        hasGradleRoot = hasSettingsGradle,
        hasAndroidGradlePlugin = hasAndroidPlugin,
        hasNativeSourcesOrScripts = hasNativeSources || hasExternalNativeBuild,
        hasExternalNativeBuild = hasExternalNativeBuild,
        hasAndroidMk = androidMkPaths.isNotEmpty(),
        hasApplicationMk = applicationMkPaths.isNotEmpty(),
        hasCmakeLists = hasCmakeLists,
        agpVersion = agpVersion,
        gradleWrapperVersion = wrapperGradleVersion,
        kotlinPluginVersion = kotlinVersion,
        hasExplicitKotlinAndroidPlugin = hasExplicitKotlinAndroid,
        compileSdk = compileSdk,
        targetSdk = targetSdk,
        minSdk = minSdk,
        buildToolsVersion = buildToolsVersion,
        javaCompatibilityMajor = javaCompatMajor,
        ndkVersion = ndkVersion,
        cmakeVersion = cmakeVersion,
        abiFilters = abiFilters.toList(),
        appAbi = appAbi.toList(),
        localPropertiesSdkDir = localProps?.getProperty("sdk.dir")?.trim()?.takeIf { it.isNotEmpty() },
        localPropertiesNdkDir = localProps?.getProperty("ndk.dir")?.trim()?.takeIf { it.isNotEmpty() },
        gradlePropertiesJavaHome = gradleProps?.getProperty("org.gradle.java.home")?.trim()?.takeIf { it.isNotEmpty() },
        gradlePropertiesJvmArgs = gradleProps?.getProperty("org.gradle.jvmargs")?.trim()?.takeIf { it.isNotEmpty() },
        gradlePropertiesAapt2Override = gradleProps?.getProperty("android.aapt2FromMavenOverride")?.trim()?.takeIf { it.isNotEmpty() },
        manifestPackage = manifestPackage,
        modulesMissingNamespace = modulesMissingNamespace,
        androidMkPaths = androidMkPaths,
        applicationMkPaths = applicationMkPaths,
        fingerprintHash = fingerprintHash,
        includedModules = includedModules,
        hasForeignLocalPropertiesKeys = hasForeignLocalProps,
        needsJvmHeapOrEncodingRepair = needsJvmHeapOrEncodingRepair,
        needsSuppressUnsupportedCompileSdk = needsSuppressUnsupportedCompileSdk,
        gradleFilesWithJcenterOrMissingRepos = filesNeedingRepoFix.distinct(),
        unauthenticatedGithubMavenFiles = unauthGithubFiles.distinct(),
        invalidResourceFiles = invalidResFiles,
    )
  }

  private fun classifyBuildMode(projectRoot: File, reqs: ProjectParsedRequirements): DetectedBuildMode {
    val offlineMarker = File(projectRoot, ".acs/offline_ndk").isFile
    if (offlineMarker) return DetectedBuildMode.OFFLINE_NDK

    val hasFullGradleRoot = reqs.hasGradleRoot && reqs.hasAndroidGradlePlugin
    if (hasFullGradleRoot) {
      return if (reqs.hasNativeSourcesOrScripts || reqs.hasAndroidMk || reqs.hasCmakeLists || !reqs.ndkVersion.isNullOrBlank()) {
        DetectedBuildMode.GRADLE_HYBRID_NDK
      } else {
        DetectedBuildMode.GRADLE_ANDROID
      }
    }

    // Check AIDE-style native layout or Android.mk/Application.mk without full Gradle root
    val aideAndroidMk =
        reqs.hasAndroidMk ||
            reqs.hasApplicationMk ||
            File(projectRoot, "jni/Android.mk").isFile ||
            File(projectRoot, "src/main/jni/Android.mk").isFile ||
            File(projectRoot, "app/src/main/jni/Android.mk").isFile ||
            File(projectRoot, "Android.mk").isFile

    if (aideAndroidMk) {
      return DetectedBuildMode.OFFLINE_NDK
    }

    // Fallback: if no Android.mk and has build.gradle* -> Gradle Android; else Offline NDK if C/C++ only
    return if (File(projectRoot, "build.gradle").isFile || File(projectRoot, "build.gradle.kts").isFile || reqs.hasGradleRoot) {
      if (reqs.hasNativeSourcesOrScripts) DetectedBuildMode.GRADLE_HYBRID_NDK else DetectedBuildMode.GRADLE_ANDROID
    } else if (reqs.hasNativeSourcesOrScripts) {
      DetectedBuildMode.OFFLINE_NDK
    } else {
      DetectedBuildMode.GRADLE_ANDROID
    }
  }

  private fun collectInventory(context: Context): InstalledToolchainInventory {
    return ToolchainPackageManager.inspectInstalledInventory(context)
  }

  private fun analyzeOfflineNdkPlan(
      projectRoot: File,
      reqs: ProjectParsedRequirements,
      inventory: InstalledToolchainInventory,
      missingPackages: MutableList<MissingPackageSpec>,
      configActions: MutableList<ConfigActionSpec>,
      mismatches: MutableList<String>,
  ) {
    if (inventory.currentIdeBuildMode != "OFFLINE_NDK") {
      mismatches.add("Project uses Offline NDK layout, but IDE is currently in Gradle Mode.")
      configActions.add(
          ConfigActionSpec(
              id = "switch_mode_offline_ndk",
              title = "Switch Build Mode to Offline NDK",
              detail = "Enable Offline NDK switch and sleep Gradle tooling/daemons.",
              target = "IDE BuildPreferences",
          )
      )
    }

    if (inventory.installedOfflineNdks.isEmpty()) {
      mismatches.add("No Offline NDK installed in ${NdkResolver.getOfflineNdkBaseDir().absolutePath}.")
      missingPackages.add(
          MissingPackageSpec(
              category = "offline_ndk",
              version = "aide_ndk_arm64",
              displayName = "Offline NDK (aide_ndk_arm64)",
              reason = "Required to compile Android.mk / native C/C++ sources in Offline NDK mode",
              estimatedSizeMb = 280,
          )
      )
    } else {
      val resolvedOffline = NdkResolver.resolveOfflineNdk(projectRoot)?.dir
      if (resolvedOffline != null) {
        val ndkBuild = File(resolvedOffline, "ndk-build").takeIf { it.exists() } ?: File(resolvedOffline, "build/ndk-build")
        if (ndkBuild.exists() && !ndkBuild.canExecute()) {
          configActions.add(
              ConfigActionSpec(
                  id = "chmod_offline_ndk",
                  title = "Repair Offline NDK permissions",
                  detail = "Apply chmod +x on ndk-build and compiler binaries in ${resolvedOffline.name}.",
                  target = resolvedOffline.absolutePath,
              )
          )
        }
      }
    }

    if (!inventory.aapt2Ready) {
      missingPackages.add(
          MissingPackageSpec(
              category = "aapt2",
              version = "arm64",
              displayName = "ARM64 AAPT2",
              reason = "Needed for Offline APK resource compilation",
              estimatedSizeMb = 6,
          )
      )
    }

    val unsupportedAbis = reqs.appAbi.filter { it !in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "all") }
    if (unsupportedAbis.isNotEmpty()) {
      mismatches.add("Application.mk specifies unsupported/legacy APP_ABI: ${unsupportedAbis.joinToString(" ")}")
      configActions.add(
          ConfigActionSpec(
              id = "normalize_app_abi",
              title = "Normalize APP_ABI in Application.mk",
              detail = "Replace legacy ABI(s) (${unsupportedAbis.joinToString(", ")}) with arm64-v8a armeabi-v7a.",
              target = reqs.applicationMkPaths.firstOrNull() ?: "Application.mk",
          )
      )
    }
  }

  private fun analyzeGradlePlan(
      projectRoot: File,
      mode: DetectedBuildMode,
      reqs: ProjectParsedRequirements,
      target: ResolvedTargetVersions,
      inventory: InstalledToolchainInventory,
      missingPackages: MutableList<MissingPackageSpec>,
      configActions: MutableList<ConfigActionSpec>,
      mismatches: MutableList<String>,
  ) {
    if (inventory.currentIdeBuildMode != "GRADLE") {
      mismatches.add("Project is a ${mode.displayName} Gradle project, but IDE is currently in Offline NDK Mode.")
      configActions.add(
          ConfigActionSpec(
              id = "switch_mode_gradle",
              title = "Switch Build Mode to Gradle",
              detail = "Disable Offline NDK switch and start Gradle Tooling Service.",
              target = "IDE BuildPreferences",
          )
      )
    }

    // 1. JDK check
    if (target.targetJdkMajor !in inventory.installedJdkMajors) {
      mismatches.add("Project requires JDK ${target.targetJdkMajor} (${target.compatibilityRule.agpRangeLabel}), not installed.")
      missingPackages.add(
          MissingPackageSpec(
              category = "jdk",
              version = target.targetJdkMajor.toString(),
              displayName = "OpenJDK ${target.targetJdkMajor}",
              reason = "Required for ${target.compatibilityRule.agpRangeLabel} & Gradle ${target.targetGradleVersion}",
              estimatedSizeMb = 175,
          )
      )
    } else if (inventory.activeJdkMajor != target.targetJdkMajor) {
      mismatches.add("Active JDK is ${inventory.activeJdkMajor ?: "none"}, project needs JDK ${target.targetJdkMajor}.")
      configActions.add(
          ConfigActionSpec(
              id = "select_jdk_${target.targetJdkMajor}",
              title = "Select Active JDK ${target.targetJdkMajor}",
              detail = "Switch IDE JAVA_HOME & org.gradle.java.home to JDK ${target.targetJdkMajor}.",
              target = "IDE JDK / gradle.properties",
          )
      )
    }

    // 2. Gradle check
    val hasTargetGradle = inventory.installedGradleVersions.any { it == target.targetGradleVersion }
    if (!hasTargetGradle) {
      mismatches.add("Project needs Gradle ${target.targetGradleVersion} (${target.compatibilityRule.agpRangeLabel}), not installed.")
      missingPackages.add(
          MissingPackageSpec(
              category = "gradle",
              version = target.targetGradleVersion,
              displayName = "Gradle ${target.targetGradleVersion}",
              reason = "Required by ${target.compatibilityRule.agpRangeLabel} / gradle-wrapper.properties",
              estimatedSizeMb = 135,
          )
      )
    } else if (inventory.activeGradleVersion != target.targetGradleVersion) {
      mismatches.add("Active Gradle is ${inventory.activeGradleVersion ?: "none"}, project needs Gradle ${target.targetGradleVersion}.")
      configActions.add(
          ConfigActionSpec(
              id = "select_gradle_${target.targetGradleVersion}",
              title = "Select Active Gradle ${target.targetGradleVersion}",
              detail = "Set active Gradle distribution to ${target.targetGradleVersion}.",
              target = "IDE Gradle Setting",
          )
      )
    }

    // 3. SDK Platform check
    val neededApi = reqs.compileSdk ?: reqs.targetSdk
    if (neededApi != null && neededApi !in inventory.installedSdkPlatforms) {
      mismatches.add("compileSdk $neededApi is not installed in \$ANDROID_HOME/platforms.")
      missingPackages.add(
          MissingPackageSpec(
              category = "sdk_platform",
              version = neededApi.toString(),
              displayName = "Android SDK Platform $neededApi",
              reason = "Declared compileSdk=$neededApi in build.gradle",
              estimatedSizeMb = 75,
          )
      )
    }

    // 4. Build-Tools check
    val neededBt = reqs.buildToolsVersion
    if (!neededBt.isNullOrBlank() && neededBt !in inventory.installedBuildTools) {
      mismatches.add("buildToolsVersion $neededBt is not installed.")
      missingPackages.add(
          MissingPackageSpec(
              category = "build_tools",
              version = neededBt,
              displayName = "SDK Build-Tools $neededBt",
              reason = "Declared buildToolsVersion=\"$neededBt\" in build.gradle",
              estimatedSizeMb = 55,
          )
      )
    }

    // 5. Online NDK & CMake (only for GRADLE_HYBRID_NDK)
    if (mode == DetectedBuildMode.GRADLE_HYBRID_NDK) {
      val desiredNdk = reqs.ndkVersion ?: target.defaultNdkVersion
      if (desiredNdk != null && desiredNdk !in inventory.installedOnlineNdks) {
        if (reqs.ndkVersion != null || inventory.installedOnlineNdks.isEmpty()) {
          mismatches.add("Project needs Online NDK ${desiredNdk} in \$ANDROID_HOME/ndk.")
          missingPackages.add(
              MissingPackageSpec(
                  category = "online_ndk",
                  version = desiredNdk,
                  displayName = "Online NDK $desiredNdk",
                  reason = if (reqs.ndkVersion != null) "Declared ndkVersion=\"$desiredNdk\"" else "Required for native Gradle build",
                  estimatedSizeMb = 380,
              )
          )
        }
      } else if (desiredNdk != null && inventory.activeOnlineNdk != desiredNdk) {
        configActions.add(
            ConfigActionSpec(
                id = "select_online_ndk_$desiredNdk",
                title = "Select Online NDK $desiredNdk",
                detail = "Align active Online NDK with project ndkVersion.",
                target = "IDE Online NDK",
            )
        )
      }

      if (!reqs.cmakeVersion.isNullOrBlank() && reqs.cmakeVersion !in inventory.installedCmakeVersions) {
        mismatches.add("CMake ${reqs.cmakeVersion} is not installed.")
        missingPackages.add(
            MissingPackageSpec(
                category = "cmake",
                version = reqs.cmakeVersion,
                displayName = "CMake ${reqs.cmakeVersion}",
                reason = "Declared cmake.version=\"${reqs.cmakeVersion}\"",
                estimatedSizeMb = 35,
            )
        )
      }
    }

    // 6. ARM64 AAPT2 + local.properties + gradle.properties + SDK licenses
    if (!inventory.aapt2Ready) {
      missingPackages.add(
          MissingPackageSpec(
              category = "aapt2",
              version = "arm64",
              displayName = "ARM64 AAPT2",
              reason = "Required to prevent x86 AAPT2 Exec format error on ARM64 Android",
              estimatedSizeMb = 6,
          )
      )
    }

    val expectedSdkDir = Environment.ANDROID_HOME?.absolutePath
    val agpMajor = ToolchainCompatibilityMatrix.parseMajorMinor(reqs.agpVersion)?.first
    val hasDeprecatedNdkDir = !reqs.localPropertiesNdkDir.isNullOrBlank() && (agpMajor == null || agpMajor >= 8)
    if (expectedSdkDir != null &&
        (reqs.localPropertiesSdkDir != expectedSdkDir || hasDeprecatedNdkDir || reqs.hasForeignLocalPropertiesKeys)
    ) {
      configActions.add(
          ConfigActionSpec(
              id = "write_local_properties",
              title = "Configure local.properties",
              detail = when {
                reqs.hasForeignLocalPropertiesKeys -> "Set verified sdk.dir and strip stale foreign IDE keys."
                hasDeprecatedNdkDir -> "Set sdk.dir and remove deprecated ndk.dir for AGP 8+."
                else -> "Set verified sdk.dir=$expectedSdkDir."
              },
              target = "local.properties",
          )
      )
    }

    val expectedAapt2Path = Environment.AAPT2?.absolutePath
    val targetJdkHome = MultiVersionToolchainManager.resolveJdkForMajorVersion(target.targetJdkMajor)?.absolutePath
    val hasWrongGradleJavaHome =
        targetJdkHome != null && reqs.gradlePropertiesJavaHome != targetJdkHome
    if ((expectedAapt2Path != null && reqs.gradlePropertiesAapt2Override != expectedAapt2Path) ||
        reqs.needsJvmHeapOrEncodingRepair ||
        reqs.needsSuppressUnsupportedCompileSdk ||
        hasWrongGradleJavaHome
    ) {
      configActions.add(
          ConfigActionSpec(
              id = "patch_gradle_properties",
              title = "Configure phone-safe gradle.properties",
              detail = buildString {
                append("Bind ARM64 AAPT2, verified JDK, & phone-safe JVM heap (-Xmx1024m)")
                if (reqs.needsSuppressUnsupportedCompileSdk) {
                  append(" + suppressUnsupportedCompileSdk=${reqs.compileSdk}")
                }
              },
              target = "gradle.properties",
          )
      )
    }

    if (reqs.gradleFilesWithJcenterOrMissingRepos.isNotEmpty()) {
      configActions.add(
          ConfigActionSpec(
              id = "repair_repositories",
              title = "Repair Gradle repositories",
              detail = "Add missing google()/mavenCentral() or replace deprecated jcenter() in ${reqs.gradleFilesWithJcenterOrMissingRepos.joinToString(", ")}.",
              target = reqs.gradleFilesWithJcenterOrMissingRepos.first(),
          )
      )
    }

    if (reqs.invalidResourceFiles.isNotEmpty()) {
      mismatches.add("${reqs.invalidResourceFiles.size} resource file(s) have invalid Android resource names.")
      configActions.add(
          ConfigActionSpec(
              id = "sanitize_invalid_resources",
              title = "Fix invalid Android resource filenames (${reqs.invalidResourceFiles.size})",
              detail = "Backup and sanitize invalid filenames (e.g. ${reqs.invalidResourceFiles.first()})",
              target = reqs.invalidResourceFiles.first(),
          )
      )
    }

    if (!inventory.sdkLicensesAccepted) {
      configActions.add(
          ConfigActionSpec(
              id = "accept_sdk_licenses",
              title = "Accept Android SDK licenses",
              detail = "Write standard SDK license files into \$ANDROID_HOME/licenses.",
              target = "android-sdk/licenses",
          )
      )
    }

    if (reqs.modulesMissingNamespace.isNotEmpty() && (agpMajor == null || agpMajor >= 8) && !reqs.manifestPackage.isNullOrBlank()) {
      configActions.add(
          ConfigActionSpec(
              id = "add_agp_namespace",
              title = "Add AGP 8+ namespace",
              detail = "Set namespace='${reqs.manifestPackage}' in ${reqs.modulesMissingNamespace.joinToString(", ")}.",
              target = reqs.modulesMissingNamespace.first(),
          )
      )
    }

    if (target.agpBuiltInKotlin && reqs.hasExplicitKotlinAndroidPlugin) {
      mismatches.add("AGP 9+ has built-in Kotlin; explicit org.jetbrains.kotlin.android plugin may conflict.")
      configActions.add(
          ConfigActionSpec(
              id = "agp9_builtin_kotlin_check",
              title = "Resolve AGP 9+ built-in Kotlin plugin",
              detail = "Safely guard redundant org.jetbrains.kotlin.android plugin on AGP 9+.",
              target = "build.gradle*",
          )
      )
    }
  }

  private fun collectBoundedConfigFiles(projectRoot: File): List<File> {
    val result = linkedSetOf<File>()
    val targetNames =
        setOf(
            "settings.gradle",
            "settings.gradle.kts",
            "build.gradle",
            "build.gradle.kts",
            "gradle.properties",
            "local.properties",
            "gradle-wrapper.properties",
            "libs.versions.toml",
            "AndroidManifest.xml",
            "Android.mk",
            "Application.mk",
            "CMakeLists.txt",
        )

    fun scan(dir: File, depth: Int) {
      if (depth > MAX_SCAN_DEPTH || result.size >= MAX_INSPECTED_FILES) return
      val children = dir.listFiles() ?: return
      for (child in children) {
        if (result.size >= MAX_INSPECTED_FILES) return
        if (child.isDirectory) {
          if (!shouldSkipDir(child)) {
            scan(child, depth + 1)
          }
        } else if (child.isFile && child.name in targetNames) {
          result.add(child)
        }
      }
    }
    scan(projectRoot, 0)
    // Also explicitly include any modules declared via settings.gradle(.kts) even if nested deeper
    for (modDir in parseIncludedModuleDirs(projectRoot)) {
      if (result.size >= MAX_INSPECTED_FILES + 32) break
      listOf("build.gradle", "build.gradle.kts", "src/main/AndroidManifest.xml", "AndroidManifest.xml").forEach { rel ->
        val f = File(modDir, rel)
        if (f.isFile) result.add(f)
      }
    }
    return result.toList()
  }

  private fun parseTomlVersions(text: String): Map<String, String> {
    if (text.isBlank()) return emptyMap()
    val map = linkedMapOf<String, String>()
    var inVersions = false
    for (rawLine in text.lineSequence()) {
      val line = rawLine.substringBefore('#').trim()
      if (line.isEmpty()) continue
      if (line.startsWith("[")) {
        inVersions = line.equals("[versions]", ignoreCase = true)
        continue
      }
      if (inVersions) {
        val m = Regex("""^([A-Za-z0-9_.-]+)\s*=\s*["']([^"']+)["']""").find(line)
        if (m != null) {
          map[m.groupValues[1]] = m.groupValues[2].trim()
        }
      }
    }
    return map
  }

  private fun parseWrapperGradleVersion(projectRoot: File): String? {
    val props = loadPropertiesFile(File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")) ?: return null
    val distUrl = props.getProperty("distributionUrl")?.trim() ?: return null
    return Regex("""gradle-([0-9]+(?:\.[0-9]+)+(?:-[a-zA-Z0-9.]+)?)-(?:bin|all)""")
        .find(distUrl)?.groupValues?.get(1)
  }

  private fun loadPropertiesFile(file: File): Properties? {
    if (!file.isFile) return null
    return runCatching {
      Properties().apply {
        FileInputStream(file).use { load(it) }
      }
    }.getOrNull()
  }

  private fun computeFingerprint(files: List<File>): String {
    val md = MessageDigest.getInstance("SHA-256")
    files.sortedBy { it.absolutePath }.forEach { f ->
      val line = "${f.name}|${f.length()}|${f.lastModified()}\n"
      md.update(line.toByteArray(Charsets.UTF_8))
    }
    return md.digest().take(12).joinToString("") { "%02x".format(it) }
  }
}
