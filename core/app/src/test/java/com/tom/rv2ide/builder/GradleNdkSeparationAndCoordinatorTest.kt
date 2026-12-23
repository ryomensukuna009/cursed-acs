package com.tom.rv2ide.builder

import com.tom.rv2ide.builder.common.BuildEnvAssembler
import com.tom.rv2ide.builder.gradle.GradleBuildCoordinator
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GradleNdkSeparationAndCoordinatorTest {

  @get:Rule val temp = TemporaryFolder()

  @Test
  fun offlineNdkEnvStripsGradleAndJavaVariables() {
    val offlineNdk = temp.newFolder("offline-ndk", "aide_ndk_arm64")
    val workTmp = temp.newFolder("tmp")
    val dirtyBase =
        mapOf(
            "GRADLE_HOME" to "/fake/gradle",
            "GRADLE_USER_HOME" to "/fake/.gradle",
            "ORG_GRADLE_PROJECT_foo" to "bar",
            "JAVA_HOME" to "/fake/jdk17",
            "ANDROID_NDK_ROOT" to "/fake/sdk/ndk/29.0",
            "PATH" to "/usr/bin",
        )

    val env =
        BuildEnvAssembler.assembleOfflineNdkEnvironment(
            baseEnv = dirtyBase,
            offlineNdkDir = offlineNdk,
            workingTempDir = workTmp,
        )

    assertFalse(env.containsKey("GRADLE_HOME"))
    assertFalse(env.containsKey("GRADLE_USER_HOME"))
    assertFalse(env.containsKey("ORG_GRADLE_PROJECT_foo"))
    assertFalse(env.containsKey("JAVA_HOME"))
    assertFalse(env.containsKey("ANDROID_NDK_ROOT"))
    assertEquals(offlineNdk.absolutePath, env["OFFLINE_NDK_HOME"])
    assertEquals(offlineNdk.absolutePath, env["NDK_ROOT"])
    assertTrue(env["PATH"]?.contains(offlineNdk.absolutePath) == true)
  }

  @Test
  fun agp813RequiresMinimumGradle813() {
    assertEquals("8.13", GradleBuildCoordinator.minimumGradleForAgp("8.13.0"))
    assertTrue(GradleBuildCoordinator.compareVersions("8.1.1", "8.13") < 0)
    assertEquals(0, GradleBuildCoordinator.compareVersions("8.13", "8.13"))
    assertTrue(GradleBuildCoordinator.compareVersions("8.13.1", "8.13") > 0)
  }

  @Test
  fun repairsFlattenedWrapperDistributionAndStaleJarCache() {
    val gradleHome = temp.newFolder(".gradle")
    val flatDist = File(gradleHome, "wrapper/dists/gradle-8.13-bin/gradle-8.13").apply { mkdirs() }
    File(flatDist, "bin").mkdirs()
    File(flatDist, "lib").mkdirs()
    File(flatDist, "bin/gradle").writeText("#!/bin/sh")

    val fixed = GradleBuildCoordinator.repairFlattenedWrapperDistributions(gradleHome)
    assertTrue(fixed.isNotEmpty())
    assertFalse(flatDist.exists())

    val jarsDir = File(gradleHome, "caches/jars-9").apply { mkdirs() }
    val staleLock = File(jarsDir, "jars-9.lock").apply {
      writeText("lock")
      setLastModified(System.currentTimeMillis() - 120_000L)
    }
    val brokenEntry = File(jarsDir, "18366b").apply { mkdirs() }
    File(brokenEntry, "bcprov-jdk18on-1.79.jar").createNewFile()

    val brokenInit = File(jarsDir, "4cffe4/init").apply { mkdirs() }
    File(jarsDir, "4cffe4/init.receipt").createNewFile()
    File(brokenInit, "ide_logger_init_abc.class").writeText("partial")

    val cleared = GradleBuildCoordinator.clearStaleJarCacheLocks(gradleHome)
    assertTrue(cleared.isNotEmpty())
    assertFalse(staleLock.exists())
    assertFalse(brokenEntry.exists())
    assertFalse(brokenInit.parentFile.exists())
  }

  @Test
  fun diagnosesBcprovAndCxx1104() {
    val bcprovHint =
        GradleBuildCoordinator.diagnoseBuildFailure(
            "org.gradle.api.GradleException: Failed to create Jar file .../bcprov-jdk18on-1.79.jar."
        )
    assertTrue(bcprovHint?.contains("Gradle 8.13+") == true)

    val cxxHint =
        GradleBuildCoordinator.diagnoseBuildFailure(
            "[CXX1104] NDK from ndk.dir had version [29.0.14206865] which disagrees"
        )
    assertTrue(cxxHint?.contains("Pkg.Revision") == true)
  }
}
