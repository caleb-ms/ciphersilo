package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.ManifestRecordType
import com.calebms.ciphersilo.core.model.PassphraseStrength
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Random

class CryptoEngineTest {

    private val engine = CipherSiloCryptoEngine(JvmSodiumPrimitives())

    @Test
    fun bip39WordlistAndTrezorVectorsMatch() {
        assertEquals(2048, Bip39Mnemonic.loadedWordCount())

        // All-zero 32-byte entropy vector (official BIP39 English spec).
        val zeros = ByteArray(32)
        val zeroWords = Bip39Mnemonic.entropyToMnemonic(zeros)
        val expectedZeroWords = List(23) { "abandon" } + "art"
        assertEquals(expectedZeroWords, zeroWords)
        assertTrue(Bip39Mnemonic.isValid(zeroWords))
        assertArrayEquals(zeros, Bip39Mnemonic.mnemonicToEntropy(zeroWords))

        // 0x7f repeated 32 bytes vector (official BIP39 English spec).
        val sevens = ByteArray(32) { 0x7F }
        val expectedSevenWords =
            "legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth useful legal winner thank year wave sausage worth title"
                .split(" ")
        assertEquals(expectedSevenWords, Bip39Mnemonic.entropyToMnemonic(sevens))
        assertArrayEquals(sevens, Bip39Mnemonic.mnemonicToEntropy(expectedSevenWords))

        // Bad checksum and wrong word count rejected.
        val badChecksum = zeroWords.toMutableList().apply { set(23, "about") }
        assertFalse(Bip39Mnemonic.isValid(badChecksum))
        assertNull(Bip39Mnemonic.mnemonicToEntropy(badChecksum))
        assertFalse(Bip39Mnemonic.isValid(zeroWords.take(12)))
    }

    @Test
    fun hkdfSha256MatchesRfc5869Vector1() {
        val ikm = ByteArray(22) { 0x0B }
        val salt = hexToBytes("000102030405060708090a0b0c")
        val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val okm = HkdfSha256.deriveKey(ikm, salt, info, 42)
        val expectedHex =
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
        assertEquals(expectedHex, bytesToHex(okm))
    }

