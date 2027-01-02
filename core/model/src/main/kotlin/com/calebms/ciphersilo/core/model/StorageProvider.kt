package com.calebms.ciphersilo.core.model

import java.io.InputStream

data class ObjectMetadata(
    val key: String,
    val contentLength: Long,
    val etag: String? = null,
    val lastModifiedEpochMs: Long? = null
)

data class ObjectListPage(
    val objects: List<ObjectMetadata>,
    val nextContinuationToken: String?,
    val isTruncated: Boolean
)

data class CompletedPart(
    val partNumber: Int,
    val etag: String
)

data class ByteRange(
    val startInclusive: Long,
    val endInclusive: Long
) {
    init {
        require(startInclusive >= 0L) { "startInclusive must be >= 0" }
        require(endInclusive >= startInclusive) { "endInclusive must be >= startInclusive" }
    }

    val length: Long get() = endInclusive - startInclusive + 1L

    fun toHeaderValue(): String = "bytes=$startInclusive-$endInclusive"
}

/**
 * S3-compatible object storage contract implemented in `:core:storage`.
 *
 * Hard protocol invariants (see `docs/BLUEPRINT.md` Section 6.1 & `docs/AGENT_PLAYBOOK.md`):
 * - NEVER send `If-Match` or `If-None-Match` headers on default writes (breaks Backblaze B2).
 * - Leave the `Range` header **unsigned** in SigV4.
 * - Send `Accept-Encoding: identity` on ranged GET requests.
 * - Send Base64 `Content-MD5` on batch `deleteObjects` XML calls, with fallback to individual deletes.
 */
interface StorageProvider {
    /**
     * Whether this backend supports S3-style multipart uploads. Non-S3 adapters such as WebDAV
     * return `false` so callers stream objects directly through [putObject].
     */
    val supportsMultipartUploads: Boolean get() = true

    suspend fun probeBucket(): CipherSiloResult<ConnectionProbeResult>

    suspend fun headObject(key: String): CipherSiloResult<ObjectMetadata?>

    suspend fun listObjects(
        prefix: String = "",
        maxKeys: Int = 1000,
        continuationToken: String? = null
    ): CipherSiloResult<ObjectListPage>

    suspend fun getObject(key: String): CipherSiloResult<InputStream>

    suspend fun getObjectRange(key: String, range: ByteRange): CipherSiloResult<InputStream>

    suspend fun putObject(
        key: String,
        contentLength: Long,
        contentType: String = "application/octet-stream",
        bodyProvider: () -> InputStream
    ): CipherSiloResult<ObjectMetadata>

    suspend fun initiateMultipartUpload(
        key: String,
        contentType: String = "application/octet-stream"
    ): CipherSiloResult<String>

    suspend fun uploadPart(
        key: String,
        uploadId: String,
        partNumber: Int,
        contentLength: Long,
        bodyProvider: () -> InputStream
    ): CipherSiloResult<CompletedPart>

    suspend fun completeMultipartUpload(
        key: String,
        uploadId: String,
        parts: List<CompletedPart>
    ): CipherSiloResult<ObjectMetadata>

    suspend fun abortMultipartUpload(key: String, uploadId: String): CipherSiloResult<Unit>

    suspend fun deleteObject(key: String): CipherSiloResult<Unit>

    /** Batch delete with `Content-MD5`, automatically falling back to individual deletes if unsupported. */
    suspend fun deleteObjects(keys: List<String>): CipherSiloResult<List<String>>
}
