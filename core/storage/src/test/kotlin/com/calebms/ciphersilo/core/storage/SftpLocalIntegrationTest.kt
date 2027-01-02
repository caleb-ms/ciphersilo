package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.ByteRange
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageOpType
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Collections
import java.util.UUID

/**
 * Env-gated end-to-end integration test against a real SFTP server (e.g. `atmoz/sftp:latest`).
 *
 * Skips cleanly in CI when `CIPHERSILO_SFTP_HOST` is unset.
 */
class SftpLocalIntegrationTest {

    @Test
    fun endToEndTofuPinningPutHeadRangeListAndDelete() = runTest {
        val host = System.getenv("CIPHERSILO_SFTP_HOST")
        val port = System.getenv("CIPHERSILO_SFTP_PORT")?.toIntOrNull() ?: 22
        val user = System.getenv("CIPHERSILO_SFTP_USER")
        val pass = System.getenv("CIPHERSILO_SFTP_PASS")
        val basePath = System.getenv("CIPHERSILO_SFTP_PATH") ?: "/vault"
        val privateKeyPath = System.getenv("CIPHERSILO_SFTP_PRIVATE_KEY_PATH")

        assumeTrue(
            "Skipping SFTP integration test (set CIPHERSILO_SFTP_HOST, USER, PASS)",
            !host.isNullOrBlank() && !user.isNullOrBlank() && !pass.isNullOrBlank()
        )

        val testRoot = "${basePath.trimEnd('/')}/it-${UUID.randomUUID().toString().take(8)}"

        // 1. First contact with NO pinned fingerprint MUST return UntrustedHostKey without sending creds
        val unpinnedConfig = ProviderPresets.sftp(
            host = host!!,
            port = port,
            username = user!!,
            remotePath = testRoot,
            password = pass!!,
            pinnedHostKeyFingerprint = null
        )
        val capturedFingerprint = SftpStorageProvider(unpinnedConfig).use { provider ->
            val res = provider.probeBucket()
            assertTrue("Expected UntrustedHostKey on unpinned first contact, got $res", res is CipherSiloResult.Failure)
            val err = (res as CipherSiloResult.Failure).error
            assertTrue("Expected AuthError.UntrustedHostKey, got $err", err is CipherSiloError.AuthError.UntrustedHostKey)
            val untrusted = err as CipherSiloError.AuthError.UntrustedHostKey
            assertTrue(untrusted.fingerprintSha256.startsWith("SHA256:"))
            untrusted.fingerprintSha256
        }

        // 2. Wrong pinned fingerprint MUST fail fast with HostKeyMismatch
        val wrongPinConfig = ProviderPresets.sftp(
            host = host,
            port = port,
            username = user,
            remotePath = testRoot,
            password = pass,
            pinnedHostKeyFingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        )
        SftpStorageProvider(wrongPinConfig).use { provider ->
            val res = provider.probeBucket()
            assertTrue(res is CipherSiloResult.Failure)
            val err = (res as CipherSiloResult.Failure).error
            assertTrue("Expected AuthError.HostKeyMismatch, got $err", err is CipherSiloError.AuthError.HostKeyMismatch)
        }

        // 3. Trusted pin: full CRUD + range + overwrite + recursive list + usage ledger
        val events = Collections.synchronizedList(mutableListOf<UsageLedgerEvent>())
        val pinnedConfig = ProviderPresets.sftp(
            host = host,
            port = port,
            username = user,
            remotePath = testRoot,
            password = pass,
            pinnedHostKeyFingerprint = capturedFingerprint
        )

        SftpStorageProvider(pinnedConfig, onUsageEvent = { events.add(it) }).use { provider ->
            val probe = provider.probeBucket()
            assertTrue("Probe with trusted pin failed: $probe", probe is CipherSiloResult.Success)
            assertFalse((probe as CipherSiloResult.Success).value.existingVaultDetected)

            val payload = ByteArray(1024 * 64 + 137) { idx -> (idx * 31 + 17).toByte() }
            val blobKey = "blobs/aa/sample.bin"
            val manifestKey = "manifests/m1.json"

            // PUT (creates nested directories + atomic .tmp rename)
            val putRes = provider.putObject(blobKey, payload.size.toLong()) { ByteArrayInputStream(payload) }
            assertTrue("putObject failed: $putRes", putRes is CipherSiloResult.Success)
            assertEquals(payload.size.toLong(), (putRes as CipherSiloResult.Success).value.contentLength)

            val putManifest = provider.putObject(manifestKey, 12L) { ByteArrayInputStream("""{"ok":true!}""".toByteArray()) }
            assertTrue(putManifest is CipherSiloResult.Success)

            // Overwrite existing file cleanly via atomic .tmp + rename
            val updatedManifest = """{"ok":true,"v":2}""".toByteArray()
            val overwriteRes = provider.putObject(manifestKey, updatedManifest.size.toLong()) {
                ByteArrayInputStream(updatedManifest)
            }
            assertTrue("Overwrite putObject failed: $overwriteRes", overwriteRes is CipherSiloResult.Success)

            // HEAD existing and missing
            val headExisting = provider.headObject(blobKey)
            assertTrue(headExisting is CipherSiloResult.Success)
            assertEquals(payload.size.toLong(), (headExisting as CipherSiloResult.Success).value?.contentLength)

            val headMissing = provider.headObject("does/not/exist.bin")
            assertTrue(headMissing is CipherSiloResult.Success)
            assertNull((headMissing as CipherSiloResult.Success).value)

            // Full GET
            val fullRes = provider.getObject(blobKey)
            assertTrue(fullRes is CipherSiloResult.Success)
            val downloaded = (fullRes as CipherSiloResult.Success).value.use { it.readBytes() }
            assertArrayEquals(payload, downloaded)

            // Ranged GET (start, middle, tail)
            val startRange = ByteRange(0L, 127L)
            val startSlice = (provider.getObjectRange(blobKey, startRange) as CipherSiloResult.Success)
                .value.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(0, 128), startSlice)

            val midRange = ByteRange(10_000L, 14_095L)
            val midSlice = (provider.getObjectRange(blobKey, midRange) as CipherSiloResult.Success)
                .value.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(10_000, 14_096), midSlice)

