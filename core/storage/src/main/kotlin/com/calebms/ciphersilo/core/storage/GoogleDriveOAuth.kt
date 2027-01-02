package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.random.Random

/**
 * Scope/space configuration for [GoogleDriveStorageProvider].
 *
 * Defaults strictly to the non-sensitive hidden `drive.appdata` scope so CipherSilo can only see
 * its own encrypted vault — never personal Drive files. Switching to `drive.file` later only
 * requires supplying a different [GoogleDriveSpaceConfig].
 */
data class GoogleDriveSpaceConfig(
    val scope: String = ProviderPresets.GOOGLE_DRIVE_SCOPE_APPDATA,
    val space: String = ProviderPresets.GOOGLE_DRIVE_SPACE_APPDATA,
    val parentId: String = ProviderPresets.GOOGLE_DRIVE_SPACE_APPDATA
) {
    companion object {
        fun appDataFolder(): GoogleDriveSpaceConfig = GoogleDriveSpaceConfig()

        fun forRegion(region: String): GoogleDriveSpaceConfig {
            val clean = region.trim()
            return if (clean.isEmpty() || clean == ProviderPresets.GOOGLE_DRIVE_SPACE_APPDATA) {
                appDataFolder()
            } else {
                GoogleDriveSpaceConfig(
                    scope = "https://www.googleapis.com/auth/drive.file",
                    space = "drive",
                    parentId = clean
                )
            }
        }
    }
}

/**
 * PKCE parameters with redacted [toString] so verifiers and state cannot leak into logs.
 */
data class PkceParams(
    val codeVerifier: String,
    val codeChallenge: String,
    val state: String,
    val challengeMethod: String = "S256"
) {
    override fun toString(): String =
        "PkceParams(codeVerifier=<redacted>, codeChallenge=<redacted>, state=<redacted>, challengeMethod=$challengeMethod)"
}

/**
 * OAuth 2.0 tokens with redacted [toString] so bearer/refresh tokens never leak into logs.
 */
data class GoogleOAuthTokens(
    val accessToken: String,
    val refreshToken: String?,
    val expiresInSeconds: Long,
    val scope: String? = null
) {
    override fun toString(): String =
        "GoogleOAuthTokens(accessToken=<redacted>, hasRefreshToken=${!refreshToken.isNullOrBlank()}, expiresInSeconds=$expiresInSeconds, scope=$scope)"
}

object GoogleDriveOAuthHelper {
    const val DEFAULT_AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    const val DEFAULT_TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    const val DEFAULT_REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"

    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
    private val URL_ENCODER = Base64.getUrlEncoder().withoutPadding()

    fun generatePkce(random: SecureRandom = SecureRandom()): PkceParams {
        val verifierBytes = ByteArray(48)
        random.nextBytes(verifierBytes)
        val verifier = URL_ENCODER.encodeToString(verifierBytes) // 64 URL-safe chars

        val stateBytes = ByteArray(24)
        random.nextBytes(stateBytes)
        val state = URL_ENCODER.encodeToString(stateBytes) // 32 URL-safe chars

        return PkceParams(
            codeVerifier = verifier,
            codeChallenge = computeCodeChallengeS256(verifier),
            state = state,
            challengeMethod = "S256"
        )
    }

    /**
     * Pure RFC 7636 S256 code challenge calculation: `BASE64URL(SHA256(ASCII(code_verifier)))`.
     */
    fun computeCodeChallengeS256(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
        return URL_ENCODER.encodeToString(digest)
    }

    fun buildAuthorizationUrl(
        clientId: String,
        redirectUri: String,
        pkce: PkceParams,
        scope: String = ProviderPresets.GOOGLE_DRIVE_SCOPE_APPDATA,
        authEndpoint: String = DEFAULT_AUTH_ENDPOINT
    ): String {
        require(clientId.isNotBlank()) { "Google Drive OAuth Client ID must not be blank." }
        return authEndpoint.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", clientId.trim())
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", scope)
            .addQueryParameter("code_challenge", pkce.codeChallenge)
            .addQueryParameter("code_challenge_method", pkce.challengeMethod)
            .addQueryParameter("state", pkce.state)
            .addQueryParameter("access_type", "offline")
            .addQueryParameter("prompt", "consent")
            .build()
            .toString()
    }

