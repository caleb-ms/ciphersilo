package com.calebms.ciphersilo.core.storage

import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * URL validation, path normalization, segment encoding, Basic Auth header construction,
 * and credential redaction helpers for [WebDavStorageProvider].
 */
object WebDavUrlHelper {
    private val BASIC_AUTH_REGEX = Regex("""(?i)\bBasic\s+[A-Za-z0-9+/=_-]+""")
    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

    /**
     * Validates and normalizes a WebDAV base URL (stripping trailing slashes).
     *
     * Security policy:
     * - HTTPS is always required in release builds (`allowInsecureHttp = false`).
     * - Plain HTTP is allowed only when `allowInsecureHttp = true` AND the host is loopback or
     *   a private LAN address (`localhost`, `127.0.0.1`, `::1`, `10.0.2.2`, RFC1918, `*.local`).
     * - Query strings, fragments, and embedded URL credentials (`user:pass@host`) are rejected.
     */
    fun validateAndNormalizeBaseUrl(rawUrl: String, allowInsecureHttp: Boolean): String {
        val trimmed = rawUrl.trim()
        require(trimmed.isNotEmpty()) { "WebDAV URL must not be blank." }

        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid WebDAV URL.")
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
            "Do not embed credentials in the WebDAV URL. Use the Username and Password fields."
        }
        require(parsed.query == null && parsed.fragment == null) {
            "WebDAV URL must not contain query parameters or fragments."
        }

        when (parsed.scheme.lowercase(Locale.ROOT)) {
            "https" -> Unit
            "http" -> {
                if (!allowInsecureHttp) {
                    throw IllegalArgumentException("HTTPS is required for WebDAV connections.")
                }
                if (!isLoopbackOrPrivateLanHost(parsed.host)) {
                    throw IllegalArgumentException(
                        "Insecure HTTP is only permitted for localhost or local LAN hosts in debug builds."
                    )
                }
            }
            else -> throw IllegalArgumentException("WebDAV URL must use https:// (or local http:// in debug builds).")
        }

