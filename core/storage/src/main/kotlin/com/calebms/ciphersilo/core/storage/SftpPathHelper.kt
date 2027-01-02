package com.calebms.ciphersilo.core.storage

import java.net.URI
import java.security.MessageDigest
import java.util.Base64

data class ParsedSftpEndpoint(
    val host: String,
    val port: Int
)

/**
 * Pure utility helpers for SFTP endpoint parsing, remote path normalization (with traversal
 * protection), OpenSSH SHA-256 host-key fingerprint formatting, and credential redaction.
 */
object SftpPathHelper {
    const val DEFAULT_PORT = 22
    const val FINGERPRINT_PREFIX = "SHA256:"

    private val PRIVATE_KEY_BLOCK_REGEX = Regex(
        pattern = """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
        options = setOf(RegexOption.IGNORE_CASE)
    )
    private val UNTERMINATED_KEY_BLOCK_REGEX = Regex(
        pattern = """-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*$""",
        options = setOf(RegexOption.IGNORE_CASE)
    )
    private val MULTI_SLASH_REGEX = Regex("/+")

    fun buildEndpointUrl(host: String, port: Int = DEFAULT_PORT): String {
        val cleanHost = sanitizeHost(host)
        require(port in 1..65535) { "SFTP port must be between 1 and 65535" }
        val formattedHost = if (cleanHost.contains(':') && !cleanHost.startsWith('[')) {
            "[$cleanHost]"
        } else {
            cleanHost
        }
        return "sftp://$formattedHost:$port"
    }

    fun parseEndpointUrl(endpointUrl: String): ParsedSftpEndpoint {
        val trimmed = endpointUrl.trim()
        require(trimmed.isNotEmpty()) { "SFTP endpoint URL must not be blank" }
        val normalized = if (trimmed.startsWith("sftp://", ignoreCase = true)) {
            trimmed
        } else {
            "sftp://$trimmed"
        }
        val uri = runCatching { URI(normalized) }.getOrElse {
            throw IllegalArgumentException("Invalid SFTP endpoint URL")
        }
        require(uri.scheme.equals("sftp", ignoreCase = true)) {
            "SFTP endpoint must use sftp:// scheme"
        }
        require(uri.rawUserInfo.isNullOrEmpty()) {
            "Do not embed credentials in the SFTP endpoint URL"
        }
        val rawHost = uri.host?.trim()?.trim('[', ']')
            ?: throw IllegalArgumentException("SFTP endpoint is missing hostname")
        val cleanHost = sanitizeHost(rawHost)
        val port = if (uri.port == -1) DEFAULT_PORT else uri.port
        require(port in 1..65535) { "SFTP port must be between 1 and 65535" }
        return ParsedSftpEndpoint(host = cleanHost, port = port)
    }

    fun sanitizeHost(rawHost: String): String {
        val trimmed = rawHost.trim().trim('[', ']')
        require(trimmed.isNotEmpty()) { "SFTP host must not be blank" }
        require(trimmed.none { it.isWhitespace() || it.code < 0x20 || it == '/' || it == '@' || it == '\\' }) {
            "SFTP host contains invalid characters"
        }
        return trimmed
    }

    /**
     * Normalizes the configured remote vault root path.
     * - Collapses duplicate slashes (`//a///b/` -> `/a/b`).
     * - Strips trailing slash except when root is `"/"`.
     * - Empty/blank returns `""` (meaning SFTP server's default home directory).
     * - Rejects `..` traversal segments, backslashes, and control characters.
     */
    fun normalizeRemoteRootPath(rawPath: String): String {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        require(trimmed.none { it.code < 0x20 || it == '\\' }) {
            "Remote vault path contains invalid characters"
        }
        val collapsed = trimmed.replace(MULTI_SLASH_REGEX, "/")
        val segments = collapsed.split('/')
        for (segment in segments) {
            require(segment != "..") { "Remote vault path must not contain '..' segments" }
        }
        if (collapsed == "/") return "/"
        return collapsed.trimEnd('/')
    }

    /**
     * Validates a vault-relative object key (`vault.json`, `manifests/x.json`, etc.) and resolves
     * it safely underneath [rootPath].
     */
    fun resolveRemotePath(rootPath: String, relativeKey: String): String {
        val normalizedRoot = normalizeRemoteRootPath(rootPath)
        val cleanKey = validateAndNormalizeRelativeKey(relativeKey)
        return when {
            normalizedRoot.isEmpty() -> cleanKey
            normalizedRoot == "/" -> "/$cleanKey"
            else -> "$normalizedRoot/$cleanKey"
        }
    }

    fun validateAndNormalizeRelativeKey(relativeKey: String): String {
        require(relativeKey.isNotEmpty()) { "Vault object key must not be empty" }
        require(relativeKey.none { it.code < 0x20 || it == '\\' }) {
            "Vault object key contains invalid characters"
        }
        val stripped = relativeKey.trimStart('/').replace(MULTI_SLASH_REGEX, "/")
        require(stripped.isNotEmpty()) { "Vault object key must not be empty" }
        val segments = stripped.split('/')
        for (seg in segments) {
            require(seg.isNotEmpty() && seg != "." && seg != "..") {
                "Vault object key contains invalid path segment"
            }
        }
        return stripped
    }

    /**
     * Converts a full remote file path returned by SFTP listing back into a vault-relative key.
     * Returns `null` if [fullRemotePath] is outside [rootPath] or equals [rootPath] itself.
     */
    fun toRelativeKey(rootPath: String, fullRemotePath: String): String? {
        val normalizedRoot = normalizeRemoteRootPath(rootPath)
        val normalizedFull = fullRemotePath.trim().replace(MULTI_SLASH_REGEX, "/").trimEnd('/')
        if (normalizedFull.isEmpty() || normalizedFull == "/") return null

        val candidate = when {
            normalizedRoot.isEmpty() -> normalizedFull.trimStart('/')
            normalizedRoot == "/" -> normalizedFull.trimStart('/')
            normalizedFull == normalizedRoot -> return null
            normalizedFull.startsWith("$normalizedRoot/") ->
                normalizedFull.removePrefix("$normalizedRoot/")
            else -> return null
        }.trimStart('/')

        return candidate.takeIf { it.isNotEmpty() }
    }

    fun parentDirectoryOf(remotePath: String): String? {
        val normalized = remotePath.replace(MULTI_SLASH_REGEX, "/").trimEnd('/')
        val lastSlash = normalized.lastIndexOf('/')
        if (lastSlash < 0) return null
        return if (lastSlash == 0) "/" else normalized.substring(0, lastSlash)
    }

    /**
     * Computes standard OpenSSH SHA-256 fingerprint (`SHA256:<unpadded-base64>`) from RFC 4253
     * public key wire bytes.
     */
    fun formatSha256Fingerprint(publicKeyWireBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKeyWireBytes)
        val encoded = Base64.getEncoder().withoutPadding().encodeToString(digest)
        return "$FINGERPRINT_PREFIX$encoded"
    }

    fun normalizeFingerprint(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.startsWith(FINGERPRINT_PREFIX, ignoreCase = false)) {
            "Host key fingerprint must start with '$FINGERPRINT_PREFIX'"
        }
        val body = trimmed.removePrefix(FINGERPRINT_PREFIX)
        require(body.isNotBlank()) { "Host key fingerprint body must not be blank" }
        return "$FINGERPRINT_PREFIX$body"
    }

    fun isTemporaryArtifact(nameOrKey: String): Boolean {
        val leaf = nameOrKey.substringAfterLast('/')
        return leaf.endsWith(".tmp", ignoreCase = true)
    }

    /**
     * Scrubs passwords, private keys (including PEM/OpenSSH key blocks), and key passphrases from
     * any error or diagnostic message.
     */
    fun redactSecrets(message: String?, secrets: List<String?>): String {
        if (message.isNullOrBlank()) return "SFTP operation failed"
        var sanitized = message
            .replace(PRIVATE_KEY_BLOCK_REGEX, "<redacted-private-key>")
            .replace(UNTERMINATED_KEY_BLOCK_REGEX, "<redacted-private-key>")
        for (secret in secrets) {
            if (!secret.isNullOrEmpty() && secret.length >= 2) {
                sanitized = sanitized.replace(secret, "<redacted>")
            }
        }
        return sanitized.trim().ifEmpty { "SFTP operation failed" }
    }
}
