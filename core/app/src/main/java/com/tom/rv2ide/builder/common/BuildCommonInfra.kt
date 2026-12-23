/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.builder.common

import com.tom.rv2ide.artificial.tools.ProcessTreeKiller
import com.tom.rv2ide.ndk.NdkResolver
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.toolchain.MultiVersionToolchainManager
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory

/** Immutable JDK toolchain descriptor for build orchestration. */
data class JdkToolchainSpec(
    val homeDir: File?,
    val majorVersion: Int,
) {
  val isValid: Boolean
    get() = homeDir != null && File(homeDir, "bin/java").isFile
}

/** Immutable Gradle toolchain descriptor isolated to Gradle builds. */
data class GradleToolchainSpec(
    val gradleHome: File?,
    val activeVersion: String?,
    val gradleUserHome: File,
)

/** Immutable NDK toolchain descriptor isolated per pipeline (offline vs SDK NDK). */
data class NdkToolchainSpec(
    val ndkHome: File?,
    val revision: String?,
    val isOfflineStandalone: Boolean,
)

/** Read-only snapshot of installed build toolchains without mutating global state. */
data class ToolchainSnapshot(
    val jdk: JdkToolchainSpec,
    val gradle: GradleToolchainSpec,
    val offlineNdk: NdkToolchainSpec?,
    val onlineSdkNdk: NdkToolchainSpec?,
    val androidHome: File?,
    val prefixDir: File?,
    val binDir: File?,
    val tmpDir: File?,
)

/**
 * Shared read-only toolchain path registry.
 *
 * Strictly separates Gradle/JDK paths from Offline NDK and Online SDK NDK paths so neither pipeline
 * alters or leaks state into the other.
 */
object BuildToolchainRegistry {

  fun snapshot(projectRoot: File? = null): ToolchainSnapshot {
    val jdkHome = runCatching { MultiVersionToolchainManager.getActiveJdkHome() }.getOrNull()
        ?: Environment.JAVA_HOME?.takeIf { it.isDirectory }
    val jdkMajor = detectJdkMajor(jdkHome)

    val gradleHome =
        runCatching { MultiVersionToolchainManager.getActiveGradleHome() }.getOrNull()
            ?: BuildPreferences.gradleInstallationDir
                .takeIf { it.isNotBlank() }
                ?.let { File(it) }
                ?.takeIf { it.isDirectory }

    val gradleVer = gradleHome?.name?.takeIf { it.isNotBlank() }
    val gradleUserHome =
        Environment.GRADLE_USER_HOME ?: File(Environment.HOME ?: File("/"), ".gradle")

    val offlineNdkDir = runCatching { NdkResolver.resolveOfflineNdk(projectRoot) }.getOrNull()
    val offlineNdkSpec =
        offlineNdkDir?.let { resolved ->
          NdkToolchainSpec(
              ndkHome = resolved.dir,
              revision = readNdkRevision(resolved.dir) ?: resolved.dir.name,
              isOfflineStandalone = true,
          )
        }

    val onlineNdkDir = runCatching { NdkResolver.resolveGradleSdkNdk(projectRoot) }.getOrNull()
    val onlineNdkSpec =
        onlineNdkDir?.let { resolved ->
          NdkToolchainSpec(
              ndkHome = resolved.dir,
              revision = readNdkRevision(resolved.dir) ?: resolved.dir.name,
              isOfflineStandalone = false,
          )
        }

    return ToolchainSnapshot(
        jdk = JdkToolchainSpec(homeDir = jdkHome, majorVersion = jdkMajor),
        gradle =
            GradleToolchainSpec(
                gradleHome = gradleHome,
                activeVersion = gradleVer,
                gradleUserHome = gradleUserHome,
            ),
        offlineNdk = offlineNdkSpec,
        onlineSdkNdk = onlineNdkSpec,
        androidHome = Environment.ANDROID_HOME?.takeIf { it.isDirectory },
        prefixDir = Environment.PREFIX?.takeIf { it.isDirectory },
        binDir = Environment.BIN_DIR?.takeIf { it.isDirectory },
        tmpDir = Environment.TMP_DIR,
    )
  }

  /** Reads `Pkg.Revision` from `source.properties`, falling back to `null` if unavailable. */
  fun readNdkRevision(ndkDir: File?): String? {
    if (ndkDir == null || !ndkDir.isDirectory) return null
    val srcProps = File(ndkDir, "source.properties")
    if (!srcProps.isFile) return null
    return runCatching {
          Properties().useLoad(srcProps).getProperty("Pkg.Revision")?.trim()?.takeIf { it.isNotEmpty() }
        }
        .getOrNull()
  }

  private fun detectJdkMajor(jdkHome: File?): Int {
    if (jdkHome == null) return 0
    val releaseFile = File(jdkHome, "release")
    if (releaseFile.isFile) {
      val ver =
          runCatching {
                Properties().useLoad(releaseFile).getProperty("JAVA_VERSION")?.replace("\"", "")
              }
              .getOrNull()
      if (!ver.isNullOrBlank()) {
        val parts = ver.split('.')
        val first = parts.firstOrNull()?.toIntOrNull()
        if (first != null) {
          return if (first == 1 && parts.size > 1) parts[1].toIntOrNull() ?: 8 else first
        }
      }
    }
    return Regex("""java-(\d+)""").find(jdkHome.name)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?: 17
  }

