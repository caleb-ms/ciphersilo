package com.calebms.ciphersilo.core.sync

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.URLConnection
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

private val EXTENSION_MIME_MAP = mapOf(
    "md" to "text/markdown",
    "markdown" to "text/markdown",
    "txt" to "text/plain",
    "json" to "application/json",
    "csv" to "text/csv",
    "xml" to "application/xml",
    "pdf" to "application/pdf",
    "doc" to "application/msword",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xls" to "application/vnd.ms-excel",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "ppt" to "application/vnd.ms-powerpoint",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "zip" to "application/zip",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "aac" to "audio/mp4",
    "wav" to "audio/wav",
    "ogg" to "audio/ogg",
    "opus" to "audio/ogg",
    "flac" to "audio/flac",
    "amr" to "audio/amr",
    "wma" to "audio/x-ms-wma",
    "weba" to "audio/webm",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "webp" to "image/webp",
    "gif" to "image/gif",
    "heic" to "image/heic",
    "heif" to "image/heif",
    "avif" to "image/avif",
    "dng" to "image/x-adobe-dng",
    "mp4" to "video/mp4",
    "m4v" to "video/mp4",
    "mkv" to "video/x-matroska",
    "mov" to "video/quicktime",
    "webm" to "video/webm",
    "3gp" to "video/3gpp"
)

/**
 * Resolves a useful MIME type from ContentResolver output, falling back to extension lookup
 * when the provider returns null, blank, or generic `application/octet-stream`.
 */
fun inferMimeTypeFromFileName(fileName: String, contentResolverType: String? = null): String {
    val cleanResolver = contentResolverType?.trim()?.lowercase(Locale.ROOT)
    if (!cleanResolver.isNullOrEmpty() && cleanResolver != "application/octet-stream") {
        return cleanResolver
    }
    val ext = fileName.substringAfterLast('.', "").trim().lowercase(Locale.ROOT)
    if (ext.isNotEmpty()) {
        EXTENSION_MIME_MAP[ext]?.let { return it }
    }
    return URLConnection.guessContentTypeFromName(fileName)?.trim()?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotEmpty() }
        ?: "application/octet-stream"
}

data class LocalMediaCandidate(
    val localUri: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val dateAddedEpochMs: Long,
    val dateModifiedEpochSec: Long,
    val relativePath: String
)

/**
 * Abstraction over local media discovery (`MediaStore`, `SAF_TREE`, `FS_PATH`) so the entire
 * backup pipeline can be tested deterministically on JVM without an emulator.
 */
interface LocalMediaSource {
    suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate>
    suspend fun scanAllAccessibleMatchingSizes(targetSizesBytes: Set<Long>): List<LocalMediaCandidate> = emptyList()
    suspend fun scanSafTreeMatchingSizes(treeUriString: String, targetSizesBytes: Set<Long>): List<LocalMediaCandidate> = emptyList()
    suspend fun resolveDocumentMetadata(localUri: String): LocalMediaCandidate? = null
    suspend fun exists(localUri: String): Boolean
    fun openInputStream(localUri: String): InputStream
}

data class SafDocumentEntry(
    val documentId: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedEpochMs: Long,
    val isDirectory: Boolean
)

/**
 * Pure, JVM-testable BFS traversal over a SAF document tree with cycle protection
 * (`visitedDocIds`) and per-directory error isolation.
 */
fun traverseSafDocumentTree(
    rootDocId: String,
    queryChildren: (parentDocId: String) -> List<SafDocumentEntry>
): List<SafDocumentEntry> {
    val visitedDirs = mutableSetOf<String>()
    val visitedFiles = mutableSetOf<String>()
    val queue = ArrayDeque<String>()
    val results = mutableListOf<SafDocumentEntry>()
    if (visitedDirs.add(rootDocId)) {
        queue.add(rootDocId)
    }
    while (queue.isNotEmpty()) {
        val parentDocId = queue.removeFirst()
        val children = runCatching { queryChildren(parentDocId) }.getOrDefault(emptyList())
        for (entry in children) {
            if (entry.isDirectory) {
                if (visitedDirs.add(entry.documentId)) {
                    queue.add(entry.documentId)
                }
            } else if (visitedFiles.add(entry.documentId)) {
                results.add(entry)
            }
        }
    }
    return results
}

/**
 * Android implementation supporting incremental `MediaStore` delta scans (`DATE_MODIFIED` cursor +
 * `RELATIVE_PATH`), `SAF_TREE` document streams, and `FS_PATH` filesystem walks (`foss` flavor).
 */
