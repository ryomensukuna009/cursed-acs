package com.tom.rv2ide.artificial.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

data class ShrunkImageResult(
    val base64: String,
    val mimeType: String,
    val previewBitmap: Bitmap,
    val originalBytes: Long,
    val finalBytes: Long,
    val width: Int,
    val height: Int,
    val wasCompressed: Boolean,
    val feedbackMessage: String,
    val cachedFilePath: String? = null
)

/**
 * Memory-safe image downsampler and compressor for Chat attachments.
 * - Uses `inJustDecodeBounds` + `inSampleSize` on `Dispatchers.IO` to prevent OOM on large camera/screenshot bitmaps.
 * - Caps longest edge at `1568px` and strips EXIF metadata via fresh bitmap re-encoding.
 * - Keeps crisp small UI PNGs (`< 350 KB` and `<= 1568px`) intact as `image/png`; compresses larger photos/screenshots
 *   with JPEG 82% quality (~150-350 KB typical).
 */
object ImageShrinker {

    private const val MAX_DIMENSION_PX = 1568
    private const val SMALL_PNG_THRESHOLD_BYTES = 350L * 1024L
    private const val JPEG_QUALITY = 82

    suspend fun shrinkUri(context: Context, uri: Uri): ShrunkImageResult? = withContext(Dispatchers.IO) {
        val cr = context.contentResolver
        val rawMime = cr.getType(uri)?.lowercase(Locale.ROOT).orEmpty()

        val rawBytes = cr.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
        if (rawBytes.isEmpty()) return@withContext null

        var originalSize = rawBytes.size.toLong()
        if (originalSize <= 0L) {
            cr.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) {
                    originalSize = c.getLong(idx).coerceAtLeast(rawBytes.size.toLong())
                }
            }
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        val origW = boundsOpts.outWidth
        val origH = boundsOpts.outHeight
        if (origW <= 0 || origH <= 0) return@withContext null