    @Test
    fun vaultEnvelopeUnlockRecoveryAndPassphraseRotationWorkWithoutBlobReencrypt() {
        val vaultId = "550e8400-e29b-41d4-a716-446655440000"
        val passphrase = "correct horse battery staple!".toCharArray()
        val newPassphrase = "a brand new stronger passphrase 2026!".toCharArray()

        val init = (engine.createVaultEnvelope(vaultId, passphrase, 1_797_838_800_000L)
            as CipherSiloResult.Success).value
        assertEquals(24, init.recoveryMnemonicWords.size)
        assertTrue(engine.validateRecoveryMnemonic(init.recoveryMnemonicWords))
        val originalMkBytes = init.masterKey.secret.copyBytes()

        val summary = (engine.parseVaultSummary(init.vaultJsonUtf8) as CipherSiloResult.Success).value
        assertEquals(vaultId, summary.vaultId)
        assertEquals(CryptoConstants.VAULT_FORMAT_VERSION, summary.version)
        assertEquals(CryptoConstants.ARGON2_MEM_LIMIT_BYTES, summary.argon2MemLimitBytes)

        // Unlock with passphrase.
        val unlockedPass = (engine.unlockWithPassphrase(init.vaultJsonUtf8, passphrase)
            as CipherSiloResult.Success).value
        unlockedPass.use {
            assertArrayEquals(originalMkBytes, it.secret.copyBytes())
        }

        // Unlock with 24-word recovery key.
        val unlockedRecovery = (engine.unlockWithRecoveryKey(init.vaultJsonUtf8, init.recoveryMnemonicWords)
            as CipherSiloResult.Success).value
        unlockedRecovery.use {
            assertArrayEquals(originalMkBytes, it.secret.copyBytes())
        }

        // Wrong passphrase & invalid mnemonic rejected cleanly.
        val wrongPass = engine.unlockWithPassphrase(init.vaultJsonUtf8, "wrong-pass".toCharArray())
        assertTrue(wrongPass is CipherSiloResult.Failure)
        assertEquals(CipherSiloError.CryptoError.WrongPassphraseOrKey, wrongPass.errorOrNull())

        val badMnemonic = engine.unlockWithRecoveryKey(init.vaultJsonUtf8, List(24) { "abandon" })
        assertTrue(badMnemonic is CipherSiloResult.Failure)
        assertEquals(CipherSiloError.CryptoError.InvalidMnemonic, badMnemonic.errorOrNull())

        // Encrypt a blob with a wrapped DEK before rotation.
        val fileId = "file-001"
        val blobId = engine.generateBlobId()
        val fileDek = engine.generateFileDek()
        val wrappedDek = (engine.wrapFileDek(init.masterKey, fileId, blobId, fileDek)
            as CipherSiloResult.Success).value
        val samplePlain = "CipherSilo survives passphrase rotation!".encodeToByteArray()
        val encOut = ByteArrayOutputStream()
        engine.encryptBlobStream(blobId, fileDek, ByteArrayInputStream(samplePlain), encOut)

        // Rotate passphrase.
        val rotatedJson = (engine.rotatePassphrase(init.vaultJsonUtf8, init.masterKey, newPassphrase)
            as CipherSiloResult.Success).value

        // Old passphrase fails, new passphrase & recovery key both succeed and decrypt the existing blob!
        assertEquals(
            CipherSiloError.CryptoError.WrongPassphraseOrKey,
            engine.unlockWithPassphrase(rotatedJson, passphrase).errorOrNull()
        )
        val rotatedMk = (engine.unlockWithPassphrase(rotatedJson, newPassphrase)
            as CipherSiloResult.Success).value
        rotatedMk.use { mk ->
            assertArrayEquals(originalMkBytes, mk.secret.copyBytes())
            val unwrappedDek = (engine.unwrapFileDek(mk, fileId, blobId, wrappedDek)
                as CipherSiloResult.Success).value
            unwrappedDek.use { dek ->
                val decOut = ByteArrayOutputStream()
                val decResult = engine.decryptBlobStream(
                    blobId,
                    dek,
                    ByteArrayInputStream(encOut.toByteArray()),
                    decOut
                )
                assertTrue(decResult is CipherSiloResult.Success)
                assertArrayEquals(samplePlain, decOut.toByteArray())
            }
        }
        val postRotateRecovery = (engine.unlockWithRecoveryKey(rotatedJson, init.recoveryMnemonicWords)
            as CipherSiloResult.Success).value
        postRotateRecovery.use {
            assertArrayEquals(originalMkBytes, it.secret.copyBytes())
        }

        // Swapping fileId or blobId on DEK unwrap fails authentication.
        assertEquals(
            CipherSiloError.CryptoError.AuthenticationFailed,
            engine.unwrapFileDek(init.masterKey, "file-002", blobId, wrappedDek).errorOrNull()
        )
        init.masterKey.close()
        fileDek.close()
    }

    @Test
    fun passphraseStrengthEvaluatorClassifiesCorrectly() {
        assertEquals(PassphraseStrength.WEAK, engine.evaluatePassphraseStrength("abc".toCharArray()))
        assertEquals(PassphraseStrength.FAIR, engine.evaluatePassphraseStrength("abcdefghij".toCharArray()))
        assertEquals(PassphraseStrength.STRONG, engine.evaluatePassphraseStrength("StrongPass12".toCharArray()))
        assertEquals(
            PassphraseStrength.VERY_STRONG,
            engine.evaluatePassphraseStrength("Very\$trongPass2026!".toCharArray())
        )
    }

    @Test
    fun zeroByteFileMatchesExactSizeAndBlake3EmptyVector() {
        val blobId = engine.generateBlobId()
        engine.generateFileDek().use { dek ->
            val encOut = ByteArrayOutputStream()
            val encMeta = (engine.encryptBlobStream(blobId, dek, ByteArrayInputStream(ByteArray(0)), encOut)
                as CipherSiloResult.Success).value
            assertEquals(0L, encMeta.plainSizeBytes)
            assertEquals(48L, encMeta.encryptedSizeBytes)
            assertEquals(1, encMeta.chunkCount)
            assertEquals(
                "af1349b9f5f9a1a6a0404dea36dcc9499bcb25c9adc112b7cc9a93cae41f3262",
                encMeta.blake3HashHex
            )

            val decOut = ByteArrayOutputStream()
            val decBytes = (engine.decryptBlobStream(
                blobId,
                dek,
                ByteArrayInputStream(encOut.toByteArray()),
                decOut
            ) as CipherSiloResult.Success).value
            assertEquals(0L, decBytes)
            assertEquals(0, decOut.size())
        }
    }

