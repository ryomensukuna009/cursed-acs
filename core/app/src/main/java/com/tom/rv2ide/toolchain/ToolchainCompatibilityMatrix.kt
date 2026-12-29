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

enum class DetectedBuildMode(val displayName: String) {
  OFFLINE_NDK("Offline NDK"),
  GRADLE_ANDROID("Gradle Android"),
  GRADLE_HYBRID_NDK("Gradle + NDK"),
}

data class AgpCompatibilityRule(
    val agpRangeLabel: String,
    val minGradle: String,
    val recommendedGradle: String,
    val minJdk: Int,
    val maxJdk: Int,
    val recommendedJdk: Int,
    val defaultNdk: String? = null,
    val builtInKotlin: Boolean = false,
)

data class ResolvedTargetVersions(
    val targetGradleVersion: String,
    val targetJdkMajor: Int,
    val defaultNdkVersion: String?,
    val agpBuiltInKotlin: Boolean,
    val compatibilityRule: AgpCompatibilityRule,
)

/**
 * Verified AGP <-> Gradle <-> JDK <-> NDK compatibility matrix for CURSED ACS.
 *
 * Encodes exact minimum Gradle versions for AGP 7.0–9.5+ and strict JDK bounds:
 * - JDK 11 only runs up to Gradle 8.14.x
 * - Gradle 8.5+ supports JDK 21
 * - Gradle 9.0+ strictly requires JDK 17+
 */
object ToolchainCompatibilityMatrix {

  const val AGP_9_DEFAULT_NDK = "28.2.13676358"
  const val DEFAULT_STABLE_NDK = "27.2.12479018"

  /**
   * Curated JDK majors supported for auto-provisioning (JDK 11 via custom/APT if available, 17, 21).
   */
  val SUPPORTED_JDK_MAJORS = listOf(11, 17, 21)

  fun compareVersions(a: String?, b: String?): Int {
    if (a.isNullOrBlank() && b.isNullOrBlank()) return 0
    if (a.isNullOrBlank()) return -1
    if (b.isNullOrBlank()) return 1
    val cleanA = a.trim().substringBefore('-').substringBefore('+')
    val cleanB = b.trim().substringBefore('-').substringBefore('+')
    val pa = cleanA.split('.').mapNotNull { it.toIntOrNull() }
    val pb = cleanB.split('.').mapNotNull { it.toIntOrNull() }
    val maxLen = maxOf(pa.size, pb.size)
    for (i in 0 until maxLen) {
      val va = pa.getOrElse(i) { 0 }
      val vb = pb.getOrElse(i) { 0 }
      if (va != vb) return va.compareTo(vb)
    }
    return 0
  }

  fun parseMajorMinor(version: String?): Pair<Int, Int>? {
    if (version.isNullOrBlank()) return null
    val clean = version.trim().substringBefore('-').substringBefore('+')
    val parts = clean.split('.')
    val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return major to minor
  }