    fun redactTokens(message: String, vararg secrets: String?): String {
        var out = BEARER_REGEX.replace(message, "Bearer <redacted>")
        for (secret in secrets) {
            if (!secret.isNullOrBlank() && secret.length >= 6) {
                out = out.replace(secret, "<redacted>")
            }
        }
        return out
    }
}

/**
 * Ephemeral localhost HTTP loopback redirect server for OAuth 2.0 PKCE sign-in using the system
 * browser / Custom Tabs — zero Google Play Services and zero WebView.
 */
class LoopbackOAuthCallbackServer(
    port: Int = 0
) : Closeable {
    private val serverSocket = ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"))

    val localPort: Int get() = serverSocket.localPort
    val redirectUri: String get() = "http://127.0.0.1:$localPort/callback"

    suspend fun awaitAuthorizationCode(
        expectedState: String,
        timeoutMs: Long = 180_000L
    ): CipherSiloResult<String> = withContext(Dispatchers.IO) {
        try {
            serverSocket.soTimeout = timeoutMs.coerceIn(1_000L, 600_000L).toInt()
            serverSocket.accept().use { client ->
                client.soTimeout = 10_000
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
                val requestLine = reader.readLine().orEmpty()
                // Drain headers lightly so browser receives the HTML response cleanly.
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                }

                val target = requestLine.split(' ').getOrNull(1).orEmpty()
                val query = target.substringAfter('?', "")
                val params = parseQueryParams(query)

                val oauthError = params["error"]
                val code = params["code"]
                val state = params["state"]

                val (ok, htmlBody, result) = when {
                    !oauthError.isNullOrBlank() -> Triple(
                        false,
                        completionHtml(
                            title = "Sign-in cancelled",
                            body = "Authorization was not completed. You can close this tab and return to CipherSilo."
                        ),
                        CipherSiloResult.Failure(
                            CipherSiloError.AuthError.InvalidCredentials(
                                message = "Google sign-in was cancelled or denied.",
                                diagnosticCode = oauthError
                            )
                        )
                    )
                    state != expectedState -> Triple(
                        false,
                        completionHtml(
                            title = "Security check failed",
                            body = "The sign-in state did not match. Please close this tab and try again from CipherSilo."
                        ),
                        CipherSiloResult.Failure(
                            CipherSiloError.AuthError.InvalidCredentials(
                                message = "OAuth state mismatch — please try signing in again.",
                                diagnosticCode = "STATE_MISMATCH"
                            )
                        )
                    )
                    code.isNullOrBlank() -> Triple(
                        false,
                        completionHtml(
                            title = "Missing authorization code",
                            body = "Google did not return an authorization code. Please close this tab and retry."
                        ),
                        CipherSiloResult.Failure(
                            CipherSiloError.AuthError.InvalidCredentials(
                                message = "Google did not return an authorization code.",
                                diagnosticCode = "MISSING_CODE"
                            )
                        )
                    )
                    else -> Triple(
                        true,
                        completionHtml(
                            title = "Signed in to CipherSilo",
                            body = "Authorization complete. You can close this tab and return to CipherSilo."
                        ),
                        CipherSiloResult.Success(code)
                    )
                }

                val statusLine = if (ok) "HTTP/1.1 200 OK" else "HTTP/1.1 400 Bad Request"
                val htmlBytes = htmlBody.toByteArray(StandardCharsets.UTF_8)
                val responseHeader = buildString {
                    append(statusLine).append("\r\n")
                    append("Content-Type: text/html; charset=utf-8\r\n")
                    append("Content-Length: ").append(htmlBytes.size).append("\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }.toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    client.getOutputStream().write(responseHeader)
                    client.getOutputStream().write(htmlBytes)
                    client.getOutputStream().flush()
                }
                result
            }
        } catch (ste: SocketTimeoutException) {
            CipherSiloResult.Failure(
                CipherSiloError.NetworkError.Timeout(
                    message = "Google sign-in timed out. Please try again.",
                    cause = ste
                )
            )
        } catch (t: Throwable) {
            CipherSiloResult.Failure(
                CipherSiloError.AuthError.InvalidCredentials(
                    message = "Unable to complete local sign-in callback.",
                    diagnosticCode = t.javaClass.simpleName
                )
            )
        } finally {
            close()
        }
    }

    override fun close() {
        runCatching {
            if (!serverSocket.isClosed) {
                serverSocket.close()
            }
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val key = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            result[decodeFormComponent(key)] = decodeFormComponent(rawVal)
        }
        return result
    }

    private fun decodeFormComponent(value: String): String =
        WebDavUrlHelper.percentDecodePath(value.replace('+', ' '))

    private fun completionHtml(title: String, body: String): String = """
        <!doctype html>
        <html lang="en">
        <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>$title</title></head>
        <body style="font-family:system-ui,sans-serif;background:#080D0C;color:#E6F2EF;display:flex;align-items:center;justify-content:center;min-height:90vh;margin:0;padding:24px;">
          <div style="max-width:420px;background:#111B19;border:1px solid #243833;border-radius:16px;padding:24px;text-align:center;">
            <h2 style="margin:0 0 8px 0;color:#2DD4BF;">$title</h2>
            <p style="margin:0;color:#B4CBC5;line-height:1.5;">$body</p>
          </div>
        </body>
        </html>
    """.trimIndent()
}

