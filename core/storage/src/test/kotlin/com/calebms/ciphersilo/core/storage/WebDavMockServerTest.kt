package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class WebDavMockServerTest {
    private lateinit var server: MockWebServer
    private val usageEvents = mutableListOf<UsageLedgerEvent>()
    private val sleeps = mutableListOf<Long>()

    @Before
    fun setUp() {
        usageEvents.clear()
        sleeps.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createProvider(subfolder: String = "CipherSilo"): WebDavStorageProvider {
        val config = ProviderPresets.webDav(
            baseUrl = server.url("/dav").toString().trimEnd('/'),
            username = "tester",
            password = "secret-app-password",
            subfolder = subfolder,
            allowInsecureHttp = true
        )
        return WebDavStorageProvider(
            config = config,
            allowInsecureHttp = true,
            onUsageEvent = { usageEvents.add(it) },
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 10L, maxDelayMs = 100L),
            sleep = { ms -> sleeps.add(ms) },
            randomUnit = { 0.5 }
        )
    }

    @Test
    fun createsParentCollectionsAndUploadsAtomicallyViaTmpPutAndMove() = runTest {
        val provider = createProvider(subfolder = "CipherSilo")
        val payload = "encrypted-blob-payload".toByteArray(StandardCharsets.UTF_8)

        // MKCOL CipherSilo (405 already exists), CipherSilo/blobs (201), CipherSilo/blobs/aa (201)
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(201))
        // PUT .tmp sibling
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"etag-tmp\""))
        // MOVE .tmp -> final target
        server.enqueue(MockResponse().setResponseCode(204).setHeader("ETag", "\"etag-final\""))

        val result = provider.putObject(
            key = "blobs/aa/item.enc",
            contentLength = payload.size.toLong(),
            bodyProvider = { ByteArrayInputStream(payload) }
        )
        assertTrue(result is CipherSiloResult.Success)
        assertEquals("etag-final", (result as CipherSiloResult.Success).value.etag)

        val mk1 = server.takeRequest()
        val mk2 = server.takeRequest()
        val mk3 = server.takeRequest()
        assertEquals("MKCOL", mk1.method)
        assertEquals("/dav/CipherSilo/", mk1.path)
        assertEquals("MKCOL", mk2.method)
        assertEquals("/dav/CipherSilo/blobs/", mk2.path)
        assertEquals("MKCOL", mk3.method)
        assertEquals("/dav/CipherSilo/blobs/aa/", mk3.path)

        val putReq = server.takeRequest()
        assertEquals("PUT", putReq.method)
        assertTrue(putReq.path!!.contains("/dav/CipherSilo/blobs/aa/item.enc.ciphersilo-"))
        assertTrue(putReq.path!!.endsWith(".tmp"))
        assertEquals(payload.toString(StandardCharsets.UTF_8), putReq.body.readUtf8())
        assertNull(putReq.getHeader("If-Match"))
        assertNull(putReq.getHeader("If-None-Match"))

        val moveReq = server.takeRequest()
        assertEquals("MOVE", moveReq.method)
        assertEquals("T", moveReq.getHeader("Overwrite"))
        assertTrue(moveReq.getHeader("Destination")!!.endsWith("/dav/CipherSilo/blobs/aa/item.enc"))
        assertNotNull(moveReq.getHeader("Authorization"))
        assertTrue(usageEvents.isNotEmpty())
        assertEquals(payload.size.toLong(), usageEvents.sumOf { it.bytesUp })
    }

    @Test
    fun fallsBackToDirectPutWhenServerRejectsMove() = runTest {
        val provider = createProvider(subfolder = "")
        val payload = "fallback-data".toByteArray(StandardCharsets.UTF_8)

        // PUT .tmp -> 201, MOVE -> 405 Method Not Allowed, cleanup DELETE .tmp -> 204, direct PUT -> 201
        server.enqueue(MockResponse().setResponseCode(201))
        server.enqueue(MockResponse().setResponseCode(405))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(MockResponse().setResponseCode(201).setHeader("ETag", "\"direct\""))

        val result = provider.putObject(
            key = "vault.json",
            contentLength = payload.size.toLong(),
            bodyProvider = { ByteArrayInputStream(payload) }
        )
        assertTrue(result is CipherSiloResult.Success)
        assertEquals("direct", (result as CipherSiloResult.Success).value.etag)

        assertEquals("PUT", server.takeRequest().method)
        assertEquals("MOVE", server.takeRequest().method)
        val cleanup = server.takeRequest()
        assertEquals("DELETE", cleanup.method)
        assertTrue(cleanup.path!!.endsWith(".tmp"))
        val directPut = server.takeRequest()
        assertEquals("PUT", directPut.method)
        assertEquals("/dav/vault.json", directPut.path)
        assertEquals("fallback-data", directPut.body.readUtf8())
    }

    @Test
    fun rangedGetSendsIdentityEncodingAndReturnsExactSlice() = runTest {
        val provider = createProvider(subfolder = "CipherSilo")
        server.enqueue(MockResponse().setResponseCode(206).setBody("BCDE"))

        val stream = (provider.getObjectRange("blobs/aa/file.enc", ByteRange(1L, 4L))
            as CipherSiloResult.Success).value
        val content = stream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertEquals("BCDE", content)

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("bytes=1-4", req.getHeader("Range"))
        assertEquals("identity", req.getHeader("Accept-Encoding"))
        assertEquals(4L, usageEvents.sumOf { it.bytesDown })
    }

    @Test
    fun retriesTransient503AndFailsFastOn401And507() = runTest {
        val provider = createProvider(subfolder = "")

        // 503 -> 503 -> 200 succeeds after 2 retries
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Length", "77"))

        val headRes = provider.headObject("vault.json")
        assertTrue(headRes is CipherSiloResult.Success)
        assertEquals(77L, (headRes as CipherSiloResult.Success).value!!.contentLength)
        assertEquals(2, sleeps.size)
        assertEquals(3, server.requestCount)

        // 401 fails fast on attempt 1 (no retries, no leaked password)
        server.enqueue(MockResponse().setResponseCode(401).setStatus("HTTP/1.1 401 Unauthorized secret-app-password"))
        val err401 = provider.headObject("vault.json").errorOrNull()
        assertTrue(err401 is CipherSiloError.AuthError.InvalidCredentials)
        assertTrue(!err401!!.message.contains("secret-app-password"))
        assertEquals(4, server.requestCount)

        // 507 fails fast on attempt 1
        server.enqueue(MockResponse().setResponseCode(507))
        val err507 = provider.headObject("vault.json").errorOrNull()
        assertTrue("Expected InsufficientRemoteStorage but got $err507", err507 is CipherSiloError.StorageError.InsufficientRemoteStorage)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun listObjectsWalksCollectionsAndTreats404PrefixAsEmpty() = runTest {
        val provider = createProvider(subfolder = "CipherSilo")

        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <d:multistatus xmlns:d="DAV:">
                  <d:response>
                    <d:href>/dav/CipherSilo/blobs/</d:href>
                    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                  </d:response>
                  <d:response>
                    <d:href>/dav/CipherSilo/blobs/aa/</d:href>
                    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
                  </d:response>
                </d:multistatus>
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(207).setBody(
                """
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/dav/CipherSilo/blobs/aa/</D:href>
                    <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/CipherSilo/blobs/aa/one.enc</D:href>
                    <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>12</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/dav/CipherSilo/blobs/aa/one.enc.ciphersilo-deadbeef.tmp</D:href>
                    <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>5</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>
                """.trimIndent()
            )
        )

        val page = (provider.listObjects(prefix = "blobs/") as CipherSiloResult.Success).value
        assertEquals(1, page.objects.size)
        assertEquals("blobs/aa/one.enc", page.objects[0].key)
        assertEquals(12L, page.objects[0].contentLength)

        server.enqueue(MockResponse().setResponseCode(404))
        val emptyPage = (provider.listObjects(prefix = "missing/") as CipherSiloResult.Success).value
        assertTrue(emptyPage.objects.isEmpty())
    }
}
