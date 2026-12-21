package com.calebms.ciphersilo.core.model

import kotlinx.coroutines.flow.Flow
import java.io.IOException

sealed interface PreviewLoadState {
    data object Idle : PreviewLoadState

    data class Loading(
        val bytesDecrypted: Long,
        val totalBytes: Long
    ) : PreviewLoadState

    data class Ready(val localFileUri: String) : PreviewLoadState

    data class Error(
        val message: String,
        val isInsufficientStorage: Boolean = false
    ) : PreviewLoadState
}

/** Raised when an S3 endpoint rejects HTTP `Range` streaming (e.g. returns HTTP 200 or 416). */
class RangeNotSupportedException(message: String) : IOException(message)

/**
 * Zero-disk random-access reader over an encrypted `CSL1` video blob.
 *
 * Implementations keep decrypted chunks strictly in bounded RAM, authenticate every chunk before
 * returning plaintext bytes, and zero all in-memory buffers & keys on [close].
 */
interface EncryptedVideoStreamSession : AutoCloseable {
    val fileId: String
    val plainSizeBytes: Long

    /**
     * Reads decrypted plaintext bytes starting at [plainOffset] into [buffer] at [offset],
     * up to [length] bytes. Returns bytes read or `-1` on EOF.
     */
    suspend fun readAt(plainOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int

    /** Cancels any in-flight chunk download without closing the session's bounded chunk cache. */
    fun cancelActiveFetch()
}

/**
 * Ephemeral preview seam for decrypted cloud media.
 *
 * Pass 3 uses [openVideoStream] for zero-disk 4 MiB encrypted video streaming and retains
 * [loadPreview] as a graceful fallback when a server rejects `Range` requests.
 */
interface MediaPreviewSource {
    fun loadPreview(file: VaultFile): Flow<PreviewLoadState>

    fun openVideoStream(file: VaultFile): CipherSiloResult<EncryptedVideoStreamSession> =
        CipherSiloResult.Failure(CipherSiloError.SyncError.SourceUnavailable("Streaming unavailable"))

    fun getCachedPreviewUri(fileId: String): String?

    fun clearPreview(fileId: String)

    fun retainOnlyPreviews(keepFileIds: Set<String>)

    fun clearAllPreviews()
}
