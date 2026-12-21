package com.calebms.ciphersilo.core.crypto

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailCryptoTest {

    private val engine = CipherSiloCryptoEngine(JvmSodiumPrimitives())

    @Test
    fun thumbKeyDiffersFromDekAndRoundTripsCleanly() {
        val blobId = engine.generateBlobId()
        val otherBlobId = engine.generateBlobId()
        val webpBytes = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 fake-webp-payload".encodeToByteArray()

        engine.generateFileDek().use { dek ->
            val dekRaw = dek.secret.copyBytes()
            val thumbKey = engine.deriveThumbnailKey(dek)
            val thumbKeyRaw = thumbKey.copyBytes()
            assertEquals(CryptoConstants.KEY_SIZE_BYTES, thumbKeyRaw.size)
            assertFalse("Derived thumbKey must differ from blob DEK", dekRaw.contentEquals(thumbKeyRaw))
            thumbKey.close()
            assertTrue(thumbKey.isCleared())

            val encrypted = (engine.encryptThumbnail(blobId, dek, webpBytes) as CipherSiloResult.Success).value
            assertEquals(
                CryptoConstants.THUMB_HEADER_SIZE_BYTES + webpBytes.size + CryptoConstants.POLY1305_TAG_SIZE_BYTES,
                encrypted.size
            )
            assertArrayEquals(CryptoConstants.THUMB_MAGIC, encrypted.copyOfRange(0, 4))
            // Ciphertext must not contain plaintext WEBP magic.
            assertFalse(encrypted.decodeToString().contains("WEBP"))

            // Nonce in header[6..29] is fresh random, not blob chunk 0 nonce (blobId || 0).
            val nonce = encrypted.copyOfRange(6, 30)
            val chunk0Nonce = ByteArray(24)
            for (i in 0 until 16) {
                chunk0Nonce[i] = blobId.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            assertFalse("Thumbnail nonce must not reuse blob chunk 0 nonce", nonce.contentEquals(chunk0Nonce))

            // Round-trip decrypt succeeds.
            val decrypted = (engine.decryptThumbnail(blobId, dek, encrypted) as CipherSiloResult.Success).value
            assertArrayEquals(webpBytes, decrypted)

            // Wrong blobId AD fails authentication.
            assertEquals(
                CipherSiloError.CryptoError.AuthenticationFailed,
                engine.decryptThumbnail(otherBlobId, dek, encrypted).errorOrNull()
            )

            // Tampered ciphertext byte fails authentication.
            val tampered = encrypted.copyOf()
            tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
            assertEquals(
                CipherSiloError.CryptoError.AuthenticationFailed,
                engine.decryptThumbnail(blobId, dek, tampered).errorOrNull()
            )
        }
    }
}
