package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class WebDavUnitTest {

    @Test
    fun normalizesBaseUrlsSubfoldersAndEncodesUnicodeSegments() {
        val base = WebDavUrlHelper.validateAndNormalizeBaseUrl(
            "https://cloud.example.com/remote.php/dav/files/alice///",
            allowInsecureHttp = false
        )
        assertEquals("https://cloud.example.com/remote.php/dav/files/alice", base)
        assertEquals("CipherSilo/phone backup", WebDavUrlHelper.normalizeSubfolder("/CipherSilo//phone backup/"))

        val objUrl = WebDavUrlHelper.buildObjectUrl(
            baseUrl = base,
            subfolder = "/CipherSilo/",
            key = "blobs/aa/my file+🔒.enc"
        )
        assertEquals(
            "https://cloud.example.com/remote.php/dav/files/alice/CipherSilo/blobs/aa/my%20file%2B%F0%9F%94%92.enc",
            objUrl
        )

        val parents = WebDavUrlHelper.parentCollectionPaths("CipherSilo", "blobs/aa/file.enc")
        assertEquals(listOf("CipherSilo", "CipherSilo/blobs", "CipherSilo/blobs/aa"), parents)

        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.normalizeSubfolder("CipherSilo/../etc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.normalizeObjectKey("blobs/../../secret")
        }
    }

    @Test
    fun enforcesHttpsInReleaseAndAllowsOnlyLocalLanHttpInDebug() {
        // Release rejects ALL plain HTTP URLs
        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://127.0.0.1:8088", allowInsecureHttp = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://cloud.example.com/dav", allowInsecureHttp = false)
        }

        // Debug allows loopback and RFC1918 LAN hosts
        assertEquals(
            "http://127.0.0.1:8088",
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://127.0.0.1:8088/", allowInsecureHttp = true)
        )
        assertEquals(
            "http://localhost:8088/dav",
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://localhost:8088/dav/", allowInsecureHttp = true)
        )
        assertEquals(
            "http://192.168.1.10:5005",
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://192.168.1.10:5005", allowInsecureHttp = true)
        )

        // Debug still rejects public HTTP hosts and embedded userinfo
        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.validateAndNormalizeBaseUrl("http://public.example.com/dav", allowInsecureHttp = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebDavUrlHelper.validateAndNormalizeBaseUrl("https://user:pass@cloud.example.com/dav", allowInsecureHttp = true)
        }
    }

    @Test
    fun encodesBasicAuthAndRedactsCredentialsFromErrors() {
        val header = WebDavUrlHelper.basicAuthHeader("alice", "s3cr3t-app-pass")
        assertTrue(header.startsWith("Basic "))
        val raw = "Request failed with Authorization: $header for alice using s3cr3t-app-pass"
        val redacted = WebDavUrlHelper.redactCredentials(raw, "alice", "s3cr3t-app-pass")
        assertFalse(redacted.contains("s3cr3t-app-pass"))
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains(header))
        assertTrue(redacted.contains("Basic <redacted>"))
    }

    @Test
    fun parsesPropfindAcrossLowerUpperAndUnprefixedNamespaces() {
        val lowerPrefixed = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/remote.php/dav/files/alice/CipherSilo/</d:href>
                <d:propstat>
                  <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/alice/CipherSilo/vault.json</d:href>
                <d:propstat>
                  <d:prop>
                    <d:resourcetype/>
                    <d:getcontentlength>42</d:getcontentlength>
                    <d:getetag>"e1"</d:getetag>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/alice/CipherSilo/my%20file+name%20%F0%9F%94%92.enc</d:href>
                <d:propstat>
                  <d:prop>
                    <d:resourcetype/>
                    <d:getcontentlength>1024</d:getcontentlength>
                  </d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status>
                </d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()

        val root = "/remote.php/dav/files/alice/CipherSilo"
        val entries = WebDavXmlParser.parsePropfindMultiStatus(lowerPrefixed, requestPath = root)
        assertEquals(2, entries.size)
        assertEquals("vault.json", WebDavXmlParser.resolveRelativeVaultKey(entries[0].decodedPath, root))
        assertEquals(42L, entries[0].contentLength)
        assertEquals("e1", entries[0].etag)
        // Ensures literal '+' is preserved (not converted to space) while %20 and UTF-8 emoji decode cleanly.
        assertEquals(
            "my file+name 🔒.enc",
            WebDavXmlParser.resolveRelativeVaultKey(entries[1].decodedPath, root)
        )

        val upperPrefixed = """
            <D:multistatus xmlns:D="DAV:">
              <D:response>
                <D:href>https://cloud.example.com/dav/blobs/</D:href>
                <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
              <D:response>
                <D:href>https://cloud.example.com/dav/blobs/aa/</D:href>
                <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
              </D:response>
            </D:multistatus>
        """.trimIndent()
        val upperEntries = WebDavXmlParser.parsePropfindMultiStatus(upperPrefixed, requestPath = "/dav/blobs")
        assertEquals(1, upperEntries.size)
        assertTrue(upperEntries[0].isCollection)
        assertEquals("blobs/aa", WebDavXmlParser.resolveRelativeVaultKey(upperEntries[0].decodedPath, "/dav"))

        val unprefixed = """
            <multistatus xmlns="DAV:">
              <response>
                <href>/</href>
                <propstat><prop><resourcetype><collection/></resourcetype></prop><status>HTTP/1.1 200 OK</status></propstat>
              </response>
              <response>
                <href>/vault.json</href>
                <propstat><prop><resourcetype/><getcontentlength>99</getcontentlength></prop><status>HTTP/1.1 200 OK</status></propstat>
              </response>
            </multistatus>
        """.trimIndent()
        val unprefixedEntries = WebDavXmlParser.parsePropfindMultiStatus(unprefixed, requestPath = "/")
        assertEquals(1, unprefixedEntries.size)
        assertEquals("vault.json", WebDavXmlParser.resolveRelativeVaultKey(unprefixedEntries[0].decodedPath, "/"))
        assertEquals(99L, unprefixedEntries[0].contentLength)
    }

    @Test
    fun mapsStatusCodesAndClassifiesRetryability() {
        val e401 = WebDavStorageProvider.mapWebDavStatusCode(401, "a")
        val e403 = WebDavStorageProvider.mapWebDavStatusCode(403, "a")
        val e404 = WebDavStorageProvider.mapWebDavStatusCode(404, "a")
        val e405 = WebDavStorageProvider.mapWebDavStatusCode(405, "a")
        val e409 = WebDavStorageProvider.mapWebDavStatusCode(409, "a")
        val e507 = WebDavStorageProvider.mapWebDavStatusCode(507, "a")

        assertTrue(e401 is CipherSiloError.AuthError.InvalidCredentials)
        assertTrue(e403 is CipherSiloError.AuthError.AccessDenied)
        assertTrue(e404 is CipherSiloError.StorageError.ObjectNotFound)
        assertTrue(e405 is CipherSiloError.NetworkError.HttpFailure && e405.statusCode == 405)
        assertTrue(e409 is CipherSiloError.NetworkError.HttpFailure && e409.statusCode == 409)
        assertTrue(e507 is CipherSiloError.StorageError.InsufficientRemoteStorage)

        // Fail fast on permanent errors
        assertFalse(isTransientRetryable(e401))
        assertFalse(isTransientRetryable(e403))
        assertFalse(isTransientRetryable(e404))
        assertFalse(isTransientRetryable(e405))
        assertFalse(isTransientRetryable(e409))
        assertFalse(isTransientRetryable(e507))

        // Retry transient HTTP & network errors
        listOf(429, 502, 503, 504).forEach { code ->
            assertTrue(
                "HTTP $code should be retryable",
                isTransientRetryable(WebDavStorageProvider.mapWebDavStatusCode(code, "a"))
            )
        }
        assertTrue(isTransientRetryable(CipherSiloError.StorageError.IoFailure("timeout", SocketTimeoutException())))
        assertTrue(isTransientRetryable(CipherSiloError.StorageError.IoFailure("dns", UnknownHostException())))
    }
}
