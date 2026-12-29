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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.StatFs
import com.google.gson.JsonParser
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.activities.IdeConfigurations.AcsProvider
import com.tom.rv2ide.activities.IdeConfigurations.getCpuArchitecture
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.lifecycle.ToolchainLifecycleManager
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.ToolsManager
import com.tom.rv2ide.ndk.NdkArchiveImporter
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.ndk.SafeNdkDeleter
import com.tom.rv2ide.ndk.ToolchainDoctor
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.slf4j.LoggerFactory

enum class PackageCategory(val id: String, val displayName: String) {
  JDK("jdk", "JDK"),
  GRADLE("gradle", "Gradle"),
  ONLINE_NDK("online_ndk", "Online NDK"),
  OFFLINE_NDK("offline_ndk", "Offline NDK"),
  SDK_PLATFORM("sdk_platform", "SDK Platform"),
  BUILD_TOOLS("build_tools", "Build-Tools"),
  CMAKE("cmake", "CMake"),
  AAPT2("aapt2", "ARM64 AAPT2");

  companion object {
    fun parse(raw: String?): PackageCategory? {
      val norm = raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_') ?: return null
      return when (norm) {
        "jdk", "java", "openjdk" -> JDK
        "gradle", "gradle_dist", "gradle_distribution" -> GRADLE
        "ndk", "online_ndk", "sdk_ndk", "gradle_ndk" -> ONLINE_NDK
        "offline_ndk", "aide_ndk", "standalone_ndk" -> OFFLINE_NDK
        "sdk", "sdk_platform", "platform", "platforms", "android_sdk" -> SDK_PLATFORM
        "build_tools", "buildtools", "sdk_build_tools" -> BUILD_TOOLS
        "cmake" -> CMAKE
        "aapt2", "arm64_aapt2" -> AAPT2
        else -> null
      }
    }
  }
}

data class PackageCatalogEntry(
    val category: PackageCategory,
    val installedVersions: List<String>,
    val availableVersions: List<String>,
    val activeVersion: String?,
    val baseDir: String,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("category", category.id)
        put("displayName", category.displayName)
        put("activeVersion", activeVersion ?: JSONObject.NULL)
        put("baseDir", baseDir)
        put("installedVersions", JSONArray(installedVersions))
        put("availableVersions", JSONArray(availableVersions))
      }
}

data class PackageInstallResult(
    val success: Boolean,
    val category: PackageCategory,
    val version: String,
    val installPath: String? = null,
    val sizeBytes: Long = 0L,
    val verified: Boolean = false,
    val message: String,
    val cancelled: Boolean = false,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("success", success)
        put("category", category.id)
        put("version", version)
        put("installPath", installPath ?: JSONObject.NULL)
        put("sizeBytes", sizeBytes)
        put("verified", verified)
        put("message", message)
        put("cancelled", cancelled)
      }
}

data class ApplyToolchainSettingsResult(
    val success: Boolean,
    val appliedActions: List<String>,
    val activeBuildMode: String,
    val activeJdk: String?,
    val activeGradle: String?,
    val activeNdk: String?,
    val aapt2Path: String?,
    val message: String,
) {
  fun toJson(): JSONObject =
      JSONObject().apply {
        put("success", success)
        put("activeBuildMode", activeBuildMode)
        put("activeJdk", activeJdk ?: JSONObject.NULL)
        put("activeGradle", activeGradle ?: JSONObject.NULL)
        put("activeNdk", activeNdk ?: JSONObject.NULL)
        put("aapt2Path", aapt2Path ?: JSONObject.NULL)
        put("appliedActions", JSONArray(appliedActions))
        put("message", message)
      }
}

/**
 * Reusable headless package inspection, single-flight download/install, license auto-acceptance,
 * and live IDE preference configuration manager shared by UI auto-config and all AI Agents.
 *
 * Strictly executes all I/O, network calls, extraction, and subprocesses on [Dispatchers.IO].
 */
object ToolchainPackageManager {

  private val log = LoggerFactory.getLogger(ToolchainPackageManager::class.java)

  private const val MIN_FREE_STORAGE_BUFFER_BYTES = 500L * 1024L * 1024L // 500 MB safety buffer

  private val packageMutexes = ConcurrentHashMap<String, Mutex>()

  val CURATED_GRADLE_DISTRIBUTIONS =
      listOf(
          "9.6.0", "9.5.0", "9.4.1", "9.3.1", "9.1.0",
          "8.13", "8.11.1", "8.10.2", "8.9", "8.7", "8.6", "8.4", "8.2.1", "8.0.2",
          "7.6.4", "7.5", "7.4.2", "7.3.3", "7.2", "7.0.2",
      )

  val CURATED_JDK_LIST = listOf("21", "17", "11")

  val CURATED_SDK_PLATFORM_LIST =
      listOf("36", "35", "34", "33", "32", "31", "30", "29", "28", "26", "24", "21")

  val DEFAULT_ONLINE_NDK_VERSIONS =
      listOf("28.2.13676358", "27.2.12479018", "26.3.11579264", "25.2.9519653")

  val DEFAULT_BUILD_TOOLS_VERSIONS = listOf("35.0.0", "34.0.4", "34.0.0", "33.0.3")

  val DEFAULT_CMAKE_VERSIONS = listOf("3.31.6", "3.22.1")

  private fun mutexFor(category: PackageCategory, version: String): Mutex =
      packageMutexes.computeIfAbsent("${category.id}:${version.trim().lowercase(Locale.ROOT)}") { Mutex() }

  // ---------------------------------------------------------------------------
  // 1. Inspect Installed & Available Packages
  // ---------------------------------------------------------------------------

