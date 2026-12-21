package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import com.calebms.ciphersilo.core.model.FileDek
import com.calebms.ciphersilo.core.model.RangeNotSupportedException
import com.calebms.ciphersilo.core.model.StorageProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-disk random-access reader over a `CSL1` encrypted cloud video blob.
 *
 * Security & memory invariants:
 * - Caches at most [maxCachedChunks] (default 3 => <= 12 MiB) decrypted chunks strictly in RAM.
 * - Zero plaintext video bytes ever touch disk.
 * - Authenticates every fetched chunk with `(header, chunkIndex, isFinal)` before returning bytes.
 * - Zeroes evicted chunk arrays and closes [fileDek] on [close].
 * - Tracks the in-flight fetch coroutine [Job] so seeks/Back cancel active downloads immediately.
 */
class EncryptedBlobChunkReader(
    override val fileId: String,
    private val blobId: String,
    override val plainSizeBytes: Long,
    private val encryptedSizeBytes: Long,
    private val fileDek: FileDek,
    private val storage: StorageProvider,
    private val crypto: CryptoEngine,
    private val maxCachedChunks: Int = DEFAULT_MAX_CACHED_CHUNKS
) : EncryptedVideoStreamSession {

    private val objectKey = CryptoConstants.blobObjectKey(blobId)
    private val cacheLock = Any()
    private val chunkCache = object : LinkedHashMap<Long, ByteArray>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            if (size > maxCachedChunks) {
                eldest?.value?.fill(0)
                return true
            }
            return false
        }
    }

    @Volatile
    private var cachedHeader: ByteArray? = null

    @Volatile
    private var closed: Boolean = false

    private val activeFetchJob = AtomicReference<Job?>(null)

    override suspend fun readAt(
        plainOffset: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Int = withContext(Dispatchers.IO) {
        if (closed) throw IOException("Video stream session is closed")
        if (length == 0) return@withContext 0
        if (plainOffset < 0L) throw IOException("Negative read offset")
        if (plainOffset >= plainSizeBytes) return@withContext -1

        val currentJob = currentCoroutineContext()[Job]
        activeFetchJob.set(currentJob)
        try {
            var remaining = minOf(length.toLong(), plainSizeBytes - plainOffset).toInt()
            var destPos = offset
            var cursor = plainOffset
            var totalRead = 0

            while (remaining > 0) {
                if (closed) throw CancellationException("Video stream closed")
                val chunkIndex = cursor / CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong()
                val intraOffset = (cursor % CryptoConstants.PLAINTEXT_CHUNK_SIZE_BYTES.toLong()).toInt()
                val chunkBytes = getOrFetchChunk(chunkIndex)
                if (intraOffset >= chunkBytes.size) break
                val copyLen = minOf(remaining, chunkBytes.size - intraOffset)
                System.arraycopy(chunkBytes, intraOffset, buffer, destPos, copyLen)
                destPos += copyLen
                cursor += copyLen.toLong()
                remaining -= copyLen
                totalRead += copyLen
            }

            if (totalRead == 0) -1 else totalRead
        } finally {
            activeFetchJob.compareAndSet(currentJob, null)
        }
    }

    override fun cancelActiveFetch() {
        activeFetchJob.getAndSet(null)?.cancel(CancellationException("Seek or close cancelled chunk fetch"))
    }

    override fun close() {
        if (closed) return
        closed = true
        cancelActiveFetch()
        synchronized(cacheLock) {
            chunkCache.values.forEach { it.fill(0) }
            chunkCache.clear()
            cachedHeader?.fill(0)
            cachedHeader = null
        }
        fileDek.close()
    }

    private suspend fun getOrFetchChunk(chunkIndex: Long): ByteArray {
        synchronized(cacheLock) {
            chunkCache[chunkIndex]?.let { return it }
        }

        val chunkRange = CryptoConstants.computeChunkByteRange(chunkIndex, encryptedSizeBytes)
        val isFinal = chunkRange.endInclusive == encryptedSizeBytes - 1L
        val existingHeader = synchronized(cacheLock) { cachedHeader }

        val header: ByteArray
        val cipherBytes: ByteArray

        if (existingHeader == null && chunkIndex == 0L) {
            // Single combined Range GET for header (32 B) + chunk 0.
            val combinedRange = ByteRange(startInclusive = 0L, endInclusive = chunkRange.endInclusive)
            val combined = fetchRangeBytes(combinedRange)
            if (combined.size < CryptoConstants.BLOB_HEADER_SIZE_BYTES) {
                throw IOException("Encrypted video header was truncated")
            }
            header = combined.copyOfRange(0, CryptoConstants.BLOB_HEADER_SIZE_BYTES)
            cipherBytes = combined.copyOfRange(CryptoConstants.BLOB_HEADER_SIZE_BYTES, combined.size)
            synchronized(cacheLock) {
                cachedHeader = header.copyOf()
            }
        } else {
            header = existingHeader ?: run {
                val hdrRange = ByteRange(
                    startInclusive = 0L,
                    endInclusive = (CryptoConstants.BLOB_HEADER_SIZE_BYTES - 1).toLong()
                )
                val fetchedHdr = fetchRangeBytes(hdrRange)
                if (fetchedHdr.size != CryptoConstants.BLOB_HEADER_SIZE_BYTES) {
                    throw IOException("Encrypted video header was truncated")
                }
                synchronized(cacheLock) {
                    cachedHeader = fetchedHdr.copyOf()
                }
                fetchedHdr
            }
            cipherBytes = fetchRangeBytes(chunkRange)
        }

        val decrypted = when (
            val dec = crypto.decryptBlobChunk(
                headerBytes = header,
                expectedBlobId = blobId,
                fileDek = fileDek,
                chunkIndex = chunkIndex,
                isFinalChunk = isFinal,
                encryptedChunkBytes = cipherBytes
            )
        ) {
            is CipherSiloResult.Success -> dec.value
            is CipherSiloResult.Failure -> throw IOException(
                "Encrypted video integrity check failed: ${dec.error.message}"
            )
        }

        synchronized(cacheLock) {
            if (closed) {
                decrypted.fill(0)
                throw CancellationException("Video stream closed")
            }
            chunkCache[chunkIndex] = decrypted
        }
        return decrypted
    }

    private suspend fun fetchRangeBytes(range: ByteRange): ByteArray {
        val stream = when (val res = storage.getObjectRange(objectKey, range)) {
            is CipherSiloResult.Success -> res.value
            is CipherSiloResult.Failure -> {
                val err = res.error
                if (err is CipherSiloError.NetworkError.HttpFailure &&
                    (err.providerCode == "RangeNotSupported" || err.statusCode == 200 || err.statusCode == 416)
                ) {
                    throw RangeNotSupportedException(err.message)
                }
                throw IOException(err.message, err.cause)
            }
        }
        return stream.use { input ->
            val expected = range.length.toInt()
            val out = ByteArray(expected)
            var total = 0
            while (total < expected) {
                val read = input.read(out, total, expected - total)
                if (read == -1) break
                total += read
            }
            if (total == expected) out else out.copyOf(total)
        }
    }

    companion object {
        const val DEFAULT_MAX_CACHED_CHUNKS = 3
    }
}