  /**
   * Resolves the verified compatibility rule for a parsed AGP version (or sensible modern default).
   */
  fun ruleForAgp(agpVersion: String?): AgpCompatibilityRule {
    val parsed = parseMajorMinor(agpVersion)
    if (parsed == null) {
      return AgpCompatibilityRule(
          agpRangeLabel = "AGP 8.x (default)",
          minGradle = "8.7",
          recommendedGradle = "8.13",
          minJdk = 17,
          maxJdk = 21,
          recommendedJdk = 17,
          defaultNdk = DEFAULT_STABLE_NDK,
          builtInKotlin = false,
      )
    }
    val (major, minor) = parsed
    return when {
      major >= 9 && minor >= 4 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 9.4–9.5",
              minGradle = "9.6.0",
              recommendedGradle = "9.6.0",
              minJdk = 17,
              maxJdk = 25,
              recommendedJdk = 21,
              defaultNdk = AGP_9_DEFAULT_NDK,
              builtInKotlin = true,
          )
      major == 9 && minor == 3 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 9.3",
              minGradle = "9.5.0",
              recommendedGradle = "9.5.0",
              minJdk = 17,
              maxJdk = 25,
              recommendedJdk = 21,
              defaultNdk = AGP_9_DEFAULT_NDK,
              builtInKotlin = true,
          )
      major == 9 && minor == 2 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 9.2",
              minGradle = "9.4.1",
              recommendedGradle = "9.4.1",
              minJdk = 17,
              maxJdk = 25,
              recommendedJdk = 21,
              defaultNdk = AGP_9_DEFAULT_NDK,
              builtInKotlin = true,
          )
      major == 9 && minor == 1 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 9.1",
              minGradle = "9.3.1",
              recommendedGradle = "9.3.1",
              minJdk = 17,
              maxJdk = 25,
              recommendedJdk = 21,
              defaultNdk = AGP_9_DEFAULT_NDK,
              builtInKotlin = true,
          )
      major >= 9 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 9.0",
              minGradle = "9.1.0",
              recommendedGradle = "9.1.0",
              minJdk = 17,
              maxJdk = 25,
              recommendedJdk = 21,
              defaultNdk = AGP_9_DEFAULT_NDK,
              builtInKotlin = true,
          )
      major == 8 && minor >= 11 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.11–8.13",
              minGradle = "8.13",
              recommendedGradle = "8.13",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor >= 9 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.9–8.10",
              minGradle = "8.11.1",
              recommendedGradle = "8.11.1",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor == 8 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.8",
              minGradle = "8.10.2",
              recommendedGradle = "8.10.2",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor == 7 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.7",
              minGradle = "8.9",
              recommendedGradle = "8.9",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor >= 5 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.5–8.6",
              minGradle = "8.7",
              recommendedGradle = "8.7",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor == 4 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.4",
              minGradle = "8.6",
              recommendedGradle = "8.6",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor == 3 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.3",
              minGradle = "8.4",
              recommendedGradle = "8.4",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 && minor == 2 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.2",
              minGradle = "8.2",
              recommendedGradle = "8.2.1",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 8 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 8.0–8.1",
              minGradle = "8.0",
              recommendedGradle = "8.0.2",
              minJdk = 17,
              maxJdk = 21,
              recommendedJdk = 17,
              defaultNdk = DEFAULT_STABLE_NDK,
          )
      major == 7 && minor >= 4 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 7.4",
              minGradle = "7.5",
              recommendedGradle = "7.5",
              minJdk = 11,
              maxJdk = 17,
              recommendedJdk = 17,
              defaultNdk = "25.2.9519653",
          )
      major == 7 && minor == 3 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 7.3",
              minGradle = "7.4",
              recommendedGradle = "7.4.2",
              minJdk = 11,
              maxJdk = 17,
              recommendedJdk = 11,
              defaultNdk = "25.2.9519653",
          )
      major == 7 && minor == 2 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 7.2",
              minGradle = "7.3.3",
              recommendedGradle = "7.3.3",
              minJdk = 11,
              maxJdk = 17,
              recommendedJdk = 11,
              defaultNdk = "25.2.9519653",
          )
      major == 7 && minor == 1 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 7.1",
              minGradle = "7.2",
              recommendedGradle = "7.2",
              minJdk = 11,
              maxJdk = 17,
              recommendedJdk = 11,
              defaultNdk = "25.2.9519653",
          )
      major == 7 ->
          AgpCompatibilityRule(
              agpRangeLabel = "AGP 7.0",
              minGradle = "7.0",
              recommendedGradle = "7.0.2",
              minJdk = 11,
              maxJdk = 17,
              recommendedJdk = 11,
              defaultNdk = "25.2.9519653",
          )
      else ->
          AgpCompatibilityRule(
              agpRangeLabel = "Legacy AGP (< 7.0)",
              minGradle = "6.7.1",
              recommendedGradle = "6.9.4",
              minJdk = 11,
              maxJdk = 11,
              recommendedJdk = 11,
              defaultNdk = "25.2.9519653",
          )
    }
  }

  /**
   * Enforces Gradle <-> JDK compatibility:
   * - JDK 11 runs only up to Gradle 8.14.x (< 9.0)
   * - Gradle 8.5+ supports JDK 21 (8.0–8.4 supports up to JDK 20; 7.3+ supports JDK 17)
   * - Gradle 9.0+ strictly requires JDK 17+
   */
  fun isJdkCompatibleWithGradle(jdkMajor: Int, gradleVersion: String?): Boolean {
    val parsed = parseMajorMinor(gradleVersion) ?: return jdkMajor in 17..21
    val (gMaj, gMin) = parsed
    return when {
      gMaj >= 9 -> jdkMajor in 17..25
      gMaj == 8 && gMin >= 5 -> jdkMajor in 11..21
      gMaj == 8 -> jdkMajor in 11..20
      gMaj == 7 && gMin >= 3 -> jdkMajor in 11..17
      gMaj == 7 -> jdkMajor == 11
      else -> jdkMajor == 11
    }
  }

  fun isGradleCompatibleWithAgp(gradleVersion: String?, agpVersion: String?): Boolean {
    if (gradleVersion.isNullOrBlank()) return false
    val rule = ruleForAgp(agpVersion)
    if (compareVersions(gradleVersion, rule.minGradle) < 0) return false
    val agpParsed = parseMajorMinor(agpVersion)
    val gradleParsed = parseMajorMinor(gradleVersion)
    if (agpParsed != null && gradleParsed != null) {
      // AGP 7.x should stay within Gradle 7.x (up to 7.6.x)
      if (agpParsed.first == 7 && gradleParsed.first >= 8) return false
      // AGP 8.x should stay within Gradle 8.x (up to 8.14.x)
      if (agpParsed.first == 8 && gradleParsed.first >= 9) return false
    }
    return true
  }

  fun minimumGradleForJdk(jdkMajor: Int): String {
    return when {
      jdkMajor >= 21 -> "8.5"
      jdkMajor >= 17 -> "7.3"
      else -> "7.0"
    }
  }

  fun minimumJdkForGradle(gradleVersion: String?): Int {
    val parsed = parseMajorMinor(gradleVersion) ?: return 17
    return if (parsed.first >= 9) 17 else 11
  }

  fun resolveTargetToolchain(
      agpVersion: String?,
      wrapperGradleVersion: String?,
      projectJavaMajor: Int?,
      installedGradleVersions: List<String>,
      installedJdkMajors: List<Int>,
  ): ResolvedTargetVersions {
    val rule = ruleForAgp(agpVersion)

    // 1. Resolve target Gradle version compatible with AGP and wrapper (if valid)
    val compatibleInstalledGradle =
        installedGradleVersions
            .filter { isGradleCompatibleWithAgp(it, agpVersion) }
            .sortedWith { a, b -> compareVersions(b, a) }

    val targetGradle =
        when {
          !wrapperGradleVersion.isNullOrBlank() &&
              isGradleCompatibleWithAgp(wrapperGradleVersion, agpVersion) -> {
            if (installedGradleVersions.any { it == wrapperGradleVersion }) {
              wrapperGradleVersion
            } else {
              // If wrapper is compatible but not installed, check if an exact/newer same-major
              // installed Gradle exists (unless wrapper is explicitly newer)
              val sameMajorInstalled =
                  compatibleInstalledGradle.firstOrNull {
                    parseMajorMinor(it)?.first == parseMajorMinor(wrapperGradleVersion)?.first &&
                        compareVersions(it, wrapperGradleVersion) >= 0
                  }
              sameMajorInstalled ?: wrapperGradleVersion
            }
          }
          compatibleInstalledGradle.isNotEmpty() -> compatibleInstalledGradle.first()
          else -> rule.recommendedGradle
        }

    // 2. Resolve target JDK major satisfying BOTH AGP rule and Gradle version (and project sourceCompat)
    val minAllowedJdk = maxOf(rule.minJdk, minimumJdkForGradle(targetGradle), projectJavaMajor ?: 0)
        .coerceIn(rule.minJdk, rule.maxJdk)
    val compatibleCandidates =
        SUPPORTED_JDK_MAJORS.filter { maj ->
          maj in minAllowedJdk..rule.maxJdk && isJdkCompatibleWithGradle(maj, targetGradle)
        }

    val installedMatching =
        installedJdkMajors.firstOrNull { it in compatibleCandidates }
            ?: installedJdkMajors.firstOrNull {
              it in rule.minJdk..rule.maxJdk && isJdkCompatibleWithGradle(it, targetGradle)
            }

    val targetJdk =
        installedMatching
            ?: compatibleCandidates.firstOrNull { it == rule.recommendedJdk }
            ?: compatibleCandidates.firstOrNull()
            ?: rule.recommendedJdk

    return ResolvedTargetVersions(
        targetGradleVersion = targetGradle,
        targetJdkMajor = targetJdk,
        defaultNdkVersion = rule.defaultNdk,
        agpBuiltInKotlin = rule.builtInKotlin,
        compatibilityRule = rule,
    )
  }
}
