package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CryptoEngine
import com.calebms.ciphersilo.core.model.FileDek
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Pull-based streaming [InputStream] that encrypts plaintext on the fly via
 * [CryptoEngine.encryptBlobStream] (single source of truth for `CSL1` framing & BLAKE3)
 * using a bounded 64 KiB pipe buffer so peak RAM never grows with file size.
 *
 * Closing this stream interrupts/terminates the producer cleanly without deadlocks.
 */
class EncryptingBlobInputStream(
    private val crypto: CryptoEngine,
    private val blobId: String,
    private val fileDek: FileDek,
    private val plaintextInput: InputStream,
    pipeBufferBytes: Int = 64 * 1024
) : InputStream() {

    private val pipedOut = PipedOutputStream()
    private val pipedIn = PipedInputStream(pipedOut, pipeBufferBytes)
    private val failure = AtomicReference<Throwable?>(null)

    private val producer: Thread = thread(
        start = true,
        isDaemon = true,
        name = "ciphersilo-enc-stream"
    ) {
        try {
            plaintextInput.use { input ->
                pipedOut.use { output ->
                    val res = crypto.encryptBlobStream(blobId, fileDek, input, output)
                    if (res is CipherSiloResult.Failure) {
                        failure.compareAndSet(null, IOException(res.error.message, res.error.cause))
                    }
                }
            }
        } catch (t: Throwable) {
            failure.compareAndSet(null, t)
            runCatching { pipedOut.close() }
            runCatching { plaintextInput.close() }
        }
    }

    override fun read(): Int {
        val b = ByteArray(1)
        val n = read(b, 0, 1)
        return if (n == -1) -1 else b[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = pipedIn.read(b, off, len)
        if (count == -1) {
            failure.get()?.let { err ->
                throw if (err is IOException) err else IOException(err.message, err)
            }
        }
        return count
    }

    override fun close() {
        try {
            pipedIn.close()
        } finally {
            runCatching { plaintextInput.close() }
            runCatching { pipedOut.close() }
            producer.join(500L)
        }
    }
}