            val tailStart = (payload.size - 200).toLong()
            val tailRange = ByteRange(tailStart, (payload.size - 1).toLong())
            val tailSlice = (provider.getObjectRange(blobKey, tailRange) as CipherSiloResult.Success)
                .value.use { it.readBytes() }
            assertArrayEquals(payload.copyOfRange(payload.size - 200, payload.size), tailSlice)

            // Recursive LIST ignores .tmp artifacts and returns relative keys
            val listAll = provider.listObjects()
            assertTrue(listAll is CipherSiloResult.Success)
            val keys = (listAll as CipherSiloResult.Success).value.objects.map { it.key }
            assertEquals(listOf(blobKey, manifestKey), keys)

            val listPrefix = provider.listObjects(prefix = "manifests/")
            assertEquals(listOf(manifestKey), (listPrefix as CipherSiloResult.Success).value.objects.map { it.key })

            // Delete existing + idempotent delete missing
            assertTrue(provider.deleteObject(blobKey) is CipherSiloResult.Success)
            assertTrue(provider.deleteObject(blobKey) is CipherSiloResult.Success)
            assertTrue(provider.deleteObject(manifestKey) is CipherSiloResult.Success)

            assertNotNull(events.firstOrNull { it.opType == StorageOpType.PUT_OBJECT && it.bytesUp > 0L })
            assertNotNull(events.firstOrNull { it.opType == StorageOpType.GET_RANGE && it.bytesDown > 0L })
            assertNotNull(events.firstOrNull { it.opType == StorageOpType.LIST_OBJECTS_V2 })
            assertNotNull(events.firstOrNull { it.opType == StorageOpType.DELETE_OBJECT })
        }

        // 4. Optional live SSH private-key authentication test when key path is provided
        if (!privateKeyPath.isNullOrBlank() && File(privateKeyPath).isFile) {
            val privateKeyPem = File(privateKeyPath).readText(Charsets.UTF_8)
            val keyConfig = ProviderPresets.sftp(
                host = host,
                port = port,
                username = user,
                remotePath = testRoot,
                authMode = SftpAuthMode.PRIVATE_KEY,
                privateKeyPem = privateKeyPem,
                pinnedHostKeyFingerprint = capturedFingerprint
            )
            SftpStorageProvider(keyConfig).use { provider ->
                val probe = provider.probeBucket()
                assertTrue("Private-key probe failed: $probe", probe is CipherSiloResult.Success)
            }
        }
    }
}
