package com.calebms.ciphersilo.core.model

/**
 * Frozen cryptographic and binary-framing constants matching `docs/CRYPTO.md` (v1).
 *
 * Modifying any constant here breaks cross-platform vault compatibility with Desktop v2.
 */
object CryptoConstants {
    const val VAULT_FORMAT_VERSION: Int = 1
    const val VAULT_FORMAT_VERSION_BYTE: Byte = 0x01
    const val CIPHER_SUITE_ID: String = "xchacha20poly1305-argon2id-blake3-v1"
    const val CIPHER_SUITE_BYTE: Byte = 0x01

    /** ASCII "CSL1" magic bytes for encrypted media/file blobs. */
    val BLOB_MAGIC: ByteArray = byteArrayOf(0x43, 0x53, 0x4C, 0x31)

    /** ASCII "CSM1" magic bytes for encrypted manifest/journal/device envelopes. */
    val MANIFEST_MAGIC: ByteArray = byteArrayOf(0x43, 0x53, 0x4D, 0x31)

    /** ASCII "CST1" magic bytes for encrypted cloud WebP thumbnails. */
    val THUMB_MAGIC: ByteArray = byteArrayOf(0x43, 0x53, 0x54, 0x31)

    const val KEY_SIZE_BYTES: Int = 32
    const val NONCE_SIZE_BYTES: Int = 24
    const val POLY1305_TAG_SIZE_BYTES: Int = 16
    const val BLOB_ID_SIZE_BYTES: Int = 16
    const val BLOB_ID_HEX_LENGTH: Int = 32

    const val BLOB_HEADER_SIZE_BYTES: Int = 32
    const val MANIFEST_HEADER_SIZE_BYTES: Int = 31
    const val THUMB_HEADER_SIZE_BYTES: Int = 30
    const val THUMB_HKDF_INFO: String = "ciphersilo-thumb-v1"

    /** 4 MiB plaintext chunk size (`0x00400000`). */
    const val PLAINTEXT_CHUNK_SIZE_BYTES: Int = 4 * 1024 * 1024

    /** 4 MiB + 16-byte Poly1305 tag per non-final chunk. */
    const val ENCRYPTED_CHUNK_STRIDE_BYTES: Int = PLAINTEXT_CHUNK_SIZE_BYTES + POLY1305_TAG_SIZE_BYTES

    /** Header (32 B) + 2 full encrypted chunks (2 * 4,194,320 B) = 8,388,672 B (~8 MiB). */
    const val SINGLE_PUT_MAX_ENCRYPTED_BYTES: Long =
        BLOB_HEADER_SIZE_BYTES.toLong() + 2L * ENCRYPTED_CHUNK_STRIDE_BYTES.toLong()

    /** S3, Cloudflare R2, and Backblaze B2 minimum non-final multipart upload part size (5 MiB). */
    const val S3_MULTIPART_MIN_PART_BYTES: Long = 5L * 1024L * 1024L

    /** Default number of encrypted chunks buffered per multipart part (~8 MiB >= 5 MiB). */
    const val MULTIPART_CHUNKS_PER_PART: Int = 2

    const val ARGON2_ALGORITHM: String = "argon2id13"
    const val ARGON2_OPS_LIMIT: Long = 3L
    const val ARGON2_MEM_LIMIT_BYTES: Long = 64L * 1024L * 1024L
    const val ARGON2_PARALLELISM: Int = 1
    const val ARGON2_SALT_SIZE_BYTES: Int = 16

    const val BIP39_WORD_COUNT: Int = 24
    const val RECOVERY_KDF_ID: String = "hkdf-sha256-bip39-entropy-v1"

    const val VAULT_METADATA_KEY: String = "vault.json"
    const val BLOBS_PREFIX: String = "blobs/"
    const val THUMBS_PREFIX: String = "thumbs/"
    const val SNAPSHOTS_PREFIX: String = "manifests/snapshots/"
    const val JOURNALS_PREFIX: String = "manifests/journals/"
    const val DEVICES_PREFIX: String = "devices/"

    private val HEX_ID_REGEX = Regex("^[0-9a-f]{32}$")

    /**
     * Computes the number of encrypted chunks emitted for a file of [plainSizeBytes].
     * A 0-byte file emits exactly 1 final chunk containing only the 16-byte Poly1305 tag.
     */
    fun computeChunkCount(plainSizeBytes: Long): Int {
        require(plainSizeBytes >= 0L) { "plainSizeBytes must be >= 0" }
        if (plainSizeBytes == 0L) return 1
        val full = plainSizeBytes / PLAINTEXT_CHUNK_SIZE_BYTES
        val rem = plainSizeBytes % PLAINTEXT_CHUNK_SIZE_BYTES
        val total = full + if (rem > 0L) 1L else 0L
        require(total <= Int.MAX_VALUE) { "File exceeds maximum supported chunk count" }
        return total.toInt()
    }

