package com.calebms.ciphersilo.core.sync

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

private const val EXPORT_COPY_BUFFER_BYTES = 128 * 1024

/**
 * Pure JVM-testable filename sanitizer shared by MediaStore and SAF exporters.
 */
fun sanitizeDownloadFilename(raw: String): String =
    raw.replace('/', '_')
        .replace('\\', '_')
        .replace('\u0000', '_')
        .trim()
        .ifBlank { "ciphersilo_download" }

/**
 * Pure JVM-testable collision-safe display name resolver (case-insensitive check).
 * Appends ` (1)`, ` (2)`, ... before the extension when a matching name already exists.
 */
fun resolveNonCollidingDisplayName(
    desiredName: String,
    existingNames: Set<String>
): String {
    val safeDesired = sanitizeDownloadFilename(desiredName)
    val existingLower = existingNames.mapTo(mutableSetOf()) { it.lowercase() }
    if (safeDesired.lowercase() !in existingLower) return safeDesired
    val dot = safeDesired.lastIndexOf('.')
    val stem = if (dot > 0) safeDesired.substring(0, dot) else safeDesired
    val ext = if (dot > 0) safeDesired.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = "$stem ($index)$ext"
        if (candidate.lowercase() !in existingLower) return candidate
        index++
    }
}

/**
 * Formats a SAF `treeUri` into a clean, human-readable label (e.g., `Documents › MyVault`),
 * never showing raw `content://` strings or percent-encoding like `%3A`.
 */
fun formatSafTreeDisplayName(treeUriString: String): String {
    val markerIdx = treeUriString.indexOf("/tree/")
    if (markerIdx < 0) return "Custom folder"
    val rawDocId = treeUriString
        .substring(markerIdx + "/tree/".length)
        .substringBefore("/document/")
        .substringBefore('?')
        .substringBefore('#')
    if (rawDocId.isBlank()) return "Custom folder"
    val decoded = runCatching {
        URLDecoder.decode(rawDocId, StandardCharsets.UTF_8.name())
    }.getOrDefault(rawDocId).trim()
    if (decoded.isBlank()) return "Custom folder"

    val hasVolume = decoded.contains(':')
    val volume = if (hasVolume) decoded.substringBefore(':') else ""
    val pathPart = if (hasVolume) decoded.substringAfter(':') else decoded
    val segments = pathPart.split('/').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    if (segments.isEmpty()) {
        return when {
            volume.equals("primary", ignoreCase = true) -> "Internal storage"
            volume.isNotBlank() -> volume
            else -> "Custom folder"
        }
    }
    if (volume.equals("primary", ignoreCase = true) && segments.first().equals("Download", ignoreCase = true)) {
        segments[0] = "Downloads"
    }
    return if (hasVolume && !volume.equals("primary", ignoreCase = true)) {
        (listOf(volume) + segments).joinToString(" › ")
    } else {
        segments.joinToString(" › ")
    }
}

/**
 * Bridge abstracting Android `DocumentsContract` / `ContentResolver` calls so
 * [CustomFolderFileExporter] is 100% JVM-unit-testable.
 */
interface SafDownloadFolderBridge {
    fun isTreeWritable(treeUriString: String): Boolean
    fun listChildDisplayNames(treeUriString: String): Set<String>
    fun createDocument(treeUriString: String, mimeType: String, displayName: String): String?
    fun openOutputStream(docUriString: String): OutputStream?
    fun deleteDocument(docUriString: String)
}

class AndroidSafDownloadFolderBridge(
    private val context: Context
) : SafDownloadFolderBridge {

    override fun isTreeWritable(treeUriString: String): Boolean = runCatching {
        val resolver = context.contentResolver
        val hasPersistedRw = resolver.persistedUriPermissions.any {
            it.uri.toString() == treeUriString && it.isReadPermission && it.isWritePermission
        }
        if (!hasPersistedRw) return@runCatching false
        val treeUri = Uri.parse(treeUriString)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        resolver.query(
            rootDocUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null,
            null,
            null
        )?.use { cursor -> cursor.moveToFirst() } == true
    }.getOrDefault(false)

    override fun listChildDisplayNames(treeUriString: String): Set<String> = runCatching {
        val treeUri = Uri.parse(treeUriString)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        val names = mutableSetOf<String>()
        context.contentResolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) {
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { names.add(it) }
                }
            }
        }
        names
    }.getOrDefault(emptySet())

    override fun createDocument(
        treeUriString: String,
        mimeType: String,
        displayName: String
    ): String? = runCatching {
        val treeUri = Uri.parse(treeUriString)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri,
            DocumentsContract.getTreeDocumentId(treeUri)
        )
        DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            mimeType,
            displayName
        )?.toString()
    }.getOrNull()

    override fun openOutputStream(docUriString: String): OutputStream? =
        context.contentResolver.openOutputStream(Uri.parse(docUriString), "w")

    override fun deleteDocument(docUriString: String) {
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(docUriString))
        }
    }
}

/**
 * Wraps the default [MediaStore] exporter with an optional user-selected SAF folder.
 *
 * Guarantees:
 * - When `customDownloadTreeUriProvider()` returns `null`/blank, delegates directly to [defaultExporter].
 * - If the custom folder is revoked/deleted/unreachable, invokes [onCustomFolderFallback] and falls
 *   back cleanly to [defaultExporter] rather than failing the download.
 * - Collision-safe document creation avoids overwriting unrelated user files.
 * - Atomic cleanup deletes partial SAF documents if streaming fails or is cancelled.
 */
class CustomFolderFileExporter(
    private val defaultExporter: LocalFileExporter,
    private val customDownloadTreeUriProvider: () -> String?,
    private val safBridge: SafDownloadFolderBridge,
    private val onCustomFolderFallback: (staleUri: String) -> Unit = {}
) : LocalFileExporter {

    override suspend fun exportDecryptedFile(
        tempFile: File,
        displayName: String,
        mimeType: String
    ): String {
        val customTreeUri = customDownloadTreeUriProvider()?.takeIf { it.isNotBlank() }
            ?: return defaultExporter.exportDecryptedFile(tempFile, displayName, mimeType)

        if (!safBridge.isTreeWritable(customTreeUri)) {
            onCustomFolderFallback(customTreeUri)
            return defaultExporter.exportDecryptedFile(tempFile, displayName, mimeType)
        }

        val safeName = sanitizeDownloadFilename(displayName)
        val effectiveMime = mimeType.trim().ifBlank { "application/octet-stream" }
        val targetName = resolveNonCollidingDisplayName(
            desiredName = safeName,
            existingNames = safBridge.listChildDisplayNames(customTreeUri)
        )
        val docUri = safBridge.createDocument(customTreeUri, effectiveMime, targetName)
        if (docUri.isNullOrBlank()) {
            onCustomFolderFallback(customTreeUri)
            return defaultExporter.exportDecryptedFile(tempFile, displayName, mimeType)
        }

        return try {
            val out = safBridge.openOutputStream(docUri)
                ?: throw IllegalStateException("Could not open output stream in custom download folder.")
            out.use { destination ->
                tempFile.inputStream().use { input ->
                    input.copyTo(destination, bufferSize = EXPORT_COPY_BUFFER_BYTES)
                }
            }
            docUri
        } catch (t: Throwable) {
            runCatching { safBridge.deleteDocument(docUri) }
            throw t
        }
    }
}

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

    private fun sanitizeFilename(raw: String): String = sanitizeDownloadFilename(raw)

    companion object {
        private const val COPY_BUFFER_BYTES = EXPORT_COPY_BUFFER_BYTES
    }
}
