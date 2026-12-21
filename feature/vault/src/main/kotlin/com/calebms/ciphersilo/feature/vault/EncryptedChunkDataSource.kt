package com.calebms.ciphersilo.feature.vault

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.calebms.ciphersilo.core.model.EncryptedVideoStreamSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * Custom Media3 [DataSource] streaming decrypted 4 MiB chunks directly from an
 * [EncryptedVideoStreamSession] with ZERO plaintext bytes written to disk.
 *
 * Calling [close] cancels any active network chunk fetch immediately (so scrubbing/Back abort
 * superseded downloads) without destroying the shared session's bounded in-RAM LRU cache.
 */
@OptIn(UnstableApi::class)
class EncryptedChunkDataSource(
    private val session: EncryptedVideoStreamSession
) : BaseDataSource(/* isNetwork = */ true) {

    private var currentUri: Uri? = null
    private var currentPosition: Long = 0L
    private var bytesRemaining: Long = 0L
    private var opened: Boolean = false
    private val activeReadJob = AtomicReference<Job?>(null)

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        val remaining = openRange(dataSpec.position, dataSpec.length)
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    internal fun openRange(position: Long, length: Long = C.LENGTH_UNSET.toLong()): Long {
        if (position < 0L || position > session.plainSizeBytes) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        currentPosition = position
        val available = session.plainSizeBytes - position
        bytesRemaining = if (length != C.LENGTH_UNSET.toLong()) {
            minOf(length, available)
        } else {
            available
        }
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val toRead = minOf(length.toLong(), bytesRemaining).toInt()
        val readJob = Job()
        activeReadJob.set(readJob)
        val bytesRead = try {
            runBlocking(readJob) {
                session.readAt(currentPosition, buffer, offset, toRead)
            }
        } catch (ce: CancellationException) {
            throw IOException("Chunk read cancelled", ce)
        } finally {
            activeReadJob.compareAndSet(readJob, null)
            readJob.complete()
        }
        if (bytesRead == -1) return C.RESULT_END_OF_INPUT
        currentPosition += bytesRead.toLong()
        bytesRemaining -= bytesRead.toLong()
        bytesTransferred(bytesRead)
        return bytesRead
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        activeReadJob.getAndSet(null)?.cancel()
        session.cancelActiveFetch()
        currentUri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    class Factory(
        private val session: EncryptedVideoStreamSession
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = EncryptedChunkDataSource(session)
    }
}
