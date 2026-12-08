package com.opencchat.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream

/**
 * Prepares an attachment for FILE_MESSAGE:
 *  - photos are downscaled to max 1920 px and re-encoded as JPEG (EXIF rotation applied);
 *  - any document is copied as-is and limited to 20 MB.
 */
object MediaUtils {

    const val MAX_BYTES = 20L * 1024 * 1024
    const val MAX_IMAGE_DIM = 1920

    data class PreparedFile(
        val file: File,
        val displayName: String,
        val mime: String,
        val isImage: Boolean
    )

    fun prepare(context: Context, uri: Uri): PreparedFile? {
        val original = queryName(context, uri) ?: "file_${System.currentTimeMillis()}"
        val mime = context.contentResolver.getType(uri) ?: guessMime(original)
        val isImage = mime.startsWith("image/", true)
        val dir = File(context.filesDir, "sent").apply { mkdirs() }

        if (isImage) {
            val compressed = compressImage(context, uri, dir, original)
            if (compressed != null) return compressed
            // HEIC / unsupported decoder -> fall through to a plain copy
        }
        return copyStream(context, uri, dir, original, mime)
    }

    private fun compressImage(context: Context, uri: Uri, dir: File, original: String): PreparedFile? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / (sample * 2) >= MAX_IMAGE_DIM &&
                bounds.outHeight / (sample * 2) >= MAX_IMAGE_DIM
            ) {
                sample *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bitmap: Bitmap? = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            }
            if (bitmap == null) return null

            // EXIF rotation
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val exif = ExifInterface(input)
                    val orientation = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                    val matrix = Matrix()
                    when (orientation) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
                    }
                    if (!matrix.isIdentity) {
                        val rotated = Bitmap.createBitmap(bitmap!!, 0, 0, bitmap!!.width, bitmap!!.height, matrix, true)
                        if (rotated !== bitmap) {
                            bitmap?.recycle()
                            bitmap = rotated
                        }
                    }
                }
            } catch (_: Exception) {
                // EXIF unavailable -> keep the unrotated bitmap
            }

            val w = bitmap!!.width
            val h = bitmap.height
            val maxDim = maxOf(w, h)
            if (maxDim > MAX_IMAGE_DIM) {
                val scale = MAX_IMAGE_DIM.toFloat() / maxDim.toFloat()
                val scaled = Bitmap.createScaledBitmap(
                    bitmap,
                    maxOf(1, (w * scale).toInt()),
                    maxOf(1, (h * scale).toInt()),
                    true
                )
                if (scaled !== bitmap) {
                    bitmap?.recycle()
                    bitmap = scaled
                }
            }

            val base = original.substringBeforeLast('.', original)
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(60)
            val out = File(dir, "${System.currentTimeMillis()}_$base.jpg")

            val target = bitmap ?: return null
            var quality = 88
            var ok = false
            while (quality >= 55) {
                out.outputStream().use { stream ->
                    ok = target.compress(Bitmap.CompressFormat.JPEG, quality, stream)
                }
                if (!ok || out.length() <= MAX_BYTES) break
                quality -= 12
            }
            target.recycle()

            if (!ok || !out.exists() || out.length() == 0L) {
                out.delete()
                return null
            }
            if (out.length() > MAX_BYTES) {
                out.delete()
                return null
            }
            PreparedFile(out, "$base.jpg", "image/jpeg", true)
        } catch (_: Exception) {
            null
        }
    }

    private fun copyStream(
        context: Context,
        uri: Uri,
        dir: File,
        original: String,
        mime: String
    ): PreparedFile? {
        val safe = original.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val out = File(dir, "${System.currentTimeMillis()}_$safe")
        return try {
            var total = 0L
            val input: InputStream = context.contentResolver.openInputStream(uri) ?: return null
            input.use { source ->
                out.outputStream().use { target ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = source.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_BYTES) {
                            target.flush()
                            out.delete()
                            return null
                        }
                        target.write(buf, 0, read)
                    }
                }
            }
            if (!out.exists() || out.length() == 0L) {
                out.delete()
                null
            } else {
                PreparedFile(out, original, mime, false)
            }
        } catch (_: Exception) {
            out.delete()
            null
        }
    }

    fun queryName(context: Context, uri: Uri): String? {
        var name: String? = null
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) name = cursor.getString(index)
                    }
                }
        } catch (_: Exception) {
        }
        return name
    }

    fun guessMime(name: String): String {
        val ext = if (name.contains('.')) name.substringAfterLast('.').lowercase() else ""
        return when (ext) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "heic", "heif" -> "image/heic"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a", "mp4" -> "audio/mp4"
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }
}
