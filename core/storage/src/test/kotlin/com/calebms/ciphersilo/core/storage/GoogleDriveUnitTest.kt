package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class GoogleDriveUnitTest {

    @Test
    fun pkceMatchesRfc7636VectorAndRedactsToString() {
        // Official RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, GoogleDriveOAuthHelper.computeCodeChallengeS256(verifier))

        val pkce = GoogleDriveOAuthHelper.generatePkce()
        assertEquals(64, pkce.codeVerifier.length)
        assertEquals(32, pkce.state.length)
        assertEquals("S256", pkce.challengeMethod)
        assertEquals(
            GoogleDriveOAuthHelper.computeCodeChallengeS256(pkce.codeVerifier),
            pkce.codeChallenge
        )
        assertFalse(pkce.toString().contains(pkce.codeVerifier))
        assertFalse(pkce.toString().contains(pkce.codeChallenge))
        assertFalse(pkce.toString().contains(pkce.state))

        val tokens = GoogleOAuthTokens("ya29.super-secret-access", "1//super-secret-refresh", 3600L)
        assertFalse(tokens.toString().contains("super-secret-access"))
        assertFalse(tokens.toString().contains("super-secret-refresh"))
        val redacted = GoogleDriveOAuthHelper.redactTokens(
            "Failed with Bearer ya29.super-secret-access and 1//super-secret-refresh",
            tokens.accessToken,
            tokens.refreshToken
        )
        assertFalse(redacted.contains("super-secret-access"))
        assertFalse(redacted.contains("super-secret-refresh"))
        assertTrue(redacted.contains("Bearer <redacted>"))
    }

    @Test
    fun authorizationUrlIncludesAppDataScopePkceAndOfflineAccess() {
        val pkce = GoogleDriveOAuthHelper.generatePkce()
        val url = GoogleDriveOAuthHelper.buildAuthorizationUrl(
            clientId = "12345.apps.googleusercontent.com",
            redirectUri = "http://127.0.0.1:45678/callback",
            pkce = pkce
        ).toHttpUrl()

        assertEquals("12345.apps.googleusercontent.com", url.queryParameter("client_id"))
        assertEquals("http://127.0.0.1:45678/callback", url.queryParameter("redirect_uri"))
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals(ProviderPresets.GOOGLE_DRIVE_SCOPE_APPDATA, url.queryParameter("scope"))
        assertEquals(pkce.codeChallenge, url.queryParameter("code_challenge"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals(pkce.state, url.queryParameter("state"))
        assertEquals("offline", url.queryParameter("access_type"))
        assertEquals("consent", url.queryParameter("prompt"))
    }

    @Test
    fun loopbackCallbackServerAcceptsValidCodeAndRejectsStateMismatch() = runTest {
        LoopbackOAuthCallbackServer().use { server ->
            val awaited = async(Dispatchers.IO) {
                server.awaitAuthorizationCode(expectedState = "expected-state", timeoutMs = 5_000L)
            }
            val statusCode = withContext(Dispatchers.IO) {
                val conn = URL("${server.redirectUri}?code=auth-code-123&state=expected-state")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3_000
                conn.readTimeout = 3_000
                val code = conn.responseCode
                conn.inputStream.use { it.readBytes() }
                code
            }
            assertEquals(200, statusCode)
            val res = awaited.await()
            assertEquals("auth-code-123", (res as CipherSiloResult.Success).value)
        }

        LoopbackOAuthCallbackServer().use { server ->
            val awaited = async(Dispatchers.IO) {
                server.awaitAuthorizationCode(expectedState = "expected-state", timeoutMs = 5_000L)
            }
            val statusCode = withContext(Dispatchers.IO) {
                val conn = URL("${server.redirectUri}?code=evil-code&state=wrong-state")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3_000
                conn.readTimeout = 3_000
                val code = conn.responseCode
                conn.errorStream?.use { it.readBytes() }
                code
            }
            assertEquals(400, statusCode)
            val res = awaited.await()
            assertTrue(res is CipherSiloResult.Failure)
            assertEquals("STATE_MISMATCH", res.errorOrNull()!!.diagnosticCode)
        }
    }

    @Test
    fun mapsDriveErrorsAndRetryabilityCleanly() {
        val quotaJson = """
            {"error":{"code":403,"message":"The user's Drive storage quota has been exceeded.","errors":[{"reason":"storageQuotaExceeded"}]}}
        """.trimIndent()
        val quotaErr = GoogleDriveStorageProvider.parseDriveError(403, quotaJson, "blobs/a.enc")
        assertTrue(quotaErr is CipherSiloError.StorageError.InsufficientRemoteStorage)
        assertFalse(isTransientRetryable(quotaErr))

        val deniedJson = """
            {"error":{"code":403,"message":"Insufficient Permission","errors":[{"reason":"insufficientPermissions"}]}}
        """.trimIndent()
        val deniedErr = GoogleDriveStorageProvider.parseDriveError(403, deniedJson, "blobs/a.enc")
        assertTrue(deniedErr is CipherSiloError.AuthError.AccessDenied)
        assertFalse(isTransientRetryable(deniedErr))

        val notFoundErr = GoogleDriveStorageProvider.parseDriveError(404, "", "blobs/missing.enc")
        assertTrue(notFoundErr is CipherSiloError.StorageError.ObjectNotFound)
        assertFalse(isTransientRetryable(notFoundErr))

        val err401 = GoogleDriveStorageProvider.parseDriveError(401, "", "vault.json")
        assertTrue(err401 is CipherSiloError.AuthError.InvalidCredentials)
        assertFalse(isTransientRetryable(err401))

        assertTrue(isTransientRetryable(GoogleDriveStorageProvider.parseDriveError(429, "", "a")))
        assertTrue(isTransientRetryable(GoogleDriveStorageProvider.parseDriveError(503, "", "a")))
    }
}
