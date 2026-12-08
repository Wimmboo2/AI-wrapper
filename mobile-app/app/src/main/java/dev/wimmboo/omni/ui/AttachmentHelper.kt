package dev.wimmboo.omni.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Base64
import dev.wimmboo.omni.data.model.PendingFile
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

object AttachmentHelper {
    private const val MAX_TEXT_CHARS = 8000
    private const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    private const val MAX_IMAGE_DIM_PX = 2048
    // Keep encoded Base64 (~1.2 MB) safely below Android SQLite's 2 MB CursorWindow row limit
    private const val TARGET_IMAGE_BYTES = 900 * 1024

    fun readAttachments(resolver: ContentResolver, uris: List<Uri>): List<PendingFile> {
        val out = mutableListOf<PendingFile>()
        for (uri in uris) {
            val item = readSingleAttachment(resolver, uri) ?: continue
            out += item
        }
        return out
    }

    private fun readSingleAttachment(resolver: ContentResolver, uri: Uri): PendingFile? {
        val meta = queryMeta(resolver, uri)
        val mime = resolver.getType(uri) ?: guessMimeFromName(meta.name)
        val isImage = mime.startsWith("image/")

        return try {
            resolver.openInputStream(uri)?.use { stream ->
                if (isImage) {
                    val rawBytes = readBoundedBytes(stream, MAX_IMAGE_BYTES)
                    val (finalBytes, finalMime) = maybeDownsampleImage(rawBytes, mime)
                    val b64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP)
                    PendingFile(
                        name = meta.name,
                        type = finalMime,
                        data = "data:$finalMime;base64,$b64",
                        size = finalBytes.size.toLong(),
                    )
                } else {
                    val body = readBoundedText(stream, MAX_TEXT_CHARS)
                    PendingFile(
                        name = meta.name,
                        type = mime,
                        data = body,
                        size = meta.size,
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun maybeDownsampleImage(rawBytes: ByteArray, mime: String): Pair<ByteArray, String> {
        val lowerMime = mime.lowercase()
        val isStaticRaster = lowerMime == "image/jpeg" ||
            lowerMime == "image/jpg" ||
            lowerMime == "image/png" ||
            lowerMime == "image/webp"
        if (!isStaticRaster || rawBytes.isEmpty()) return rawBytes to mime

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return rawBytes to mime

        val longest = max(srcW, srcH)
        if (longest <= MAX_IMAGE_DIM_PX && rawBytes.size <= TARGET_IMAGE_BYTES) {
            return rawBytes to mime
        }

        var sample = 1
        while (longest / (sample * 2) >= MAX_IMAGE_DIM_PX) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return rawBytes to mime

        var scaled: Bitmap = decoded
        try {
            val curLong = max(decoded.width, decoded.height)
            if (curLong > MAX_IMAGE_DIM_PX) {
                val ratio = MAX_IMAGE_DIM_PX.toFloat() / curLong.toFloat()
                val targetW = (decoded.width * ratio).roundToInt().coerceAtLeast(1)
                val targetH = (decoded.height * ratio).roundToInt().coerceAtLeast(1)
                scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            }

            val preserveAlpha = (lowerMime == "image/png" || lowerMime == "image/webp") && scaled.hasAlpha()
            val encoded = encodeWithinBudget(scaled, lowerMime, preserveAlpha)
            return if (encoded != null && (encoded.first.size < rawBytes.size || longest > MAX_IMAGE_DIM_PX)) {
                encoded
            } else {
                rawBytes to mime
            }
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    }

    private fun encodeWithinBudget(
        bitmap: Bitmap,
        lowerMime: String,
        preserveAlpha: Boolean,
    ): Pair<ByteArray, String>? {
        val out = ByteArrayOutputStream(minOf(TARGET_IMAGE_BYTES, 128 * 1024))
        if (preserveAlpha && lowerMime == "image/png") {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            if (out.size() in 1..TARGET_IMAGE_BYTES) {
                return out.toByteArray() to "image/png"
            }
        }

        val format: Bitmap.CompressFormat
        val outMime: String
        if (preserveAlpha) {
            format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            outMime = "image/webp"
        } else {
            format = Bitmap.CompressFormat.JPEG
            outMime = "image/jpeg"
        }

        var lastBytes: ByteArray? = null
        for (quality in intArrayOf(86, 76, 66)) {
            out.reset()
            if (bitmap.compress(format, quality, out)) {
                val arr = out.toByteArray()
                if (arr.isNotEmpty()) {
                    lastBytes = arr
                    if (arr.size <= TARGET_IMAGE_BYTES) return arr to outMime
                }
            }
        }
        return lastBytes?.let { it to outMime }
    }

    fun readUtf8Text(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.openInputStream(uri)?.use { it.bufferedReader(Charsets.UTF_8).readText() }
    } catch (_: Exception) {
        null
    }

    fun writeUtf8Text(resolver: ContentResolver, uri: Uri, content: String): Boolean = try {
        resolver.openOutputStream(uri)?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        true
    } catch (_: Exception) {
        false
    }

    private data class FileMeta(val name: String, val size: Long)

    private fun queryMeta(resolver: ContentResolver, uri: Uri): FileMeta {
        var name = "attachment"
        var size = 0L
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameCol >= 0) name = cursor.getString(nameCol) ?: name
                        if (sizeCol >= 0 && !cursor.isNull(sizeCol)) size = cursor.getLong(sizeCol)
                    }
                }
        } catch (_: Exception) {
            // fall back to defaults
        }
        return FileMeta(name, size)
    }

    private fun readBoundedText(input: InputStream, maxChars: Int): String {
        val reader = input.bufferedReader(Charsets.UTF_8)
        val sb = StringBuilder(minOf(maxChars + 32, 8192))
        val buf = CharArray(4096)
        var remaining = maxChars + 1
        while (remaining > 0) {
            val n = reader.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            sb.append(buf, 0, n)
            remaining -= n
        }
        return if (sb.length > maxChars) {
            sb.setLength(maxChars)
            sb.append("\n... [truncated]")
            sb.toString()
        } else {
            sb.toString()
        }
    }

    private fun readBoundedBytes(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun guessMimeFromName(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "json" -> "application/json"
            "md" -> "text/markdown"
            "csv" -> "text/csv"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "text/javascript"
            "ts" -> "text/typescript"
            "py" -> "text/x-python"
            else -> "text/plain"
        }
    }
}
