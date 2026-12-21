package com.calebms.ciphersilo.core.model

import kotlinx.coroutines.flow.Flow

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

/**
 * Ephemeral preview seam for decrypted cloud media.
 *
 * Pass 2 backs this with app-private `cacheDir/media_preview` decryption; Pass 3 can swap in
 * streaming `EncryptedChunkDataSource` playback without rewriting UI screens.
 */
interface MediaPreviewSource {
    fun loadPreview(file: VaultFile): Flow<PreviewLoadState>

    fun getCachedPreviewUri(fileId: String): String?

    fun clearPreview(fileId: String)

    fun retainOnlyPreviews(keepFileIds: Set<String>)

    fun clearAllPreviews()
}
