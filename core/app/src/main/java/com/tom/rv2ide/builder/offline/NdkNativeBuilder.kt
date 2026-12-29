/*
 *  This file is part of AndroidCodeStudio.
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
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.builder.offline

import com.tom.rv2ide.ndk.NdkSmokeTester
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.GeneralFileUtils
import com.tom.rv2ide.utils.IBuildSystemUtils
import java.io.File
import java.util.concurrent.TimeUnit

class NdkNativeBuilder {

  data class NativeBuildOutput(
      val stageResult: OfflineStageResult,
      val compiledLibraries: List<File> = emptyList()
  )

  fun build(
      contract: OfflineProjectContract,
      workspace: OfflineWorkspace,
      listener: OfflineBuildProgressListener? = null
  ): NativeBuildOutput {
    val startTime = System.currentTimeMillis()

    if (!contract.hasNativeCode || contract.androidMkFile == null) {
      listener?.onStageLog(OfflineBuildStage.NATIVE, "No JNI code (Android.mk) configured. Skipping native build.")
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = true,
              message = "No native JNI code configured. Skipping.",
              durationMs = 0
          ),
          compiledLibraries = emptyList()
      )
    }

    listener?.onStageLog(OfflineBuildStage.NATIVE, "Found Android.mk at ${contract.androidMkFile.absolutePath}")

    // 1. Locate installed Offline NDK strictly via NdkResolver ($HOME/offline-ndk only)
    val activeNdkDir = com.tom.rv2ide.ndk.NdkResolver.resolveOfflineNdk(contract.projectDir)?.dir
    if (activeNdkDir == null) {
      val offlineNdkBase = com.tom.rv2ide.ndk.NdkResolver.getOfflineNdkBaseDir()
      val errMsg = "Native code compilation requested, but no valid Offline NDK (ndk-build, compiler, linker) is installed in ${offlineNdkBase.absolutePath}."
      listener?.onStageLog(OfflineBuildStage.NATIVE, "ERROR: $errMsg")
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = errMsg,
              durationMs = System.currentTimeMillis() - startTime,
              details = "Please install Offline NDK in IDE Configurations > Offline NDK before building in OFFLINE_NDK mode."
          )
      )
    }

    listener?.onStageLog(OfflineBuildStage.NATIVE, "Using NDK toolchain: ${activeNdkDir.name} (${activeNdkDir.absolutePath})")

    // 2. Locate ndk-build
    val ndkBuildScript = File(activeNdkDir, "ndk-build").takeIf { it.exists() }
        ?: File(activeNdkDir, "build/ndk-build")
    if (!ndkBuildScript.exists()) {
      val errMsg = "ndk-build executable not found in ${activeNdkDir.absolutePath}"
      listener?.onStageLog(OfflineBuildStage.NATIVE, "ERROR: $errMsg")
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = errMsg,
              durationMs = System.currentTimeMillis() - startTime
          )
      )
    }

    if (!ndkBuildScript.canExecute()) {
      ndkBuildScript.setExecutable(true)
    }

    // 3. Prepare command respecting Application.mk, abiFilters, target ABIs, and special-character paths
    val ndkProjectDir = contract.jniDir?.parentFile ?: contract.projectDir
    val shBinary = NdkSmokeTester().resolveShellBinary(activeNdkDir)

    val appMkFile = contract.androidMkFile.parentFile?.let { File(it, "Application.mk") }
    val requestedAbi = resolveRequestedAbi(appMkFile, contract.moduleDir, contract.projectDir)

    // Special-Character Path Protection (Task 7):
    // When project paths contain spaces, parentheses, '@', brackets, or shell metacharacters,
    // GNU Make and /system/bin/sh can fail with syntax errors (e.g. unexpected '(').
    // We establish a clean bridge inside the isolated workspace to insulate ndk-build and clang.
    val needsPathSanitization =
        com.tom.rv2ide.utils.ProjectPathSanitizer.needsNativeSafeSymlink(ndkProjectDir) ||
            com.tom.rv2ide.utils.ProjectPathSanitizer.needsNativeSafeSymlink(contract.androidMkFile) ||
            (appMkFile != null && com.tom.rv2ide.utils.ProjectPathSanitizer.needsNativeSafeSymlink(appMkFile))

    var bridgeCreated = false
    val (effectiveProjectDir, effectiveAndroidMk, effectiveAppMk) = if (needsPathSanitization) {
      val internalSymlink = com.tom.rv2ide.utils.ProjectPathSanitizer.getOrCreateSafeSymlink(ndkProjectDir)
      val safeBaseDir =
          if (internalSymlink != null) {
            listener?.onStageLog(
                OfflineBuildStage.NATIVE,
                "Using internal safe ASCII symlink: ${internalSymlink.absolutePath} -> ${ndkProjectDir.name}"
            )
            internalSymlink
          } else {
            val bridgeDir = workspace.projectBridgeDir
            bridgeCreated = createSafePathBridge(ndkProjectDir, bridgeDir, listener)
            if (bridgeCreated) bridgeDir else null
          }
      if (safeBaseDir != null) {
        val relAndroidMk = try {
          contract.androidMkFile.relativeTo(ndkProjectDir).path
        } catch (_: Exception) {
          contract.androidMkFile.name
        }
        val safeAndroidMk = File(safeBaseDir, relAndroidMk)
        val safeAppMk = appMkFile?.let {
          try {
            File(safeBaseDir, it.relativeTo(ndkProjectDir).path)
          } catch (_: Exception) {
            File(safeBaseDir, it.name)
          }
        }
        Triple(safeBaseDir, safeAndroidMk, safeAppMk)
      } else {
        Triple(ndkProjectDir, contract.androidMkFile, appMkFile)
      }
    } else {
      Triple(ndkProjectDir, contract.androidMkFile, appMkFile)
    }

    val jobCount = resolveThermalAwareJobCount(listener)
    val cmd = mutableListOf(
        shBinary,
        ndkBuildScript.absolutePath,
        "-j$jobCount",
        "NDK_PROJECT_PATH=${effectiveProjectDir.absolutePath}",
        "APP_BUILD_SCRIPT=${effectiveAndroidMk.absolutePath}",
        "NDK_OUT=${workspace.nativeOutDir.absolutePath}",
        "NDK_LIBS_OUT=${workspace.libsOutDir.absolutePath}",
        "V=1"
    )

    if (effectiveAppMk != null && effectiveAppMk.exists()) {
      cmd.add("NDK_APPLICATION_MK=${effectiveAppMk.absolutePath}")
    }
    cmd.add("APP_ABI=$requestedAbi")

    listener?.onStageLog(OfflineBuildStage.NATIVE, "Invoking ndk-build for target ABI(s): $requestedAbi...")

    // 4. Execute ndk-build using strictly isolated Offline NDK environment (zero Gradle/SDK-NDK contamination)
    val processBuilder = ProcessBuilder(cmd)
        .directory(effectiveProjectDir)
        .redirectErrorStream(false)

    val env = processBuilder.environment()
    val isolatedEnv =
        com.tom.rv2ide.builder.common.BuildEnvAssembler.assembleOfflineNdkEnvironment(
            offlineNdkDir = activeNdkDir,
            workingTempDir = workspace.nativeOutDir,
        )
    env.clear()
    env.putAll(isolatedEnv)
    val ndkPathEntries = buildList {
      add(File(activeNdkDir, "bin").absolutePath)
      listOf("linux-arm64", "linux-aarch64", "android-aarch64", "android-arm", "linux-x86_64").forEach { host ->
        val pBin = File(activeNdkDir, "prebuilt/$host/bin")
        if (pBin.isDirectory) add(pBin.absolutePath)
      }
      add(Environment.BIN_DIR.absolutePath)
    }
    val currentPath = env["PATH"] ?: "/system/bin"
    env["PATH"] = (ndkPathEntries + currentPath).distinct().joinToString(":")
    env["ANDROID_NDK_ROOT"] = activeNdkDir.absolutePath
    env["NDK_ROOT"] = activeNdkDir.absolutePath
    env["SHELL"] = shBinary

    val process = com.tom.rv2ide.artificial.tools.ProcessTreeKiller.startIsolated(processBuilder)
    com.tom.rv2ide.builder.SharedBuildOrchestrator.registerActiveProcess(process)
    val stdoutSb = StringBuilder()
    val stderrSb = StringBuilder()
    val stdoutThread = Thread({
      try {
        process.inputStream.bufferedReader().use { reader ->
          var line: String?
          while (reader.readLine().also { line = it } != null) {
            stdoutSb.appendLine(line)
          }
        }
      } catch (_: Throwable) {}
    }, "ndk-build-stdout").apply { isDaemon = true; start() }
    val stderrThread = Thread({
      try {
        process.errorStream.bufferedReader().use { reader ->
          var line: String?
          while (reader.readLine().also { line = it } != null) {
            stderrSb.appendLine(line)
          }
        }
      } catch (_: Throwable) {}
    }, "ndk-build-stderr").apply { isDaemon = true; start() }

    val deadlineMs = System.currentTimeMillis() + 180_000L
    var wasCancelled = false
    var timedOut = false
    try {
      while (process.isAlive) {
        if (com.tom.rv2ide.builder.SharedBuildOrchestrator.isCancellationRequested() ||
            Thread.currentThread().isInterrupted
        ) {
          wasCancelled = true
          try {
            com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(process, forceImmediate = true)
          } catch (_: Throwable) {}
          break
        }
        if (System.currentTimeMillis() >= deadlineMs) {
          timedOut = true
          try {
            com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(process, forceImmediate = true)
          } catch (_: Throwable) {}
          break
        }
        try {
          process.waitFor(150, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
          wasCancelled = true
          try {
            com.tom.rv2ide.artificial.tools.ProcessTreeKiller.killProcessTree(process, forceImmediate = true)
          } catch (_: Throwable) {}
          break
        }
      }
      try { stdoutThread.join(1000L) } catch (_: Throwable) {}
      try { stderrThread.join(1000L) } catch (_: Throwable) {}
    } finally {
      com.tom.rv2ide.builder.SharedBuildOrchestrator.registerActiveProcess(null)
    }

    val stdout = stdoutSb.toString()
    val stderr = stderrSb.toString()

    if (wasCancelled) {
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = "ndk-build cancelled by user.",
              durationMs = System.currentTimeMillis() - startTime,
              details = "Stdout:\n$stdout\n\nStderr:\n$stderr"
          )
      )
    }

    if (timedOut) {
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = "ndk-build timed out after 180 seconds.",
              durationMs = System.currentTimeMillis() - startTime,
              details = "Stdout:\n$stdout\n\nStderr:\n$stderr"
          )
      )
    }

    if (process.exitValue() != 0) {
      val failMsg = "ndk-build compilation failed with exit code ${process.exitValue()}"
      listener?.onStageLog(OfflineBuildStage.NATIVE, "ERROR: $failMsg")
      stderr.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList().takeLast(12).forEach { ln ->
        listener?.onStageLog(OfflineBuildStage.NATIVE, ln)
      }
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = failMsg,
              durationMs = System.currentTimeMillis() - startTime,
              details = "Command: ${cmd.joinToString(" ")}\n\nStderr:\n$stderr\n\nStdout:\n$stdout"
          )
      )
    }

    // 5. Scan and verify compiled shared libraries (.so) across all target ABIs
    val soFiles = if (workspace.libsOutDir.exists()) {
      workspace.libsOutDir.walkTopDown()
          .filter { it.isFile && it.extension.equals("so", ignoreCase = true) }
          .toList()
    } else {
      emptyList()
    }

    if (soFiles.isEmpty()) {
      val emptyMsg = "ndk-build succeeded with exit 0, but no .so shared libraries were generated in ${workspace.libsOutDir.absolutePath}."
      listener?.onStageLog(OfflineBuildStage.NATIVE, "ERROR: $emptyMsg")
      return NativeBuildOutput(
          stageResult = OfflineStageResult(
              stage = OfflineBuildStage.NATIVE,
              success = false,
              message = emptyMsg,
              durationMs = System.currentTimeMillis() - startTime,
              details = "Stdout:\n$stdout"
          )
      )
    }

    // 6. Verify ELF headers for each compiled library strictly against its own ABI directory
    for (soFile in soFiles) {
      val abiName = soFile.parentFile?.name ?: "native"
      val elfResult = NdkSmokeTester.verifyElfSharedLibrary(soFile, expectedAbi = abiName)
      if (!elfResult.isValid) {
        val elfErr = "ELF verification failed for generated library '${soFile.name}' [$abiName]: ${elfResult.errorMessage}"
        listener?.onStageLog(OfflineBuildStage.NATIVE, "ERROR: $elfErr")
        return NativeBuildOutput(
            stageResult = OfflineStageResult(
                stage = OfflineBuildStage.NATIVE,
                success = false,
                message = elfErr,
                durationMs = System.currentTimeMillis() - startTime,
                details = "File: ${soFile.absolutePath} (${soFile.length()} bytes)"
            )
        )
      }

      val bitness = if (elfResult.is64Bit) 64 else 32
      listener?.onStageLog(
          OfflineBuildStage.NATIVE,
          "Verified library [$abiName] '${soFile.name}': ${soFile.length()} bytes, ${elfResult.architecture} ($bitness-bit ELF)."
      )
    }

    return NativeBuildOutput(
        stageResult = OfflineStageResult(
            stage = OfflineBuildStage.NATIVE,
            success = true,
            message = "Compiled and verified ${soFiles.size} native library(s) for target ABIs.",
            durationMs = System.currentTimeMillis() - startTime
        ),
        compiledLibraries = soFiles
    )
  }

  private fun resolveRequestedAbi(appMkFile: File?, moduleDir: File, projectDir: File): String {
    if (appMkFile != null && appMkFile.exists()) {
      runCatching {
        val abiLine = appMkFile.useLines { lines ->
          lines.map { it.substringBefore('#').trim() }
              .firstOrNull { Regex("""^APP_ABI\s*[:?+]?=""").containsMatchIn(it) }
        }
        val parsed = abiLine?.substringAfter('=')?.trim()?.replace(Regex("""\s+"""), " ")
        if (!parsed.isNullOrBlank()) return parsed
      }
    }
    val gradleFiles = listOf(
        File(moduleDir, "build.gradle"),
        File(moduleDir, "build.gradle.kts"),
        File(projectDir, "build.gradle"),
        File(projectDir, "build.gradle.kts")
    )
    for (gf in gradleFiles) {
      if (!gf.exists() || !gf.isFile) continue
      val text = runCatching { gf.readText() }.getOrNull() ?: continue
      val match = Regex("""abiFilters(?:\.addAll)?\s*\(?([^)\r\n]+)\)?""").find(text)
      if (match != null) {
        val abis = Regex("""["']([a-zA-Z0-9_-]+)["']""")
            .findAll(match.groupValues[1])
            .map { it.groupValues[1] }
            .filter { it in setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64", "armeabi") }
            .toList()
        if (abis.isNotEmpty()) return abis.distinct().joinToString(" ")
      }
    }
    return "arm64-v8a"
  }

  private fun resolveThermalAwareJobCount(listener: OfflineBuildProgressListener?): Int {
    val cpuCores = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
      return cpuCores
    }
    return try {
      val app = com.tom.rv2ide.app.IDEApplication.instance
      val pm = app.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
      val status = pm?.currentThermalStatus ?: android.os.PowerManager.THERMAL_STATUS_NONE
      val capped = when {
        status >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> 1
        status == android.os.PowerManager.THERMAL_STATUS_MODERATE -> minOf(cpuCores, 2)
        else -> cpuCores
      }
      if (capped < cpuCores) {
        listener?.onStageLog(
            OfflineBuildStage.NATIVE,
            "Thermal throttling active (status=$status): capping ndk-build parallelism to -j$capped (cores=$cpuCores)."
        )
      }
      capped
    } catch (_: Throwable) {
      cpuCores
    }
  }

  private fun hasSpecialPathCharacters(path: String): Boolean {
    return com.tom.rv2ide.utils.ProjectPathSanitizer.needsNativeSafeSymlink(File(path))
  }

  internal fun createSafePathBridge(
      sourceDir: File,
      bridgeDir: File,
      listener: OfflineBuildProgressListener?
  ): Boolean {
    try {
      if (bridgeDir.exists()) {
        try {
          java.nio.file.Files.deleteIfExists(bridgeDir.toPath())
        } catch (_: Throwable) {
          bridgeDir.delete()
        }
      }

      // Attempt 1: Java NIO symbolic link (works natively on Linux/Android ext4/f2fs and Windows Dev Mode)
      try {
        java.nio.file.Files.createSymbolicLink(bridgeDir.toPath(), sourceDir.toPath())
        listener?.onStageLog(
            OfflineBuildStage.NATIVE,
            "Created sanitized path bridge via symbolic link: ${bridgeDir.name} -> ${sourceDir.name}"
        )
        return true
      } catch (_: Throwable) {
        // Fallback for Windows without DevMode: Directory Junction (mklink /J, no admin needed)
        val osName = System.getProperty("os.name")?.lowercase() ?: ""
        if (osName.contains("win")) {
          val pb = ProcessBuilder("cmd", "/c", "mklink", "/J", bridgeDir.absolutePath, sourceDir.absolutePath)
          val p = pb.start()
          p.waitFor(5, TimeUnit.SECONDS)
          if (p.exitValue() == 0 && bridgeDir.exists()) {
            listener?.onStageLog(
                OfflineBuildStage.NATIVE,
                "Created sanitized path bridge via directory junction: ${bridgeDir.name} -> ${sourceDir.name}"
            )
            return true
          }
        }
      }

      // Fallback 2: Direct tree copy for filesystems without symlink/junction support
      listener?.onStageLog(
          OfflineBuildStage.NATIVE,
          "Symlink/junction unavailable; creating isolated build shadow copy for native build..."
      )
      sourceDir.copyRecursively(bridgeDir, overwrite = true)
      return true
    } catch (e: Exception) {
      listener?.onStageLog(
          OfflineBuildStage.NATIVE,
          "Warning: Could not create sanitized path bridge: ${e.message}. Proceeding with direct path."
      )
      return false
    }
  }

  companion object {
    fun shQuote(arg: String): String {
      if (arg.isEmpty()) return "''"
      if (arg.matches(Regex("^[a-zA-Z0-9_./@=-]+$"))) return arg
      return "'" + arg.replace("'", "'\\''") + "'"
    }
  }
}
