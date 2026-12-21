package com.calebms.ciphersilo.feature.vault

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import kotlinx.coroutines.delay
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(UnstableApi::class)
class EncryptedChunkDataSourceTest {

    private class FakeStreamSession(
        private val data: ByteArray,
        private val failWithTamper: Boolean = false,
        private val delayMs: Long = 0L
    ) : EncryptedVideoStreamSession {
        override val fileId: String = "video-1"
        override val plainSizeBytes: Long = data.size.toLong()
        var cancelCount = 0

        override suspend fun readAt(plainOffset: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            if (delayMs > 0L) delay(delayMs)
            if (failWithTamper) throw IOException("Encrypted video integrity check failed")
            if (plainOffset >= data.size) return -1
            val count = minOf(length.toLong(), data.size.toLong() - plainOffset).toInt()
            System.arraycopy(data, plainOffset.toInt(), buffer, offset, count)
            return count
        }

        override fun cancelActiveFetch() {
            cancelCount++
        }

        override fun close() = Unit
    }

    @Test
    fun readsCrossChunkBoundaryTailSeekAndHonorsEof() {
        val chunkSize = CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES
        val payload = ByteArray(chunkSize + 65_536) { (it * 13 + 5).toByte() }
        val session = FakeStreamSession(payload)
        val ds = EncryptedChunkDataSource(session)

        // 1. Open spanning the 4 MiB chunk boundary.
        val crossStart = chunkSize.toLong() - 1024L
        val crossLen = 4096L
        val opened = ds.openRange(position = crossStart, length = crossLen)
        assertEquals(crossLen, opened)

        val out = ByteArray(crossLen.toInt())
        var readTotal = 0
        while (readTotal < out.size) {
            val n = ds.read(out, readTotal, out.size - readTotal)
            assertTrue(n > 0)
            readTotal += n
        }
        assertArrayEquals(payload.copyOfRange(crossStart.toInt(), (crossStart + crossLen).toInt()), out)
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(16), 0, 16))
        ds.close()
        assertTrue(session.cancelCount >= 1)

        // 2. Seek to tail (moov atom pattern) with LENGTH_UNSET.
        val tailStart = payload.size.toLong() - 512L
        val tailOpened = ds.openRange(position = tailStart, length = C.LENGTH_UNSET.toLong())
        assertEquals(512L, tailOpened)
        val tailBuf = ByteArray(1024)
        val nTail = ds.read(tailBuf, 0, tailBuf.size)
        assertEquals(512, nTail)
        assertArrayEquals(payload.copyOfRange(tailStart.toInt(), payload.size), tailBuf.copyOf(512))
        assertEquals(C.RESULT_END_OF_INPUT, ds.read(tailBuf, 0, tailBuf.size))
        ds.close()
    }

    @Test
    fun rejectsTamperedChunkWithoutEmittingBadBytes() {
        val payload = ByteArray(1024) { 0x42 }
        val session = FakeStreamSession(payload, failWithTamper = true)
        val ds = EncryptedChunkDataSource(session)
        ds.openRange(position = 0L, length = C.LENGTH_UNSET.toLong())

        val buf = ByteArray(256) { 0x00 }
        var threw = false
        try {
            ds.read(buf, 0, buf.size)
        } catch (io: IOException) {
            threw = io.message?.contains("integrity check failed") == true
        } finally {
            ds.close()
        }
        assertTrue("Expected integrity check IOException", threw)
        assertTrue("No bad bytes should be written to buffer", buf.all { it == 0x00.toByte() })
    }
}
