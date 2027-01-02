package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Env-gated end-to-end integration test against a real local WebDAV server (e.g. `rclone serve webdav`).
 *
 * Skips cleanly in CI when `CIPHERSILO_WEBDAV_URL` is unset.
 */
class WebDavLocalIntegrationTest {

    @Test
    fun endToEndPutHeadGetRangeListDeleteAgainstLocalWebDav() = runTest {
        val url = System.getenv("CIPHERSILO_WEBDAV_URL")?.trim().orEmpty()
        Assume.assumeTrue("Set CIPHERSILO_WEBDAV_URL to run WebDavLocalIntegrationTest", url.isNotEmpty())
        val user = System.getenv("CIPHERSILO_WEBDAV_USER") ?: "tester"
        val pass = System.getenv("CIPHERSILO_WEBDAV_PASS") ?: "secretpass"
        val subfolder = "ciphersilo-test-${UUID.randomUUID().toString().take(8)}"

        val usageEvents = mutableListOf<UsageLedgerEvent>()
        val config = ProviderPresets.webDav(
            baseUrl = url,
            username = user,
            password = pass,
            subfolder = subfolder,
            allowInsecureHttp = true
        )
        val provider = WebDavStorageProvider(
            config = config,
            allowInsecureHttp = true,
            onUsageEvent = { usageEvents.add(it) }
        )

        // 1. Probe empty vault folder
        val probe = (provider.probeBucket() as CipherSiloResult.Success).value
        assertTrue(probe.bucketReachable)
        assertTrue(!probe.existingVaultDetected)

        // 2. Upload vault.json & nested blob (including ResumableMultipartUploader fallback check)
        val vaultBytes = """{"formatVersion":1,"vaultId":"test"}""".toByteArray(StandardCharsets.UTF_8)
        val putVault = provider.putObject(
            key = "vault.json",
            contentLength = vaultBytes.size.toLong(),
            contentType = "application/json",
            bodyProvider = { ByteArrayInputStream(vaultBytes) }
        )
        assertTrue("PUT vault.json failed: ${putVault.errorOrNull()}", putVault is CipherSiloResult.Success)

        val blobKey = "blobs/ab/sample.enc"
        val blobBytes = ByteArray(1024) { (it * 31 and 0xFF).toByte() }
        val uploader = ResumableMultipartUploader()
        val putBlob = uploader.uploadEncryptedBlob(
            storage = provider,
            key = blobKey,
            totalEncryptedSize = blobBytes.size.toLong(),
            encryptedStream = ByteArrayInputStream(blobBytes)
        )
        assertTrue("Upload blob failed: ${putBlob.errorOrNull()}", putBlob is CipherSiloResult.Success)

        // 3. Re-probe detects existing vault.json
        val reProbe = (provider.probeBucket() as CipherSiloResult.Success).value
        assertTrue(reProbe.existingVaultDetected)

        // 4. HEAD verifies Content-Length
        val meta = (provider.headObject(blobKey) as CipherSiloResult.Success).value
        assertNotNull(meta)
        assertEquals(blobBytes.size.toLong(), meta!!.contentLength)

        // 5. Full GET & ranged GET
        val full = (provider.getObject(blobKey) as CipherSiloResult.Success).value.use { it.readBytes() }
        assertArrayEquals(blobBytes, full)

        val slice = (provider.getObjectRange(blobKey, ByteRange(100L, 199L))
            as CipherSiloResult.Success).value.use { it.readBytes() }
        assertArrayEquals(blobBytes.copyOfRange(100, 200), slice)

        // 6. Recursive PROPFIND listing
        val listed = (provider.listObjects(prefix = "blobs/") as CipherSiloResult.Success).value
        assertEquals(listOf(blobKey), listed.objects.map { it.key })

        // 7. DELETE & idempotent re-DELETE
        assertTrue(provider.deleteObject(blobKey) is CipherSiloResult.Success)
        assertTrue(provider.deleteObject(blobKey) is CipherSiloResult.Success)
        assertNull((provider.headObject(blobKey) as CipherSiloResult.Success).value)
        assertTrue(provider.deleteObject("vault.json") is CipherSiloResult.Success)

        // 8. Usage ledger recorded requests & bytes
        assertTrue(usageEvents.isNotEmpty())
        assertTrue(usageEvents.sumOf { it.bytesUp } >= (vaultBytes.size + blobBytes.size).toLong())
        assertTrue(usageEvents.sumOf { it.bytesDown } >= (blobBytes.size + 100).toLong())
    }
}
