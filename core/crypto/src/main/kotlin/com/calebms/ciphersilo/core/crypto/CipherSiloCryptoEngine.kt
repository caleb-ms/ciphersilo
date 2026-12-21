package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.EncryptedStreamResult
import com.calebms.ciphersilo.core.model.FileDek
import com.calebms.ciphersilo.core.model.ManifestRecordType
import com.calebms.ciphersilo.core.model.MasterKey
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.SensitiveBytes
import com.calebms.ciphersilo.core.model.VaultEnvelopeSummary
import com.calebms.ciphersilo.core.model.VaultInitializationResult
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.apache.commons.codec.digest.Blake3
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Frozen v1 implementation of [CryptoEngine] conforming strictly to `docs/CRYPTO.md`.
 *
 * Security invariants:
 * - Zero logging of passphrases, BIP39 words, keys, or decrypted content.
 * - Temporary secret byte arrays are wiped in `finally` blocks.
 * - Streaming blob encryption/decryption uses a single reusable chunk buffer + 1-byte lookahead
 *   (never loads whole media files into memory).
 */
class CipherSiloCryptoEngine(
    private val primitives: SodiumPrimitives
) : CryptoEngine {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = false
        encodeDefaults = true
    }

    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()

    override fun generateMasterKey(): MasterKey =
        MasterKey(SensitiveBytes(primitives.randomBytes(CryptoConstants.KEY_SIZE_BYTES)))

    override fun generateFileDek(): FileDek =
        FileDek(SensitiveBytes(primitives.randomBytes(CryptoConstants.KEY_SIZE_BYTES)))

    override fun generateBlobId(): String =
        primitives.randomBytes(CryptoConstants.BLOB_ID_SIZE_BYTES).toLowerHex()

    override fun generateRecoveryMnemonic(): List<String> {
        val entropy = primitives.randomBytes(ENTROPY_SIZE_BYTES)
        return try {
            Bip39Mnemonic.entropyToMnemonic(entropy)
        } finally {
            entropy.fill(0)
        }
    }

    override fun validateRecoveryMnemonic(words: List<String>): Boolean =
        Bip39Mnemonic.isValid(words)

    override fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength {
        if (passphrase.isEmpty()) return PassphraseStrength.WEAK
        val hasLower = passphrase.any { it.isLowerCase() }
        val hasUpper = passphrase.any { it.isUpperCase() }
        val hasDigit = passphrase.any { it.isDigit() }
        val hasSymbol = passphrase.any { !it.isLetterOrDigit() }
        val categories = listOf(hasLower, hasUpper, hasDigit, hasSymbol).count { it }
        val length = passphrase.size

        return when {
            length < 8 -> PassphraseStrength.WEAK
            length >= 16 && categories >= 3 -> PassphraseStrength.VERY_STRONG
            length >= 20 -> PassphraseStrength.VERY_STRONG
            length >= 12 && categories >= 2 -> PassphraseStrength.STRONG
            length >= 10 || categories >= 3 -> PassphraseStrength.FAIR
            else -> PassphraseStrength.WEAK
        }
    }

    override fun createVaultEnvelope(
        vaultId: String,
        passphrase: CharArray,
        createdAtEpochMs: Long
    ): CipherSiloResult<VaultInitializationResult> {
        if (vaultId.isBlank()) {
            return CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("vaultId must not be blank")
            )
        }
        val masterKey = generateMasterKey()
        val mkBytes = masterKey.secret.copyBytes()
        val passSalt = primitives.randomBytes(CryptoConstants.ARGON2_SALT_SIZE_BYTES)
        val passNonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        val recoverySalt = primitives.randomBytes(CryptoConstants.ARGON2_SALT_SIZE_BYTES)
        val recoveryNonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        val recoveryEntropy = primitives.randomBytes(ENTROPY_SIZE_BYTES)
        var passUtf8: ByteArray? = null
        var passKek: ByteArray? = null
        var recoveryKek: ByteArray? = null

        return try {
            val mnemonicWords = Bip39Mnemonic.entropyToMnemonic(recoveryEntropy)
            passUtf8 = normalizePassphraseToUtf8(passphrase)
            passKek = primitives.argon2idHash(
                passwordUtf8 = passUtf8,
                salt = passSalt,
                opsLimit = CryptoConstants.ARGON2_OPS_LIMIT,
                memLimitBytes = CryptoConstants.ARGON2_MEM_LIMIT_BYTES,
                outputLength = CryptoConstants.KEY_SIZE_BYTES
            )
            val passCipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = mkBytes,
                associatedData = CryptoConstants.passphraseWrapAssociatedData(vaultId),
                nonce = passNonce,
                key = passKek
            )

            recoveryKek = deriveRecoveryKek(recoveryEntropy, recoverySalt, vaultId)
            val recoveryCipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = mkBytes,
                associatedData = CryptoConstants.recoveryWrapAssociatedData(vaultId),
                nonce = recoveryNonce,
                key = recoveryKek
            )

            val dto = VaultEnvelopeDto(
                version = CryptoConstants.VAULT_FORMAT_VERSION,
                vaultId = vaultId,
                cipherSuite = CryptoConstants.CIPHER_SUITE_ID,
                chunkSizeBytes = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES,
                createdAtEpochMs = createdAtEpochMs,
                kdf = KdfParamsDto(
                    algorithm = CryptoConstants.ARGON2_ALGORITHM,
                    opsLimit = CryptoConstants.ARGON2_OPS_LIMIT,
                    memLimitBytes = CryptoConstants.ARGON2_MEM_LIMIT_BYTES,
                    parallelism = CryptoConstants.ARGON2_PARALLELISM,
                    saltBase64 = base64Encoder.encodeToString(passSalt)
                ),
                passphraseWrap = PassphraseWrapDto(
                    nonceBase64 = base64Encoder.encodeToString(passNonce),
                    ciphertextBase64 = base64Encoder.encodeToString(passCipher)
                ),
                recoveryWrap = RecoveryWrapDto(
                    kdf = CryptoConstants.RECOVERY_KDF_ID,
                    saltBase64 = base64Encoder.encodeToString(recoverySalt),
                    nonceBase64 = base64Encoder.encodeToString(recoveryNonce),
                    ciphertextBase64 = base64Encoder.encodeToString(recoveryCipher)
                )
            )

            CipherSiloResult.Success(
                VaultInitializationResult(
                    vaultJsonUtf8 = json.encodeToString(dto),
                    summary = dto.toSummary(),
                    masterKey = masterKey,
                    recoveryMnemonicWords = mnemonicWords
                )
            )
        } catch (t: Throwable) {
            masterKey.close()
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to initialize vault envelope", t)
            )
        } finally {
            mkBytes.fill(0)
            recoveryEntropy.fill(0)
            passUtf8?.fill(0)
            passKek?.fill(0)
            recoveryKek?.fill(0)
        }
    }

    override fun parseVaultSummary(vaultJsonUtf8: String): CipherSiloResult<VaultEnvelopeSummary> =
        parseAndValidateEnvelope(vaultJsonUtf8).let { result ->
            when (result) {
                is CipherSiloResult.Success -> CipherSiloResult.Success(result.value.toSummary())
                is CipherSiloResult.Failure -> result
            }
        }

    override fun unlockWithPassphrase(
        vaultJsonUtf8: String,
        passphrase: CharArray
    ): CipherSiloResult<MasterKey> {
        val dto = when (val parsed = parseAndValidateEnvelope(vaultJsonUtf8)) {
            is CipherSiloResult.Success -> parsed.value
            is CipherSiloResult.Failure -> return parsed
        }
        val salt = decodeBase64Exact(dto.kdf.saltBase64, CryptoConstants.ARGON2_SALT_SIZE_BYTES)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        val nonce = decodeBase64Exact(dto.passphraseWrap.nonceBase64, CryptoConstants.NONCE_SIZE_BYTES)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        val ciphertext = decodeBase64Exact(
            dto.passphraseWrap.ciphertextBase64,
            CryptoConstants.KEY_SIZE_BYTES + CryptoConstants.POLY1305_TAG_SIZE_BYTES
        ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)

        var passUtf8: ByteArray? = null
        var kek: ByteArray? = null
        return try {
            passUtf8 = normalizePassphraseToUtf8(passphrase)
            kek = primitives.argon2idHash(
                passwordUtf8 = passUtf8,
                salt = salt,
                opsLimit = dto.kdf.opsLimit,
                memLimitBytes = dto.kdf.memLimitBytes,
                outputLength = CryptoConstants.KEY_SIZE_BYTES
            )
            val mk = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = ciphertext,
                associatedData = CryptoConstants.passphraseWrapAssociatedData(dto.vaultId),
                nonce = nonce,
                key = kek
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.WrongPassphraseOrKey)

            CipherSiloResult.Success(MasterKey(SensitiveBytes(mk)))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to unlock vault", t)
            )
        } finally {
            passUtf8?.fill(0)
            kek?.fill(0)
        }
    }

    override fun unlockWithRecoveryKey(
        vaultJsonUtf8: String,
        mnemonicWords: List<String>
    ): CipherSiloResult<MasterKey> {
        val entropy = Bip39Mnemonic.mnemonicToEntropy(mnemonicWords)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.InvalidMnemonic)
        var recoveryKek: ByteArray? = null

        return try {
            val dto = when (val parsed = parseAndValidateEnvelope(vaultJsonUtf8)) {
                is CipherSiloResult.Success -> parsed.value
                is CipherSiloResult.Failure -> return parsed
            }
            if (dto.recoveryWrap.kdf != CryptoConstants.RECOVERY_KDF_ID) {
                return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
            }
            val salt = decodeBase64Exact(dto.recoveryWrap.saltBase64, CryptoConstants.ARGON2_SALT_SIZE_BYTES)
                ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
            val nonce = decodeBase64Exact(dto.recoveryWrap.nonceBase64, CryptoConstants.NONCE_SIZE_BYTES)
                ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
            val ciphertext = decodeBase64Exact(
                dto.recoveryWrap.ciphertextBase64,
                CryptoConstants.KEY_SIZE_BYTES + CryptoConstants.POLY1305_TAG_SIZE_BYTES
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)

            recoveryKek = deriveRecoveryKek(entropy, salt, dto.vaultId)
            val mk = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = ciphertext,
                associatedData = CryptoConstants.recoveryWrapAssociatedData(dto.vaultId),
                nonce = nonce,
                key = recoveryKek
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.WrongPassphraseOrKey)

            CipherSiloResult.Success(MasterKey(SensitiveBytes(mk)))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to recover vault", t)
            )
        } finally {
            entropy.fill(0)
            recoveryKek?.fill(0)
        }
    }

    override fun rotatePassphrase(
        existingVaultJsonUtf8: String,
        masterKey: MasterKey,
        newPassphrase: CharArray
    ): CipherSiloResult<String> {
        val dto = when (val parsed = parseAndValidateEnvelope(existingVaultJsonUtf8)) {
            is CipherSiloResult.Success -> parsed.value
            is CipherSiloResult.Failure -> return parsed
        }
        val mkBytes = masterKey.secret.copyBytes()
        val newSalt = primitives.randomBytes(CryptoConstants.ARGON2_SALT_SIZE_BYTES)
        val newNonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        var passUtf8: ByteArray? = null
        var newKek: ByteArray? = null

        return try {
            passUtf8 = normalizePassphraseToUtf8(newPassphrase)
            newKek = primitives.argon2idHash(
                passwordUtf8 = passUtf8,
                salt = newSalt,
                opsLimit = CryptoConstants.ARGON2_OPS_LIMIT,
                memLimitBytes = CryptoConstants.ARGON2_MEM_LIMIT_BYTES,
                outputLength = CryptoConstants.KEY_SIZE_BYTES
            )
            val newCipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = mkBytes,
                associatedData = CryptoConstants.passphraseWrapAssociatedData(dto.vaultId),
                nonce = newNonce,
                key = newKek
            )
            val rotated = dto.copy(
                kdf = KdfParamsDto(
                    algorithm = CryptoConstants.ARGON2_ALGORITHM,
                    opsLimit = CryptoConstants.ARGON2_OPS_LIMIT,
                    memLimitBytes = CryptoConstants.ARGON2_MEM_LIMIT_BYTES,
                    parallelism = CryptoConstants.ARGON2_PARALLELISM,
                    saltBase64 = base64Encoder.encodeToString(newSalt)
                ),
                passphraseWrap = PassphraseWrapDto(
                    nonceBase64 = base64Encoder.encodeToString(newNonce),
                    ciphertextBase64 = base64Encoder.encodeToString(newCipher)
                )
            )
            CipherSiloResult.Success(json.encodeToString(rotated))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to rotate passphrase", t)
            )
        } finally {
            mkBytes.fill(0)
            passUtf8?.fill(0)
            newKek?.fill(0)
        }
    }

    override fun wrapFileDek(
        masterKey: MasterKey,
        fileId: String,
        blobId: String,
        fileDek: FileDek
    ): CipherSiloResult<String> {
        val mkBytes = masterKey.secret.copyBytes()
        val dekBytes = fileDek.secret.copyBytes()
        val nonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        return try {
            val cipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = dekBytes,
                associatedData = CryptoConstants.fileDekAssociatedData(fileId, blobId),
                nonce = nonce,
                key = mkBytes
            )
            val packed = ByteArray(nonce.size + cipher.size)
            System.arraycopy(nonce, 0, packed, 0, nonce.size)
            System.arraycopy(cipher, 0, packed, nonce.size, cipher.size)
            CipherSiloResult.Success(base64Encoder.encodeToString(packed))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to wrap file DEK", t)
            )
        } finally {
            mkBytes.fill(0)
            dekBytes.fill(0)
        }
    }

    override fun unwrapFileDek(
        masterKey: MasterKey,
        fileId: String,
        blobId: String,
        encryptedDekBase64: String
    ): CipherSiloResult<FileDek> {
        val packed = decodeBase64Exact(encryptedDekBase64, WRAPPED_DEK_BYTES)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        val nonce = packed.copyOfRange(0, CryptoConstants.NONCE_SIZE_BYTES)
        val cipher = packed.copyOfRange(CryptoConstants.NONCE_SIZE_BYTES, packed.size)
        val mkBytes = masterKey.secret.copyBytes()
        return try {
            val dek = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = cipher,
                associatedData = CryptoConstants.fileDekAssociatedData(fileId, blobId),
                nonce = nonce,
                key = mkBytes
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)
            CipherSiloResult.Success(FileDek(SensitiveBytes(dek)))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to unwrap file DEK", t)
            )
        } finally {
            mkBytes.fill(0)
        }
    }

    override fun encryptBlobStream(
        blobId: String,
        fileDek: FileDek,
        plaintextInput: InputStream,
        ciphertextOutput: OutputStream
    ): CipherSiloResult<EncryptedStreamResult> {
        val blobIdRaw = parseBlobIdHex(blobId)
            ?: return CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("blobId must be 32 lowercase hex chars")
            )
        val dekBytes = fileDek.secret.copyBytes()
        val header = buildBlobHeader(blobIdRaw)
        val buffer = ByteArray(CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES)
        val hasher = Blake3.initHash()

        return try {
            ciphertextOutput.write(header)
            var totalPlainBytes = 0L
            var totalEncryptedBytes = header.size.toLong()
            var chunkIndex = 0L
            var pendingByte: Int = plaintextInput.read()

            if (pendingByte == -1) {
                // Zero-byte file: emit exactly 1 chunk at chunkIndex = 0 with isFinal = 0x01.
                val nonce = buildChunkNonce(blobIdRaw, 0L)
                val ad = buildChunkAssociatedData(header, 0L, isFinal = true)
                val encrypted = primitives.xChaCha20Poly1305Encrypt(
                    plaintext = ByteArray(0),
                    associatedData = ad,
                    nonce = nonce,
                    key = dekBytes
                )
                ciphertextOutput.write(encrypted)
                totalEncryptedBytes += encrypted.size.toLong()
                chunkIndex = 1L
            } else {
                while (pendingByte != -1) {
                    buffer[0] = pendingByte.toByte()
                    val filled = 1 + readFully(plaintextInput, buffer, 1, buffer.size - 1)
                    val isFinal: Boolean
                    if (filled < buffer.size) {
                        isFinal = true
                        pendingByte = -1
                    } else {
                        pendingByte = plaintextInput.read()
                        isFinal = (pendingByte == -1)
                    }

                    val chunkPlain = if (filled == buffer.size) buffer else buffer.copyOf(filled)
                    hasher.update(chunkPlain)
                    totalPlainBytes += filled.toLong()

                    val nonce = buildChunkNonce(blobIdRaw, chunkIndex)
                    val ad = buildChunkAssociatedData(header, chunkIndex, isFinal)
                    val encrypted = primitives.xChaCha20Poly1305Encrypt(
                        plaintext = chunkPlain,
                        associatedData = ad,
                        nonce = nonce,
                        key = dekBytes
                    )
                    if (chunkPlain !== buffer) {
                        chunkPlain.fill(0)
                    }

                    ciphertextOutput.write(encrypted)
                    totalEncryptedBytes += encrypted.size.toLong()
                    chunkIndex++
                }
            }

            ciphertextOutput.flush()
            val hashBytes = ByteArray(32)
            hasher.doFinalize(hashBytes)

            CipherSiloResult.Success(
                EncryptedStreamResult(
                    blobId = blobId,
                    plainSizeBytes = totalPlainBytes,
                    encryptedSizeBytes = totalEncryptedBytes,
                    chunkCount = chunkIndex.toInt(),
                    blake3HashHex = hashBytes.toLowerHex()
                )
            )
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to encrypt blob stream", t)
            )
        } finally {
            dekBytes.fill(0)
            buffer.fill(0)
        }
    }

    override fun decryptBlobStream(
        expectedBlobId: String,
        fileDek: FileDek,
        ciphertextInput: InputStream,
        plaintextOutput: OutputStream
    ): CipherSiloResult<Long> {
        val expectedBlobIdRaw = parseBlobIdHex(expectedBlobId)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        val dekBytes = fileDek.secret.copyBytes()
        val header = ByteArray(CryptoConstants.BLOB_HEADER_SIZE_BYTES)
        val buffer = ByteArray(CryptoConstants.ENCRYPTED_CHUNK_STRIDE_BYTES)

        return try {
            val headerRead = readFully(ciphertextInput, header, 0, header.size)
            if (headerRead < header.size) {
                return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
            }
            if (!validateBlobHeader(header, expectedBlobIdRaw)) {
                return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
            }

            var pendingByte = ciphertextInput.read()
            if (pendingByte == -1) {
                return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
            }

            var chunkIndex = 0L
            var totalPlainBytes = 0L
            while (pendingByte != -1) {
                buffer[0] = pendingByte.toByte()
                val filled = 1 + readFully(ciphertextInput, buffer, 1, buffer.size - 1)
                if (filled < CryptoConstants.POLY1305_TAG_SIZE_BYTES) {
                    return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
                }

                val isFinal: Boolean
                if (filled < buffer.size) {
                    // Must be EOF — otherwise stream had trailing bytes or malformed short mid-chunk.
                    if (ciphertextInput.read() != -1) {
                        return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)
                    }
                    isFinal = true
                    pendingByte = -1
                } else {
                    pendingByte = ciphertextInput.read()
                    isFinal = (pendingByte == -1)
                }

                val cipherChunk = if (filled == buffer.size) buffer else buffer.copyOf(filled)
                val nonce = buildChunkNonce(expectedBlobIdRaw, chunkIndex)
                val ad = buildChunkAssociatedData(header, chunkIndex, isFinal)
                val plain = primitives.xChaCha20Poly1305Decrypt(
                    ciphertextAndTag = cipherChunk,
                    associatedData = ad,
                    nonce = nonce,
                    key = dekBytes
                ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)

                if (plain.isNotEmpty()) {
                    plaintextOutput.write(plain)
                    totalPlainBytes += plain.size.toLong()
                    plain.fill(0)
                }
                chunkIndex++
            }

            plaintextOutput.flush()
            CipherSiloResult.Success(totalPlainBytes)
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to decrypt blob stream", t)
            )
        } finally {
            dekBytes.fill(0)
            buffer.fill(0)
        }
    }

    override fun decryptBlobChunk(
        headerBytes: ByteArray,
        expectedBlobId: String,
        fileDek: FileDek,
        chunkIndex: Long,
        isFinalChunk: Boolean,
        encryptedChunkBytes: ByteArray
    ): CipherSiloResult<ByteArray> {
        if (chunkIndex < 0L) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        val expectedBlobIdRaw = parseBlobIdHex(expectedBlobId)
            ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        if (!validateBlobHeader(headerBytes, expectedBlobIdRaw)) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (encryptedChunkBytes.size < CryptoConstants.POLY1305_TAG_SIZE_BYTES) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
        }

        val dekBytes = fileDek.secret.copyBytes()
        return try {
            val nonce = buildChunkNonce(expectedBlobIdRaw, chunkIndex)
            val ad = buildChunkAssociatedData(headerBytes, chunkIndex, isFinalChunk)
            val plain = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = encryptedChunkBytes,
                associatedData = ad,
                nonce = nonce,
                key = dekBytes
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)
            CipherSiloResult.Success(plain)
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to decrypt blob chunk", t)
            )
        } finally {
            dekBytes.fill(0)
        }
    }

    override fun encryptManifestRecord(
        masterKey: MasterKey,
        recordType: ManifestRecordType,
        objectKey: String,
        payloadJsonUtf8: String,
        compressGzip: Boolean
    ): CipherSiloResult<ByteArray> {
        val mkBytes = masterKey.secret.copyBytes()
        val nonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        val rawUtf8 = payloadJsonUtf8.toByteArray(StandardCharsets.UTF_8)
        var payload: ByteArray? = null

        return try {
            payload = if (compressGzip) gzipCompress(rawUtf8) else rawUtf8
            val compressionByte: Byte = if (compressGzip) COMPRESSION_GZIP else COMPRESSION_NONE
            val header = ByteArray(CryptoConstants.MANIFEST_HEADER_SIZE_BYTES)
            System.arraycopy(CryptoConstants.MANIFEST_MAGIC, 0, header, 0, 4)
            header[4] = CryptoConstants.VAULT_FORMAT_VERSION_BYTE
            header[5] = recordType.wireByte
            header[6] = compressionByte
            System.arraycopy(nonce, 0, header, 7, CryptoConstants.NONCE_SIZE_BYTES)

            val ad = buildManifestAssociatedData(header, objectKey)
            val cipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = payload,
                associatedData = ad,
                nonce = nonce,
                key = mkBytes
            )
            val out = ByteArray(header.size + cipher.size)
            System.arraycopy(header, 0, out, 0, header.size)
            System.arraycopy(cipher, 0, out, header.size, cipher.size)
            CipherSiloResult.Success(out)
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to encrypt manifest record", t)
            )
        } finally {
            mkBytes.fill(0)
            rawUtf8.fill(0)
            payload?.fill(0)
        }
    }

    override fun decryptManifestRecord(
        masterKey: MasterKey,
        expectedRecordType: ManifestRecordType,
        objectKey: String,
        envelopeBytes: ByteArray
    ): CipherSiloResult<String> {
        if (envelopeBytes.size < CryptoConstants.MANIFEST_HEADER_SIZE_BYTES + CryptoConstants.POLY1305_TAG_SIZE_BYTES) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
        }
        val header = envelopeBytes.copyOfRange(0, CryptoConstants.MANIFEST_HEADER_SIZE_BYTES)
        if (!header.copyOfRange(0, 4).contentEquals(CryptoConstants.MANIFEST_MAGIC)) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (header[4] != CryptoConstants.VAULT_FORMAT_VERSION_BYTE) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (header[5] != expectedRecordType.wireByte) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        val compressionByte = header[6]
        if (compressionByte != COMPRESSION_NONE && compressionByte != COMPRESSION_GZIP) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }

        val nonce = header.copyOfRange(7, CryptoConstants.MANIFEST_HEADER_SIZE_BYTES)
        val cipher = envelopeBytes.copyOfRange(CryptoConstants.MANIFEST_HEADER_SIZE_BYTES, envelopeBytes.size)
        val mkBytes = masterKey.secret.copyBytes()
        var decrypted: ByteArray? = null
        var decompressed: ByteArray? = null

        return try {
            val ad = buildManifestAssociatedData(header, objectKey)
            decrypted = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = cipher,
                associatedData = ad,
                nonce = nonce,
                key = mkBytes
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)

            // Authenticate BEFORE gunzipping.
            val plainBytes = if (compressionByte == COMPRESSION_GZIP) {
                decompressed = gzipDecompress(decrypted)
                decompressed
            } else {
                decrypted
            }
            CipherSiloResult.Success(String(plainBytes, StandardCharsets.UTF_8))
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to decrypt manifest record", t)
            )
        } finally {
            mkBytes.fill(0)
            decrypted?.fill(0)
            decompressed?.fill(0)
        }
    }

    override fun deriveThumbnailKey(fileDek: FileDek): SensitiveBytes {
        val dekBytes = fileDek.secret.copyBytes()
        return try {
            val derived = HkdfSha256.deriveKey(
                ikm = dekBytes,
                salt = ByteArray(0),
                info = CryptoConstants.THUMB_HKDF_INFO.toByteArray(StandardCharsets.UTF_8),
                outputLength = CryptoConstants.KEY_SIZE_BYTES
            )
            SensitiveBytes(derived)
        } finally {
            dekBytes.fill(0)
        }
    }

    override fun encryptThumbnail(
        blobId: String,
        fileDek: FileDek,
        webpPlaintext: ByteArray
    ): CipherSiloResult<ByteArray> {
        if (parseBlobIdHex(blobId) == null) {
            return CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("blobId must be 32 lowercase hex chars")
            )
        }
        val thumbKey = deriveThumbnailKey(fileDek)
        val thumbKeyBytes = thumbKey.copyBytes()
        val nonce = primitives.randomBytes(CryptoConstants.NONCE_SIZE_BYTES)
        return try {
            val header = ByteArray(CryptoConstants.THUMB_HEADER_SIZE_BYTES)
            System.arraycopy(CryptoConstants.THUMB_MAGIC, 0, header, 0, 4)
            header[4] = CryptoConstants.VAULT_FORMAT_VERSION_BYTE
            header[5] = CryptoConstants.CIPHER_SUITE_BYTE
            System.arraycopy(nonce, 0, header, 6, CryptoConstants.NONCE_SIZE_BYTES)

            val cipher = primitives.xChaCha20Poly1305Encrypt(
                plaintext = webpPlaintext,
                associatedData = CryptoConstants.thumbAssociatedData(blobId),
                nonce = nonce,
                key = thumbKeyBytes
            )
            val out = ByteArray(header.size + cipher.size)
            System.arraycopy(header, 0, out, 0, header.size)
            System.arraycopy(cipher, 0, out, header.size, cipher.size)
            CipherSiloResult.Success(out)
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to encrypt thumbnail", t)
            )
        } finally {
            thumbKeyBytes.fill(0)
            thumbKey.close()
        }
    }

    override fun decryptThumbnail(
        expectedBlobId: String,
        fileDek: FileDek,
        encryptedThumbBytes: ByteArray
    ): CipherSiloResult<ByteArray> {
        if (parseBlobIdHex(expectedBlobId) == null) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        val minSize = CryptoConstants.THUMB_HEADER_SIZE_BYTES + CryptoConstants.POLY1305_TAG_SIZE_BYTES
        if (encryptedThumbBytes.size < minSize) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.UnexpectedTruncation)
        }
        val header = encryptedThumbBytes.copyOfRange(0, CryptoConstants.THUMB_HEADER_SIZE_BYTES)
        if (!header.copyOfRange(0, 4).contentEquals(CryptoConstants.THUMB_MAGIC)) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (header[4] != CryptoConstants.VAULT_FORMAT_VERSION_BYTE ||
            header[5] != CryptoConstants.CIPHER_SUITE_BYTE
        ) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        val nonce = header.copyOfRange(6, CryptoConstants.THUMB_HEADER_SIZE_BYTES)
        val cipher = encryptedThumbBytes.copyOfRange(
            CryptoConstants.THUMB_HEADER_SIZE_BYTES,
            encryptedThumbBytes.size
        )
        val thumbKey = deriveThumbnailKey(fileDek)
        val thumbKeyBytes = thumbKey.copyBytes()
        return try {
            val plain = primitives.xChaCha20Poly1305Decrypt(
                ciphertextAndTag = cipher,
                associatedData = CryptoConstants.thumbAssociatedData(expectedBlobId),
                nonce = nonce,
                key = thumbKeyBytes
            ) ?: return CipherSiloResult.Failure(CipherSiloError.CryptoError.AuthenticationFailed)
            CipherSiloResult.Success(plain)
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.CryptoError.InternalFailure("Failed to decrypt thumbnail", t)
            )
        } finally {
            thumbKeyBytes.fill(0)
            thumbKey.close()
        }
    }

    private fun parseAndValidateEnvelope(vaultJsonUtf8: String): CipherSiloResult<VaultEnvelopeDto> {
        val dto = try {
            json.decodeFromString<VaultEnvelopeDto>(vaultJsonUtf8)
        } catch (_: SerializationException) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        } catch (_: IllegalArgumentException) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }

        if (dto.version != CryptoConstants.VAULT_FORMAT_VERSION) {
            return CipherSiloResult.Failure(CipherSiloError.VaultError.UnsupportedVersion(dto.version))
        }
        if (dto.cipherSuite != CryptoConstants.CIPHER_SUITE_ID) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (dto.chunkSizeBytes != CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        if (dto.kdf.algorithm != CryptoConstants.ARGON2_ALGORITHM || dto.kdf.parallelism != CryptoConstants.ARGON2_PARALLELISM) {
            return CipherSiloResult.Failure(CipherSiloError.CryptoError.MalformedHeader)
        }
        return CipherSiloResult.Success(dto)
    }

    private fun VaultEnvelopeDto.toSummary(): VaultEnvelopeSummary = VaultEnvelopeSummary(
        version = version,
        vaultId = vaultId,
        cipherSuite = cipherSuite,
        chunkSizeBytes = chunkSizeBytes,
        createdAtEpochMs = createdAtEpochMs,
        kdfAlgorithm = kdf.algorithm,
        argon2OpsLimit = kdf.opsLimit,
        argon2MemLimitBytes = kdf.memLimitBytes,
        argon2Parallelism = kdf.parallelism
    )

    private fun normalizePassphraseToUtf8(passphrase: CharArray): ByteArray {
        val normalized = Normalizer.normalize(CharBuffer.wrap(passphrase), Normalizer.Form.NFC)
        val byteBuffer = StandardCharsets.UTF_8.encode(normalized)
        val bytes = ByteArray(byteBuffer.remaining())
        byteBuffer.get(bytes)
        if (byteBuffer.hasArray()) {
            byteBuffer.array().fill(0)
        }
        return bytes
    }

    private fun deriveRecoveryKek(entropy: ByteArray, salt: ByteArray, vaultId: String): ByteArray {
        val info = "ciphersilo:v1:recovery-kek:$vaultId".toByteArray(StandardCharsets.UTF_8)
        return HkdfSha256.deriveKey(
            ikm = entropy,
            salt = salt,
            info = info,
            outputLength = CryptoConstants.KEY_SIZE_BYTES
        )
    }

    private fun decodeBase64Exact(value: String, expectedLength: Int): ByteArray? = try {
        val decoded = base64Decoder.decode(value)
        if (decoded.size == expectedLength) decoded else null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun buildBlobHeader(blobIdRaw: ByteArray): ByteArray {
        val header = ByteArray(CryptoConstants.BLOB_HEADER_SIZE_BYTES)
        System.arraycopy(CryptoConstants.BLOB_MAGIC, 0, header, 0, 4)
        header[4] = CryptoConstants.VAULT_FORMAT_VERSION_BYTE
        header[5] = CryptoConstants.CIPHER_SUITE_BYTE
        ByteBuffer.wrap(header, 6, 4).putInt(CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES)
        System.arraycopy(blobIdRaw, 0, header, 10, CryptoConstants.BLOB_ID_SIZE_BYTES)
        // Bytes 26..31 reserved flags remain 0x00.
        return header
    }

    private fun validateBlobHeader(header: ByteArray, expectedBlobIdRaw: ByteArray): Boolean {
        if (header.size != CryptoConstants.BLOB_HEADER_SIZE_BYTES) return false
        for (i in 0..3) {
            if (header[i] != CryptoConstants.BLOB_MAGIC[i]) return false
        }
        if (header[4] != CryptoConstants.VAULT_FORMAT_VERSION_BYTE) return false
        if (header[5] != CryptoConstants.CIPHER_SUITE_BYTE) return false
        val chunkSize = ByteBuffer.wrap(header, 6, 4).int
        if (chunkSize != CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES) return false
        for (i in 0 until CryptoConstants.BLOB_ID_SIZE_BYTES) {
            if (header[10 + i] != expectedBlobIdRaw[i]) return false
        }
        for (i in 26 until 32) {
            if (header[i] != 0.toByte()) return false
        }
        return true
    }

    private fun buildChunkNonce(blobIdRaw: ByteArray, chunkIndex: Long): ByteArray {
        val nonce = ByteArray(CryptoConstants.NONCE_SIZE_BYTES)
        System.arraycopy(blobIdRaw, 0, nonce, 0, CryptoConstants.BLOB_ID_SIZE_BYTES)
        ByteBuffer.wrap(nonce, CryptoConstants.BLOB_ID_SIZE_BYTES, 8).putLong(chunkIndex)
        return nonce
    }

    private fun buildChunkAssociatedData(
        header: ByteArray,
        chunkIndex: Long,
        isFinal: Boolean
    ): ByteArray {
        val ad = ByteArray(CryptoConstants.BLOB_HEADER_SIZE_BYTES + 8 + 1)
        System.arraycopy(header, 0, ad, 0, CryptoConstants.BLOB_HEADER_SIZE_BYTES)
        ByteBuffer.wrap(ad, CryptoConstants.BLOB_HEADER_SIZE_BYTES, 8).putLong(chunkIndex)
        ad[ad.size - 1] = if (isFinal) 0x01 else 0x00
        return ad
    }

    private fun buildManifestAssociatedData(header: ByteArray, objectKey: String): ByteArray {
        val keyBytes = objectKey.toByteArray(StandardCharsets.UTF_8)
        val ad = ByteArray(7 + keyBytes.size)
        System.arraycopy(header, 0, ad, 0, 7)
        System.arraycopy(keyBytes, 0, ad, 7, keyBytes.size)
        return ad
    }

    private fun gzipCompress(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun gzipDecompress(compressed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
            input.copyTo(out)
        }
        return out.toByteArray()
    }

    private fun readFully(input: InputStream, dest: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val read = input.read(dest, offset + total, length - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    private fun parseBlobIdHex(blobId: String): ByteArray? {
        if (blobId.length != CryptoConstants.BLOB_ID_HEX_LENGTH) return null
        val out = ByteArray(CryptoConstants.BLOB_ID_SIZE_BYTES)
        for (i in out.indices) {
            val hi = hexDigitValue(blobId[i * 2]) ?: return null
            val lo = hexDigitValue(blobId[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigitValue(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        else -> null
    }

    private fun ByteArray.toLowerHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    companion object {
        private const val ENTROPY_SIZE_BYTES = 32
        private const val WRAPPED_DEK_BYTES =
            CryptoConstants.NONCE_SIZE_BYTES +
                CryptoConstants.KEY_SIZE_BYTES +
                CryptoConstants.POLY1305_TAG_SIZE_BYTES
        private const val COMPRESSION_NONE: Byte = 0x00
        private const val COMPRESSION_GZIP: Byte = 0x01
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /** Factory for Android production runtime backed by `lazysodium-android`. */
        fun android(): CipherSiloCryptoEngine = CipherSiloCryptoEngine(AndroidSodiumPrimitives())
    }
}