  fun inspectInstalledInventory(context: Context): InstalledToolchainInventory {
    val installedJdks =
        runCatching { MultiVersionToolchainManager.listInstalledJdks(includeSizes = false) }
            .getOrDefault(emptyList())
    val jdkMajors =
        installedJdks
            .mapNotNull { MultiVersionToolchainManager.extractMajorJavaVersion(it.version).toIntOrNull() }
            .distinct()
            .sortedDescending()
    val activeJdkMajor =
        installedJdks
            .firstOrNull { it.isActive }
            ?.let { MultiVersionToolchainManager.extractMajorJavaVersion(it.version).toIntOrNull() }
            ?: runCatching {
              MultiVersionToolchainManager.getActiveJdkHome()?.let { dir ->
                Regex("""(\d+)""").find(dir.name)?.groupValues?.get(1)?.toIntOrNull()
              }
            }.getOrNull()

    val installedGradles =
        runCatching { MultiVersionToolchainManager.listInstalledGradle(includeSizes = false) }
            .getOrDefault(emptyList())
    val gradleVers = installedGradles.map { it.version }.distinct()
    val activeGradleVer =
        installedGradles.firstOrNull { it.isActive }?.version
            ?: runCatching { MultiVersionToolchainManager.getActiveGradleVersion() }.getOrNull()

    val installedOnlineNdks =
        runCatching { MultiVersionToolchainManager.listInstalledOnlineNdks(includeSizes = false) }
            .getOrDefault(emptyList())
            .map { it.version }
    val activeOnlineNdk =
        runCatching { MultiVersionToolchainManager.getActiveOnlineNdkVersion() }.getOrNull()

    val offlineDeleter =
        runCatching {
          SafeNdkDeleter(
              baseNdkDir = NdkResolver.getOfflineNdkBaseDir(),
              prefManager = BaseApplication.getBaseInstance()?.prefManager,
          )
        }.getOrNull()
    val installedOfflineNdks = runCatching { offlineDeleter?.getInstalledVersions().orEmpty() }.getOrDefault(emptyList())
    val activeOfflineNdk = runCatching { offlineDeleter?.getActiveNdkVersion() }.getOrNull()

    val installedPlatforms =
        runCatching { MultiVersionToolchainManager.listInstalledSdkPlatforms(includeSizes = false) }
            .getOrDefault(emptyList())
            .mapNotNull { it.version.removePrefix("android-").toIntOrNull() }
            .sortedDescending()

    val installedBt =
        runCatching { MultiVersionToolchainManager.listInstalledBuildTools(includeSizes = false) }
            .getOrDefault(emptyList())
            .map { it.version }

    val installedCmake =
        runCatching { MultiVersionToolchainManager.listInstalledCmake(includeSizes = false) }
            .getOrDefault(emptyList())
            .map { it.version }

    val aapt2File = resolveExistingArm64Aapt2(context)
    val aapt2Ready = aapt2File != null && aapt2File.isFile && aapt2File.length() > 0L

    val licensesOk = areCoreSdkLicensesPresent()
    val modeStr = if (BuildPreferences.isOfflineNdkBuild) "OFFLINE_NDK" else "GRADLE"

    return InstalledToolchainInventory(
        installedJdkMajors = jdkMajors,
        activeJdkMajor = activeJdkMajor,
        installedGradleVersions = gradleVers,
        activeGradleVersion = activeGradleVer,
        installedOnlineNdks = installedOnlineNdks,
        activeOnlineNdk = activeOnlineNdk,
        installedOfflineNdks = installedOfflineNdks,
        activeOfflineNdk = activeOfflineNdk,
        installedSdkPlatforms = installedPlatforms,
        installedBuildTools = installedBt,
        installedCmakeVersions = installedCmake,
        aapt2Ready = aapt2Ready,
        aapt2Path = aapt2File?.absolutePath,
        sdkLicensesAccepted = licensesOk,
        currentIdeBuildMode = modeStr,
    )
  }

