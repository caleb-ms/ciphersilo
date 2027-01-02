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

class GoogleDriveMockServerTest {
    private lateinit var server: MockWebServer
    private val usageEvents = mutableListOf<UsageLedgerEvent>()
    private val sleeps = mutableListOf<Long>()
    private val updatedTokens = mutableListOf<Pair<String, String?>>()

    @Before
    fun setUp() {
        usageEvents.clear()
        sleeps.clear()
        updatedTokens.clear()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun createProvider(
        accessToken: String = "initial-access-token",
        refreshToken: String = "initial-refresh-token",
        tokenClient: GoogleDriveTokenClient = FakeTokenClient()
    ): GoogleDriveStorageProvider {
        val config = ProviderPresets.googleDrive(
            clientId = "test-client-id.apps.googleusercontent.com",
            accessToken = accessToken,
            refreshToken = refreshToken,
            apiBaseUrl = server.url("/").toString().trimEnd('/')
        )
        return GoogleDriveStorageProvider(
            config = config,
            tokenClient = tokenClient,
            onTokensUpdated = { access, refresh -> updatedTokens.add(access to refresh) },
            onUsageEvent = { usageEvents.add(it) },
            retryPolicy = S3RetryPolicy(maxAttempts = 3, baseDelayMs = 10L, maxDelayMs = 100L),
            sleep = { ms -> sleeps.add(ms) },
            randomUnit = { 0.5 }
        )
    }

    private class FakeTokenClient(
        private val refreshResult: CipherSiloResult<GoogleOAuthTokens> = CipherSiloResult.Success(
            GoogleOAuthTokens("rotated-access-token", "rotated-refresh-token", 3600L)
        )
    ) : GoogleDriveTokenClient {
        var refreshCalls = 0
        override suspend fun exchangeAuthorizationCode(clientId: String, code: String, codeVerifier: String, redirectUri: String) =
            error("unused")
        override suspend fun refreshAccessToken(clientId: String, refreshToken: String): CipherSiloResult<GoogleOAuthTokens> {
            refreshCalls++
            return refreshResult
        }
        override suspend fun revokeToken(token: String) = CipherSiloResult.Success(Unit)
    }

    @Test
    fun refreshesTokenOnceOn401AndPersistsUpdatedTokens() = runTest {
        val fakeTokens = FakeTokenClient()
        val provider = createProvider(tokenClient = fakeTokens)

        // First call returns 401 -> refreshes token -> retries with rotated Bearer token -> 200
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"files":[{"id":"id-vault","name":"vault.json","size":"50","appProperties":{"ciphersiloKey":"vault.json"}}]}"""
            )
        )

        val meta = (provider.headObject("vault.json") as CipherSiloResult.Success).value
        assertNotNull(meta)
        assertEquals(50L, meta!!.contentLength)
        assertEquals(1, fakeTokens.refreshCalls)
        assertEquals(listOf("rotated-access-token" to "rotated-refresh-token"), updatedTokens)

        val firstReq = server.takeRequest()
        val retryReq = server.takeRequest()
        assertEquals("Bearer initial-access-token", firstReq.getHeader("Authorization"))
        assertEquals("Bearer rotated-access-token", retryReq.getHeader("Authorization"))

        // Subsequent 401 after another call still only refreshes once and fails fast if still 401
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(401))
        val err = provider.listObjects().errorOrNull()
        assertTrue(err is CipherSiloError.AuthError.InvalidCredentials)
        assertEquals(2, fakeTokens.refreshCalls)
    }

    @Test
    fun cachesFileIdAndInvalidatesOnDeleteAnd404() = runTest {
        val provider = createProvider()

        // 1. First headObject queries by name and caches key -> fileId
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"files":[{"id":"fid-1","name":"vault.json","size":"10","appProperties":{"ciphersiloKey":"vault.json"}}]}"""
            )
        )
        assertEquals(10L, (provider.headObject("vault.json") as CipherSiloResult.Success).value!!.contentLength)
        assertTrue(server.takeRequest().path!!.contains("q="))

        // 2. Second headObject fetches directly by cached fileId (skips list query)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"id":"fid-1","name":"vault.json","size":"12","trashed":false,"appProperties":{"ciphersiloKey":"vault.json"}}"""
            )
        )
        assertEquals(12L, (provider.headObject("vault.json") as CipherSiloResult.Success).value!!.contentLength)
        assertTrue(server.takeRequest().path!!.startsWith("/drive/v3/files/fid-1"))

        // 3. Delete uses cached fileId and invalidates cache
        server.enqueue(MockResponse().setResponseCode(204))
        assertTrue(provider.deleteObject("vault.json") is CipherSiloResult.Success)
        val delReq = server.takeRequest()
        assertEquals("DELETE", delReq.method)
        assertTrue(delReq.path!!.startsWith("/drive/v3/files/fid-1"))

        // 4. Subsequent headObject re-queries (proving cache invalidated)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))
        assertNull((provider.headObject("vault.json") as CipherSiloResult.Success).value)
        assertTrue(server.takeRequest().path!!.contains("q="))
    }

    @Test
    fun listsObjectsWithNextPageTokenAndStreamsRangedGetWithIdentityEncoding() = runTest {
        val provider = createProvider()

        // First page only has an unrelated file + nextPageToken -> provider continues automatically to page 2!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"nextPageToken":"page-2","files":[
                  {"id":"f0","name":"vault.json","size":"10","appProperties":{"ciphersiloKey":"vault.json"}}
                ]}
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"files":[
                  {"id":"f1","name":"blobs/aa/one.enc","size":"99","appProperties":{"ciphersiloKey":"blobs/aa/one.enc"}}
                ]}
                """.trimIndent()
            )
        )

        val page = (provider.listObjects(prefix = "blobs/") as CipherSiloResult.Success).value
        assertEquals(listOf("blobs/aa/one.enc"), page.objects.map { it.key })
        assertNull(page.nextContinuationToken)
        assertEquals(false, page.isTruncated)
        server.takeRequest()
        assertTrue(server.takeRequest().path!!.contains("pageToken=page-2"))

        // Ranged GET uses cached f1 directly without extra query
        server.enqueue(MockResponse().setResponseCode(206).setBody("RANGE"))
        val slice = (provider.getObjectRange("blobs/aa/one.enc", ByteRange(5L, 9L))
            as CipherSiloResult.Success).value.use { it.readBytes().toString(StandardCharsets.UTF_8) }
        assertEquals("RANGE", slice)
        val rangeReq = server.takeRequest()
        assertEquals("bytes=5-9", rangeReq.getHeader("Range"))
        assertEquals("identity", rangeReq.getHeader("Accept-Encoding"))
        assertNull(rangeReq.getHeader("If-Match"))
        assertNull(rangeReq.getHeader("If-None-Match"))
        assertTrue(rangeReq.path!!.startsWith("/drive/v3/files/f1?alt=media"))
    }

    @Test
    fun uploadsSmallFileMultipartUpsertsExistingAndUsesResumableForLargeFiles() = runTest {
        val provider = createProvider()
        val small = "hello-drive".toByteArray(StandardCharsets.UTF_8)

        // 1. Create new small file: query (none) -> POST uploadType=multipart
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"fid-small","name":"vault.json","size":"11","md5Checksum":"m1"}"""))
        val createMeta = (provider.putObject("vault.json", small.size.toLong(), "application/json") {
            ByteArrayInputStream(small)
        } as CipherSiloResult.Success).value
        assertEquals("m1", createMeta.etag)
        server.takeRequest() // query
        val postReq = server.takeRequest()
        assertEquals("POST", postReq.method)
        assertTrue(postReq.path!!.contains("uploadType=multipart"))

        // 2. Upsert existing small file: skips query (cached fid-small) -> PATCH uploadType=multipart (no duplicate!)
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"fid-small","name":"vault.json","size":"11","md5Checksum":"m2"}"""))
        val updateMeta = (provider.putObject("vault.json", small.size.toLong(), "application/json") {
            ByteArrayInputStream(small)
        } as CipherSiloResult.Success).value
        assertEquals("m2", updateMeta.etag)
        val patchReq = server.takeRequest()
        assertEquals("PATCH", patchReq.method)
        assertTrue(patchReq.path!!.contains("/upload/drive/v3/files/fid-small"))
        assertTrue(patchReq.path!!.contains("uploadType=multipart"))

        // 3. Large file (> 5 MiB): query (none) -> POST uploadType=resumable -> PUT session URI
        val largeSize = 5L * 1024L * 1024L + 16L
        val largeBytes = ByteArray(largeSize.toInt()) { 0x2A }
        val sessionUrl = server.url("/resumable-session/xyz").toString()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))
        server.enqueue(MockResponse().setResponseCode(200).setHeader("Location", sessionUrl))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"fid-large","name":"blobs/bb/big.enc","size":"$largeSize","md5Checksum":"mlarge"}"""))

        val largeMeta = (provider.putObject("blobs/bb/big.enc", largeSize, "application/octet-stream") {
            ByteArrayInputStream(largeBytes)
        } as CipherSiloResult.Success).value
        assertEquals("mlarge", largeMeta.etag)
        server.takeRequest() // query
        val initReq = server.takeRequest()
        assertEquals("POST", initReq.method)
        assertTrue(initReq.path!!.contains("uploadType=resumable"))
        assertEquals(largeSize.toString(), initReq.getHeader("X-Upload-Content-Length"))
        val uploadReq = server.takeRequest()
        assertEquals("PUT", uploadReq.method)
        assertEquals("/resumable-session/xyz", uploadReq.path)
        assertEquals(largeSize, uploadReq.bodySize)
        assertTrue(usageEvents.isNotEmpty())
    }

    @Test
    fun retries429And503HonoringRetryAfterAndFailsFastOn403Quota() = runTest {
        val provider = createProvider()

        // 429 (Retry-After: 1 -> clamped to maxDelayMs=100) -> 503 -> 200
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1"))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"files":[]}"""))

        val listRes = provider.listObjects()
        assertTrue(listRes is CipherSiloResult.Success)
        assertEquals(2, sleeps.size)
        assertEquals(100L, sleeps[0])
        assertEquals(3, server.requestCount)

        // 403 storageQuotaExceeded fails fast on attempt 1
        server.enqueue(
            MockResponse().setResponseCode(403).setBody(
                """{"error":{"code":403,"message":"Quota exceeded","errors":[{"reason":"storageQuotaExceeded"}]}}"""
            )
        )
        val quotaErr = provider.listObjects().errorOrNull()
        assertTrue(quotaErr is CipherSiloError.StorageError.InsufficientRemoteStorage)
        assertEquals(4, server.requestCount)
    }
}
