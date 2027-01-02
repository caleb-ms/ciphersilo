package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.CryptoConstants
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class OkHttpS3RetryAndStreamTest {

    private val testConfig = BucketConfig(
        preset = ProviderPreset.CUSTOM_S3,
        endpointUrl = "https://s3.example.test",
        region = "us-east-1",
        bucketName = "test-bucket",
        credentials = StorageCredentials(accessKeyId = "AKIAEXAMPLE", secretAccessKey = "SECRETEXAMPLE"),
        addressingStyle = AddressingStyle.PATH_STYLE
    )

    private fun okResponse(req: okhttp3.Request, code: Int = 200, body: String = "", etag: String? = null): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/xml".toMediaType()))
        if (etag != null) builder.header("ETag", etag)
        return builder.build()
    }

    @Test
    fun retryPolicySeparatesTransientFromPermanentAndAppliesBoundedBackoff() {
        assertTrue(isTransientRetryable(CipherSiloError.NetworkError.Timeout()))
        assertTrue(isTransientRetryable(CipherSiloError.NetworkError.Offline()))
        assertTrue(isTransientRetryable(CipherSiloError.NetworkError.HttpFailure(429, "SlowDown", "Slow down")))
        assertTrue(isTransientRetryable(CipherSiloError.NetworkError.HttpFailure(503, "ServiceUnavailable", "Busy")))
        assertTrue(isTransientRetryable(CipherSiloError.StorageError.IoFailure("Pipe closed")))
        assertTrue(isTransientRetryable(CipherSiloError.StorageError.IoFailure("reset", SocketException("Connection reset"))))
        assertTrue(isTransientRetryable(CipherSiloError.StorageError.IoFailure("eof", EOFException("EOF"))))

        assertFalse(isTransientRetryable(CipherSiloError.AuthError.AccessDenied()))
        assertFalse(isTransientRetryable(CipherSiloError.AuthError.InvalidCredentials()))
        assertFalse(isTransientRetryable(CipherSiloError.StorageError.BucketNotFound()))
        assertFalse(isTransientRetryable(CipherSiloError.StorageError.ObjectNotFound("k")))
        assertFalse(isTransientRetryable(CipherSiloError.NetworkError.HttpFailure(400, "BadRequest", "Bad")))
        assertFalse(isTransientRetryable(CipherSiloError.NetworkError.TlsHandshakeFailure()))

        val policy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 1_000L, maxDelayMs = 8_000L, jitterFraction = 0.25)
        assertEquals(1_000L, policy.computeDelayMs(attemptIndex = 1, randomUnit = 0.5))
        assertEquals(2_000L, policy.computeDelayMs(attemptIndex = 2, randomUnit = 0.5))
        assertEquals(5_000L, policy.computeDelayMs(attemptIndex = 1, retryAfterMs = 5_000L))
        assertEquals(8_000L, policy.computeDelayMs(attemptIndex = 1, retryAfterMs = 60_000L))
    }

    @Test
    fun singlePutBuffersEncryptedStreamForReplayableRetryWithoutPipeClosed() = runTest {
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val attempts = AtomicInteger(0)
        val receivedBytes = mutableListOf<ByteArray>()
        val sleepDelays = mutableListOf<Long>()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                receivedBytes.add(buf.readByteArray())
                if (attempts.incrementAndGet() == 1) {
                    throw SocketException("Connection reset")
                }
                okResponse(req, code = 200, etag = "\"etag-single-1\"")
            }
            .build()

        val storage = OkHttpS3StorageProvider(
            config = testConfig,
            baseHttpClient = client,
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 100L, maxDelayMs = 500L, jitterFraction = 0.0),
            sleepFn = { sleepDelays.add(it) }
        )

        // Single-use InputStream simulating EncryptingBlobInputStream pipe that fails if re-read.
        var streamOpenedOnce = false
        val oneShotStream = object : java.io.ByteArrayInputStream(payload) {
            override fun close() {
                super.close()
                if (streamOpenedOnce) {
                    // Simulate closed pipe on subsequent reads!
                    pos = count
                }
                streamOpenedOnce = true
            }
        }

        val result = ResumableMultipartUploader().uploadEncryptedBlob(
            storage = storage,
            key = "blobs/single.bin",
            totalEncryptedSize = payload.size.toLong(),
            encryptedStream = oneShotStream
        )

        assertTrue("Expected success after retry, got $result", result is CipherSiloResult.Success)
        assertEquals(2, attempts.get())
        assertEquals(listOf(100L), sleepDelays)
        assertArrayEquals(payload, receivedBytes[0])
        assertArrayEquals(payload, receivedBytes[1])
    }

    @Test
    fun multipartUploadRetriesOnlyFailingPartAndPreservesCheckpoints() = runTest {
        val totalSize = CryptoConstants.SINGLE_PUT_MAX_ENCRYPTED_BYTES + 1024L
        val payload = ByteArray(totalSize.toInt()) { (it % 199).toByte() }
        val part1Attempts = AtomicInteger(0)
        val part2Attempts = AtomicInteger(0)
        val completedPartsSeen = mutableListOf<CompletedPart>()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val partNum = req.url.queryParameter("partNumber")?.toIntOrNull()
                when {
                    req.method == "POST" && req.url.queryParameter("uploads") != null ->
                        okResponse(req, body = "<InitiateMultipartUploadResult><UploadId>up-1</UploadId></InitiateMultipartUploadResult>")
                    req.method == "PUT" && partNum == 1 -> {
                        part1Attempts.incrementAndGet()
                        okResponse(req, etag = "\"etag-part-1\"")
                    }
                    req.method == "PUT" && partNum == 2 -> {
                        if (part2Attempts.incrementAndGet() == 1) {
                            okResponse(req, code = 503, body = "<Error><Code>ServiceUnavailable</Code><Message>Busy</Message></Error>")
                        } else {
                            okResponse(req, etag = "\"etag-part-2\"")
                        }
                    }
                    req.method == "POST" && req.url.queryParameter("uploadId") == "up-1" ->
                        okResponse(req, body = "<CompleteMultipartUploadResult><ETag>\"final\"</ETag></CompleteMultipartUploadResult>")
                    else -> error("Unexpected request: ${req.method} ${req.url}")
                }
            }
            .build()

        val storage = OkHttpS3StorageProvider(
            config = testConfig,
            baseHttpClient = client,
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 50L, maxDelayMs = 200L, jitterFraction = 0.0),
            sleepFn = {}
        )

        val result = ResumableMultipartUploader().uploadEncryptedBlob(
            storage = storage,
            key = "blobs/big.bin",
            totalEncryptedSize = totalSize,
            encryptedStream = ByteArrayInputStream(payload),
            listener = object : MultipartCheckpointListener {
                override suspend fun onUploadInitiated(uploadId: String) {}
                override suspend fun onPartUploaded(partNumber: Int, etag: String) {
                    completedPartsSeen.add(CompletedPart(partNumber, etag))
                }
            }
        )

        assertTrue(result is CipherSiloResult.Success)
        assertEquals(1, part1Attempts.get())
        assertEquals(2, part2Attempts.get())
        assertEquals(
            listOf(CompletedPart(1, "etag-part-1"), CompletedPart(2, "etag-part-2")),
            completedPartsSeen
        )
    }

    @Test
    fun permanentErrorsFailFastAndRangeHeadersStayClean() = runTest {
        val authAttempts = AtomicInteger(0)
        var capturedRangeHeader: String? = null
        var capturedAcceptEncoding: String? = null
        var capturedAuthHeader: String? = null
        var capturedIfMatch: String? = null
        var capturedIfNoneMatch: String? = null

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                if (req.method == "HEAD") {
                    authAttempts.incrementAndGet()
                    okResponse(req, code = 403, body = "<Error><Code>AccessDenied</Code><Message>Denied</Message></Error>")
                } else {
                    capturedRangeHeader = req.header("Range")
                    capturedAcceptEncoding = req.header("Accept-Encoding")
                    capturedAuthHeader = req.header("Authorization")
                    capturedIfMatch = req.header("If-Match")
                    capturedIfNoneMatch = req.header("If-None-Match")
                    okResponse(req, code = 206, body = "0123456789")
                }
            }
            .build()

        val storage = OkHttpS3StorageProvider(
            config = testConfig,
            baseHttpClient = client,
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 10L, maxDelayMs = 50L),
            sleepFn = {}
        )

        val headRes = storage.headObject("vault.json")
        assertTrue(headRes is CipherSiloResult.Failure)
        assertTrue((headRes as CipherSiloResult.Failure).error is CipherSiloError.AuthError.AccessDenied)
        assertEquals(1, authAttempts.get())

        val rangeRes = storage.getObjectRange("blobs/a.bin", ByteRange(0L, 9L))
        assertTrue(rangeRes is CipherSiloResult.Success)
        (rangeRes as CipherSiloResult.Success).value.close()
        assertEquals("bytes=0-9", capturedRangeHeader)
        assertEquals("identity", capturedAcceptEncoding)
        assertFalse(capturedAuthHeader!!.contains("range", ignoreCase = true))
        assertNull(capturedIfMatch)
        assertNull(capturedIfNoneMatch)
    }

    @Test
    fun transientDnsAndTimeoutRetryWithBoundedBackoff() = runTest {
        val attempts = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                when (attempts.incrementAndGet()) {
                    1 -> throw UnknownHostException("temporary DNS glitch")
                    2 -> throw SocketTimeoutException("read timed out")
                    else -> okResponse(chain.request(), code = 200)
                }
            }
            .build()

        val storage = OkHttpS3StorageProvider(
            config = testConfig,
            baseHttpClient = client,
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 10L, maxDelayMs = 50L, jitterFraction = 0.0),
            sleepFn = {}
        )

        val res = storage.headObject("vault.json")
        assertTrue(res is CipherSiloResult.Success)
        assertEquals(3, attempts.get())
    }
}
