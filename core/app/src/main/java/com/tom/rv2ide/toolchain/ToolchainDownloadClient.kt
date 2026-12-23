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

import com.tom.rv2ide.utils.Environment
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory

/**
 * Reliable, cancellable HTTP download + atomic archive extraction + safe deletion utilities
 * shared by all multi-version toolchain managers.
 */
object ToolchainDownloadClient {

  private val log = LoggerFactory.getLogger(ToolchainDownloadClient::class.java)

  private val httpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()
  }

  fun fetchText(url: String, cancelSignal: AtomicBoolean? = null): String {
    if (cancelSignal?.get() == true) throw CancellationException("Cancelled")
    val request = Request.Builder().url(url).get().build()
    val call = httpClient.newCall(request)
    try {
      call.execute().use { response ->
        if (cancelSignal?.get() == true) {
          call.cancel()
          throw CancellationException("Cancelled")
        }
        if (!response.isSuccessful) {
          throw IOException("HTTP ${response.code} fetching $url")
        }
        return response.body?.string() ?: throw IOException("Empty response from $url")
      }
    } catch (e: IOException) {
      if (cancelSignal?.get() == true) throw CancellationException("Cancelled")
      throw e
    }
  }

  fun downloadToFile(
      url: String,
      destFile: File,
      cancelSignal: AtomicBoolean,
      phaseLabel: String = "Downloading",
      expectedSha256: String? = null,
      onProgress: (DownloadProgress) -> Unit,
  ) {
    destFile.parentFile?.mkdirs()
    val partFile = File(destFile.parentFile, "${destFile.name}.part")
    if (partFile.exists()) partFile.delete()
    if (destFile.exists()) destFile.delete()

    val request = Request.Builder().url(url).get().build()
    val call: Call = httpClient.newCall(request)
    var expectedLen = -1L

    try {
      call.execute().use { response ->
        if (cancelSignal.get()) {
          call.cancel()
          throw CancellationException("Download cancelled")
        }
        if (!response.isSuccessful) {
          throw IOException("HTTP ${response.code} downloading $url")
        }
        val body = response.body ?: throw IOException("Empty response body")
        val totalBytes = body.contentLength()
        expectedLen = totalBytes
        val buffer = ByteArray(16 * 1024)
        var downloaded = 0L
        var lastEmitMs = 0L

        FileOutputStream(partFile).use { out ->
          body.byteStream().use { input ->
            while (true) {
              if (cancelSignal.get()) {
                call.cancel()
                throw CancellationException("Download cancelled")
              }
              val read = input.read(buffer)
              if (read == -1) break
              out.write(buffer, 0, read)
              downloaded += read

              val now = System.currentTimeMillis()
              if (now - lastEmitMs >= 120L || (totalBytes > 0L && downloaded >= totalBytes)) {
                lastEmitMs = now
                val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                onProgress(DownloadProgress(downloaded, totalBytes, pct, phaseLabel))
              }
            }
          }
        }
      }

      if (cancelSignal.get()) throw CancellationException("Download cancelled")
      if (!partFile.exists() || partFile.length() == 0L) {
        throw IOException("Downloaded file is empty")
      }
      if (expectedLen > 0L && partFile.length() < expectedLen) {
        throw IOException("Incomplete download (${partFile.length()} of $expectedLen bytes)")
      }
      if (!expectedSha256.isNullOrBlank() && !verifySha256(partFile, expectedSha256)) {
        throw IOException("Integrity check (SHA-256) failed for ${destFile.name}")
      }
      if (!partFile.renameTo(destFile)) {
        partFile.copyTo(destFile, overwrite = true)
        partFile.delete()
      }
    } catch (t: Throwable) {
      partFile.delete()
      destFile.delete()
      if (cancelSignal.get() && t !is CancellationException) {
        throw CancellationException("Download cancelled")
      }
      throw t
    }
  }

  fun verifySha256(file: File, expectedSha256: String): Boolean {
    val expected = expectedSha256.trim().lowercase()
    if (expected.isEmpty()) return true
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteArray(16 * 1024)
    FileInputStream(file).use { input ->
      while (true) {
        val read = input.read(buf)
        if (read == -1) break
        md.update(buf, 0, read)
      }
    }
    val actual = md.digest().joinToString("") { "%02x".format(it) }
    return actual == expected
  }

  fun extractZipSafely(
      zipFile: File,
      stagingDir: File,
      cancelSignal: AtomicBoolean,
      onProgress: ((String) -> Unit)? = null,
  ) {
    if (stagingDir.exists()) stagingDir.deleteRecursively()
    stagingDir.mkdirs()

    val canonicalBase = stagingDir.canonicalFile
    val buffer = ByteArray(16 * 1024)
    var entries = 0

    ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 32 * 1024)).use { zis ->
      while (true) {
        if (cancelSignal.get()) throw CancellationException("Extraction cancelled")
        val entry = zis.nextEntry ?: break
        val outFile = File(canonicalBase, entry.name)
        val outCanonical = outFile.canonicalFile
        val basePrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separator
        if (outCanonical.path != canonicalBase.path && !outCanonical.path.startsWith(basePrefix)) {
          throw SecurityException("Zip slip blocked: ${entry.name}")
        }

        if (entry.isDirectory) {
          outCanonical.mkdirs()
        } else {
          outCanonical.parentFile?.mkdirs()
          FileOutputStream(outCanonical).use { fos ->
            while (true) {
              if (cancelSignal.get()) throw CancellationException("Extraction cancelled")
              val len = zis.read(buffer)
              if (len == -1) break
              fos.write(buffer, 0, len)
            }
          }
          markExecutableIfNeeded(outCanonical)
        }
        zis.closeEntry()
        entries++
        if (entries % 200 == 0) {
          onProgress?.invoke("Extracting files ($entries)...")
        }
      }
    }
  }

  fun extractTarSafely(
      tarFile: File,
      stagingDir: File,
      cancelSignal: AtomicBoolean,
  ) {
    if (stagingDir.exists()) stagingDir.deleteRecursively()
    stagingDir.mkdirs()

    val tarBin = listOf(
        File(Environment.BIN_DIR, "tar"),
        File("/system/bin/tar"),
    ).firstOrNull { it.exists() && it.canExecute() }
        ?: throw IOException("tar binary not found in ${Environment.BIN_DIR?.absolutePath}")

    val pb = ProcessBuilder(
        tarBin.absolutePath,
        "-xf",
        tarFile.absolutePath,
        "-C",
        stagingDir.absolutePath,
    ).redirectErrorStream(true)

    val env = pb.environment()
    Environment.HOME?.let { env["HOME"] = it.absolutePath }
    Environment.PREFIX?.let { env["PREFIX"] = it.absolutePath }
    Environment.BIN_DIR?.let { env["PATH"] = "${it.absolutePath}:/system/bin" }
    Environment.LIB_DIR?.let { env["LD_LIBRARY_PATH"] = it.absolutePath }
    Environment.TMP_DIR?.let { env["TMPDIR"] = it.absolutePath }

    val proc = pb.start()
    val output = StringBuilder()
    val readerThread = Thread {
      try {
        proc.inputStream.bufferedReader().useLines { lines ->
          lines.forEach { line ->
            if (output.length < 4096) output.appendLine(line)
          }
        }
      } catch (_: Throwable) {}
    }
    readerThread.start()

    while (true) {
      if (cancelSignal.get()) {
        proc.destroyForcibly()
        throw CancellationException("Extraction cancelled")
      }
      if (proc.waitFor(200, TimeUnit.MILLISECONDS)) break
    }
    readerThread.join(2000)

    if (proc.exitValue() != 0) {
      throw IOException("tar failed (${proc.exitValue()}): ${output.toString().trim()}")
    }
  }

  private fun markExecutableIfNeeded(file: File) {
    val parentName = file.parentFile?.name ?: ""
    val name = file.name
    if (parentName == "bin" ||
        name == "gradlew" ||
        name == "gradle" ||
        name == "ndk-build" ||
        name == "aidl" ||
        name == "aapt" ||
        name == "aapt2" ||
        name == "zipalign" ||
        name == "d8" ||
        name == "apksigner" ||
        name.endsWith(".sh")) {
      file.setExecutable(true, false)
    }
  }

  fun markBinariesExecutable(dir: File) {
    if (!dir.exists() || !dir.isDirectory) return
    try {
      dir.walkTopDown().maxDepth(5).forEach { file ->
        if (file.isFile) {
          markExecutableIfNeeded(file)
        }
      }
    } catch (_: Throwable) {}
  }

  fun moveAtomically(sourceDir: File, targetDir: File) {
    targetDir.parentFile?.mkdirs()
    val backupDir = if (targetDir.exists()) {
      File(targetDir.parentFile, ".bak-${targetDir.name}-${System.currentTimeMillis()}").also { bak ->
        if (bak.exists()) bak.deleteRecursively()
        if (!targetDir.renameTo(bak)) {
          deleteDirectorySafely(targetDir, targetDir.parentFile!!)
        }
      }
    } else null

    try {
      if (!sourceDir.renameTo(targetDir)) {
        sourceDir.copyRecursively(targetDir, overwrite = true)
        sourceDir.deleteRecursively()
      }
      markBinariesExecutable(targetDir)
      backupDir?.let { if (it.exists()) deleteDirectorySafely(it, it.parentFile!!) }
    } catch (t: Throwable) {
      if (backupDir != null && backupDir.exists() && !targetDir.exists()) {
        backupDir.renameTo(targetDir)
      }
      throw t
    }
  }

  private const val PREF_DIR_SIZE_CACHE = "pref_toolchain_dir_size_cache"
  private val dirSizeMemCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()

  private fun dirSizePrefs(): android.content.SharedPreferences? {
    return try {
      com.tom.rv2ide.app.IDEApplication.instance.applicationContext
          .getSharedPreferences(PREF_DIR_SIZE_CACHE, android.content.Context.MODE_PRIVATE)
    } catch (_: Throwable) {
      null
    }
  }

  private fun dirCacheKey(dir: File): String {
    return try {
      dir.canonicalPath
    } catch (_: Throwable) {
      dir.absolutePath
    }
  }

  /**
   * Returns an instant cached directory size (in bytes) if the path+lastModified matches,
   * without touching the filesystem recursively.
   */
  fun getCachedDirectorySize(dir: File): Long? {
    if (!dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    val key = dirCacheKey(dir)
    val lastMod = runCatching { dir.lastModified() }.getOrDefault(-1L)
    dirSizeMemCache[key]?.let { (cachedMod, cachedBytes) ->
      if (cachedMod == lastMod && cachedBytes >= 0L) return cachedBytes
    }
    val raw = dirSizePrefs()?.getString(key, null) ?: return null
    val parts = raw.split(':')
    if (parts.size == 2) {
      val savedMod = parts[0].toLongOrNull() ?: return null
      val savedBytes = parts[1].toLongOrNull() ?: return null
      if (savedMod == lastMod && savedBytes >= 0L) {
        dirSizeMemCache[key] = savedMod to savedBytes
        return savedBytes
      }
    }
    return null
  }

  fun invalidateDirectorySizeCache(dir: File? = null) {
    if (dir == null) {
      dirSizeMemCache.clear()
      dirSizePrefs()?.edit()?.clear()?.apply()
      return
    }
    val key = dirCacheKey(dir)
    val prefix = key.trimEnd(File.separatorChar) + File.separator
    dirSizeMemCache.keys.filter { it == key || it.startsWith(prefix) }.forEach { dirSizeMemCache.remove(it) }
    val prefs = dirSizePrefs() ?: return
    val editor = prefs.edit()
    prefs.all.keys.filter { it == key || it.startsWith(prefix) }.forEach { editor.remove(it) }
    editor.apply()
  }

  private fun saveCachedDirectorySize(dir: File, bytes: Long) {
    val key = dirCacheKey(dir)
    val lastMod = runCatching { dir.lastModified() }.getOrDefault(-1L)
    dirSizeMemCache[key] = lastMod to bytes
    dirSizePrefs()?.edit()?.putString(key, "$lastMod:$bytes")?.apply()
  }

  /**
   * Computes directory size fast & safely:
   * 1. Instant hit from in-memory + SharedPreferences cache (keyed by path + lastModified).
   * 2. Native `du -sk <dir>` via ProcessBuilder with strict 2s timeout (handles 60k+ files in ~50ms).
   * 3. Bounded fallback walk (max 2s budget) only if `du` is unavailable.
   */
  fun calculateDirectorySize(dir: File, forceRefresh: Boolean = false): Long {
    if (!dir.exists()) return 0L
    if (dir.isFile) return dir.length()
    if (!forceRefresh) {
      getCachedDirectorySize(dir)?.let { return it }
    }

    val duBytes = tryCalculateSizeWithDu(dir, timeoutMs = 2000L)
    if (duBytes != null && duBytes >= 0L) {
      saveCachedDirectorySize(dir, duBytes)
      return duBytes
    }

    var total = 0L
    val deadlineMs = System.currentTimeMillis() + 2000L
    try {
      val iterator = dir.walkTopDown()
          .onEnter { sub ->
            if (System.currentTimeMillis() >= deadlineMs || Thread.currentThread().isInterrupted) {
              return@onEnter false
            }
            try {
              !Files.isSymbolicLink(sub.toPath())
            } catch (_: Throwable) {
              true
            }
          }
          .iterator()
      while (iterator.hasNext()) {
        if (System.currentTimeMillis() >= deadlineMs || Thread.currentThread().isInterrupted) {
          break
        }
        val file = iterator.next()
        try {
          if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
            total += file.length()
          }
        } catch (_: Throwable) {}
      }
    } catch (_: Throwable) {}
    if (System.currentTimeMillis() < deadlineMs && !Thread.currentThread().isInterrupted) {
      saveCachedDirectorySize(dir, total)
    }
    return total
  }

  private fun tryCalculateSizeWithDu(dir: File, timeoutMs: Long): Long? {
    val duBins = listOf("/system/bin/du", "du")
    for (duBin in duBins) {
      var proc: Process? = null
      try {
        proc = ProcessBuilder(duBin, "-sk", dir.absolutePath)
            .redirectErrorStream(false)
            .start()
        val outRef = java.util.concurrent.atomic.AtomicReference("")
        val reader = Thread({
          try {
            outRef.set(proc.inputStream.bufferedReader().readLine().orEmpty())
          } catch (_: Throwable) {}
        }, "du-size-reader").apply {
          isDaemon = true
          start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
          proc.destroyForcibly()
          return null
        }
        reader.join(300L)
        if (proc.exitValue() == 0) {
          val kb = outRef.get().trim().substringBefore('\t').substringBefore(' ').toLongOrNull()
          if (kb != null && kb >= 0L) {
            return kb * 1024L
          }
        }
      } catch (_: Throwable) {
        runCatching { proc?.destroyForcibly() }
      }
    }
    return null
  }

  fun deleteDirectorySafely(targetDir: File, allowedBaseDir: File): Boolean {
    return try {
      val canonicalBase = allowedBaseDir.canonicalFile
      val canonicalTarget = targetDir.canonicalFile
      val basePrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separator
      val normTarget = canonicalTarget.path.replace("/data/user/0/", "/data/data/")
      val normBase = basePrefix.replace("/data/user/0/", "/data/data/")
      val isContained = (canonicalTarget.path.startsWith(basePrefix) && canonicalTarget.path != canonicalBase.path) ||
          (normTarget.startsWith(normBase) && normTarget != normBase.trimEnd(File.separatorChar))
      if (!isContained) {
        log.error("Refusing to delete path outside {}: {}", canonicalBase, canonicalTarget)
        return false
      }
      deleteRecursiveUnlocked(targetDir)
      if (targetDir.exists()) {
        try {
          ProcessBuilder("chmod", "-R", "u+wx", targetDir.absolutePath).start().waitFor(5, TimeUnit.SECONDS)
          ProcessBuilder("rm", "-rf", targetDir.absolutePath).start().waitFor(30, TimeUnit.SECONDS)
        } catch (_: Throwable) {}
      }
      val existsAfter = targetDir.exists()
      invalidateDirectorySizeCache(targetDir)
      !existsAfter
    } catch (e: Exception) {
      log.error("Failed to delete {}: {}", targetDir.absolutePath, e.message)
      false
    }
  }

  private fun deleteRecursiveUnlocked(file: File) {
    val isLink = try {
      Files.isSymbolicLink(file.toPath())
    } catch (_: Throwable) {
      false
    }
    if (isLink) {
      try {
        Files.deleteIfExists(file.toPath())
      } catch (_: Throwable) {
        file.delete()
      }
      return
    }
    if (file.isDirectory) {
      file.setWritable(true, false)
      file.setReadable(true, false)
      file.setExecutable(true, false)
      file.listFiles()?.forEach { deleteRecursiveUnlocked(it) }
    }
    file.setWritable(true, false)
    file.setExecutable(true, false)
    try {
      Files.deleteIfExists(file.toPath())
    } catch (_: Throwable) {
      file.delete()
    }
  }
}
