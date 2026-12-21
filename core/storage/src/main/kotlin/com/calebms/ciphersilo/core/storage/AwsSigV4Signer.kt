package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.StorageCredentials
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signed headers produced by [AwsSigV4Signer]. [toString] is redacted so secrets/signatures
 * cannot leak into logs.
 */
data class SignedRequestHeaders(
    val authorization: String,
    val amzDate: String,
    val contentSha256: String,
    val signedHeaders: String,
    val signature: String,
    val canonicalRequest: String
) {
    override fun toString(): String =
        "SignedRequestHeaders(amzDate=$amzDate, signedHeaders=$signedHeaders, signature=<redacted>)"
}

/**
 * Pure-Kotlin AWS Signature Version 4 (`AWS4-HMAC-SHA256`) signer with zero Android dependencies.
 *
 * Hard protocol invariants (Blueprint Section 6.1 & Guardrail #2):
 * - `range`, `if-match`, and `if-none-match` are ALWAYS excluded from signed headers.
 * - Preserves `/` in object keys when canonicalizing URI paths.
 */
object AwsSigV4Signer {
    const val ALGORITHM: String = "AWS4-HMAC-SHA256"
    const val SERVICE_S3: String = "s3"
    const val UNSIGNED_PAYLOAD: String = "UNSIGNED-PAYLOAD"
    const val EMPTY_PAYLOAD_SHA256: String =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private val FORBIDDEN_SIGNED_HEADERS = setOf("range", "if-match", "if-none-match")
    private val AMZ_DATE_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val DATE_STAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC)
    private val WHITESPACE_COLLAPSE = Regex("\\s+")
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun sign(
        method: String,
        canonicalUriPath: String,
        queryParams: List<Pair<String, String>>,
        headersToSign: Map<String, String>,
        payloadHashHex: String,
        credentials: StorageCredentials,
        region: String,
        service: String = SERVICE_S3,
        timestampUtc: Instant
    ): SignedRequestHeaders {
        val amzDate = AMZ_DATE_FORMATTER.format(timestampUtc)
        val dateStamp = DATE_STAMP_FORMATTER.format(timestampUtc)
        val credentialScope = "$dateStamp/$region/$service/aws4_request"

        val normalizedHeaders = sortedMapOf<String, String>()
        for ((rawName, rawValue) in headersToSign) {
            val lower = rawName.trim().lowercase(Locale.ROOT)
            if (lower in FORBIDDEN_SIGNED_HEADERS) continue
            normalizedHeaders[lower] = normalizeHeaderValue(rawValue)
        }
        normalizedHeaders["x-amz-content-sha256"] = payloadHashHex
        normalizedHeaders["x-amz-date"] = amzDate
        if (credentials.sessionToken != null) {
            normalizedHeaders["x-amz-security-token"] = normalizeHeaderValue(credentials.sessionToken!!)
        }

        val canonicalHeaders = buildString {
            for ((name, value) in normalizedHeaders) {
                append(name).append(':').append(value).append('\n')
            }
        }
        val signedHeadersList = normalizedHeaders.keys.joinToString(";")
        val canonicalUri = canonicalizeUri(canonicalUriPath)
        val canonicalQuery = canonicalQueryString(queryParams)

        val canonicalRequest = buildString {
            append(method.uppercase(Locale.ROOT)).append('\n')
            append(canonicalUri).append('\n')
            append(canonicalQuery).append('\n')
            append(canonicalHeaders).append('\n')
            append(signedHeadersList).append('\n')
            append(payloadHashHex)
        }

        val canonicalRequestHash = sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8))
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(amzDate).append('\n')
            append(credentialScope).append('\n')
            append(canonicalRequestHash)
        }

        val signingKey = deriveSigningKey(credentials.secretAccessKey, dateStamp, region, service)
        val signature = try {
            toLowerHex(hmacSha256(signingKey, stringToSign.toByteArray(StandardCharsets.UTF_8)))
        } finally {
            signingKey.fill(0)
        }

        val authorization =
            "$ALGORITHM Credential=${credentials.accessKeyId}/$credentialScope, " +
                "SignedHeaders=$signedHeadersList, Signature=$signature"

        return SignedRequestHeaders(
            authorization = authorization,
            amzDate = amzDate,
            contentSha256 = payloadHashHex,
            signedHeaders = signedHeadersList,
            signature = signature,
            canonicalRequest = canonicalRequest
        )
    }

    fun canonicalizeUri(rawPath: String): String {
        val withLeadingSlash = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
        return uriEncode(withLeadingSlash, encodeSlash = false)
    }

    fun canonicalQueryString(params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return ""
        return params
            .map { (k, v) -> uriEncode(k, encodeSlash = true) to uriEncode(v, encodeSlash = true) }
            .sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
            .joinToString("&") { (k, v) -> "$k=$v" }
    }

    /** RFC 3986 URI encoding used by AWS SigV4. */
    fun uriEncode(input: String, encodeSlash: Boolean): String {
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val ch = b.toInt() and 0xFF
            val isUnreserved =
                (ch in 'A'.code..'Z'.code) ||
                    (ch in 'a'.code..'z'.code) ||
                    (ch in '0'.code..'9'.code) ||
                    ch == '-'.code ||
                    ch == '_'.code ||
                    ch == '.'.code ||
                    ch == '~'.code
            when {
                isUnreserved -> out.append(ch.toChar())
                ch == '/'.code && !encodeSlash -> out.append('/')
                else -> {
                    out.append('%')
                    out.append(HEX_CHARS[ch ushr 4].uppercaseChar())
                    out.append(HEX_CHARS[ch and 0x0F].uppercaseChar())
                }
            }
        }
        return out.toString()
    }

    fun sha256Hex(bytes: ByteArray): String =
        toLowerHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun md5Base64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes))

    private fun deriveSigningKey(
        secretAccessKey: String,
        dateStamp: String,
        region: String,
        service: String
    ): ByteArray {
        val kSecret = ("AWS4$secretAccessKey").toByteArray(StandardCharsets.UTF_8)
        var kDate: ByteArray? = null
        var kRegion: ByteArray? = null
        var kService: ByteArray? = null
        return try {
            kDate = hmacSha256(kSecret, dateStamp.toByteArray(StandardCharsets.UTF_8))
            kRegion = hmacSha256(kDate, region.toByteArray(StandardCharsets.UTF_8))
            kService = hmacSha256(kRegion, service.toByteArray(StandardCharsets.UTF_8))
            hmacSha256(kService, "aws4_request".toByteArray(StandardCharsets.UTF_8))
        } finally {
            kSecret.fill(0)
            kDate?.fill(0)
            kRegion?.fill(0)
            kService?.fill(0)
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun normalizeHeaderValue(value: String): String =
        value.trim().replace(WHITESPACE_COLLAPSE, " ")

    private fun toLowerHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }
}