  suspend fun listPackages(
      context: Context,
      categoryFilter: String = "all",
      fetchRemoteCatalog: Boolean = true,
  ): List<PackageCatalogEntry> =
      withContext(Dispatchers.IO) {
        val inv = inspectInstalledInventory(context)
        val filterNorm = categoryFilter.trim().lowercase(Locale.ROOT)
        val categories =
            if (filterNorm.isEmpty() || filterNorm == "all") {
              PackageCategory.entries
            } else {
              listOfNotNull(PackageCategory.parse(filterNorm)).ifEmpty { PackageCategory.entries }
            }

        val remoteNdks =
            if (fetchRemoteCatalog &&
                (PackageCategory.ONLINE_NDK in categories || PackageCategory.OFFLINE_NDK in categories)
            ) {
              runCatching { MultiVersionToolchainManager.fetchAvailableOnlineNdkVersions() }
                  .getOrDefault(emptyList())
            } else {
              emptyList()
            }

        val remoteBt =
            if (fetchRemoteCatalog && PackageCategory.BUILD_TOOLS in categories) {
              runCatching { MultiVersionToolchainManager.fetchAvailableBuildToolsVersions().keys.toList() }
                  .getOrDefault(emptyList())
            } else {
              emptyList()
            }

        val remoteCmake =
            if (fetchRemoteCatalog && PackageCategory.CMAKE in categories) {
              runCatching { MultiVersionToolchainManager.fetchAvailableCmakeVersions() }
                  .getOrDefault(emptyList())
            } else {
              emptyList()
            }

        categories.map { cat ->
          when (cat) {
            PackageCategory.JDK ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedJdkMajors.map { it.toString() },
                    availableVersions = CURATED_JDK_LIST,
                    activeVersion = inv.activeJdkMajor?.toString(),
                    baseDir = MultiVersionToolchainManager.getJvmBaseDir().absolutePath,
                )
            PackageCategory.GRADLE ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedGradleVersions,
                    availableVersions = (inv.installedGradleVersions + CURATED_GRADLE_DISTRIBUTIONS).distinct(),
                    activeVersion = inv.activeGradleVersion,
                    baseDir = MultiVersionToolchainManager.getManagedGradleBaseDir().absolutePath,
                )
            PackageCategory.ONLINE_NDK ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedOnlineNdks,
                    availableVersions = (remoteNdks + DEFAULT_ONLINE_NDK_VERSIONS).distinct(),
                    activeVersion = inv.activeOnlineNdk,
                    baseDir = NdkResolver.getOnlineSdkNdkBaseDir().absolutePath,
                )
            PackageCategory.OFFLINE_NDK ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedOfflineNdks,
                    availableVersions = (listOf("aide_ndk_arm64") + remoteNdks).distinct(),
                    activeVersion = inv.activeOfflineNdk,
                    baseDir = NdkResolver.getOfflineNdkBaseDir().absolutePath,
                )
            PackageCategory.SDK_PLATFORM ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedSdkPlatforms.map { "android-$it" },
                    availableVersions = CURATED_SDK_PLATFORM_LIST.map { "android-$it" },
                    activeVersion = inv.installedSdkPlatforms.firstOrNull()?.let { "android-$it" },
                    baseDir = MultiVersionToolchainManager.getSdkPlatformsDir().absolutePath,
                )
            PackageCategory.BUILD_TOOLS ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedBuildTools,
                    availableVersions = (remoteBt + DEFAULT_BUILD_TOOLS_VERSIONS).distinct(),
                    activeVersion = inv.installedBuildTools.firstOrNull(),
                    baseDir = MultiVersionToolchainManager.getSdkBuildToolsDir().absolutePath,
                )
            PackageCategory.CMAKE ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = inv.installedCmakeVersions,
                    availableVersions = (remoteCmake + DEFAULT_CMAKE_VERSIONS).distinct(),
                    activeVersion = inv.installedCmakeVersions.firstOrNull(),
                    baseDir = MultiVersionToolchainManager.getSdkCmakeDir().absolutePath,
                )
            PackageCategory.AAPT2 ->
                PackageCatalogEntry(
                    category = cat,
                    installedVersions = if (inv.aapt2Ready) listOf("arm64") else emptyList(),
                    availableVersions = listOf("arm64"),
                    activeVersion = if (inv.aapt2Ready) inv.aapt2Path else null,
                    baseDir = Environment.ANDROIDIDE_HOME?.absolutePath ?: "",
                )
          }
        }
      }

  // ---------------------------------------------------------------------------
  // 2. Headless Single-Flight Download, Extraction, Permissions & Verification
  // ---------------------------------------------------------------------------

  suspend fun installPackage(
      context: Context,
      categoryRaw: String,
      versionRaw: String,
      progressCallback: (DownloadProgress) -> Unit = {},
  ): PackageInstallResult =
      withContext(Dispatchers.IO) {
        val category =
            PackageCategory.parse(categoryRaw)
                ?: return@withContext PackageInstallResult(
                    success = false,
                    category = PackageCategory.GRADLE,
                    version = versionRaw,
                    message = "Unknown package category '$categoryRaw'. Supported: jdk, gradle, online_ndk, offline_ndk, sdk_platform, build_tools, cmake, aapt2.",
                )

        val cleanVersion = normalizeVersionForCategory(category, versionRaw)
        val mutex = mutexFor(category, cleanVersion)
        val appCtx = context.applicationContext ?: context

        mutex.withLock {
          currentCoroutineContext().ensureActive()

          // Fast path if already installed and verified
          checkExistingVerified(appCtx, category, cleanVersion)?.let { existing ->
            return@withLock existing
          }

          // AAPT2 & local Offline NDK can be provisioned without internet
          val needsNetwork =
              category != PackageCategory.AAPT2 &&
                  !(category == PackageCategory.OFFLINE_NDK && findLocalOfflineNdkArchive() != null)

          if (needsNetwork && !isInternetReachable(appCtx)) {
            return@withLock PackageInstallResult(
                success = false,
                category = category,
                version = cleanVersion,
                message = "No active internet connection to download ${category.displayName} $cleanVersion.",
            )
          }

          val requiredStorageBytes = estimateRequiredBytes(category) + MIN_FREE_STORAGE_BUFFER_BYTES
          val storageCheckDir = Environment.HOME ?: appCtx.filesDir
          val freeBytes = getAvailableStorageBytes(storageCheckDir)
          if (freeBytes in 1L until requiredStorageBytes) {
            return@withLock PackageInstallResult(
                success = false,
                category = category,
                version = cleanVersion,
                message =
                    "Insufficient storage space: ${ToolchainFormatters.formatBytes(freeBytes)} free, need at least ${ToolchainFormatters.formatBytes(requiredStorageBytes)} (including 500 MB safety buffer).",
            )
          }

          val cancelSignal = AtomicBoolean(false)
          return@withLock try {
            val result =
                when (category) {
                  PackageCategory.JDK -> installJdkPackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.GRADLE -> installGradlePackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.ONLINE_NDK -> installOnlineNdkPackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.OFFLINE_NDK -> installOfflineNdkPackage(appCtx, cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.SDK_PLATFORM -> installSdkPlatformPackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.BUILD_TOOLS -> installBuildToolsPackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.CMAKE -> installCmakePackage(cleanVersion, cancelSignal, progressCallback)
                  PackageCategory.AAPT2 -> installArm64Aapt2(appCtx, progressCallback)
                }
            result
          } catch (c: CancellationException) {
            cancelSignal.set(true)
            PackageInstallResult(
                success = false,
                category = category,
                version = cleanVersion,
                message = "Installation of ${category.displayName} $cleanVersion was cancelled.",
                cancelled = true,
            )
          } catch (t: Throwable) {
            log.error("installPackage failed for {}:{}", category, cleanVersion, t)
            PackageInstallResult(
                success = false,
                category = category,
                version = cleanVersion,
                message = t.message ?: "Failed installing ${category.displayName} $cleanVersion",
            )
          }
        }
      }

  private fun checkExistingVerified(
      context: Context,
      category: PackageCategory,
      version: String,
  ): PackageInstallResult? {
    return when (category) {
      PackageCategory.JDK -> {
        val maj = version.toIntOrNull() ?: return null
        val dir = MultiVersionToolchainManager.resolveJdkForMajorVersion(maj) ?: return null
        val javaBin = File(dir, "bin/java")
        if (!javaBin.isFile) return null
        javaBin.setExecutable(true, false)
        PackageInstallResult(
            success = true,
            category = category,
            version = version,
            installPath = dir.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: 0L,
            verified = true,
            message = "OpenJDK $version is already installed at ${dir.absolutePath}.",
        )
      }
      PackageCategory.GRADLE -> {
        val home = MultiVersionToolchainManager.resolveGradleHome(version) ?: return null
        val bin = File(home, "bin/gradle")
        if (!bin.isFile) return null
        bin.setExecutable(true, false)
        PackageInstallResult(
            success = true,
            category = category,
            version = version,
            installPath = home.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(home) ?: 0L,
            verified = true,
            message = "Gradle $version is already installed at ${home.absolutePath}.",
        )
      }
      PackageCategory.ONLINE_NDK -> {
        val base = NdkResolver.getOnlineSdkNdkBaseDir()
        val dir = File(base, version)
        if (!SafeNdkDeleter.isValidNdkDir(dir)) return null
        ensureNdkExecutables(dir)
        PackageInstallResult(
            success = true,
            category = category,
            version = version,
            installPath = dir.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: 0L,
            verified = true,
            message = "Online NDK $version is already installed at ${dir.absolutePath}.",
        )
      }
      PackageCategory.OFFLINE_NDK -> {
        val offlineBase = NdkResolver.getOfflineNdkBaseDir()
        val resolved =
            File(offlineBase, version).takeIf { NdkResolver.isValidNdkDirectory(it) }
                ?: NdkResolver.resolveOfflineNdk(null)?.dir
                ?: return null
        ensureNdkExecutables(resolved)
        PackageInstallResult(
            success = true,
            category = category,
            version = resolved.name,
            installPath = resolved.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(resolved) ?: 0L,
            verified = true,
            message = "Offline NDK ${resolved.name} is already installed at ${resolved.absolutePath}.",
        )
      }
      PackageCategory.SDK_PLATFORM -> {
        val api = version.removePrefix("android-")
        val dir = File(MultiVersionToolchainManager.getSdkPlatformsDir(), "android-$api")
        val jar = File(dir, "android.jar")
        if (!jar.isFile || jar.length() <= 0L) return null
        ensureSdkLicensesAccepted()
        PackageInstallResult(
            success = true,
            category = category,
            version = "android-$api",
            installPath = dir.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: jar.length(),
            verified = true,
            message = "SDK Platform android-$api is already installed.",
        )
      }
      PackageCategory.BUILD_TOOLS -> {
        val dir = File(MultiVersionToolchainManager.getSdkBuildToolsDir(), version)
        if (!dir.isDirectory || (!File(dir, "aapt2").exists() && !File(dir, "d8").exists())) return null
        ensureBuildToolsExecutables(dir)
        ensureSdkLicensesAccepted()
        PackageInstallResult(
            success = true,
            category = category,
            version = version,
            installPath = dir.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: 0L,
            verified = true,
            message = "Build-Tools $version is already installed.",
        )
      }
      PackageCategory.CMAKE -> {
        val dir = File(MultiVersionToolchainManager.getSdkCmakeDir(), version)
        val bin = File(dir, "bin/cmake")
        if (!bin.isFile) return null
        ToolchainDownloadClient.markBinariesExecutable(dir)
        PackageInstallResult(
            success = true,
            category = category,
            version = version,
            installPath = dir.absolutePath,
            sizeBytes = ToolchainDownloadClient.getCachedDirectorySize(dir) ?: 0L,
            verified = true,
            message = "CMake $version is already installed.",
        )
      }
      PackageCategory.AAPT2 -> {
        val file = resolveExistingArm64Aapt2(context) ?: return null
        file.setExecutable(true, false)
        PackageInstallResult(
            success = true,
            category = category,
            version = "arm64",
            installPath = file.absolutePath,
            sizeBytes = file.length(),
            verified = true,
            message = "ARM64 AAPT2 is ready at ${file.absolutePath}.",
        )
      }
    }
  }

  private fun installJdkPackage(
      majorVersion: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    val res = MultiVersionToolchainManager.installJdk(majorVersion, cancelSignal, onProgress)
    val installDir = res.installDir
    if (res.success && installDir != null) {
      ToolchainDownloadClient.markBinariesExecutable(installDir)
      val verified = File(installDir, "bin/java").let { it.isFile && it.canExecute() }
      val sz = ToolchainDownloadClient.calculateDirectorySize(installDir)
      return PackageInstallResult(true, PackageCategory.JDK, res.version, installDir.absolutePath, sz, verified, res.message)
    }
    return PackageInstallResult(false, PackageCategory.JDK, majorVersion, message = res.message, cancelled = res.cancelled)
  }

  private fun installGradlePackage(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    val res = MultiVersionToolchainManager.downloadGradle(version, cancelSignal, activateOnSuccess = true, onProgress = onProgress)
    val installDir = res.installDir
    if (res.success && installDir != null) {
      val gradleHome = MultiVersionToolchainManager.findGradleRootInDir(installDir) ?: installDir
      ToolchainDownloadClient.markBinariesExecutable(gradleHome)
      val verified = File(gradleHome, "bin/gradle").let { it.isFile && it.canExecute() }
      val sz = ToolchainDownloadClient.calculateDirectorySize(gradleHome)
      return PackageInstallResult(true, PackageCategory.GRADLE, res.version, gradleHome.absolutePath, sz, verified, res.message)
    }
    return PackageInstallResult(false, PackageCategory.GRADLE, version, message = res.message, cancelled = res.cancelled)
  }

  private fun installOnlineNdkPackage(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    ensureSdkLicensesAccepted()
    var res = MultiVersionToolchainManager.downloadOnlineNdk(version, cancelSignal, activateOnSuccess = true, onProgress = onProgress)
    if (!res.success && !res.cancelled && findSdkManagerBinary() != null) {
      onProgress(DownloadProgress(10L, 100L, 10, "Trying sdkmanager for NDK $version"))
      val sdkRes = runSdkManagerInstall("ndk;$version", cancelSignal, onProgress)
      if (sdkRes) {
        val dir = File(NdkResolver.getOnlineSdkNdkBaseDir(), version)
        if (SafeNdkDeleter.isValidNdkDir(dir)) {
          MultiVersionToolchainManager.setActiveOnlineNdk(version)
          res = ToolchainActionResult(true, version, dir, "Online NDK $version installed via sdkmanager.")
        }
      }
    }
    val dir = res.installDir
    if (res.success && dir != null) {
      ensureNdkExecutables(dir)
      val sz = ToolchainDownloadClient.calculateDirectorySize(dir)
      return PackageInstallResult(true, PackageCategory.ONLINE_NDK, res.version, dir.absolutePath, sz, true, res.message)
    }
    return PackageInstallResult(false, PackageCategory.ONLINE_NDK, version, message = res.message, cancelled = res.cancelled)
  }

  private fun installOfflineNdkPackage(
      context: Context,
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    val offlineBase = NdkResolver.getOfflineNdkBaseDir().apply { mkdirs() }
    val importer = NdkArchiveImporter()

    // 1. Check local downloaded archives in $HOME/acs or Downloads first
    val localArchive = findLocalOfflineNdkArchive()
    if (localArchive != null) {
      onProgress(DownloadProgress(15L, 100L, 15, "Importing local Offline NDK (${localArchive.name})"))
      val importRes =
          importer.importArchive(
              archiveFile = localArchive,
              targetBaseDir = offlineBase,
              suggestedName = version.ifBlank { "aide_ndk_arm64" },
              onProgress = { msg -> onProgress(DownloadProgress(55L, 100L, 55, msg)) },
              isCancelled = { cancelSignal.get() },
          )
      if (importRes.success && importRes.installedDir != null) {
        ensureNdkExecutables(importRes.installedDir)
        setActiveOfflineNdk(importRes.installedDir.name)
        val sz = ToolchainDownloadClient.calculateDirectorySize(importRes.installedDir)
        return PackageInstallResult(
            success = true,
            category = PackageCategory.OFFLINE_NDK,
            version = importRes.installedDir.name,
            installPath = importRes.installedDir.absolutePath,
            sizeBytes = sz,
            verified = true,
            message = "Offline NDK ${importRes.installedDir.name} imported & activated.",
        )
      }
    }

    // 2. Download ARM64 NDK from ACS manifest strictly into $HOME/offline-ndk/<ver>
    val arch = resolveAcsArch()
    val json = ToolchainDownloadClient.fetchText(AcsProvider.getManifestUrl, cancelSignal)
    val root = JsonParser.parseString(json).asJsonObject
    val arr = root.getAsJsonArray("packages")
        ?: return PackageInstallResult(false, PackageCategory.OFFLINE_NDK, version, message = "ACS manifest contains no packages.")

    var chosenUrl: String? = null
    var chosenVer: String? = null
    var chosenFilename: String? = null
    var chosenSha: String? = null

    for (el in arr) {
      val obj = el.asJsonObject
      val pArch = obj.get("architecture")?.asString
      val pId = obj.get("id")?.asString
      val pVer = obj.get("version")?.asString
      if (pArch == arch && (pId == "offline-ndk" || pId == "aide-ndk" || pId == "android-native-kit") && !pVer.isNullOrBlank()) {
        if (pVer == version || chosenUrl == null) {
          chosenUrl = obj.get("url")?.asString
          chosenVer = pVer
          chosenFilename = obj.get("filename")?.asString ?: "offline-ndk-$pVer.tar.xz"
          chosenSha = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString
          if (pVer == version) break
        }
      }
    }

    if (chosenUrl.isNullOrBlank() || chosenVer.isNullOrBlank()) {
      return PackageInstallResult(
          success = false,
          category = PackageCategory.OFFLINE_NDK,
          version = version,
          message = "No Offline NDK package found for $arch in ACS manifest.",
      )
    }

    val folderName = if (version == "aide_ndk_arm64") "aide_ndk_arm64" else chosenVer
    val targetDir = File(offlineBase, folderName)
    val tmpArchive = File(Environment.TMP_DIR ?: offlineBase, "offline-ndk-${chosenFilename ?: folderName}")
    val stagingDir = File(offlineBase, ".tmp-offline-$folderName-${System.currentTimeMillis()}")

    return try {
      ToolchainDownloadClient.downloadToFile(
          url = chosenUrl,
          destFile = tmpArchive,
          cancelSignal = cancelSignal,
          phaseLabel = "Downloading Offline NDK ($folderName)",
          expectedSha256 = chosenSha,
          onProgress = onProgress,
      )
      onProgress(DownloadProgress(tmpArchive.length(), tmpArchive.length(), 100, "Extracting Offline NDK"))
      if (tmpArchive.name.endsWith(".zip", ignoreCase = true)) {
        ToolchainDownloadClient.extractZipSafely(tmpArchive, stagingDir, cancelSignal)
      } else {
        ToolchainDownloadClient.extractTarSafely(tmpArchive, stagingDir, cancelSignal)
      }
      val resolvedRoot = NdkResolver.resolveEffectiveNdkRoot(stagingDir)
      val sourceRoot =
          if (NdkResolver.isValidNdkDirectory(resolvedRoot)) resolvedRoot
          else stagingDir.listFiles()?.firstOrNull { it.isDirectory && NdkResolver.isValidNdkDirectory(it) }
              ?: throw IOException("Extracted Offline NDK archive missing ndk-build/clang/linker")

      ToolchainDownloadClient.moveAtomically(sourceRoot, targetDir)
      ensureNdkExecutables(targetDir)
      setActiveOfflineNdk(targetDir.name)
      val sz = ToolchainDownloadClient.calculateDirectorySize(targetDir)
      PackageInstallResult(
          success = true,
          category = PackageCategory.OFFLINE_NDK,
          version = targetDir.name,
          installPath = targetDir.absolutePath,
          sizeBytes = sz,
          verified = true,
          message = "Offline NDK ${targetDir.name} installed in ${targetDir.absolutePath}.",
      )
    } finally {
      tmpArchive.delete()
      if (stagingDir.exists()) stagingDir.deleteRecursively()
    }
  }

  private fun installSdkPlatformPackage(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    ensureSdkLicensesAccepted()
    val api = version.removePrefix("android-")
    var res = MultiVersionToolchainManager.downloadSdkPlatform(api, cancelSignal, onProgress)
    if (!res.success && !res.cancelled && findSdkManagerBinary() != null) {
      onProgress(DownloadProgress(10L, 100L, 10, "Running sdkmanager platforms;android-$api"))
      val sdkOk = runSdkManagerInstall("platforms;android-$api", cancelSignal, onProgress)
      if (sdkOk) {
        val dir = File(MultiVersionToolchainManager.getSdkPlatformsDir(), "android-$api")
        if (File(dir, "android.jar").isFile) {
          res = ToolchainActionResult(true, "android-$api", dir, "SDK Platform android-$api installed via sdkmanager.")
        }
      }
    }
    val dir = res.installDir
    if (res.success && dir != null) {
      val sz = ToolchainDownloadClient.calculateDirectorySize(dir)
      return PackageInstallResult(true, PackageCategory.SDK_PLATFORM, "android-$api", dir.absolutePath, sz, File(dir, "android.jar").isFile, res.message)
    }
    return PackageInstallResult(false, PackageCategory.SDK_PLATFORM, "android-$api", message = res.message, cancelled = res.cancelled)
  }

  private fun installBuildToolsPackage(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    ensureSdkLicensesAccepted()
    var res = MultiVersionToolchainManager.downloadBuildTools(version, null, cancelSignal, onProgress)
    if (!res.success && !res.cancelled && findSdkManagerBinary() != null) {
      onProgress(DownloadProgress(10L, 100L, 10, "Running sdkmanager build-tools;$version"))
      val sdkOk = runSdkManagerInstall("build-tools;$version", cancelSignal, onProgress)
      if (sdkOk) {
        val dir = File(MultiVersionToolchainManager.getSdkBuildToolsDir(), version)
        if (dir.isDirectory) {
          res = ToolchainActionResult(true, version, dir, "Build-Tools $version installed via sdkmanager.")
        }
      }
    }
    val dir = res.installDir
    if (res.success && dir != null) {
      ensureBuildToolsExecutables(dir)
      val sz = ToolchainDownloadClient.calculateDirectorySize(dir)
      return PackageInstallResult(true, PackageCategory.BUILD_TOOLS, version, dir.absolutePath, sz, true, res.message)
    }
    return PackageInstallResult(false, PackageCategory.BUILD_TOOLS, version, message = res.message, cancelled = res.cancelled)
  }

  private fun installCmakePackage(
      version: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    ensureSdkLicensesAccepted()
    var res = MultiVersionToolchainManager.downloadCmake(version, cancelSignal, onProgress)
    if (!res.success && !res.cancelled && findSdkManagerBinary() != null) {
      onProgress(DownloadProgress(10L, 100L, 10, "Running sdkmanager cmake;$version"))
      val sdkOk = runSdkManagerInstall("cmake;$version", cancelSignal, onProgress)
      if (sdkOk) {
        val dir = File(MultiVersionToolchainManager.getSdkCmakeDir(), version)
        if (File(dir, "bin/cmake").isFile) {
          res = ToolchainActionResult(true, version, dir, "CMake $version installed via sdkmanager.")
        }
      }
    }
    val dir = res.installDir
    if (res.success && dir != null) {
      ToolchainDownloadClient.markBinariesExecutable(dir)
      val sz = ToolchainDownloadClient.calculateDirectorySize(dir)
      return PackageInstallResult(true, PackageCategory.CMAKE, version, dir.absolutePath, sz, File(dir, "bin/cmake").isFile, res.message)
    }
    return PackageInstallResult(false, PackageCategory.CMAKE, version, message = res.message, cancelled = res.cancelled)
  }

  private fun installArm64Aapt2(
      context: Context,
      onProgress: (DownloadProgress) -> Unit,
  ): PackageInstallResult {
    onProgress(DownloadProgress(20L, 100L, 20, "Extracting bundled ARM64 AAPT2"))
    runCatching { ToolsManager.extractAapt2() }
    val target = Environment.AAPT2 ?: File(Environment.ANDROIDIDE_HOME, "aapt2")
    if (!target.exists() || target.length() <= 0L) {
      // Fallback: copy from nativeLibraryDir or $PREFIX/bin/aapt2
      val candidates =
          listOfNotNull(
              File(context.applicationInfo.nativeLibraryDir, "libaapt2.so"),
              Environment.BIN_DIR?.let { File(it, "aapt2") },
          )
      val src = candidates.firstOrNull { it.isFile && it.length() > 0L }
      if (src != null) {
        target.parentFile?.mkdirs()
        src.copyTo(target, overwrite = true)
      }
    }
    if (!target.isFile || target.length() <= 0L) {
      return PackageInstallResult(false, PackageCategory.AAPT2, "arm64", message = "Could not locate or extract ARM64 AAPT2 binary.")
    }
    target.setExecutable(true, false)
    onProgress(DownloadProgress(100L, 100L, 100, "ARM64 AAPT2 ready"))
    return PackageInstallResult(
        success = true,
        category = PackageCategory.AAPT2,
        version = "arm64",
        installPath = target.absolutePath,
        sizeBytes = target.length(),
        verified = target.canExecute(),
        message = "ARM64 AAPT2 ready at ${target.absolutePath}.",
    )
  }

  // ---------------------------------------------------------------------------
  // 3. SDK Licenses & sdkmanager Helpers
  // ---------------------------------------------------------------------------

  fun areCoreSdkLicensesPresent(): Boolean {
    val sdkHome = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    val licenseDir = File(sdkHome, "licenses")
    val mainLic = File(licenseDir, "android-sdk-license")
    return mainLic.isFile && mainLic.length() > 16L
  }

  fun ensureSdkLicensesAccepted(): Boolean {
    val sdkHome = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    val licensesDir = File(sdkHome, "licenses")
    return try {
      if (!licensesDir.exists()) licensesDir.mkdirs()
      val standardLicenses =
          mapOf(
              "android-sdk-license" to "\n24333f8a63b6825ea9c5514f83c2829b004d1fee\n8933bad161af4178b1185d1a37fbf41ea5269c55\nd56f5187479451eabf01fb78af6dfcb131a6481e\n",
              "android-sdk-preview-license" to "\n84831b9409646a918e30573bab4c9c91346d8abd\n",
              "android-googletv-license" to "\n601085b94cd77f0b54ff86406957099ebe79c4d6\n",
              "google-gdk-license" to "\n33b6a2b64607f11b759f320ef9dff4ae5c47d97a\n",
              "mips-android-sysimage-license" to "\ne9acab5b5fbb560a72cfaecce8946896ff6aab9d\n",
              "android-sdk-arm-dbt-license" to "\n859f317696f67ef3d7f30a50a5560e7834b43903\n",
          )
      for ((name, content) in standardLicenses) {
        val f = File(licensesDir, name)
        if (!f.isFile || f.length() == 0L) {
          f.writeText(content, Charsets.UTF_8)
        }
      }
      true
    } catch (t: Throwable) {
      log.warn("Failed writing SDK license files: {}", t.message)
      false
    }
  }

  private fun findSdkManagerBinary(): File? {
    val sdkHome = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    val candidates =
        listOf(
            File(sdkHome, "cmdline-tools/latest/bin/sdkmanager"),
            File(sdkHome, "cmdline-tools/bin/sdkmanager"),
            File(sdkHome, "tools/bin/sdkmanager"),
            Environment.BIN_DIR?.let { File(it, "sdkmanager") },
        )
    return candidates.firstOrNull { it != null && it.isFile }?.also {
      it.setExecutable(true, false)
    }
  }

  private fun runSdkManagerInstall(
      packageSpec: String,
      cancelSignal: AtomicBoolean,
      onProgress: (DownloadProgress) -> Unit,
  ): Boolean {
    val sdkManager = findSdkManagerBinary() ?: return false
    val sdkHome = Environment.ANDROID_HOME ?: File(Environment.HOME, "android-sdk")
    return try {
      val quotedSpec = "'" + packageSpec.replace("'", "'\"'\"'") + "'"
      val quotedMgr = "'" + sdkManager.absolutePath.replace("'", "'\"'\"'") + "'"
      val quotedRoot = "'" + sdkHome.absolutePath.replace("'", "'\"'\"'") + "'"
      val shell = Environment.BASH_SHELL?.takeIf { it.isFile }?.absolutePath ?: "/system/bin/sh"
      val pb =
          ProcessBuilder(
                  shell,
                  "-c",
                  "yes | $quotedMgr --sdk_root=$quotedRoot $quotedSpec",
              )
              .redirectErrorStream(true)
      val env = pb.environment()
      Environment.putEnvironment(env, true)
      env["ANDROID_HOME"] = sdkHome.absolutePath
      env["ANDROID_SDK_ROOT"] = sdkHome.absolutePath
      val proc = ProcessTreeKiller.startIsolated(pb)
      val reader =
          Thread {
            runCatching {
              proc.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                  val t = line.trim()
                  if (t.isNotEmpty()) {
                    val pctMatch = Regex("""(\d+)%""").find(t)?.groupValues?.get(1)?.toIntOrNull()
                    if (pctMatch != null) {
                      onProgress(DownloadProgress(pctMatch.toLong(), 100L, pctMatch, t.take(64)))
                    }
                  }
                }
              }
            }
          }.apply {
            isDaemon = true
            start()
          }
      val deadline = System.currentTimeMillis() + 480_000L
      while (proc.isAlive) {
        if (cancelSignal.get() || System.currentTimeMillis() > deadline) {
          ProcessTreeKiller.killProcessTree(proc, forceImmediate = true)
          reader.join(500L)
          return false
        }
        Thread.sleep(150L)
      }
      reader.join(1000L)
      proc.exitValue() == 0
    } catch (t: Throwable) {
      log.warn("sdkmanager install failed for {}: {}", packageSpec, t.message)
      false
    }
  }

  // ---------------------------------------------------------------------------
  // 4. Live IDE Configuration Switcher
  // ---------------------------------------------------------------------------

  suspend fun applyToolchainSettings(
      context: Context,
      buildMode: String? = null,
      jdkVersion: String? = null,
      gradleVersion: String? = null,
      ndkVersion: String? = null,
      applyArm64Aapt2: Boolean = false,
      updateLocalProperties: Boolean = false,
      projectRoot: File? = null,
  ): ApplyToolchainSettingsResult =
      withContext(Dispatchers.IO) {
        val actions = mutableListOf<String>()
        var allOk = true

        // 1. Switch Build Mode (OFFLINE_NDK <-> GRADLE)
        val normMode = buildMode?.trim()?.uppercase(Locale.ROOT)
        if (normMode == "OFFLINE_NDK" || normMode == "GRADLE") {
          val targetOffline = (normMode == "OFFLINE_NDK")
          ToolchainLifecycleManager.applyBuildModeAndSync(
              context = context,
              offlineNdk = targetOffline,
              restartGradleServiceIfNeeded = false,
          )
          actions.add("Switched IDE Build Mode to $normMode")
        }

        // 2. Select Active JDK
        if (!jdkVersion.isNullOrBlank()) {
          val major = MultiVersionToolchainManager.extractMajorJavaVersion(jdkVersion).toIntOrNull()
          val jdkDir = major?.let { MultiVersionToolchainManager.resolveJdkForMajorVersion(it) }
          if (jdkDir != null && MultiVersionToolchainManager.setActiveJdk(jdkDir)) {
            actions.add("Activated JDK $major (${jdkDir.name})")
            // Restart Tooling Server if currently running on a different JDK
            runCatching {
              val buildService = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService
              if (buildService != null && buildService.isToolingServerStarted() && !buildService.isBuildInProgress) {
                val running = buildService.getRunningToolingServerJavaHome()
                if (running == null || running.canonicalPath != jdkDir.canonicalPath) {
                  buildService.restartToolingServer()
                  actions.add("Restarted Gradle Tooling Server on JDK $major")
                }
              }
            }
          } else {
            allOk = false
            actions.add("Requested JDK $jdkVersion is not installed")
          }
        }

        // 3. Select Active Gradle
        if (!gradleVersion.isNullOrBlank()) {
          if (MultiVersionToolchainManager.setActiveGradle(gradleVersion)) {
            actions.add("Activated Gradle $gradleVersion")
          } else {
            allOk = false
            actions.add("Requested Gradle $gradleVersion is not installed")
          }
        }

        // 4. Select Active NDK (strictly respects OFFLINE_NDK vs GRADLE mode)
        if (!ndkVersion.isNullOrBlank()) {
          if (BuildPreferences.isOfflineNdkBuild) {
            if (setActiveOfflineNdk(ndkVersion)) {
              actions.add("Activated Offline NDK $ndkVersion")
            } else {
              allOk = false
              actions.add("Offline NDK $ndkVersion is not installed in ${NdkResolver.getOfflineNdkBaseDir().absolutePath}")
            }
          } else {
            if (MultiVersionToolchainManager.setActiveOnlineNdk(ndkVersion)) {
              actions.add("Activated Online NDK $ndkVersion")
            } else {
              allOk = false
              actions.add("Online NDK $ndkVersion is not installed in ${NdkResolver.getOnlineSdkNdkBaseDir().absolutePath}")
            }
          }
        }

        // 5. ARM64 AAPT2 + project local.properties / gradle.properties
        var aapt2Path: String? = resolveExistingArm64Aapt2(context)?.absolutePath
        if (applyArm64Aapt2) {
          if (aapt2Path == null) {
            val aaptRes = installArm64Aapt2(context) {}
            if (aaptRes.success) {
              aapt2Path = aaptRes.installPath
            }
          }
          if (aapt2Path != null) {
            actions.add("Verified ARM64 AAPT2 at $aapt2Path")
            if (projectRoot != null && projectRoot.isDirectory) {
              patchGradlePropertiesAapt2AndHeap(projectRoot, aapt2Path, MultiVersionToolchainManager.getActiveJdkHome())
              actions.add("Updated gradle.properties with android.aapt2FromMavenOverride")
            }
          }
        }

        if (updateLocalProperties && projectRoot != null && projectRoot.isDirectory && !BuildPreferences.isOfflineNdkBuild) {
          writeCleanLocalProperties(projectRoot, agpMajor = null)
          actions.add("Updated local.properties with sdk.dir")
        }

        val inv = inspectInstalledInventory(context)
        val activeNdk =
            if (inv.currentIdeBuildMode == "OFFLINE_NDK") inv.activeOfflineNdk else inv.activeOnlineNdk

        ApplyToolchainSettingsResult(
            success = allOk,
            appliedActions = actions,
            activeBuildMode = inv.currentIdeBuildMode,
            activeJdk = inv.activeJdkMajor?.toString(),
            activeGradle = inv.activeGradleVersion,
            activeNdk = activeNdk,
            aapt2Path = aapt2Path,
            message = if (actions.isEmpty()) "No toolchain changes requested." else actions.joinToString("; "),
        )
      }

  fun setActiveOfflineNdk(version: String): Boolean {
    val offlineBase = NdkResolver.getOfflineNdkBaseDir()
    val target = File(offlineBase, version)
    if (!NdkResolver.isValidNdkDirectory(target)) return false
    ensureNdkExecutables(target)
    runCatching {
      val prefManager = BaseApplication.getBaseInstance().prefManager
      prefManager.putBoolean("ndk_installed", true)
      IBuildSystemUtils.setNdkVersion(version)
      prefManager.putString("bs_native_kit_version", version)
      prefManager.putString("pref_active_offline_ndk_version", version)
    }
    return true
  }

  fun writeCleanLocalProperties(projectRoot: File, agpMajor: Int?): Boolean {
    val localPropsFile = File(projectRoot, "local.properties")
    val props = Properties()
    if (localPropsFile.isFile) {
      runCatching { FileInputStream(localPropsFile).use { props.load(it) } }
    }
    val sdkPath = Environment.ANDROID_HOME?.absolutePath ?: return false
    var changed = false
    if (props.getProperty("sdk.dir") != sdkPath) {
      props.setProperty("sdk.dir", sdkPath)
      changed = true
    }
    // Strip foreign IDE keys (e.g. org.gradle.java.home left by AndroidIDE/other IDEs)
    val keysToRemove = mutableListOf<String>()
    for (k in props.stringPropertyNames()) {
      val v = props.getProperty(k).orEmpty()
      val isForeignPath =
          v.contains("com.itsaky.androidide", ignoreCase = true) ||
              (v.contains("/data/data/", ignoreCase = true) && !v.contains("com.tom.rv2ide", ignoreCase = true)) ||
              (v.contains("/data/user/", ignoreCase = true) && !v.contains("com.tom.rv2ide", ignoreCase = true))
      if (k == "org.gradle.java.home" || k == "java.home" || isForeignPath) {
        keysToRemove.add(k)
      }
    }
    for (k in keysToRemove) {
      props.remove(k)
      changed = true
    }
    // Avoid deprecated ndk.dir on AGP 8+
    if ((agpMajor == null || agpMajor >= 8) && props.containsKey("ndk.dir")) {
      props.remove("ndk.dir")
      changed = true
    }
    if (changed || !localPropsFile.exists()) {
      FileOutputStream(localPropsFile).use { out ->
        props.store(out, "Configured by CURSED ACS Auto-Configurator")
      }
      return true
    }
    return false
  }

  fun maxTestedCompileSdkForAgp(agpVersion: String?): Int {
    val parsed = ToolchainCompatibilityMatrix.parseMajorMinor(agpVersion) ?: return 35
    val (major, minor) = parsed
    return when {
      major >= 9 -> 36
      major == 8 && minor >= 10 -> 36
      major == 8 && minor >= 6 -> 35
      major == 8 && minor >= 2 -> 34
      major == 8 -> 33
      major == 7 && minor >= 3 -> 33
      major == 7 && minor >= 1 -> 32
      major == 7 -> 31
      else -> 30
    }
  }

  fun patchGradlePropertiesAapt2AndHeap(
      projectRoot: File,
      aapt2Path: String?,
      jdkHome: File? = null,
      forceHeapTuning: Boolean = false,
      compileSdk: Int? = null,
      agpVersion: String? = null,
  ): Boolean {
    val propsFile = File(projectRoot, "gradle.properties")
    val existingLines =
        if (propsFile.isFile) propsFile.readLines(Charsets.UTF_8).toMutableList() else mutableListOf()

    var changed = false

    fun upsertProperty(key: String, value: String, onlyIfMissing: Boolean = false) {
      val idx = existingLines.indexOfFirst { line ->
        val trimmed = line.trim()
        !trimmed.startsWith("#") && trimmed.substringBefore('=').trim() == key
      }
      if (idx >= 0) {
        if (!onlyIfMissing) {
          val newLine = "$key=$value"
          if (existingLines[idx].trim() != newLine) {
            existingLines[idx] = newLine
            changed = true
          }
        }
      } else {
        existingLines.add("$key=$value")
        changed = true
      }
    }

    if (!aapt2Path.isNullOrBlank()) {
      upsertProperty("android.aapt2FromMavenOverride", aapt2Path)
    }

    val currentJvmArgs =
        existingLines
            .firstOrNull { !it.trim().startsWith("#") && it.substringBefore('=').trim() == "org.gradle.jvmargs" }
            ?.substringAfter('=', "")
            ?.trim()
    val parsedHeapMb =
        currentJvmArgs?.let { args ->
          Regex("""-Xmx(\d+)([mgMG])""").find(args)?.let { m ->
            val num = m.groupValues[1].toIntOrNull() ?: 0
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            if (unit == "g") num * 1024 else num
          }
        }
    val unsafeHeap =
        currentJvmArgs.isNullOrBlank() ||
            forceHeapTuning ||
            parsedHeapMb == null ||
            parsedHeapMb < 768 ||
            parsedHeapMb >= 1536 ||
            !currentJvmArgs.contains("-Dfile.encoding=", ignoreCase = true)
    if (unsafeHeap) {
      upsertProperty(
          "org.gradle.jvmargs",
          "-Xmx1024m -XX:MaxMetaspaceSize=384m -Dfile.encoding=UTF-8",
          onlyIfMissing = false,
      )
    }

    if (jdkHome != null && jdkHome.isDirectory && File(jdkHome, "bin/java").isFile) {
      upsertProperty("org.gradle.java.home", jdkHome.absolutePath)
    } else {
      // Strip stale/foreign org.gradle.java.home pointing to another IDE or non-existent dir
      val javaHomeLine =
          existingLines.firstOrNull {
            val t = it.trim()
            !t.startsWith("#") && t.substringBefore('=').trim() == "org.gradle.java.home"
          }
      if (javaHomeLine != null) {
        val rawPath = javaHomeLine.substringAfter('=', "").trim()
        val f = File(rawPath)
        if (!f.isDirectory || !File(f, "bin/java").isFile) {
          val fallback = MultiVersionToolchainManager.getActiveJdkHome()
          if (fallback != null && File(fallback, "bin/java").isFile) {
            upsertProperty("org.gradle.java.home", fallback.absolutePath)
          }
        }
      }
    }

    if (compileSdk != null && compileSdk > maxTestedCompileSdkForAgp(agpVersion)) {
      val existingSuppress =
          existingLines
              .firstOrNull { !it.trim().startsWith("#") && it.substringBefore('=').trim() == "android.suppressUnsupportedCompileSdk" }
              ?.substringAfter('=', "")
              ?.trim()
      val targetStr = compileSdk.toString()
      val mergedSuppress =
          if (existingSuppress.isNullOrBlank()) {
            targetStr
          } else {
            val tokens = existingSuppress.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (targetStr in tokens) existingSuppress else (tokens + targetStr).joinToString(",")
          }
      upsertProperty("android.suppressUnsupportedCompileSdk", mergedSuppress, onlyIfMissing = false)
    }

    upsertProperty("org.gradle.workers.max", "1", onlyIfMissing = !forceHeapTuning)
    upsertProperty("android.useAndroidX", "true", onlyIfMissing = true)

    if (changed || !propsFile.exists()) {
      propsFile.writeText(existingLines.joinToString("\n").trimEnd() + "\n", Charsets.UTF_8)
      return true
    }
    return false
  }

  // ---------------------------------------------------------------------------
  // Internal Utilities
  // ---------------------------------------------------------------------------

  fun resolveExistingArm64Aapt2(context: Context): File? {
    val envAapt2 = Environment.AAPT2
    if (envAapt2 != null && envAapt2.isFile && envAapt2.length() > 0L) {
      envAapt2.setExecutable(true, false)
      return envAapt2
    }
    val nativeLib =
        runCatching { File(context.applicationInfo.nativeLibraryDir, "libaapt2.so") }.getOrNull()
    if (nativeLib != null && nativeLib.isFile && nativeLib.length() > 0L && envAapt2 != null) {
      runCatching {
        envAapt2.parentFile?.mkdirs()
        nativeLib.copyTo(envAapt2, overwrite = true)
        envAapt2.setExecutable(true, false)
        return envAapt2
      }
    }
    return null
  }

  fun ensureNdkExecutables(ndkDir: File) {
    runCatching { NdkArchiveImporter().ensureExecutablePermissions(ndkDir) }
    ToolchainDownloadClient.markBinariesExecutable(ndkDir)
  }

  private fun ensureBuildToolsExecutables(btDir: File) {
    runCatching { ToolchainDoctor.repairBuildToolsWrappers(Environment.ANDROID_HOME) }
    ToolchainDownloadClient.markBinariesExecutable(btDir)
    btDir.listFiles()?.forEach { f ->
      if (f.isFile) {
        f.setExecutable(true, false)
      }
    }
  }

  private fun findLocalOfflineNdkArchive(): File? {
    val dirs =
        listOfNotNull(
            Environment.HOME?.let { File(it, "acs") },
            File("/sdcard/Download"),
            File("/storage/emulated/0/Download"),
        ).filter { it.isDirectory }
    for (dir in dirs) {
      val match =
          dir.listFiles()?.firstOrNull { f ->
            f.isFile &&
                f.length() > 5_000_000L &&
                f.name.contains("ndk", ignoreCase = true) &&
                (f.name.endsWith(".tar.xz", true) ||
                    f.name.endsWith(".tar.gz", true) ||
                    f.name.endsWith(".tgz", true) ||
                    f.name.endsWith(".zip", true))
          }
      if (match != null) return match
    }
    return null
  }

  private fun normalizeVersionForCategory(category: PackageCategory, raw: String): String {
    val trimmed = raw.trim()
    return when (category) {
      PackageCategory.JDK -> MultiVersionToolchainManager.extractMajorJavaVersion(trimmed)
      PackageCategory.SDK_PLATFORM -> trimmed.removePrefix("android-")
      PackageCategory.AAPT2 -> trimmed.ifBlank { "arm64" }
      PackageCategory.OFFLINE_NDK -> trimmed.ifBlank { "aide_ndk_arm64" }
      else -> trimmed
    }
  }

  private fun estimateRequiredBytes(category: PackageCategory): Long =
      when (category) {
        PackageCategory.JDK -> 180L * 1024 * 1024
        PackageCategory.GRADLE -> 140L * 1024 * 1024
        PackageCategory.ONLINE_NDK -> 420L * 1024 * 1024
        PackageCategory.OFFLINE_NDK -> 320L * 1024 * 1024
        PackageCategory.SDK_PLATFORM -> 85L * 1024 * 1024
        PackageCategory.BUILD_TOOLS -> 65L * 1024 * 1024
        PackageCategory.CMAKE -> 45L * 1024 * 1024
        PackageCategory.AAPT2 -> 10L * 1024 * 1024
      }

  private fun getAvailableStorageBytes(dir: File): Long {
    return runCatching {
      val target = if (dir.exists()) dir else Environment.ROOT ?: return@runCatching Long.MAX_VALUE
      val stat = StatFs(target.absolutePath)
      stat.availableBytes
    }.getOrDefault(Long.MAX_VALUE)
  }

  @Suppress("DEPRECATION")
  private fun isInternetReachable(context: Context): Boolean {
    return runCatching {
      val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching true
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      } else {
        cm.activeNetworkInfo?.isConnected == true
      }
    }.getOrDefault(true)
  }

  private fun resolveAcsArch(): String {
    return when (getCpuArchitecture()) {
      "armeabi-v7a" -> "armeabi-v7a"
      "x86_64" -> "x86_64"
      else -> "arm64-v8a"
    }
  }
}
