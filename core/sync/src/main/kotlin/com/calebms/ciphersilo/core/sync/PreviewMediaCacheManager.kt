package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import com.calebms.ciphersilo.core.model.MediaPreviewSource
import com.calebms.ciphersilo.core.model.PreviewLoadState
import com.calebms.ciphersilo.core.model.VaultFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Ephemeral preview cache backed strictly by app-private `cacheDir/media_preview`.
 *
 * Security & privacy invariants:
 * - Opaque cache filenames derived from SHA-256(fileId) + safe lowercase extension (never displayName).
 * - Never writes to MediaStore, Downloads, or external storage.
 * - Pre-flight disk check ensures free space exceeds `plainSizeBytes + 50 MiB`.
 * - Atomic `.tmp` rename on completion; partial `.tmp` files are always deleted on failure/cancel.
 * - Zero logging of filenames or secrets.
 */
class PreviewMediaCacheManager(
    private val previewDir: File,
    private val availableBytesProvider: () -> Long,
    private val decryptToStream: suspend (
        fileId: String,
        output: OutputStream,
        onProgress: (Long) -> Unit,
        isCancelled: () -> Boolean
    ) -> CipherSiloResult<Long>,
    private val streamSessionOpener: (VaultFile) -> CipherSiloResult<EncryptedVideoStreamSession> = {
        CipherSiloResult.Failure(CipherSiloError.SyncError.SourceUnavailable("Streaming unavailable"))
    },
    private val safetyBufferBytes: Long = DEFAULT_SAFETY_BUFFER_BYTES
) : MediaPreviewSource {

    override fun openVideoStream(file: VaultFile): CipherSiloResult<EncryptedVideoStreamSession> =
        streamSessionOpener(file)

    override fun loadPreview(file: VaultFile): Flow<PreviewLoadState> = channelFlow {
        if (!previewDir.exists() && !previewDir.mkdirs()) {
            send(PreviewLoadState.Error("Unable to prepare temporary preview storage."))
            return@channelFlow
        }

        val baseName = opaqueBaseName(file.fileId)
        val ext = safeExtension(file.mimeType, file.displayName)
        val targetFile = File(previewDir, "$baseName$ext")
        val tmpFile = File(previewDir, "$baseName.tmp")

        if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L &&
            (file.plainSizeBytes <= 0L || targetFile.length() == file.plainSizeBytes)
        ) {
            send(PreviewLoadState.Ready(targetFile.toURI().toString()))
            return@channelFlow
        }

        val requiredBytes = file.plainSizeBytes.coerceAtLeast(0L) + safetyBufferBytes
        val availableBytes = runCatching { availableBytesProvider() }.getOrDefault(0L)
        if (availableBytes <= requiredBytes) {
            send(
                PreviewLoadState.Error(
                    message = "Not enough free storage to preview this file.",
                    isInsufficientStorage = true
                )
            )
            return@channelFlow
        }

        // Remove stale temp/target before starting a fresh streaming decrypt.
        runCatching { if (tmpFile.exists()) tmpFile.delete() }
        runCatching { if (targetFile.exists()) targetFile.delete() }

        send(PreviewLoadState.Loading(bytesDecrypted = 0L, totalBytes = file.plainSizeBytes))

        val jobContext = currentCoroutineContext()
        var succeeded = false
        try {
            val result = FileOutputStream(tmpFile).use { out ->
                decryptToStream(
                    file.fileId,
                    out,
                    { written ->
                        trySend(PreviewLoadState.Loading(written, file.plainSizeBytes))
                    },
                    { !jobContext.isActive }
                )
            }
            when (result) {
                is CipherSiloResult.Success -> {
                    if (!renameOrMove(tmpFile, targetFile)) {
                        send(PreviewLoadState.Error("Unable to finalize preview file."))
                        return@channelFlow
                    }
                    succeeded = true
                    send(PreviewLoadState.Ready(targetFile.toURI().toString()))
                }
                is CipherSiloResult.Failure -> {
                    send(PreviewLoadState.Error(result.error.message))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            send(PreviewLoadState.Error("Unable to decrypt preview right now."))
        } finally {
            if (!succeeded) {
                runCatching { if (tmpFile.exists()) tmpFile.delete() }
            }
        }
    }.flowOn(Dispatchers.IO)

    override fun getCachedPreviewUri(fileId: String): String? {
        if (!previewDir.exists()) return null
        val prefix = "${opaqueBaseName(fileId)}."
        val match = previewDir.listFiles()?.firstOrNull { candidate ->
            candidate.isFile &&
                candidate.name.startsWith(prefix) &&
                !candidate.name.endsWith(".tmp") &&
                candidate.length() > 0L
        } ?: return null
        return match.toURI().toString()
    }

    override fun clearPreview(fileId: String) {
        if (!previewDir.exists()) return
        val base = opaqueBaseName(fileId)
        previewDir.listFiles()?.forEach { candidate ->
            if (candidate.name == base || candidate.name.startsWith("$base.")) {
                runCatching { candidate.delete() }
            }
        }
    }

    override fun retainOnlyPreviews(keepFileIds: Set<String>) {
        if (!previewDir.exists()) return
        val keepBases = keepFileIds.map(::opaqueBaseName).toSet()
        previewDir.listFiles()?.forEach { candidate ->
            val candidateBase = candidate.name.substringBefore('.')
            if (candidateBase !in keepBases) {
                runCatching { candidate.deleteRecursively() }
            }
        }
    }

    override fun clearAllPreviews() {
        clearDirectoryContents(previewDir)
    }

    private fun renameOrMove(source: File, target: File): Boolean {
        if (target.exists()) target.delete()
        if (source.renameTo(target)) return true
        return try {
            source.copyTo(target, overwrite = true)
            source.delete()
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        const val PREVIEW_DIR_NAME = "media_preview"
        const val DEFAULT_SAFETY_BUFFER_BYTES = 50L * 1024L * 1024L

        fun opaqueBaseName(fileId: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(fileId.toByteArray(Charsets.UTF_8))
            return buildString(32) {
                for (i in 0 until 16) {
                    val v = digest[i].toInt() and 0xFF
                    append(HEX_CHARS[v ushr 4])
                    append(HEX_CHARS[v and 0x0F])
                }
            }
        }

        fun clearDirectoryContents(dir: File) {
            if (!dir.exists()) return
            dir.listFiles()?.forEach { entry ->
                runCatching { entry.deleteRecursively() }
            }
        }

        private fun safeExtension(mimeType: String, displayName: String): String {
            val fromName = displayName.substringAfterLast('.', "").lowercase()
                .filter { it in 'a'..'z' || it in '0'..'9' }
                .take(8)
            if (fromName in ALLOWED_EXTENSIONS) return ".$fromName"
            val fromMime = when (mimeType.trim().lowercase()) {
                "image/jpeg" -> "jpg"
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/heic" -> "heic"
                "image/heif" -> "heif"
                "image/gif" -> "gif"
                "image/avif" -> "avif"
                "video/mp4" -> "mp4"
                "video/x-matroska" -> "mkv"
                "video/quicktime" -> "mov"
                "video/webm" -> "webm"
                "video/3gpp" -> "3gp"
                "video/x-m4v" -> "m4v"
                "audio/mpeg" -> "mp3"
                "audio/mp4", "audio/x-m4a" -> "m4a"
                "audio/wav", "audio/x-wav" -> "wav"
                "audio/ogg" -> "ogg"
                "audio/opus" -> "opus"
                "audio/flac" -> "flac"
                "audio/aac" -> "aac"
                "application/pdf" -> "pdf"
                "text/markdown", "text/x-markdown" -> "md"
                "text/plain" -> "txt"
                "application/json", "text/json" -> "json"
                "text/csv" -> "csv"
                "application/xml", "text/xml" -> "xml"
                "application/x-yaml", "text/yaml" -> "yaml"
                "text/x-shellscript", "application/x-sh" -> "sh"
                "text/x-python" -> "py"
                "text/javascript", "application/javascript" -> "js"
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
                "application/msword" -> "doc"
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx"
                "application/vnd.ms-powerpoint" -> "ppt"
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
                "application/vnd.ms-excel" -> "xls"
                "application/vnd.oasis.opendocument.text" -> "odt"
                "application/vnd.oasis.opendocument.spreadsheet" -> "ods"
                "application/vnd.oasis.opendocument.presentation" -> "odp"
                "application/rtf", "text/rtf" -> "rtf"
                "application/epub+zip" -> "epub"
                "application/zip" -> "zip"
                else -> "bin"
            }
            return ".$fromMime"
        }

        private val ALLOWED_EXTENSIONS = setOf(
            // Images
            "jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "avif", "dng",
            // Video
            "mp4", "mkv", "mov", "webm", "3gp", "m4v",
            // Audio
            "mp3", "m4a", "wav", "ogg", "opus", "flac", "aac", "amr", "wma", "weba",
            // In-app documents (PDF, Markdown, Plain Text)
            "pdf", "md", "markdown", "txt", "log", "json", "csv", "xml", "yml", "yaml",
            "ini", "conf", "toml", "sh", "py", "kt", "js", "ts", "rs",
            // External handoff (Office, e-books, archives)
            "docx", "doc", "pptx", "ppt", "xlsx", "xls", "odt", "ods", "odp", "rtf", "epub", "zip"
        )
        private const val HEX_CHARS = "0123456789abcdef"
    }
}
