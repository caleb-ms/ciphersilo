package com.calebms.ciphersilo.core.sync

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

/**
 * Exports a verified, fully decrypted temporary file into user-visible storage strictly on an
 * explicit user `Download` action. Returns the exported content/file URI string.
 */
fun interface LocalFileExporter {
    suspend fun exportDecryptedFile(
        tempFile: File,
        displayName: String,
        mimeType: String
    ): String
}

class AndroidMediaStoreFileExporter(
    private val context: Context
) : LocalFileExporter {

    override suspend fun exportDecryptedFile(
        tempFile: File,
        displayName: String,
        mimeType: String
    ): String {
        val safeName = sanitizeFilename(displayName)
        val effectiveMime = mimeType.trim().ifBlank { "application/octet-stream" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStore(tempFile, safeName, effectiveMime)
        } else {
            exportLegacyApi28(tempFile, safeName)
        }
    }

    private fun exportWithMediaStore(
        tempFile: File,
        safeName: String,
        mimeType: String
    ): String {
        val lowerMime = mimeType.lowercase()
        val (collection, relativePath) = when {
            lowerMime.startsWith("image/") ->
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_PICTURES}/CipherSilo"
            lowerMime.startsWith("video/") ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_MOVIES}/CipherSilo"
            else ->
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                    "${Environment.DIRECTORY_DOWNLOADS}/CipherSilo"
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val insertedUri = resolver.insert(collection, values)
            ?: throw IllegalStateException("Could not create MediaStore entry for download.")

        return try {
            val out = resolver.openOutputStream(insertedUri)
                ?: throw IllegalStateException("Could not open output stream for download.")
            out.use { destination ->
                tempFile.inputStream().use { input ->
                    input.copyTo(destination, bufferSize = COPY_BUFFER_BYTES)
                }
            }
            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(insertedUri, publish, null, null)
            insertedUri.toString()
        } catch (t: Throwable) {
            runCatching { resolver.delete(insertedUri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacyApi28(
        tempFile: File,
        safeName: String
    ): String {
        val baseDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "CipherSilo"
        )
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IllegalStateException("Unable to create Downloads/CipherSilo folder.")
        }
        val target = resolveNonCollidingFile(baseDir, safeName)
        FileOutputStream(target).use { out ->
            tempFile.inputStream().use { input ->
                input.copyTo(out, bufferSize = COPY_BUFFER_BYTES)
            }
        }
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), null, null)
        return Uri.fromFile(target).toString()
    }

    private fun resolveNonCollidingFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($index)$ext")
            index++
        }
        return candidate
    }

    private fun sanitizeFilename(raw: String): String =
        raw.replace('/', '_')
            .replace('\\', '_')
            .replace('\u0000', '_')
            .trim()
            .ifBlank { "ciphersilo_download" }

    companion object {
        private const val COPY_BUFFER_BYTES = 128 * 1024
    }
}
