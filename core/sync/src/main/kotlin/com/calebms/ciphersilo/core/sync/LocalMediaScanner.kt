package com.calebms.ciphersilo.core.sync

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.URLConnection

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
    suspend fun exists(localUri: String): Boolean
    fun openInputStream(localUri: String): InputStream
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
        BackupSourceType.SAF_TREE -> emptyList() // Populated via DocumentFile traversal in :app SAF picker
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

        val selection = "${MediaStore.MediaColumns.DATE_MODIFIED} >= ? AND ${MediaStore.MediaColumns.SIZE} > 0"
        val selectionArgs = arrayOf(minDateModifiedSec.toString())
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
                val mime = URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream"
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
}