        return parsed.toString().trimEnd('/')
    }

    /**
     * Returns true for loopback, Android emulator host (`10.0.2.2`), RFC1918 LAN IPv4 addresses,
     * and mDNS `.local` hostnames.
     */
    fun isLoopbackOrPrivateLanHost(host: String): Boolean {
        val lower = host.trim().trim('[', ']').lowercase(Locale.ROOT)
        if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "10.0.2.2") {
            return true
        }
        if (lower.endsWith(".local")) {
            return true
        }
        val m = IPV4_REGEX.matchEntire(lower) ?: return false
        val octets = m.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets[0] to octets[1]
        return a == 127 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    /**
     * Normalizes an optional vault subfolder/prefix (e.g. `"/CipherSilo/"` → `"CipherSilo"`).
     * Rejects `.` and `..` path traversal segments.
     */
    fun normalizeSubfolder(raw: String): String {
        val segments = raw.trim().split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            require(segment != "." && segment != "..") {
                "Invalid path segment in WebDAV subfolder."
            }
        }
        return segments.joinToString("/")
    }

    /**
     * Normalizes a vault object key (e.g. `"blobs/aa/file.enc"`) and rejects traversal segments.
     */
    fun normalizeObjectKey(rawKey: String): String {
        val segments = rawKey.trim().split('/').filter { it.isNotEmpty() }
        for (segment in segments) {
            require(segment != "." && segment != "..") {
                "Invalid path segment in WebDAV object key."
            }
        }
        return segments.joinToString("/")
    }

    /**
     * Builds the encoded URL for the vault root directory (`baseUrl` or `baseUrl/subfolder`).
     */
    fun buildRootUrl(baseUrl: String, subfolder: String, trailingSlash: Boolean = false): String {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanSub = normalizeSubfolder(subfolder)
        val joined = if (cleanSub.isEmpty()) {
            cleanBase
        } else {
            "$cleanBase/${encodePathSegments(cleanSub)}"
        }
        return if (trailingSlash && !joined.endsWith('/')) "$joined/" else joined
    }

    /**
     * Builds the encoded URL for an object or collection inside the vault root.
     */
    fun buildObjectUrl(
        baseUrl: String,
        subfolder: String,
        key: String,
        trailingSlash: Boolean = false
    ): String {
        val cleanKey = normalizeObjectKey(key)
        val root = buildRootUrl(baseUrl, subfolder, trailingSlash = false)
        val joined = if (cleanKey.isEmpty()) {
            root
        } else {
            "$root/${encodePathSegments(cleanKey)}"
        }
        return if (trailingSlash && !joined.endsWith('/')) "$joined/" else joined
    }

    /**
     * Returns the decoded URL path component of the vault root (no trailing slash, leading slash).
     * For example: `"https://cloud.example.com/remote.php/dav/files/alice"` + `"CipherSilo"`
     * → `"/remote.php/dav/files/alice/CipherSilo"`.
     */
    fun vaultRootPath(baseUrl: String, subfolder: String): String {
        val parsed = baseUrl.trimEnd('/').toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid WebDAV base URL.")
        val basePath = percentDecodePath(parsed.encodedPath).trimEnd('/')
        val cleanSub = normalizeSubfolder(subfolder)
        val combined = buildString {
            if (basePath.isNotEmpty()) append(basePath)
            if (cleanSub.isNotEmpty()) append('/').append(cleanSub)
        }
        return if (combined.isEmpty()) "/" else combined
    }

    /**
     * Returns all relative collection paths (relative to `baseUrl`) that must exist before
     * uploading [key], ordered shallowest-to-deepest.
     *
     * Example: `subfolder = "CipherSilo"`, `key = "blobs/aa/file.enc"`
     * → `["CipherSilo", "CipherSilo/blobs", "CipherSilo/blobs/aa"]`.
     */
    fun parentCollectionPaths(subfolder: String, key: String): List<String> {
        val subSegments = normalizeSubfolder(subfolder).split('/').filter { it.isNotEmpty() }
        val keySegments = normalizeObjectKey(key).split('/').filter { it.isNotEmpty() }
        val keyDirs = if (keySegments.size > 1) keySegments.dropLast(1) else emptyList()
        val allDirs = subSegments + keyDirs
        val paths = ArrayList<String>(allDirs.size)
        val acc = StringBuilder()
        for (segment in allDirs) {
            if (acc.isNotEmpty()) acc.append('/')
            acc.append(segment)
            paths.add(acc.toString())
        }
        return paths
    }

    /**
     * Builds the URL for a collection path relative to `baseUrl` (always with trailing slash).
     */
    fun buildCollectionUrl(baseUrl: String, relativeCollectionPath: String): String {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanRel = normalizeSubfolder(relativeCollectionPath)
        val url = if (cleanRel.isEmpty()) cleanBase else "$cleanBase/${encodePathSegments(cleanRel)}"
        return if (url.endsWith('/')) url else "$url/"
    }

    /**
     * Encodes each `/`-delimited path segment using RFC 3986 UTF-8 encoding.
     */
    fun encodePathSegments(path: String): String =
        path.split('/')
            .filter { it.isNotEmpty() }
            .joinToString("/") { segment -> AwsSigV4Signer.uriEncode(segment, encodeSlash = true) }

    /**
     * RFC 3986 UTF-8 percent-decoder for URI paths. Unlike `java.net.URLDecoder`, preserves `+`.
     */
    fun percentDecodePath(encoded: String): String {
        val out = ByteArrayOutputStream(encoded.length)
        var i = 0
        while (i < encoded.length) {
            val ch = encoded[i]
            if (ch == '%' && i + 2 < encoded.length) {
                val hi = encoded[i + 1].digitToIntOrNull(16)
                val lo = encoded[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
            out.write(bytes)
            i++
        }
        return out.toString(StandardCharsets.UTF_8.name())
    }

    fun basicAuthHeader(username: String, password: String): String =
        Credentials.basic(username, password, StandardCharsets.UTF_8)

    /**
     * Strips credentials and any `Basic <token>` header fragment from error/diagnostic messages.
     */
    fun redactCredentials(message: String, username: String, password: String): String {
        var result = BASIC_AUTH_REGEX.replace(message, "Basic <redacted>")
        if (password.isNotEmpty()) {
            result = result.replace(password, "<redacted>")
        }
        if (username.isNotEmpty() && username.length >= 3) {
            result = result.replace(username, "<redacted>")
        }
        return result
    }
}
