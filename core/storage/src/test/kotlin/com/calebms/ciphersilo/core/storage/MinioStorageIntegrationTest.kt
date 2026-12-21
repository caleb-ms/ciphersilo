package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Random
import java.util.UUID

/**
 * Integration tests executed against a live disposable MinIO S3 server (`http://127.0.0.1:9000`).
 * Never uses real cloud credentials or buckets.
 *
 * Set `CIPHERSILO_REQUIRE_MINIO=true` (used in CI and local M2 verification) to fail instead of
 * skipping if MinIO is unreachable.
 */
class MinioStorageIntegrationTest {

    private val endpoint = System.getenv("CIPHERSILO_MINIO_ENDPOINT") ?: "http://127.0.0.1:9000"
    private val accessKey = System.getenv("CIPHERSILO_MINIO_ACCESS_KEY") ?: "minioadmin"
    private val secretKey = System.getenv("CIPHERSILO_MINIO_SECRET_KEY") ?: "minioadmin"
    private val requireMinio = System.getenv("CIPHERSILO_REQUIRE_MINIO") == "true"

    private val usageEvents = mutableListOf<UsageLedgerEvent>()
    private val wireViolations = mutableListOf<String>()

    private lateinit var bucketName: String
    private lateinit var provider: OkHttpS3StorageProvider
    private lateinit var baseClient: OkHttpClient

    @Before
    fun setUp() {
        usageEvents.clear()
        wireViolations.clear()

        val reachable = isMinioHealthy()
        if (requireMinio) {
            assertTrue("MinIO is required at $endpoint/minio/health/live but is unreachable", reachable)
        } else {
            assumeTrue("MinIO not running at $endpoint; skipping integration test", reachable)
        }

        bucketName = "ciphersilo-it-${UUID.randomUUID().toString().take(8)}"
        val creds = StorageCredentials(accessKey, secretKey)
        val config = ProviderPresets.customS3(
            endpointUrl = endpoint,
            bucketName = bucketName,
            region = "us-east-1",
            credentials = creds
        )

        // Record & assert wire-level Guardrail #2 invariants on EVERY HTTP request sent to MinIO.
        baseClient = OkHttpClient.Builder()
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                if (req.header("If-Match") != null) {
                    wireViolations.add("If-Match sent on ${req.method} ${req.url}")
                }
                if (req.header("If-None-Match") != null) {
                    wireViolations.add("If-None-Match sent on ${req.method} ${req.url}")
                }
                if (req.header("Range") != null) {
                    val auth = req.header("Authorization").orEmpty()
                    val signedHeaders = Regex("SignedHeaders=([^,]+)").find(auth)?.groupValues?.getOrNull(1).orEmpty()
                    if (signedHeaders.split(';').contains("range")) {
                        wireViolations.add("Range header was signed on ${req.method} ${req.url}")
                    }
                    if (req.header("Accept-Encoding") != "identity") {
                        wireViolations.add("Missing Accept-Encoding: identity on ranged GET ${req.url}")
                    }
                }
                chain.proceed(req)
            }
            .build()

        createDisposableBucket(config)

