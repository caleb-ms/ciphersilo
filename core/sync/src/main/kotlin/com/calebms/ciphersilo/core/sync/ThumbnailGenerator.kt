package com.calebms.ciphersilo.core.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

fun interface ThumbnailGenerator {
    /** Returns WebP bytes (max edge 256 px, quality ~75) or `null` if skipped/unsupported. */
    fun generateWebpThumbnail(localUri: String, mimeType: String, displayName: String): ByteArray?
}

/**
 * Generates compact, upright WebP thumbnails (`<= 256 px`, quality `75`) strictly from local media.
 * Always recycles bitmaps immediately and swallows errors so primary uploads never fail.
 */
class AndroidThumbnailGenerator(
    private val context: Context
) : ThumbnailGenerator {

    override fun generateWebpThumbnail(
        localUri: String,
        mimeType: String,
        displayName: String
    ): ByteArray? = try {
        when (classifyMediaKind(mimeType, displayName)) {
            MediaKind.PHOTO -> generatePhotoThumbnail(localUri)
            MediaKind.VIDEO -> generateVideoThumbnail(localUri)
            MediaKind.OTHER -> null
        }
    } catch (_: Throwable) {
        null
    }

    private fun generatePhotoThumbnail(localUri: String): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openInputStream(localUri).use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        }
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(srcW, srcH, MAX_EDGE_PX)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var decoded: Bitmap? = null
        var rotated: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            decoded = openInputStream(localUri).use { input ->
                BitmapFactory.decodeStream(input, null, decodeOpts)
            } ?: return null

            val orientationDegrees = readExifRotationDegrees(localUri)
            rotated = if (orientationDegrees != 0f) {
                val matrix = Matrix().apply { postRotate(orientationDegrees) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            } else {
                decoded
            }

            scaled = scaleToMaxEdge(rotated, MAX_EDGE_PX)
            compressWebp(scaled, WEBP_QUALITY)
        } finally {
            if (scaled != null && scaled !== rotated && scaled !== decoded) scaled.recycle()
            if (rotated != null && rotated !== decoded) rotated.recycle()
            decoded?.recycle()
        }
    }

    private fun generateVideoThumbnail(localUri: String): ByteArray? {
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            when {
                localUri.startsWith("content://") -> retriever.setDataSource(context, Uri.parse(localUri))
                localUri.startsWith("file://") -> retriever.setDataSource(Uri.parse(localUri).path)
                else -> retriever.setDataSource(localUri)
            }
            frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    -1L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_EDGE_PX,
                    MAX_EDGE_PX
                ) ?: retriever.frameAtTime
            } else {
                retriever.frameAtTime
            } ?: return null

            scaled = scaleToMaxEdge(frame, MAX_EDGE_PX)
            compressWebp(scaled, WEBP_QUALITY)
        } finally {
            if (scaled != null && scaled !== frame) scaled.recycle()
            frame?.recycle()
            runCatching { retriever.release() }
        }
    }

    private fun readExifRotationDegrees(localUri: String): Float = try {
        openInputStream(localUri).use { input ->
            val exif = ExifInterface(input)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }
    } catch (_: Throwable) {
        0f
    }

    private fun scaleToMaxEdge(source: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = max(source.width, source.height)
        if (maxDim <= maxEdge) return source
        val scale = maxEdge.toFloat() / maxDim.toFloat()
        val dstW = (source.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (source.height * scale).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, dstW, dstH, true)
    }

    @Suppress("DEPRECATION")
    private fun compressWebp(bitmap: Bitmap, quality: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        return if (bitmap.compress(format, quality, out)) out.toByteArray() else null
    }

    private fun openInputStream(localUri: String): InputStream = when {
        localUri.startsWith("content://") -> {
            context.contentResolver.openInputStream(Uri.parse(localUri))
                ?: throw IllegalStateException("Unable to open content URI")
        }
        localUri.startsWith("file://") -> FileInputStream(requireNotNull(Uri.parse(localUri).path))
        else -> FileInputStream(File(localUri))
    }

    private enum class MediaKind { PHOTO, VIDEO, OTHER }

    companion object {
        const val MAX_EDGE_PX = 256
        const val WEBP_QUALITY = 75

        private val PHOTO_EXTS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "avif", "dng")
        private val VIDEO_EXTS = setOf("mp4", "mkv", "mov", "webm", "3gp", "m4v")

        internal fun isThumbnailableMedia(mimeType: String, displayName: String): Boolean =
            classifyMediaKind(mimeType, displayName) != MediaKind.OTHER

        private fun classifyMediaKind(mimeType: String, displayName: String): MediaKind {
            val mime = mimeType.trim().lowercase()
            if (mime.isNotEmpty() && mime != "application/octet-stream") {
                if (mime.startsWith("image/")) return MediaKind.PHOTO
                if (mime.startsWith("video/")) return MediaKind.VIDEO
                return MediaKind.OTHER
            }
            val ext = displayName.substringAfterLast('.', "").lowercase()
            return when {
                ext in PHOTO_EXTS -> MediaKind.PHOTO
                ext in VIDEO_EXTS -> MediaKind.VIDEO
                else -> MediaKind.OTHER
            }
        }

        private fun computeSampleSize(srcW: Int, srcH: Int, targetMaxEdge: Int): Int {
            var sample = 1
            val longest = max(srcW, srcH)
            while (longest / (sample * 2) >= targetMaxEdge) {
                sample *= 2
            }
            return sample
        }
    }
}
