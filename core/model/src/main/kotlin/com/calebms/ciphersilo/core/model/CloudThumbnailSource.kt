package com.calebms.ciphersilo.core.model

/**
 * Contract for lazy fetching and encrypted-at-rest local caching of `thumbs/<shard>/<blobId>.enc`.
 */
interface CloudThumbnailSource {
    suspend fun loadThumbnailBytes(file: VaultFile): ByteArray?

    fun clearCache()

    fun cacheSizeBytes(): Long
}