class AndroidMediaStoreScanner(
    private val context: Context
) : LocalMediaSource {

    override suspend fun scanRule(rule: BackupRule): List<LocalMediaCandidate> = when (rule.sourceType) {
        BackupSourceType.MEDIASTORE_BUCKET -> scanMediaStore(rule)
        BackupSourceType.FS_PATH -> scanFilesystemPath(rule)
        BackupSourceType.SAF_TREE -> scanSafTree(rule)
    }

    override suspend fun scanAllAccessibleMatchingSizes(targetSizesBytes: Set<Long>): List<LocalMediaCandidate> {
        if (targetSizesBytes.isEmpty()) return emptyList()
        val dedup = linkedMapOf<String, LocalMediaCandidate>()

        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Files.getContentUri("external")
        )
        for (collection in collections) {
            runCatching {
                queryCollectionBySizes(collection, targetSizesBytes).forEach { candidate ->
                    dedup.putIfAbsent(candidate.localUri, candidate)
                }
            }
        }

        // Also check public Downloads directly when filesystem access is available (FOSS / API 28).
        runCatching {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloads.exists() && downloads.isDirectory && downloads.canRead()) {
                downloads.walkTopDown()
                    .filter { it.isFile && it.length() in targetSizesBytes }
                    .forEach { file ->
                        val uri = file.absolutePath
                        if (uri !in dedup) {
                            dedup[uri] = LocalMediaCandidate(
                                localUri = uri,
                                displayName = file.name,
                                mimeType = URLConnection.guessContentTypeFromName(file.name)
                                    ?: "application/octet-stream",
                                sizeBytes = file.length(),
                                dateAddedEpochMs = file.lastModified(),
                                dateModifiedEpochSec = file.lastModified() / 1000L,
                                relativePath = downloads.absolutePath
                            )
                        }
                    }
            }
        }

        return dedup.values.toList()
    }

    private fun queryCollectionBySizes(
        collection: Uri,
        targetSizesBytes: Set<Long>
    ): List<LocalMediaCandidate> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val results = mutableListOf<LocalMediaCandidate>()
        for (batch in targetSizesBytes.chunked(SIZE_QUERY_BATCH_LIMIT)) {
            val placeholders = batch.joinToString(",") { "?" }
            val selection = "${MediaStore.MediaColumns.SIZE} IN ($placeholders)"
            val args = batch.map { it.toString() }.toTypedArray()

            context.contentResolver.query(
                collection,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val addedIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    if (idIdx < 0 || sizeIdx < 0) continue
                    val id = cursor.getLong(idIdx)
                    val size = cursor.getLong(sizeIdx)
                    if (size <= 0L) continue
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "file_$id" else "file_$id"
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "application/octet-stream" else "application/octet-stream"
                    val addedMs = if (addedIdx >= 0 && !cursor.isNull(addedIdx)) cursor.getLong(addedIdx) * 1000L else 0L
                    val modSec = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    val uri = ContentUris.withAppendedId(collection, id).toString()
                    results.add(
                        LocalMediaCandidate(
                            localUri = uri,
                            displayName = name,
                            mimeType = mime,
                            sizeBytes = size,
                            dateAddedEpochMs = addedMs,
                            dateModifiedEpochSec = modSec,
                            relativePath = ""
                        )
                    )
                }
            }
        }
        return results
    }

    override suspend fun resolveDocumentMetadata(localUri: String): LocalMediaCandidate? {
        return try {
        val nowMs = System.currentTimeMillis()
        when {
            localUri.startsWith("content://") -> {
                val uri = Uri.parse(localUri)
                var displayName: String? = null
                var sizeBytes: Long? = null
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }
                        }
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            val queried = cursor.getLong(sizeIdx)
                            if (queried > 0L) sizeBytes = queried
                        }
                    }
                }
                if (sizeBytes == null) {
                    sizeBytes = runCatching {
                        context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                            val len = afd.length
                            if (len >= 0L) len else null
                        }
                    }.getOrNull()
                }
                if (sizeBytes == null) {
                    sizeBytes = runCatching {
                        openInputStream(localUri).use { input ->
                            val buf = ByteArray(64 * 1024)
                            var total = 0L
                            while (true) {
                                val r = input.read(buf)
                                if (r == -1) break
                                total += r.toLong()
                            }
                            total
                        }
                    }.getOrNull()
                }
                val resolvedName = displayName ?: run {
                    val decoded = runCatching {
                        URLDecoder.decode(uri.lastPathSegment.orEmpty(), StandardCharsets.UTF_8.name())
                    }.getOrDefault(uri.lastPathSegment.orEmpty())
                    decoded.substringAfterLast('/').substringAfterLast(':').ifBlank { "Selected file" }
                }
                val resolvedMime = inferMimeTypeFromFileName(
                    fileName = resolvedName,
                    contentResolverType = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                )
                LocalMediaCandidate(
                    localUri = localUri,
                    displayName = resolvedName,
                    mimeType = resolvedMime,
                    sizeBytes = (sizeBytes ?: 0L).coerceAtLeast(0L),
                    dateAddedEpochMs = nowMs,
                    dateModifiedEpochSec = nowMs / 1000L,
                    relativePath = ""
                )
            }
            localUri.startsWith("file://") -> {
                val path = Uri.parse(localUri).path ?: return null
                val file = File(path)
                if (!file.exists()) return null
                LocalMediaCandidate(
                    localUri = localUri,
                    displayName = file.name.ifBlank { "Selected file" },
                    mimeType = inferMimeTypeFromFileName(file.name),
                    sizeBytes = file.length().coerceAtLeast(0L),
                    dateAddedEpochMs = file.lastModified().takeIf { it > 0L } ?: nowMs,
                    dateModifiedEpochSec = (file.lastModified().takeIf { it > 0L } ?: nowMs) / 1000L,
                    relativePath = file.parent.orEmpty()
                )
            }
            else -> {
                val file = File(localUri)
                if (!file.exists()) return null
                LocalMediaCandidate(
                    localUri = localUri,
                    displayName = file.name.ifBlank { "Selected file" },
                    mimeType = inferMimeTypeFromFileName(file.name),
                    sizeBytes = file.length().coerceAtLeast(0L),
                    dateAddedEpochMs = file.lastModified().takeIf { it > 0L } ?: nowMs,
                    dateModifiedEpochSec = (file.lastModified().takeIf { it > 0L } ?: nowMs) / 1000L,
                    relativePath = file.parent.orEmpty()
                )
            }
        }
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun exists(localUri: String): Boolean = try {
        when {
            localUri.startsWith("content://") -> {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(localUri), "r")?.use { true } ?: false
            }
            localUri.startsWith("file://") -> {
                Uri.parse(localUri).path?.let { File(it).exists() } ?: false
            }
            else -> File(localUri).exists()
        }
    } catch (_: Throwable) {
        false
    }

    override fun openInputStream(localUri: String): InputStream = when {
        localUri.startsWith("content://") -> {
            context.contentResolver.openInputStream(Uri.parse(localUri))
                ?: throw IllegalStateException("Unable to open content URI")
        }
        localUri.startsWith("file://") -> {
            FileInputStream(requireNotNull(Uri.parse(localUri).path))
        }
        else -> FileInputStream(File(localUri))
    }

    private fun scanMediaStore(rule: BackupRule): List<LocalMediaCandidate> {
        val results = mutableListOf<LocalMediaCandidate>()
        val cursorSec = rule.lastScanCursor?.toLongOrNull() ?: 0L
        val normalizedTarget = rule.sourceIdentifier.trim('/').lowercase()

        results.addAll(
            queryCollection(
                collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                normalizedTarget = normalizedTarget,
                minDateModifiedSec = cursorSec
            )
        )
        if (rule.includeVideos) {
            results.addAll(
                queryCollection(
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    normalizedTarget = normalizedTarget,
                    minDateModifiedSec = cursorSec
                )
            )
        }
        return results.sortedBy { it.dateModifiedEpochSec }
    }

    private fun queryCollection(
        collection: Uri,
        normalizedTarget: String,
        minDateModifiedSec: Long
    ): List<LocalMediaCandidate> {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.RELATIVE_PATH)
        } else {
            @Suppress("DEPRECATION")
            projection.add(MediaStore.MediaColumns.DATA)
        }

        val selectionParts = mutableListOf(
            "(${MediaStore.MediaColumns.DATE_MODIFIED} >= ? OR ${MediaStore.MediaColumns.DATE_ADDED} >= ?)",
            "${MediaStore.MediaColumns.SIZE} > 0"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selectionParts.add("${MediaStore.MediaColumns.IS_PENDING} = 0")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            selectionParts.add("${MediaStore.MediaColumns.IS_TRASHED} = 0")
        }
        val selection = selectionParts.joinToString(" AND ")
        val selectionArgs = arrayOf(minDateModifiedSec.toString(), minDateModifiedSec.toString())
        val items = mutableListOf<LocalMediaCandidate>()

        context.contentResolver.query(
            collection,
            projection.toTypedArray(),
            selection,
            selectionArgs,
            "${MediaStore.MediaColumns.DATE_MODIFIED} ASC"
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val addedIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val modIdx = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val pathIdx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            }

            while (cursor.moveToNext()) {
                val rawPath = cursor.getString(pathIdx).orEmpty()
                val normalizedPath = rawPath.trim('/').lowercase()
                val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    normalizedPath == normalizedTarget || normalizedPath.startsWith("$normalizedTarget/")
                } else {
                    normalizedPath.contains(normalizedTarget)
                }
                if (!matches) continue

                val id = cursor.getLong(idIdx)
                val uri = ContentUris.withAppendedId(collection, id).toString()
                items.add(
                    LocalMediaCandidate(
                        localUri = uri,
                        displayName = cursor.getString(nameIdx) ?: "file_$id",
                        mimeType = cursor.getString(mimeIdx) ?: "application/octet-stream",
                        sizeBytes = cursor.getLong(sizeIdx),
                        dateAddedEpochMs = cursor.getLong(addedIdx) * 1000L,
                        dateModifiedEpochSec = cursor.getLong(modIdx),
                        relativePath = rawPath
                    )
                )
            }
        }
        return items
    }

    private fun scanFilesystemPath(rule: BackupRule): List<LocalMediaCandidate> {
        val root = File(rule.sourceIdentifier)
        if (!root.exists() || !root.isDirectory) return emptyList()
        val cursorSec = rule.lastScanCursor?.toLongOrNull() ?: 0L
        return root.walkTopDown()
            .filter { it.isFile && it.length() > 0L }
            .mapNotNull { file ->
                val modSec = file.lastModified() / 1000L
                if (modSec < cursorSec) return@mapNotNull null
                val mime = inferMimeTypeFromFileName(file.name)
                if (!rule.includeVideos && mime.startsWith("video/")) return@mapNotNull null
                LocalMediaCandidate(
                    localUri = file.absolutePath,
                    displayName = file.name,
                    mimeType = mime,
                    sizeBytes = file.length(),
                    dateAddedEpochMs = file.lastModified(),
                    dateModifiedEpochSec = modSec,
                    relativePath = rule.sourceIdentifier
                )
            }
            .sortedBy { it.dateModifiedEpochSec }
            .toList()
    }

    override suspend fun scanSafTreeMatchingSizes(
        treeUriString: String,
        targetSizesBytes: Set<Long>
    ): List<LocalMediaCandidate> {
        if (targetSizesBytes.isEmpty()) return emptyList()
        return runCatching {
            val treeUri = Uri.parse(treeUriString)
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val entries = traverseSafDocumentTree(rootDocId) { parentDocId ->
                querySafChildren(treeUri, parentDocId)
            }
            entries
                .filter { it.sizeBytes in targetSizesBytes }
                .map { entry ->
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
                    LocalMediaCandidate(
                        localUri = docUri.toString(),
                        displayName = entry.displayName,
                        mimeType = inferMimeTypeFromFileName(entry.displayName, entry.mimeType),
                        sizeBytes = entry.sizeBytes,
                        dateAddedEpochMs = entry.lastModifiedEpochMs,
                        dateModifiedEpochSec = entry.lastModifiedEpochMs / 1000L,
                        relativePath = treeUriString
                    )
                }
        }.getOrDefault(emptyList())
    }

    private fun scanSafTree(rule: BackupRule): List<LocalMediaCandidate> = runCatching {
        val treeUri = Uri.parse(rule.sourceIdentifier)
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val cursorSec = rule.lastScanCursor?.toLongOrNull() ?: 0L
        traverseSafDocumentTree(rootDocId) { parentDocId ->
            querySafChildren(treeUri, parentDocId)
        }
            .filter { entry ->
                entry.sizeBytes > 0L &&
                    (entry.lastModifiedEpochMs / 1000L) >= cursorSec &&
                    (rule.includeVideos || !entry.mimeType.startsWith("video/"))
            }
            .map { entry ->
                val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
                LocalMediaCandidate(
                    localUri = docUri.toString(),
                    displayName = entry.displayName,
                    mimeType = inferMimeTypeFromFileName(entry.displayName, entry.mimeType),
                    sizeBytes = entry.sizeBytes,
                    dateAddedEpochMs = entry.lastModifiedEpochMs,
                    dateModifiedEpochSec = entry.lastModifiedEpochMs / 1000L,
                    relativePath = rule.sourceLabel
                )
            }
            .sortedBy { it.dateModifiedEpochSec }
    }.getOrDefault(emptyList())

    private fun querySafChildren(treeUri: Uri, parentDocId: String): List<SafDocumentEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val entries = mutableListOf<SafDocumentEntry>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext()) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) ?: "application/octet-stream" else "application/octet-stream"
                val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (!isDir && sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val modMs = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "file" else "file"
                entries.add(
                    SafDocumentEntry(
                        documentId = docId,
                        displayName = name,
                        mimeType = mime,
                        sizeBytes = size,
                        lastModifiedEpochMs = modMs,
                        isDirectory = isDir
                    )
                )
            }
        }
        return entries
    }

    companion object {
        private const val SIZE_QUERY_BATCH_LIMIT = 200
    }
}