interface GoogleDriveTokenClient {
    suspend fun exchangeAuthorizationCode(
        clientId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
        clientSecret: String? = null
    ): CipherSiloResult<GoogleOAuthTokens>

    suspend fun refreshAccessToken(
        clientId: String,
        refreshToken: String,
        clientSecret: String? = null
    ): CipherSiloResult<GoogleOAuthTokens>

    suspend fun revokeToken(token: String): CipherSiloResult<Unit>
}

@Serializable
private data class GoogleTokenResponseDto(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long = 3600L,
    val scope: String? = null
)

@Serializable
private data class GoogleOAuthErrorDto(
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)

class OkHttpGoogleDriveTokenClient(
    baseHttpClient: OkHttpClient? = null,
    private val tokenEndpoint: String = GoogleDriveOAuthHelper.DEFAULT_TOKEN_ENDPOINT,
    private val revokeEndpoint: String = GoogleDriveOAuthHelper.DEFAULT_REVOKE_ENDPOINT,
    private val retryPolicy: S3RetryPolicy = S3RetryPolicy(
        maxAttempts = 4,
        baseDelayMs = 1_000L,
        maxDelayMs = 4_000L,
        jitterFraction = 0.2
    ),
    private val sleep: (suspend (Long) -> Unit)? = null,
    private val randomUnit: () -> Double = { Random.nextDouble() }
) : GoogleDriveTokenClient {

    private val json = Json { ignoreUnknownKeys = true }
    private val client: OkHttpClient = baseHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    override suspend fun exchangeAuthorizationCode(
        clientId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String,
        clientSecret: String?
    ): CipherSiloResult<GoogleOAuthTokens> = withContext(Dispatchers.IO) {
        val cleanSecret = clientSecret?.trim()?.takeIf { it.isNotEmpty() }
        val builder = FormBody.Builder()
            .add("client_id", clientId)
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .add("redirect_uri", redirectUri)
            .add("grant_type", "authorization_code")
        if (cleanSecret != null) {
            builder.add("client_secret", cleanSecret)
        }
        postTokenRequest(builder.build(), secrets = arrayOf(code, codeVerifier, cleanSecret))
    }

    override suspend fun refreshAccessToken(
        clientId: String,
        refreshToken: String,
        clientSecret: String?
    ): CipherSiloResult<GoogleOAuthTokens> = withContext(Dispatchers.IO) {
        val cleanSecret = clientSecret?.trim()?.takeIf { it.isNotEmpty() }
        val builder = FormBody.Builder()
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .add("grant_type", "refresh_token")
        if (cleanSecret != null) {
            builder.add("client_secret", cleanSecret)
        }
        postTokenRequest(builder.build(), secrets = arrayOf(refreshToken, cleanSecret))
    }

    override suspend fun revokeToken(token: String): CipherSiloResult<Unit> = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext CipherSiloResult.Success(Unit)
        val body = FormBody.Builder().add("token", token).build()
        val request = Request.Builder().url(revokeEndpoint).post(body).build()
        try {
            client.newCall(request).execute().use {
                // Best-effort revocation; ignore 400 if already expired/revoked.
                CipherSiloResult.Success(Unit)
            }
        } catch (_: Throwable) {
            CipherSiloResult.Success(Unit)
        }
    }

    private suspend fun postTokenRequest(
        formBody: FormBody,
        secrets: Array<String?>
    ): CipherSiloResult<GoogleOAuthTokens> = executeWithS3Retry(
        policy = retryPolicy,
        sleep = sleep,
        randomUnit = randomUnit
    ) {
        val request = Request.Builder()
            .url(tokenEndpoint)
            .post(formBody)
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val raw = response.body?.string().orEmpty()
                val retryAfterMs = parseRetryAfterMs(response.header("Retry-After"))
                if (!response.isSuccessful) {
                    val errDto = runCatching { json.decodeFromString<GoogleOAuthErrorDto>(raw) }.getOrNull()
                    val code = errDto?.error ?: "HTTP_${response.code}"
                    val desc = GoogleDriveOAuthHelper.redactTokens(
                        errDto?.errorDescription?.takeIf { it.isNotBlank() }
                            ?: "Google OAuth token request failed (HTTP ${response.code}).",
                        *secrets
                    )
                    val mapped = when {
                        response.code == 401 || code == "invalid_grant" || code == "invalid_client" ->
                            CipherSiloError.AuthError.InvalidCredentials(
                                message = desc,
                                diagnosticCode = code
                            )
                        response.code == 403 ->
                            CipherSiloError.AuthError.AccessDenied(
                                message = desc,
                                diagnosticCode = code
                            )
                        else ->
                            CipherSiloError.NetworkError.HttpFailure(
                                statusCode = response.code,
                                providerCode = code,
                                message = desc
                            )
                    }
                    return@use S3RetryAttempt(CipherSiloResult.Failure(mapped), retryAfterMs = retryAfterMs)
                }
                val dto = json.decodeFromString<GoogleTokenResponseDto>(raw)
                if (dto.accessToken.isBlank()) {
                    return@use S3RetryAttempt(
                        CipherSiloResult.Failure(
                            CipherSiloError.AuthError.InvalidCredentials(
                                message = "Google OAuth response was missing an access token.",
                                diagnosticCode = "MISSING_ACCESS_TOKEN"
                            )
                        )
                    )
                }
                S3RetryAttempt(
                    CipherSiloResult.Success(
                        GoogleOAuthTokens(
                            accessToken = dto.accessToken,
                            refreshToken = dto.refreshToken?.takeIf { it.isNotBlank() },
                            expiresInSeconds = dto.expiresIn,
                            scope = dto.scope
                        )
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (uhe: UnknownHostException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.Offline(
                        message = "Couldn't reach Google to finish sign-in (DNS/network lookup failed). Check your connection and try again.",
                        diagnosticCode = "UnknownHostException"
                    )
                )
            )
        } catch (ce: ConnectException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.Offline(
                        message = "Couldn't connect to Google to finish sign-in. Check your connection and try again.",
                        diagnosticCode = "ConnectException"
                    )
                )
            )
        } catch (ste: SocketTimeoutException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.Timeout(
                        message = "Timed out contacting Google to finish sign-in. Check your connection and try again.",
                        cause = ste
                    )
                )
            )
        } catch (ssl: SSLHandshakeException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.TlsHandshakeFailure(
                        message = "TLS handshake failed while contacting Google.",
                        cause = ssl,
                        diagnosticCode = "SSLHandshakeException"
                    )
                )
            )
        } catch (ssl: SSLException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.NetworkError.TlsHandshakeFailure(
                        message = "TLS handshake failed while contacting Google.",
                        cause = ssl,
                        diagnosticCode = ssl.javaClass.simpleName
                    )
                )
            )
        } catch (io: IOException) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(
                        GoogleDriveOAuthHelper.redactTokens(
                            io.message ?: "Unable to reach Google OAuth token endpoint.",
                            *secrets
                        ),
                        io
                    )
                )
            )
        } catch (t: Throwable) {
            S3RetryAttempt(
                CipherSiloResult.Failure(
                    CipherSiloError.StorageError.IoFailure(
                        GoogleDriveOAuthHelper.redactTokens(
                            t.message ?: "Unable to reach Google OAuth token endpoint.",
                            *secrets
                        ),
                        t
                    )
                )
            )
        }
    }
}