  private fun Properties.useLoad(file: File): Properties = apply {
    file.inputStream().use { load(it) }
  }
}

/**
 * Pure, isolated environment builder.
 *
 * Guarantees Gradle and Offline NDK pipelines never pollute each other's `PATH`, `JAVA_HOME`,
 * `GRADLE_*`, or `ANDROID_NDK_*` variables.
 */
object BuildEnvAssembler {

  private val OFFLINE_NDK_ONLY_VARS =
      listOf("OFFLINE_NDK_HOME", "NDK_BUILD_CMD", "AIDE_NDK_ROOT")
  private val GRADLE_ONLY_VARS =
      listOf("GRADLE_HOME", "GRADLE_USER_HOME", "GRADLE_OPTS", "JAVA_HOME", "JDK_HOME")

  /** Returns an isolated environment map for Gradle builds & Tooling API daemons. */
  fun assembleGradleEnvironment(
      baseEnv: Map<String, String> = System.getenv(),
      javaHomeOverride: File? = null,
      gradleHomeOverride: File? = null,
      includeOnlineSdkNdk: File? = null,
  ): MutableMap<String, String> {
    val env = LinkedHashMap<String, String>(baseEnv.size + 16)
    env.putAll(baseEnv)

    // Remove any offline-NDK-only variables so they cannot leak into Gradle/AGP
    for (k in OFFLINE_NDK_ONLY_VARS) {
      env.remove(k)
    }
    env.keys
        .filter { it.startsWith("OFFLINE_NDK_") }
        .toList()
        .forEach { env.remove(it) }

    // Apply standard IDE base environment without forcing Offline NDK vars
    Environment.putEnvironment(env, true)

    val snapshot = BuildToolchainRegistry.snapshot()
    val effectiveJava =
        javaHomeOverride?.takeIf { it.isDirectory }
            ?: snapshot.jdk.homeDir?.takeIf { it.isDirectory }
    if (effectiveJava != null) {
      env["JAVA_HOME"] = effectiveJava.absolutePath
    }

    if (gradleHomeOverride != null && gradleHomeOverride.isDirectory) {
      env["GRADLE_HOME"] = gradleHomeOverride.absolutePath
    }
    env["GRADLE_USER_HOME"] = snapshot.gradle.gradleUserHome.absolutePath

    // Scope PATH with active JDK/bin first, then IDE/system binaries (excluding offline-ndk)
    val pathSegments = LinkedHashSet<String>()
    effectiveJava?.let { File(it, "bin").takeIf { d -> d.isDirectory }?.absolutePath }?.let(pathSegments::add)
    gradleHomeOverride?.let { File(it, "bin").takeIf { d -> d.isDirectory }?.absolutePath }?.let(pathSegments::add)
    snapshot.binDir?.absolutePath?.let(pathSegments::add)
    snapshot.androidHome?.let { File(it, "platform-tools").takeIf { d -> d.isDirectory }?.absolutePath }?.let(pathSegments::add)
    env["PATH"]?.split(File.pathSeparatorChar)?.forEach { seg ->
      if (seg.isNotBlank() && !seg.contains("offline-ndk")) {
        pathSegments.add(seg)
      }
    }
    env["PATH"] = pathSegments.joinToString(File.pathSeparator)

    // Clear online NDK vars unless caller explicitly passes a validated Online SDK NDK
    env.remove("ANDROID_NDK_HOME")
    env.remove("ANDROID_NDK_ROOT")
    env.remove("NDK_HOME")
    env.remove("NDK_ROOT")
    if (includeOnlineSdkNdk != null && includeOnlineSdkNdk.isDirectory) {
      env["ANDROID_NDK_ROOT"] = includeOnlineSdkNdk.absolutePath
      env["ANDROID_NDK_HOME"] = includeOnlineSdkNdk.absolutePath
    }

    return env
  }

  /** Returns an isolated environment map strictly for Offline NDK (`ndk-build` / Clang) pipelines. */
  fun assembleOfflineNdkEnvironment(
      baseEnv: Map<String, String> = System.getenv(),
      offlineNdkDir: File,
      workingTempDir: File? = null,
  ): MutableMap<String, String> {
    val env = LinkedHashMap<String, String>(baseEnv.size + 12)
    env.putAll(baseEnv)

    // Scrub Gradle/JDK/online-SDK-NDK vars so offline native builds remain hermetic
    for (k in GRADLE_ONLY_VARS) {
      env.remove(k)
    }
    env.keys
        .filter { it.startsWith("ORG_GRADLE_") || it.startsWith("ANDROID_NDK_") }
        .toList()
        .forEach { env.remove(it) }
    env.remove("NDK_HOME")

    val snapshot = BuildToolchainRegistry.snapshot()
    env["HOME"] = (Environment.HOME ?: offlineNdkDir.parentFile ?: offlineNdkDir).absolutePath
    snapshot.prefixDir?.let { env["PREFIX"] = it.absolutePath }
    snapshot.androidHome?.let { env["ANDROID_HOME"] = it.absolutePath }
    env["NDK_ROOT"] = offlineNdkDir.absolutePath
    env["OFFLINE_NDK_HOME"] = offlineNdkDir.absolutePath
    (workingTempDir ?: snapshot.tmpDir)?.let { env["TMPDIR"] = it.absolutePath }

    val pathSegments = LinkedHashSet<String>()
    pathSegments.add(offlineNdkDir.absolutePath)
    File(offlineNdkDir, "bin").takeIf { it.isDirectory }?.let { pathSegments.add(it.absolutePath) }
    snapshot.binDir?.let { pathSegments.add(it.absolutePath) }
    pathSegments.add("/system/bin")
    pathSegments.add("/system/xbin")
    env["PATH"] = pathSegments.joinToString(File.pathSeparator)

    return env
  }
}

