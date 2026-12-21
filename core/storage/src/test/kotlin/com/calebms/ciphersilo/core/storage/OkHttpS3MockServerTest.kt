package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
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
import java.nio.charset.StandardCharsets

class OkHttpS3MockServerTest {
    private lateinit var server: MockWebServer
    private lateinit var provider: OkHttpS3StorageProvider
    private val usageEvents = mutableListOf<UsageLedgerEvent>()

    @Before
    fun setUp() {
        usageEvents.clear()
        server = MockWebServer()
        server.start()
        val config = ProviderPresets.customS3(
            endpointUrl = server.url("/").toString().trimEnd('/'),
            bucketName = "mock-bucket",
            credentials = StorageCredentials("minioadmin", "minioadmin")
        )
        provider = OkHttpS3StorageProvider(
            config = config,
            onUsageEvent = { usageEvents.add(it) }
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun clockSkewErrorMapsToActionableMessage() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody(
                    """
                    <Error>
                      <Code>RequestTimeTooSkewed</Code>
                      <Message>The difference between the request time and the current time is too large.</Message>
                    </Error>
                    """.trimIndent()
                )
        )
        val result = provider.listObjects(maxKeys = 1)
        assertTrue(result is CipherSiloResult.Failure)
        val err = result.errorOrNull()
        assertTrue(err is CipherSiloError.AuthError.ClockSkew)
        assertTrue(err!!.message.contains("date & time", ignoreCase = true))
    }

    @Test
    fun batchDeleteSendsContentMd5AndFallsBackOn501() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(501)
                .setBody("<Error><Code>NotImplemented</Code><Message>No batch delete</Message></Error>")
        )
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(204))

        val result = provider.deleteObjects(listOf("blobs/aa/1.enc", "blobs/bb/2.enc"))
        assertTrue(result is CipherSiloResult.Success)
        assertEquals(listOf("blobs/aa/1.enc", "blobs/bb/2.enc"), (result as CipherSiloResult.Success).value)

        val batchReq = server.takeRequest()
        assertEquals("POST", batchReq.method)
        val expectedMd5 = AwsSigV4Signer.md5Base64(batchReq.body.readByteArray())
        assertEquals(expectedMd5, batchReq.getHeader("Content-MD5"))

        val single1 = server.takeRequest()
        val single2 = server.takeRequest()
        assertEquals("DELETE", single1.method)
        assertEquals("DELETE", single2.method)
    }

    @Test
    fun getObjectRangeLeavesRangeUnsignedAndSetsIdentityEncoding() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setBody("0123456789")
        )

        val stream = (provider.getObjectRange("blobs/aa/file.enc", ByteRange(32L, 41L))
            as CipherSiloResult.Success).value
        val content = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertEquals("0123456789", content)

        val req = server.takeRequest()
        assertEquals("bytes=32-41", req.getHeader("Range"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertNull(req.getHeader("If-Match"))
        assertNull(req.getHeader("If-None-Match"))

        val auth = req.getHeader("Authorization")
        assertNotNull(auth)
        val signedHeaders = Regex("SignedHeaders=([^,]+)").find(auth!!)!!.groupValues[1]
        assertFalse("Range must not be signed in SigV4", signedHeaders.split(';').contains("range"))
    }

    @Test(expected = IllegalStateException::class)
    fun usageLedgerInterceptorBlocksIfMatchHeader() {
        server.enqueue(MockResponse().setResponseCode(200))
        val client = OkHttpClient.Builder()
            .addInterceptor(UsageLedgerInterceptor { })
            .build()
        val req = Request.Builder()
            .url(server.url("/test"))
            .header("If-Match", "\"etag123\"")
            .build()
        client.newCall(req).execute().close()
    }

    @Test
    fun mapsSpecificS3ErrorCodesWithDiagnostics() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>SignatureDoesNotMatch</Code><Message>Signature mismatch</Message></Error>")
        )
        val sigErr = provider.listObjects(maxKeys = 1).errorOrNull()
        assertTrue(sigErr is CipherSiloError.AuthError.InvalidCredentials)
        assertEquals("SignatureDoesNotMatch", sigErr!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>InvalidAccessKeyId</Code><Message>Unknown key</Message></Error>")
        )
        val keyErr = provider.listObjects(maxKeys = 1).errorOrNull()
        assertTrue(keyErr is CipherSiloError.AuthError.InvalidCredentials)
        assertEquals("InvalidAccessKeyId", keyErr!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("<Error><Code>AuthorizationHeaderMalformed</Code><Message>Wrong region</Message></Error>")
        )
        val regionErr = provider.listObjects(maxKeys = 1).errorOrNull()
        assertTrue(regionErr is CipherSiloError.AuthError.RegionMismatch)
        assertEquals("AuthorizationHeaderMalformed", regionErr!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("<Error><Code>AccessDenied</Code><Message>Denied</Message></Error>")
        )
        val deniedErr = provider.listObjects(maxKeys = 1).errorOrNull()
        assertTrue(deniedErr is CipherSiloError.AuthError.AccessDenied)
        assertEquals("AccessDenied", deniedErr!!.diagnosticCode)

        server.enqueue(
            MockResponse().setResponseCode(404)
                .setBody("<Error><Code>NoSuchBucket</Code><Message>Missing bucket</Message></Error>")
        )
        val bucketErr = provider.listObjects(maxKeys = 1).errorOrNull()
        assertTrue(bucketErr is CipherSiloError.StorageError.BucketNotFound)
        assertEquals("NoSuchBucket", bucketErr!!.diagnosticCode)
    }
}