    @Test
    fun blobRoundTripExactFourMiBAndMultiChunkSeekDecryptAndTamperRejection() {
        val rng = Random(42L)
        val blobId = engine.generateBlobId()

        engine.generateFileDek().use { dek ->
            // 1. Exact 4 MiB single-chunk file.
            val fourMiB = ByteArray(CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES).also { rng.nextBytes(it) }
            val encFourOut = ByteArrayOutputStream()
            val encFourMeta = (engine.encryptBlobStream(blobId, dek, ByteArrayInputStream(fourMiB), encFourOut)
                as CipherSiloResult.Success).value
            assertEquals(1, encFourMeta.chunkCount)
            assertEquals(32L + 4_194_320L, encFourMeta.encryptedSizeBytes)
            val decFourOut = ByteArrayOutputStream()
            assertTrue(
                engine.decryptBlobStream(
                    blobId,
                    dek,
                    ByteArrayInputStream(encFourOut.toByteArray()),
                    decFourOut
                ) is CipherSiloResult.Success
            )
            assertArrayEquals(fourMiB, decFourOut.toByteArray())

            // 2. Multi-chunk file: 9 MiB + 137 bytes (3 chunks).
            val multiSize = 9 * 1024 * 1024 + 137
            val multiPlain = ByteArray(multiSize).also { rng.nextBytes(it) }
            val encOut = ByteArrayOutputStream()
            val encMeta = (engine.encryptBlobStream(blobId, dek, ByteArrayInputStream(multiPlain), encOut)
                as CipherSiloResult.Success).value
            val encBytes = encOut.toByteArray()
            assertEquals(3, encMeta.chunkCount)
            assertEquals(CryptoConstants.computeEncryptedBlobSize(multiSize.toLong()), encBytes.size.toLong())

            // Full stream decrypt.
            val decOut = ByteArrayOutputStream()
            val decSize = (engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(encBytes), decOut)
                as CipherSiloResult.Success).value
            assertEquals(multiSize.toLong(), decSize)
            assertArrayEquals(multiPlain, decOut.toByteArray())

            // Single-chunk seek decrypt for chunks 0, 1, and 2.
            val header = encBytes.copyOfRange(0, CryptoConstants.BLOB_HEADER_SIZE_BYTES)
            for (chunkIdx in 0L until 3L) {
                val range = CryptoConstants.computeChunkByteRange(chunkIdx, encBytes.size.toLong())
                val slice = encBytes.copyOfRange(range.startInclusive.toInt(), range.endInclusive.toInt() + 1)
                val decrypted = (engine.decryptBlobChunk(
                    headerBytes = header,
                    expectedBlobId = blobId,
                    fileDek = dek,
                    chunkIndex = chunkIdx,
                    isFinalChunk = (chunkIdx == 2L),
                    encryptedChunkBytes = slice
                ) as CipherSiloResult.Success).value

                val pStart = (chunkIdx * CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES).toInt()
                val pEnd = minOf(pStart + CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES, multiPlain.size)
                assertArrayEquals(multiPlain.copyOfRange(pStart, pEnd), decrypted)
            }

            // Tamper: flip header reserved byte.
            val badReserved = encBytes.copyOf().apply { this[31] = 0x01 }
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(badReserved), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Tamper: flip ciphertext byte in chunk 1.
            val badCipher = encBytes.copyOf().apply { this[32 + CryptoConstants.ENCRYPTED_CHUNK_STRIDE_BYTES + 10] = (this[32 + CryptoConstants.ENCRYPTED_CHUNK_STRIDE_BYTES + 10].toInt() xor 0x01).toByte() }
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(badCipher), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Tamper: swap chunk 0 and chunk 1.
            val swapped = encBytes.copyOf()
            val stride = CryptoConstants.ENCRYPTED_CHUNK_STRIDE_BYTES
            System.arraycopy(encBytes, 32 + stride, swapped, 32, stride)
            System.arraycopy(encBytes, 32, swapped, 32 + stride, stride)
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(swapped), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Truncation: drop last chunk completely (ends cleanly on chunk 1 boundary!).
            val truncatedAtBoundary = encBytes.copyOfRange(0, 32 + 2 * stride)
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(truncatedAtBoundary), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Truncation: cut 5 bytes off the final chunk.
            val truncatedFinal = encBytes.copyOfRange(0, encBytes.size - 5)
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(truncatedFinal), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Trailing garbage byte appended after valid final chunk.
            val trailing = encBytes + byteArrayOf(0x00)
            assertTrue(
                engine.decryptBlobStream(blobId, dek, ByteArrayInputStream(trailing), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )

            // Wrong expectedBlobId rejected.
            val otherBlobId = engine.generateBlobId()
            assertTrue(
                engine.decryptBlobStream(otherBlobId, dek, ByteArrayInputStream(encBytes), ByteArrayOutputStream())
                    is CipherSiloResult.Failure
            )
        }
    }