/** Result from [BuildProcessRunner]. */
data class BuildProcessResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
    val cancelled: Boolean = false,
    val durationMs: Long = 0L,
)

/** Common cancellation-safe process execution helper for both Gradle and NDK builders. */
object BuildProcessRunner {

  private const val MAX_CAPTURED_CHARS = 512 * 1024

  fun runStreaming(
      command: List<String>,
      workingDir: File,
      environment: Map<String, String>,
      timeoutSeconds: Long = 300L,
      cancelSignal: AtomicBoolean? = null,
      onLine: ((String) -> Unit)? = null,
  ): BuildProcessResult {
    val startMs = System.currentTimeMillis()
    val pb =
        ProcessBuilder(command)
            .directory(workingDir)
            .redirectErrorStream(true)
    val pbEnv = pb.environment()
    pbEnv.clear()
    pbEnv.putAll(environment)

    val proc = ProcessTreeKiller.startIsolated(pb)
    val captured = StringBuilder()
    val captureLock = Any()

    val reader =
        Thread {
              try {
                proc.inputStream.bufferedReader().use { reader ->
                  var line: String?
                  while (reader.readLine().also { line = it } != null) {
                    val safeLine = line ?: continue
                    synchronized(captureLock) {
                      if (captured.length < MAX_CAPTURED_CHARS) {
                        captured.appendLine(safeLine)
                      }
                    }
                    onLine?.invoke(safeLine)
                  }
                }
              } catch (_: Throwable) {}
            }
            .apply {
              isDaemon = true
              name = "BuildProcReader"
              start()
            }

    val deadlineMs = System.currentTimeMillis() + timeoutSeconds.coerceAtLeast(5L) * 1000L
    var cancelled = false
    var timedOut = false
    while (proc.isAlive) {
      if (cancelSignal?.get() == true) {
        cancelled = true
        ProcessTreeKiller.killProcessTree(proc)
        break
      }
      if (System.currentTimeMillis() > deadlineMs) {
        timedOut = true
        ProcessTreeKiller.killProcessTree(proc)
        break
      }
      try {
        Thread.sleep(100L)
      } catch (_: InterruptedException) {
        cancelled = true
        ProcessTreeKiller.killProcessTree(proc)
        break
      }
    }

    runCatching { reader.join(1000L) }
    val exitCode =
        if (cancelled) 130
        else if (timedOut) 124
        else runCatching { proc.exitValue() }.getOrDefault(-1)

    val outText = synchronized(captureLock) { captured.toString() }
    return BuildProcessResult(
        exitCode = exitCode,
        output = outText,
        timedOut = timedOut,
        cancelled = cancelled,
        durationMs = System.currentTimeMillis() - startMs,
    )
  }
}

/** Bounded streaming log bus shared across build pipelines without holding unbounded UI memory. */
object BuildLogBus {

  private const val MAX_BUFFERED_LINES = 1500
  private val log = LoggerFactory.getLogger(BuildLogBus::class.java)
  private val listeners = CopyOnWriteArrayList<(String, String) -> Unit>()
  private val ring = ArrayDeque<Pair<String, String>>(MAX_BUFFERED_LINES)
  private val lock = Any()

  fun subscribe(listener: (pipeline: String, line: String) -> Unit) {
    listeners.addIfAbsent(listener)
  }

  fun unsubscribe(listener: (pipeline: String, line: String) -> Unit) {
    listeners.remove(listener)
  }

  fun emit(pipeline: String, line: String) {
    synchronized(lock) {
      while (ring.size >= MAX_BUFFERED_LINES) {
        ring.removeFirst()
      }
      ring.addLast(pipeline to line)
    }
    for (listener in listeners) {
      runCatching { listener(pipeline, line) }
          .onFailure { log.debug("BuildLogBus listener error", it) }
    }
  }

  fun recentLines(limit: Int = 200): List<Pair<String, String>> {
    synchronized(lock) {
      if (ring.isEmpty()) return emptyList()
      val dropCount = (ring.size - limit).coerceAtLeast(0)
      return ring.drop(dropCount)
    }
  }

  fun clear() {
    synchronized(lock) { ring.clear() }
  }
}