        // Keep crisp small UI PNGs (< 350 KB, <= 1568px) intact as lossless PNG (re-encoded to strip any metadata chunks)
        val isPng = rawMime == "image/png" || isPngHeader(rawBytes)
        if (isPng && originalSize < SMALL_PNG_THRESHOLD_BYTES && origW <= MAX_DIMENSION_PX && origH <= MAX_DIMENSION_PX) {
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return@withContext null
            val pngOut = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            val candidateBytes = pngOut.toByteArray()
            val finalBytes = if (candidateBytes.size <= SMALL_PNG_THRESHOLD_BYTES) candidateBytes else rawBytes
            val base64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP)
            val cachedPath = writeImageToAttachmentCache(context, finalBytes, "png")
            return@withContext ShrunkImageResult(
                base64 = base64,
                mimeType = "image/png",
                previewBitmap = bmp,
                originalBytes = originalSize,
                finalBytes = finalBytes.size.toLong(),
                width = bmp.width,
                height = bmp.height,
                wasCompressed = finalBytes.size.toLong() < originalSize,
                feedbackMessage = "PNG attached (${formatSize(finalBytes.size.toLong())}, crisp lossless)",
                cachedFilePath = cachedPath
            )
        }

        // Compute power-of-two sample size to keep memory footprint tiny
        var sampleSize = 1
        while ((origW / (sampleSize * 2)) >= MAX_DIMENSION_PX || (origH / (sampleSize * 2)) >= MAX_DIMENSION_PX) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampledBmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return@withContext null

        val sw = sampledBmp.width
        val sh = sampledBmp.height
        val finalBmp = if (sw > MAX_DIMENSION_PX || sh > MAX_DIMENSION_PX) {
            val scale = minOf(MAX_DIMENSION_PX.toFloat() / sw, MAX_DIMENSION_PX.toFloat() / sh)
            val targetW = (sw * scale).toInt().coerceAtLeast(1)
            val targetH = (sh * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(sampledBmp, targetW, targetH, true)
            if (scaled !== sampledBmp) {
                sampledBmp.recycle()
            }
            scaled
        } else {
            sampledBmp
        }

        // Re-encoding bitmap strips all EXIF metadata automatically
        val out = ByteArrayOutputStream()
        finalBmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        val jpegBytes = out.toByteArray()
        val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

        val finalSize = jpegBytes.size.toLong()
        val cachedPath = writeImageToAttachmentCache(context, jpegBytes, "jpg")
        val feedback = if (finalSize < originalSize) {
            "Image compressed: ${formatSize(originalSize)} → ${formatSize(finalSize)}"
        } else {
            "Image attached (${formatSize(finalSize)})"
        }

        ShrunkImageResult(
            base64 = base64,
            mimeType = "image/jpeg",
            previewBitmap = finalBmp,
            originalBytes = originalSize,
            finalBytes = finalSize,
            width = finalBmp.width,
            height = finalBmp.height,
            wasCompressed = finalSize < originalSize,
            feedbackMessage = feedback,
            cachedFilePath = cachedPath
        )
    }

    private fun writeImageToAttachmentCache(context: Context, bytes: ByteArray, ext: String): String? {
        return runCatching {
            val dir = File(context.cacheDir, "attachments/images").apply { mkdirs() }
            // Prune cached attachment images older than 24 hours
            val cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L
            dir.listFiles()?.forEach { old ->
                if (old.isFile && old.lastModified() < cutoff) {
                    runCatching { old.delete() }
                }
            }
            val dest = File(dir, "img_${System.currentTimeMillis()}.$ext")
            dest.writeBytes(bytes)
            dest.absolutePath
        }.getOrNull()
    }

    private fun isPngHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
    }

    /**
     * Aggressively optimizes an already-encoded base64 image for fast OpenCode / Vision Bridge transfer:
     * caps longest edge at [maxDimensionPx] (default 1024px) and compresses JPEG so final payload
     * stays under [targetMaxBytes] (default 175 KB).
     */
    fun optimizeForVision(
        base64: String,
        mimeType: String?,
        maxDimensionPx: Int = 1024,
        initialQuality: Int = 78,
        targetMaxBytes: Int = 175 * 1024
    ): Pair<String, String> {
        return try {
            val rawBytes = Base64.decode(base64, Base64.DEFAULT)
            if (rawBytes.isEmpty()) return base64 to (mimeType ?: "image/jpeg")

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            val origW = bounds.outWidth
            val origH = bounds.outHeight
            if (origW <= 0 || origH <= 0) return base64 to (mimeType ?: "image/jpeg")

            val isAlreadyJpeg = mimeType?.contains("jpeg", ignoreCase = true) == true ||
                mimeType?.contains("jpg", ignoreCase = true) == true
            if (isAlreadyJpeg && rawBytes.size <= targetMaxBytes && origW <= maxDimensionPx && origH <= maxDimensionPx) {
                return base64 to "image/jpeg"
            }

            var sampleSize = 1
            while ((origW / (sampleSize * 2)) >= maxDimensionPx || (origH / (sampleSize * 2)) >= maxDimensionPx) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val sampled = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return base64 to (mimeType ?: "image/jpeg")

            val sw = sampled.width
            val sh = sampled.height
            val finalBmp = if (sw > maxDimensionPx || sh > maxDimensionPx) {
                val scale = minOf(maxDimensionPx.toFloat() / sw, maxDimensionPx.toFloat() / sh)
                val tw = (sw * scale).toInt().coerceAtLeast(1)
                val th = (sh * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(sampled, tw, th, true).also {
                    if (it !== sampled) sampled.recycle()
                }
            } else {
                sampled
            }

            val out = ByteArrayOutputStream()
            var q = initialQuality.coerceIn(45, 92)
            var compressed: ByteArray
            while (true) {
                out.reset()
                finalBmp.compress(Bitmap.CompressFormat.JPEG, q, out)
                compressed = out.toByteArray()
                if (compressed.size <= targetMaxBytes || q <= 52) break
                q = (q - 10).coerceAtLeast(52)
            }
            finalBmp.recycle()
            Base64.encodeToString(compressed, Base64.NO_WRAP) to "image/jpeg"
        } catch (_: Throwable) {
            base64 to (mimeType ?: "image/jpeg")
        }
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}
