package com.calebms.ciphersilo.core.model

import java.io.InputStream
import java.io.OutputStream

/**
 * Wrapper around sensitive byte arrays that wipes memory on [close] and always redacts [toString].
 */
class SensitiveBytes(private val raw: ByteArray) : AutoCloseable {
    @Volatile
    private var cleared: Boolean = false

    val size: Int get() = raw.size

    fun copyBytes(): ByteArray {
        check(!cleared) { "SensitiveBytes has already been cleared" }
        return raw.copyOf()
    }

    fun isCleared(): Boolean = cleared

    override fun close() {
        raw.fill(0)
        cleared = true
    }

    override fun toString(): String = "SensitiveBytes(size=${raw.size}, redacted=true)"
}

/** 256-bit vault Master Key (MK). */
class MasterKey(val secret: SensitiveBytes) : AutoCloseable {
    init {
        require(secret.size == CryptoConstants.KEY_SIZE_BYTES) {
            "MasterKey must be exactly ${CryptoConstants.KEY_SIZE_BYTES} bytes"
        }
    }

    override fun close() = secret.close()
    override fun toString(): String = "MasterKey(<redacted>)"
}

/** 256-bit per-file Data Encryption Key (DEK). */
class FileDek(val secret: SensitiveBytes) : AutoCloseable {
    init {
        require(secret.size == CryptoConstants.KEY_SIZE_BYTES) {
            "FileDek must be exactly ${CryptoConstants.KEY_SIZE_BYTES} bytes"
        }
    }

    override fun close() = secret.close()
    override fun toString(): String = "FileDek(<redacted>)"
}

enum class PassphraseStrength {
    WEAK,
    FAIR,
    STRONG,
    VERY_STRONG
}

enum class ManifestRecordType(val wireByte: Byte) {
    SNAPSHOT(0x01),
    JOURNAL(0x02),
    DEVICE_PROFILE(0x03)
}

data class EncryptedStreamResult(
    val blobId: String,
    val plainSizeBytes: Long,
    val encryptedSizeBytes: Long,
    val chunkCount: Int,
    val blake3HashHex: String
)

data class VaultInitializationResult(
    val vaultJsonUtf8: String,
    val summary: VaultEnvelopeSummary,
    val masterKey: MasterKey,
    val recoveryMnemonicWords: List<String>
)

/**
 * Streaming cryptographic engine contract implemented in `:core:crypto` (Libsodium + BLAKE3).
 *
 * Implementations MUST strictly conform to `docs/CRYPTO.md` and never buffer whole media files in memory.
 */
interface CryptoEngine {
    fun generateMasterKey(): MasterKey

    fun generateFileDek(): FileDek

    fun generateBlobId(): String

    fun generateRecoveryMnemonic(): List<String>

    fun validateRecoveryMnemonic(words: List<String>): Boolean

    fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength

    fun createVaultEnvelope(
        vaultId: String,
        passphrase: CharArray,
        createdAtEpochMs: Long
    ): CipherSiloResult<VaultInitializationResult>

    fun parseVaultSummary(vaultJsonUtf8: String): CipherSiloResult<VaultEnvelopeSummary>

    fun unlockWithPassphrase(
        vaultJsonUtf8: String,
        passphrase: CharArray
    ): CipherSiloResult<MasterKey>

    fun unlockWithRecoveryKey(
        vaultJsonUtf8: String,
        mnemonicWords: List<String>
    ): CipherSiloResult<MasterKey>

    /** Re-wraps the existing MK under a new passphrase + salt without touching any blobs. */
    fun rotatePassphrase(
        existingVaultJsonUtf8: String,
        masterKey: MasterKey,
        newPassphrase: CharArray
    ): CipherSiloResult<String>

    fun wrapFileDek(
        masterKey: MasterKey,
        fileId: String,
        blobId: String,
        fileDek: FileDek
    ): CipherSiloResult<String>

    fun unwrapFileDek(
        masterKey: MasterKey,
        fileId: String,
        blobId: String,
        encryptedDekBase64: String
    ): CipherSiloResult<FileDek>

    /**
     * Streams plaintext from [plaintextInput], computes BLAKE3 in the same pass, and emits
     * `CSL1` header + 4 MiB XChaCha20-Poly1305 chunks to [ciphertextOutput].
     */
    fun encryptBlobStream(
        blobId: String,
        fileDek: FileDek,
        plaintextInput: InputStream,
        ciphertextOutput: OutputStream
    ): CipherSiloResult<EncryptedStreamResult>

    /** Decrypts and authenticates a full `CSL1` stream, verifying truncation & trailing-byte rules. */
    fun decryptBlobStream(
        expectedBlobId: String,
        fileDek: FileDek,
        ciphertextInput: InputStream,
        plaintextOutput: OutputStream
    ): CipherSiloResult<Long>

    /** Decrypts a single 0-based encrypted chunk fetched via HTTP `Range`. */
    fun decryptBlobChunk(
        headerBytes: ByteArray,
        expectedBlobId: String,
        fileDek: FileDek,
        chunkIndex: Long,
        isFinalChunk: Boolean,
        encryptedChunkBytes: ByteArray
    ): CipherSiloResult<ByteArray>

    /** Encrypts a snapshot, journal batch, or device profile under `CSM1` framing bound to [objectKey]. */
    fun encryptManifestRecord(
        masterKey: MasterKey,
        recordType: ManifestRecordType,
        objectKey: String,
        payloadJsonUtf8: String,
        compressGzip: Boolean = true
    ): CipherSiloResult<ByteArray>

    /** Decrypts and authenticates a `CSM1` envelope bound to [objectKey]. */
    fun decryptManifestRecord(
        masterKey: MasterKey,
        expectedRecordType: ManifestRecordType,
        objectKey: String,
        envelopeBytes: ByteArray
    ): CipherSiloResult<String>

    /** Derives the dedicated 256-bit thumbnail key from [fileDek] via HKDF-SHA256. */
    fun deriveThumbnailKey(fileDek: FileDek): SensitiveBytes

    /** Encrypts a WebP thumbnail under `CST1` framing bound to [blobId]. */
    fun encryptThumbnail(
        blobId: String,
        fileDek: FileDek,
        webpPlaintext: ByteArray
    ): CipherSiloResult<ByteArray>

    /** Decrypts and authenticates a `CST1` thumbnail bound to [expectedBlobId]. */
    fun decryptThumbnail(
        expectedBlobId: String,
        fileDek: FileDek,
        encryptedThumbBytes: ByteArray
    ): CipherSiloResult<ByteArray>
}
