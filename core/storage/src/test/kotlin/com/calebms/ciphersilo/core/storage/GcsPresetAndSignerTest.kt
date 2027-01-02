package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.StorageCredentials
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class GcsPresetAndSignerTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun gcsPresetUsesStorageGoogleApisPathStyleAndAutoRegion() {
        val creds = StorageCredentials("GOOG1EEXAMPLEKEY", "secret-hmac-value")
        val config = ProviderPresets.gcs(bucketName = "my-private-gcs-bucket", credentials = creds)

        assertEquals(ProviderPreset.GCS, config.preset)
        assertEquals("https://storage.googleapis.com", config.endpointUrl)
        assertEquals("auto", config.region)
        assertEquals(AddressingStyle.PATH_STYLE, config.addressingStyle)

        val built = S3UrlBuilder.buildUrl(config, "blobs/aa/chunk.enc")
        assertEquals(
            "https://storage.googleapis.com/my-private-gcs-bucket/blobs/aa/chunk.enc",
            built.fullUrl
        )
        assertEquals("storage.googleapis.com", built.hostHeader)

        val regional = ProviderPresets.gcs(
            bucketName = "eu-bucket",
            credentials = creds,
            region = "europe-west1"
        )
        assertEquals("europe-west1", regional.region)
        assertEquals(AddressingStyle.PATH_STYLE, regional.addressingStyle)
    }

    @Test
    fun gcsRangedGetListHeadUploadPartAndErrorMapping() = runTest {
        val config = ProviderPresets.gcs(
            bucketName = "gcs-test-bucket",
            credentials = StorageCredentials("GOOG1ETEST", "TESTSECRET"),
            endpointUrl = server.url("/").toString().trimEnd('/')
        )
        val provider = OkHttpS3StorageProvider(config = config)

        // 1. ListObjectsV2
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    <ListBucketResult>
                      <Name>gcs-test-bucket</Name>
                      <IsTruncated>false</IsTruncated>
                      <Contents>
                        <Key>vault.json</Key>
                        <Size>123</Size>
                        <ETag>"abc123"</ETag>
                      </Contents>
                    </ListBucketResult>
                    """.trimIndent()
                )
        )
        val page = (provider.listObjects(maxKeys = 10) as CipherSiloResult.Success).value
        assertEquals(1, page.objects.size)
        assertEquals("vault.json", page.objects.first().key)
        val listReq = server.takeRequest()
        assertTrue(listReq.path!!.startsWith("/gcs-test-bucket"))
        assertNull(listReq.getHeader("If-Match"))
        assertNull(listReq.getHeader("If-None-Match"))

        // 2. HEAD
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", "123")
                .setHeader("ETag", "\"abc123\"")
        )
        val meta = (provider.headObject("vault.json") as CipherSiloResult.Success).value
        assertNotNull(meta)
        assertEquals(123L, meta!!.contentLength)
        val headReq = server.takeRequest()
        assertEquals("HEAD", headReq.method)
        assertEquals("/gcs-test-bucket/vault.json", headReq.path)

        // 3. UploadPart
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("ETag", "\"part-etag-1\"")
        )
        val payload = "encrypted-part-bytes".toByteArray(StandardCharsets.UTF_8)
        val part = (provider.uploadPart(
            key = "blobs/aa/big.enc",
            uploadId = "gcs-upload-id",
            partNumber = 1,
            contentLength = payload.size.toLong(),
            bodyProvider = { ByteArrayInputStream(payload) }
        ) as CipherSiloResult.Success).value
        assertEquals(1, part.partNumber)
        assertEquals("part-etag-1", part.etag)
        val partReq = server.takeRequest()
        assertEquals("PUT", partReq.method)
        assertTrue(partReq.path!!.contains("/gcs-test-bucket/blobs/aa/big.enc"))
        assertNull(partReq.getHeader("If-Match"))
        assertNull(partReq.getHeader("If-None-Match"))

        // 4. Ranged GET: unsigned Range + Accept-Encoding: identity
        server.enqueue(MockResponse().setResponseCode(206).setBody("slice"))
        val slice = (provider.getObjectRange("blobs/aa/big.enc", ByteRange(10L, 14L))
            as CipherSiloResult.Success).value.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertEquals("slice", slice)
        val rangeReq = server.takeRequest()
        assertEquals("bytes=10-14", rangeReq.getHeader("Range"))
        assertEquals("identity", rangeReq.getHeader("Accept-Encoding"))
        val auth = rangeReq.getHeader("Authorization")!!
        val signedHeaders = Regex("SignedHeaders=([^,]+)").find(auth)!!.groupValues[1]
        assertFalse("Range must remain unsigned for GCS HMAC", signedHeaders.split(';').contains("range"))

        // 5. GCS 403 InvalidSecurity & AccessDenied & SignatureDoesNotMatch & 404 NoSuchBucket
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>InvalidSecurity</Code><Message>HMAC key not found</Message></Error>")
        )
        val invalidSec = provider.listObjects().errorOrNull()
        assertTrue(invalidSec is CipherSiloError.AuthError.InvalidCredentials)
        assertEquals("InvalidSecurity", invalidSec!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>AccessDenied</Code><Message>Caller does not have storage.objects.list</Message></Error>")
        )
        val denied = provider.listObjects().errorOrNull()
        assertTrue(denied is CipherSiloError.AuthError.AccessDenied)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>SignatureDoesNotMatch</Code><Message>Signature mismatch</Message></Error>")
        )
        val sigMismatch = provider.listObjects().errorOrNull()
        assertTrue(sigMismatch is CipherSiloError.AuthError.InvalidCredentials)
        assertEquals("SignatureDoesNotMatch", sigMismatch!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(404)
                .setBody("<Error><Code>NoSuchBucket</Code><Message>The specified bucket does not exist.</Message></Error>")
        )
        val noBucket = provider.listObjects().errorOrNull()
        assertTrue(noBucket is CipherSiloError.StorageError.BucketNotFound)
    }
}