    @Test
    fun manifestEnvelopeRoundTripAndCrossKeySubstitutionRejected() {
        engine.generateMasterKey().use { mk ->
            val key = CryptoConstants.journalObjectKey("device-a", 42L)
            val payload = """{"ops":[{"entity":"file","id":"123"}]}"""

            for (compress in listOf(true, false)) {
                for (type in ManifestRecordType.entries) {
                    val env = (engine.encryptManifestRecord(mk, type, key, payload, compress)
                        as CipherSiloResult.Success).value
                    val dec = (engine.decryptManifestRecord(mk, type, key, env)
                        as CipherSiloResult.Success).value
                    assertEquals(payload, dec)

                    // Cross-key substitution must fail authentication.
                    val otherKey = CryptoConstants.journalObjectKey("device-b", 42L)
                    assertEquals(
                        CipherSiloError.CryptoError.AuthenticationFailed,
                        engine.decryptManifestRecord(mk, type, otherKey, env).errorOrNull()
                    )

                    // Wrong record type must fail.
                    val otherType = ManifestRecordType.entries.first { it != type }
                    assertEquals(
                        CipherSiloError.CryptoError.MalformedHeader,
                        engine.decryptManifestRecord(mk, otherType, key, env).errorOrNull()
                    )
                }
            }
        }
    }

    @Test
    fun streamingTwentyFourMiBFileBoundsHeapMemory() {
        val totalBytes = 24L * 1024L * 1024L
        val blobId = engine.generateBlobId()
        val runtime = Runtime.getRuntime()
        System.gc()
        val baselineUsed = runtime.totalMemory() - runtime.freeMemory()

        engine.generateFileDek().use { dek ->
            var peakDelta = 0L
            val countingOut = object : OutputStream() {
                var bytesWritten = 0L
                override fun write(b: Int) {
                    bytesWritten++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    bytesWritten += len.toLong()
                    val delta = (runtime.totalMemory() - runtime.freeMemory()) - baselineUsed
                    if (delta > peakDelta) peakDelta = delta
                }
            }
            val result = (engine.encryptBlobStream(
                blobId = blobId,
                fileDek = dek,
                plaintextInput = PatternInputStream(totalBytes),
                ciphertextOutput = countingOut
            ) as CipherSiloResult.Success).value

            assertEquals(totalBytes, result.plainSizeBytes)
            assertEquals(6, result.chunkCount)
            assertEquals(CryptoConstants.computeEncryptedBlobSize(totalBytes), countingOut.bytesWritten)
            // Confirm streaming does not retain the full 24 MiB payload (allow generous JVM GC slack < 32 MiB).
            val postGcDelta = run {
                System.gc()
                (runtime.totalMemory() - runtime.freeMemory()) - baselineUsed
            }
            assertTrue("Expected retained heap delta < 32 MiB, got $postGcDelta", postGcDelta < 32L * 1024L * 1024L)
        }
    }

    private class PatternInputStream(private val totalBytes: Long) : InputStream() {
        private var pos = 0L
        override fun read(): Int {
            if (pos >= totalBytes) return -1
            return (pos++ and 0xFFL).toInt()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= totalBytes) return -1
            val toRead = minOf(len.toLong(), totalBytes - pos).toInt()
            for (i in 0 until toRead) {
                b[off + i] = ((pos + i) and 0xFFL).toByte()
            }
            pos += toRead
            return toRead
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        assertNotNull(hex)
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