    /** Computes the exact on-wire encrypted size of a `CSL1` blob for [plainSizeBytes]. */
    fun computeEncryptedBlobSize(plainSizeBytes: Long): Long {
        val chunks = computeChunkCount(plainSizeBytes).toLong()
        return BLOB_HEADER_SIZE_BYTES.toLong() + plainSizeBytes + chunks * POLY1305_TAG_SIZE_BYTES.toLong()
    }

    /** Returns true if a blob of [encryptedSizeBytes] fits in a single S3 PUT call. */
    fun shouldUseSinglePut(encryptedSizeBytes: Long): Boolean {
        require(encryptedSizeBytes >= BLOB_HEADER_SIZE_BYTES + POLY1305_TAG_SIZE_BYTES) {
            "encryptedSizeBytes is smaller than minimum valid CSL1 blob"
        }
        return encryptedSizeBytes <= SINGLE_PUT_MAX_ENCRYPTED_BYTES
    }

    /**
     * Computes the inclusive HTTP byte range covering encrypted chunk [chunkIndex]
     * inside a `CSL1` blob of [totalEncryptedSize] bytes.
     */
    fun computeChunkByteRange(chunkIndex: Long, totalEncryptedSize: Long): ByteRange {
        require(chunkIndex >= 0L) { "chunkIndex must be >= 0" }
        val minValidSize = BLOB_HEADER_SIZE_BYTES.toLong() + POLY1305_TAG_SIZE_BYTES.toLong()
        require(totalEncryptedSize >= minValidSize) {
            "totalEncryptedSize must be >= $minValidSize bytes"
        }
        val start = BLOB_HEADER_SIZE_BYTES.toLong() + chunkIndex * ENCRYPTED_CHUNK_STRIDE_BYTES.toLong()
        require(start < totalEncryptedSize) {
            "chunkIndex $chunkIndex is out of bounds for totalEncryptedSize $totalEncryptedSize"
        }
        val rawEnd = start + ENCRYPTED_CHUNK_STRIDE_BYTES.toLong() - 1L
        val endInclusive = minOf(rawEnd, totalEncryptedSize - 1L)
        return ByteRange(startInclusive = start, endInclusive = endInclusive)
    }

    /** Builds the opaque object key `blobs/<shard>/<blobId>.enc` for a 32-char lowercase hex [blobId]. */
    fun blobObjectKey(blobId: String): String {
        require(HEX_ID_REGEX.matches(blobId)) {
            "blobId must be exactly 32 lowercase hex characters"
        }
        val shard = blobId.substring(0, 2)
        return "$BLOBS_PREFIX$shard/$blobId.enc"
    }

    /** Builds the opaque object key `thumbs/<shard>/<blobId>.enc` for a 32-char lowercase hex [blobId]. */
    fun thumbObjectKey(blobId: String): String {
        require(HEX_ID_REGEX.matches(blobId)) {
            "blobId must be exactly 32 lowercase hex characters"
        }
        val shard = blobId.substring(0, 2)
        return "$THUMBS_PREFIX$shard/$blobId.enc"
    }

    /** Builds the per-device append-only journal object key. */
    fun journalObjectKey(deviceId: String, sequenceNumber: Long): String {
        require(deviceId.isNotBlank() && !deviceId.contains('/')) { "Invalid deviceId" }
        require(sequenceNumber >= 0L) { "sequenceNumber must be >= 0" }
        val padded = sequenceNumber.toString().padStart(12, '0')
        return "$JOURNALS_PREFIX$deviceId/$padded.enc"
    }

    /** Builds the encrypted snapshot object key. */
    fun snapshotObjectKey(timestampEpochMs: Long, deviceId: String): String {
        require(deviceId.isNotBlank() && !deviceId.contains('/')) { "Invalid deviceId" }
        require(timestampEpochMs >= 0L) { "timestampEpochMs must be >= 0" }
        return "$SNAPSHOTS_PREFIX$timestampEpochMs-$deviceId.enc"
    }

    /** Builds the encrypted device profile object key. */
    fun deviceProfileObjectKey(deviceId: String): String {
        require(deviceId.isNotBlank() && !deviceId.contains('/')) { "Invalid deviceId" }
        return "$DEVICES_PREFIX$deviceId.enc"
    }

    fun passphraseWrapAssociatedData(vaultId: String): ByteArray =
        "ciphersilo:v1:mk-wrap:passphrase:$vaultId".encodeToByteArray()

    fun recoveryWrapAssociatedData(vaultId: String): ByteArray =
        "ciphersilo:v1:mk-wrap:recovery:$vaultId".encodeToByteArray()

    fun fileDekAssociatedData(fileId: String, blobId: String): ByteArray =
        "ciphersilo:v1:dek:$fileId:$blobId".encodeToByteArray()

    fun thumbAssociatedData(blobId: String): ByteArray =
        "ciphersilo:v1:thumb:$blobId".encodeToByteArray()
}
