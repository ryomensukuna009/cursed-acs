/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.services.builder

import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.toolchain.ProjectToolchainResolver
import com.tom.rv2ide.tooling.api.messages.GradleDistributionParams
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File

/**
 * Resolves the Gradle installation root directory from an unpacked wrapper dists directory
 * or managed Gradle store (e.g. ~/.androidide/gradle/8.13 or ~/.gradle/wrapper/dists/...).
 */
fun findGradleHomeInDir(distDir: File): File? =
    MultiVersionToolchainManager.findGradleRootInDir(distDir)

fun findAnyInstalledGradleHome(): File? {
  val installed = MultiVersionToolchainManager.listInstalledGradle(includeSizes = false)
  for (entry in installed) {
    val home = MultiVersionToolchainManager.findGradleRootInDir(entry.installDir)
    if (home != null && home.exists()) return home
  }
  return null
}

/**
 * Resolves the Gradle distribution for a specific [projectDir]:
 * 1. Per-project auto-matched Gradle version (if Auto-Match is enabled and installed locally).
 * 2. Active selected Gradle version in MultiVersionToolchainManager / custom installation path.
 * 3. Any locally installed Gradle distribution.
 * 4. Gradle wrapper fallback.
 */
fun resolveGradleDistributionParamsForProject(projectDir: File?): GradleDistributionParams {
  // Run isolated Gradle housekeeping (fix broken wrapper dists & stale jars-9 locks)
  val preflight =
      try {
        com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.runPreFlightHousekeeping(projectDir)
      } catch (_: Throwable) {
        null
      }

  // 1. Per-project or global active Gradle resolved via ProjectToolchainResolver (with AGP compat check)
  try {
    val resolvedHome = ProjectToolchainResolver.resolveEffectiveGradleHome(projectDir)
    val agpVer = projectDir?.let { com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.parseAgpVersion(it) }
    val minForAgp = com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.minimumGradleForAgp(agpVer)
    if (resolvedHome != null && resolvedHome.exists()) {
      val tooOld =
          minForAgp != null &&
              com.tom.rv2ide.builder.gradle.GradleBuildCoordinator.compareVersions(
                  resolvedHome.name, minForAgp) < 0
      if (!tooOld) {
        return GradleDistributionParams.forInstallationDir(resolvedHome.absolutePath)
      }
      val compat = preflight?.resolvedGradleHome
      if (compat != null && compat.exists()) {
        return GradleDistributionParams.forInstallationDir(compat.absolutePath)
      }
    } else if (preflight?.resolvedGradleHome != null && preflight.resolvedGradleHome.exists()) {
      return GradleDistributionParams.forInstallationDir(preflight.resolvedGradleHome.absolutePath)
    }
  } catch (_: Throwable) {}

  // 2. Explicit custom Gradle installation directory preference
  if (BuildPreferences.gradleInstallationDir.isNotBlank()) {
    val customDir = File(BuildPreferences.gradleInstallationDir)
    if (customDir.exists() && customDir.isDirectory) {
      return GradleDistributionParams.forInstallationDir(BuildPreferences.gradleInstallationDir)
    }
  }

  // 3. Active selected version from IDEConfigurations / IBuildSystemUtils
  val selectedVersion = IBuildSystemUtils.getActiveGradleVersion()
  if (!selectedVersion.isNullOrBlank() && selectedVersion != "skip" && selectedVersion != "all") {
    MultiVersionToolchainManager.resolveGradleHome(selectedVersion)?.let { home ->
      return GradleDistributionParams.forInstallationDir(home.absolutePath)
    }
  }

  // 4. Fallback: Automatically use any other locally installed Gradle version if available
  val anyHome = findAnyInstalledGradleHome()
  if (anyHome != null && anyHome.exists()) {
    return GradleDistributionParams.forInstallationDir(anyHome.absolutePath)
  }

  // 5. Default to Gradle wrapper
  return GradleDistributionParams.WRAPPER
}

val gradleDistributionParams: GradleDistributionParams
  get() {
    val projectDir =
        try {
          ProjectManagerImpl.getInstance().projectDir
        } catch (_: Throwable) {
          null
        }
    return resolveGradleDistributionParamsForProject(projectDir)
  }