        provider = OkHttpS3StorageProvider(
            config = config,
            baseHttpClient = baseClient,
            onUsageEvent = { usageEvents.add(it) }
        )
    }

    @Test
    fun endToEndMinioCrudResumableMultipartRangePaginationDeleteAndLedger() = runTest {
        // 1. Empty bucket probe detects no vault.json.
        val emptyProbe = (provider.probeBucket() as CipherSiloResult.Success).value
        assertTrue(emptyProbe.bucketReachable)
        assertFalse(emptyProbe.existingVaultDetected)

        // 2. Upload vault.json -> probe detects existing vault; HEAD & GET round-trip.
        val vaultJson = """{"version":1,"vaultId":"it-test"}""".toByteArray(StandardCharsets.UTF_8)
        assertTrue(
            provider.putObject("vault.json", vaultJson.size.toLong(), "application/json") {
                ByteArrayInputStream(vaultJson)
            } is CipherSiloResult.Success
        )
        val existingProbe = (provider.probeBucket() as CipherSiloResult.Success).value
        assertTrue(existingProbe.existingVaultDetected)

        val head = (provider.headObject("vault.json") as CipherSiloResult.Success).value
        assertNotNull(head)
        assertEquals(vaultJson.size.toLong(), head!!.contentLength)

        val gotVault = (provider.getObject("vault.json") as CipherSiloResult.Success).value
            .use { it.readBytes() }
        assertArrayEquals(vaultJson, gotVault)

        // 3. 10 MiB resumable multipart upload: simulate crash after Part 1, then resume!
        val blobSize = 10 * 1024 * 1024
        val payload = ByteArray(blobSize).also { Random(77L).nextBytes(it) }
        val blobKey = "blobs/aa/0123456789abcdef0123456789abcdef.enc"
        val uploader = ResumableMultipartUploader()

        var savedUploadId: String? = null
        val savedParts = mutableMapOf<Int, String>()
        val firstRun = try {
            uploader.uploadEncryptedBlob(
                storage = provider,
                key = blobKey,
                totalEncryptedSize = payload.size.toLong(),
                encryptedStream = ByteArrayInputStream(payload),
                listener = object : MultipartCheckpointListener {
                    override suspend fun onUploadInitiated(uploadId: String) {
                        savedUploadId = uploadId
                    }

                    override suspend fun onPartUploaded(partNumber: Int, etag: String) {
                        savedParts[partNumber] = etag
                        if (partNumber == 1) {
                            throw SimulatedCrashException()
                        }
                    }
                }
            )
            false
        } catch (_: SimulatedCrashException) {
            true
        }
        assertTrue("Expected simulated crash after part 1", firstRun)
        assertNotNull(savedUploadId)
        assertEquals(setOf(1), savedParts.keys)

        // Resume upload from saved checkpoint (skips Part 1, uploads only Part 2, completes).
        var resumedPartsUploaded = mutableListOf<Int>()
        val resumeResult = uploader.uploadEncryptedBlob(
            storage = provider,
            key = blobKey,
            totalEncryptedSize = payload.size.toLong(),
            encryptedStream = ByteArrayInputStream(payload),
            existingCheckpoint = MultipartCheckpoint(savedUploadId!!, savedParts.toMap()),
            listener = object : MultipartCheckpointListener {
                override suspend fun onUploadInitiated(uploadId: String) = Unit
                override suspend fun onPartUploaded(partNumber: Int, etag: String) {
                    resumedPartsUploaded.add(partNumber)
                }
            }
        )
        assertTrue("Resume upload failed: $resumeResult", resumeResult is CipherSiloResult.Success)
        assertEquals(listOf(2), resumedPartsUploaded)

        // Verify downloaded 10 MiB blob matches bit-for-bit.
        val downloadedBlob = (provider.getObject(blobKey) as CipherSiloResult.Success).value
            .use { it.readBytes() }
        assertArrayEquals(payload, downloadedBlob)

        // 4. Ranged GET verification (chunk 0 + tail slice).
        val chunk0Slice = (provider.getObjectRange(blobKey, ByteRange(32L, 4_194_351L))
            as CipherSiloResult.Success).value.use { it.readBytes() }
        assertArrayEquals(payload.copyOfRange(32, 4_194_352), chunk0Slice)

        val tailSlice = (provider.getObjectRange(blobKey, ByteRange(blobSize - 256L, blobSize - 1L))
            as CipherSiloResult.Success).value.use { it.readBytes() }
        assertArrayEquals(payload.copyOfRange(blobSize - 256, blobSize), tailSlice)

        // 5. listObjects pagination with maxKeys = 2 across 5 small objects.
        val pageKeys = (1..5).map { "blobs/bb/item0$it.enc" }
        for (k in pageKeys) {
            val data = k.toByteArray(StandardCharsets.UTF_8)
            assertTrue(
                provider.putObject(k, data.size.toLong()) { ByteArrayInputStream(data) }
                    is CipherSiloResult.Success
            )
        }
        val listed = mutableListOf<String>()
        var token: String? = null
        var pageCount = 0
        do {
            val page = (provider.listObjects(prefix = "blobs/bb/", maxKeys = 2, continuationToken = token)
                as CipherSiloResult.Success).value
            listed.addAll(page.objects.map { it.key })
            token = if (page.isTruncated) page.nextContinuationToken else null
            pageCount++
        } while (token != null)
        assertTrue("Expected pagination across >= 3 pages", pageCount >= 3)
        assertEquals(pageKeys.sorted(), listed.sorted())

        // 6. Batch deleteObjects with Content-MD5.
        val deleted = (provider.deleteObjects(pageKeys) as CipherSiloResult.Success).value
        assertEquals(pageKeys.sorted(), deleted.sorted())
        assertNull((provider.headObject(pageKeys.first()) as CipherSiloResult.Success).value)

        // Clean up vault.json & 10 MiB blob.
        assertTrue(provider.deleteObjects(listOf("vault.json", blobKey)) is CipherSiloResult.Success)

        // 7. Tier 1 UsageLedgerInterceptor verification.
        assertTrue(usageEvents.any { it.opClass == OperationClass.CLASS_A })
        assertTrue(usageEvents.any { it.opClass == OperationClass.CLASS_B })
        assertTrue(usageEvents.any { it.opClass == OperationClass.FREE })
        val totalUp = usageEvents.sumOf { it.bytesUp }
        val totalDown = usageEvents.sumOf { it.bytesDown }
        assertTrue("Expected bytesUp >= 10 MiB, got $totalUp", totalUp >= blobSize.toLong())
        assertTrue("Expected bytesDown >= 10 MiB, got $totalDown", totalDown >= blobSize.toLong())

        // 8. Zero wire-level guardrail violations.
        assertTrue("Wire guardrail violations: $wireViolations", wireViolations.isEmpty())
    }

    private fun isMinioHealthy(): Boolean = try {
        val client = OkHttpClient()
        val req = Request.Builder().url("$endpoint/minio/health/live").get().build()
        client.newCall(req).execute().use { it.isSuccessful }
    } catch (_: Throwable) {
        false
    }

    private fun createDisposableBucket(config: com.calebms.ciphersilo.core.model.BucketConfig) {
        val built = S3UrlBuilder.buildUrl(config, key = null)
        val signed = AwsSigV4Signer.sign(
            method = "PUT",
            canonicalUriPath = built.canonicalPath,
            queryParams = emptyList(),
            headersToSign = mapOf("host" to built.hostHeader),
            payloadHashHex = AwsSigV4Signer.EMPTY_PAYLOAD_SHA256,
            credentials = config.credentials,
            region = config.region,
            timestampUtc = Instant.now()
        )
        val req = Request.Builder()
            .url(built.fullUrl)
            .header("Host", built.hostHeader)
            .header("x-amz-date", signed.amzDate)
            .header("x-amz-content-sha256", signed.contentSha256)
            .header("Authorization", signed.authorization)
            .put(ByteArray(0).toRequestBody())
            .build()
        baseClient.newCall(req).execute().use { response ->
            assertTrue("Failed to create test bucket (HTTP ${response.code})", response.isSuccessful)
        }
    }

    private class SimulatedCrashException : RuntimeException("Simulated process death after part 1")
}
