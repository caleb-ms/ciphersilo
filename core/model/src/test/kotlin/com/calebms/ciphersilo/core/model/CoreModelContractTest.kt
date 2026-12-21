package com.calebms.ciphersilo.core.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreModelContractTest {

    @Test
    fun zeroByteFileHasHeaderAndSingleTag() {
        assertEquals(1, CryptoConstants.computeChunkCount(0L))
        assertEquals(48L, CryptoConstants.computeEncryptedBlobSize(0L))
        assertTrue(CryptoConstants.shouldUseSinglePut(48L))
    }

    @Test
    fun exactFourMiBFileUsesOneChunk() {
        val plain = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong()
        assertEquals(1, CryptoConstants.computeChunkCount(plain))
        assertEquals(32L + 4_194_320L, CryptoConstants.computeEncryptedBlobSize(plain))
        assertTrue(CryptoConstants.shouldUseSinglePut(CryptoConstants.computeEncryptedBlobSize(plain)))
    }

    @Test
    fun fourMiBPlusOneUsesTwoChunksAndFitsSinglePut() {
        val plain = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong() + 1L
        val encrypted = CryptoConstants.computeEncryptedBlobSize(plain)
        assertEquals(2, CryptoConstants.computeChunkCount(plain))
        assertEquals(32L + 4_194_320L + 17L, encrypted)
        assertTrue(CryptoConstants.shouldUseSinglePut(encrypted))
    }

    @Test
    fun exactEightMiBFileFitsSinglePutAndEightMiBPlusOneUsesMultipart() {
        val eightMiB = 2L * CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong()
        val encEightMiB = CryptoConstants.computeEncryptedBlobSize(eightMiB)
        assertEquals(CryptoConstants.SINGLE_PUT_MAX_ENCRYPTED_BYTES, encEightMiB)
        assertTrue(CryptoConstants.shouldUseSinglePut(encEightMiB))

        val encOverEightMiB = CryptoConstants.computeEncryptedBlobSize(eightMiB + 1L)
        assertFalse(CryptoConstants.shouldUseSinglePut(encOverEightMiB))
        assertTrue(encEightMiB >= CryptoConstants.S3_MULTIPART_MIN_PART_BYTES)
    }

    @Test
    fun computeChunkByteRangeMatchesSpec() {
        val totalEnc = CryptoConstants.computeEncryptedBlobSize(
            CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong() + 100L
        )
        val first = CryptoConstants.computeChunkByteRange(0L, totalEnc)
        assertEquals(32L, first.startInclusive)
        assertEquals(32L + 4_194_320L - 1L, first.endInclusive)
        assertEquals("bytes=32-4194351", first.toHeaderValue())

        val second = CryptoConstants.computeChunkByteRange(1L, totalEnc)
        assertEquals(32L + 4_194_320L, second.startInclusive)
        assertEquals(totalEnc - 1L, second.endInclusive)
        assertEquals(116L, second.length)
    }

    @Test
    fun blobObjectKeyUsesTwoCharHexShard() {
        val blobId = "ab12cd34ef5600112233445566778899"
        assertEquals("blobs/ab/$blobId.enc", CryptoConstants.blobObjectKey(blobId))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blobObjectKeyRejectsUppercaseOrPlaintext() {
        CryptoConstants.blobObjectKey("DCIM/photo.jpg")
    }

    @Test
    fun sensitiveBytesAndCredentialsRedactAndZeroize() {
        val secretBytes = byteArrayOf(1, 2, 3, 4, 5)
        val sensitive = SensitiveBytes(secretBytes)
        assertFalse(sensitive.toString().contains("1"))
        assertTrue(sensitive.toString().contains("redacted"))
        sensitive.close()
        assertTrue(sensitive.isCleared())
        assertArrayEquals(ByteArray(5), secretBytes)

        val creds = StorageCredentials(
            accessKeyId = "AKIASECRETKEY123",
            secretAccessKey = "SUPERSECRETVALUE456"
        )
        assertFalse(creds.toString().contains("AKIASECRETKEY123"))
        assertFalse(creds.toString().contains("SUPERSECRETVALUE456"))
    }
}
