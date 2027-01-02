package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageCredentials
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.userauth.UserAuthException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Base64

class SftpUnitTest {

    @Test
    fun endpointBuildAndParseSupportsDefaultCustomPortsAndIpv6() {
        assertEquals("sftp://nas.example.com:22", SftpPathHelper.buildEndpointUrl(" nas.example.com ", 22))
        assertEquals("sftp://192.168.1.10:2222", SftpPathHelper.buildEndpointUrl("192.168.1.10", 2222))
        assertEquals("sftp://[::1]:2222", SftpPathHelper.buildEndpointUrl("::1", 2222))

        val parsed = SftpPathHelper.parseEndpointUrl("sftp://nas.example.com:2022")
        assertEquals("nas.example.com", parsed.host)
        assertEquals(2022, parsed.port)

        val defaultPort = SftpPathHelper.parseEndpointUrl("sftp://nas.example.com")
        assertEquals("nas.example.com", defaultPort.host)
        assertEquals(22, defaultPort.port)

        val ipv6 = SftpPathHelper.parseEndpointUrl("sftp://[::1]:2222")
        assertEquals("::1", ipv6.host)
        assertEquals(2222, ipv6.port)
    }

    @Test(expected = IllegalArgumentException::class)
    fun endpointRejectsEmbeddedCredentials() {
        SftpPathHelper.parseEndpointUrl("sftp://user:pass@nas.example.com:22")
    }

    @Test
    fun remotePathNormalizationAndTraversalRejection() {
        assertEquals("", SftpPathHelper.normalizeRemoteRootPath("   "))
        assertEquals("/", SftpPathHelper.normalizeRemoteRootPath("///"))
        assertEquals("/CipherSilo", SftpPathHelper.normalizeRemoteRootPath("/CipherSilo/"))
        assertEquals("/home/user/vault", SftpPathHelper.normalizeRemoteRootPath("//home///user//vault//"))

        assertEquals("/CipherSilo/vault.json", SftpPathHelper.resolveRemotePath("/CipherSilo/", "vault.json"))
        assertEquals("/CipherSilo/blobs/a/b", SftpPathHelper.resolveRemotePath("/CipherSilo", "/blobs//a/b"))
        assertEquals("/vault.json", SftpPathHelper.resolveRemotePath("/", "vault.json"))
        assertEquals("blobs/x", SftpPathHelper.resolveRemotePath("", "blobs/x"))

        assertEquals("vault.json", SftpPathHelper.toRelativeKey("/CipherSilo", "/CipherSilo/vault.json"))
        assertEquals("blobs/aa/bb", SftpPathHelper.toRelativeKey("/CipherSilo/", "/CipherSilo/blobs/aa/bb"))
        assertNull(SftpPathHelper.toRelativeKey("/CipherSilo", "/CipherSilo"))
        assertNull(SftpPathHelper.toRelativeKey("/CipherSilo", "/Other/vault.json"))
        assertTrue(SftpPathHelper.isTemporaryArtifact("blobs/abc.ciphersilo-1234abcd.tmp"))
        assertFalse(SftpPathHelper.isTemporaryArtifact("blobs/abc.bin"))

        val invalidRoots = listOf("/vault/../etc", "..", "/a\\b", "/bad\npath")
        for (bad in invalidRoots) {
            val threw = runCatching { SftpPathHelper.normalizeRemoteRootPath(bad) }.isFailure
            assertTrue("Expected root '$bad' to be rejected", threw)
        }

        val invalidKeys = listOf("", "../vault.json", "blobs/../../etc/passwd", "a\\b", "a/./b")
        for (bad in invalidKeys) {
            val threw = runCatching { SftpPathHelper.resolveRemotePath("/vault", bad) }.isFailure
            assertTrue("Expected key '$bad' to be rejected", threw)
        }
    }

    @Test
    fun sha256FingerprintMatchesOpenSshUnpaddedBase64Format() {
        val sampleWireBytes = byteArrayOf(0, 0, 0, 7, 's'.code.toByte(), 's'.code.toByte(), 'h'.code.toByte())
        val expected = "SHA256:" + Base64.getEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(sampleWireBytes))
        assertEquals(expected, SftpPathHelper.formatSha256Fingerprint(sampleWireBytes))
        assertFalse(expected.endsWith("="))
        assertEquals(expected, SftpPathHelper.normalizeFingerprint("  $expected  "))
    }

    @Test
    fun hostKeyVerifierAcceptsPinnedMatchRejectsMismatchAndCapturingAlwaysAborts() {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048)
        val serverKey = keyGen.generateKeyPair().public
        val otherKey = keyGen.generateKeyPair().public

        val capturing = CapturingSftpHostKeyVerifier()
        assertFalse("Capturing verifier MUST always reject before auth", capturing.verify("127.0.0.1", 2222, serverKey))
        val observedFp = capturing.observedFingerprint
        assertNotNull(observedFp)
        assertTrue(observedFp!!.startsWith("SHA256:"))

        val (_, otherFp) = computeSshPublicKeyFingerprint(otherKey)
        val matchingPin = PinnedSftpHostKeyVerifier(observedFp)
        assertTrue(matchingPin.verify("127.0.0.1", 2222, serverKey))
        assertFalse(matchingPin.mismatched)

        val mismatchPin = PinnedSftpHostKeyVerifier(otherFp)
        assertFalse(mismatchPin.verify("127.0.0.1", 2222, serverKey))
        assertTrue(mismatchPin.mismatched)
        assertEquals(observedFp, mismatchPin.observedFingerprint)
    }

    @Test
    fun errorMapperAndRetryPolicyClassifyPermanentVsTransientCorrectly() {
        val untrusted = SftpErrorMapper.map(
            SftpUntrustedHostKeyException("host", 22, "ssh-ed25519", "SHA256:abc")
        )
        assertTrue(untrusted is CipherSiloError.AuthError.UntrustedHostKey)
        assertFalse(isTransientRetryable(untrusted))

        val mismatch = SftpErrorMapper.map(
            SftpHostKeyMismatchException("host", 22, "SHA256:old", "SHA256:new")
        )
        assertTrue(mismatch is CipherSiloError.AuthError.HostKeyMismatch)
        assertFalse(isTransientRetryable(mismatch))

        val authFail = SftpErrorMapper.map(UserAuthException("bad password SuperSecret123"), listOf("SuperSecret123"))
        assertTrue(authFail is CipherSiloError.AuthError.InvalidCredentials)
        assertFalse(isTransientRetryable(authFail))
        assertFalse(authFail.message.contains("SuperSecret123"))

        val missingObj = SftpErrorMapper.mapSftpStatus(Response.StatusCode.NO_SUCH_FILE, "missing", remoteKey = "vault.json")
        assertTrue(missingObj is CipherSiloError.StorageError.ObjectNotFound)
        assertFalse(isTransientRetryable(missingObj))

        val denied = SftpErrorMapper.mapSftpStatus(Response.StatusCode.PERMISSION_DENIED, "denied")
        assertTrue(denied is CipherSiloError.AuthError.AccessDenied)
        assertFalse(isTransientRetryable(denied))

        val diskFull = SftpErrorMapper.mapSftpStatus(Response.StatusCode.FAILURE, "No space left on device")
        assertTrue(diskFull is CipherSiloError.StorageError.InsufficientRemoteStorage)
        assertFalse(isTransientRetryable(diskFull))

        val noSpaceCode = SftpErrorMapper.mapSftpStatus(Response.StatusCode.NO_SPACE_ON_FILESYSTEM, "full")
        assertTrue(noSpaceCode is CipherSiloError.StorageError.InsufficientRemoteStorage)
        assertFalse(isTransientRetryable(noSpaceCode))

        val lost = SftpErrorMapper.mapSftpStatus(Response.StatusCode.CONNECITON_LOST, "connection dropped")
        assertTrue(isTransientRetryable(lost))

        val timeout = SftpErrorMapper.map(SocketTimeoutException("timed out"))
        assertTrue(timeout is CipherSiloError.NetworkError.Timeout)
        assertTrue(isTransientRetryable(timeout))

        val offline = SftpErrorMapper.map(UnknownHostException("bad.host"))
        assertTrue(offline is CipherSiloError.NetworkError.Offline)
        assertTrue(isTransientRetryable(offline))

        val connectReset = SftpErrorMapper.map(ConnectException("refused"))
        assertTrue(isTransientRetryable(connectReset))

        // Verify SFTPException constructor path works cleanly
        val sftpDenied = SftpErrorMapper.map(SFTPException(Response.StatusCode.PERMISSION_DENIED, "Permission denied"))
        assertTrue(sftpDenied is CipherSiloError.AuthError.AccessDenied)
    }

    @Test
    fun credentialsAndErrorMessagesRedactPasswordsPrivateKeysAndPassphrases() {
        val fakePass = "ultra-secret-ssh-password!"
        val fakePassphrase = "key-passphrase-9988"
        val fakePem = """
            -----BEGIN OPENSSH PRIVATE KEY-----
            b3BlbnNzaC1rZXktdjEAAAAACmFlczI1Ni1jdHIAAAAGYmNyeXB0
            -----END OPENSSH PRIVATE KEY-----
        """.trimIndent()

        val creds = StorageCredentials(
            accessKeyId = "alice",
            secretAccessKey = fakePass,
            sftpAuthMode = SftpAuthMode.PRIVATE_KEY,
            sftpPrivateKeyPem = fakePem,
            sftpPrivateKeyPassphrase = fakePassphrase,
            sftpPinnedHostKeyFingerprint = "SHA256:pinned"
        )
        val credsStr = creds.toString()
        assertFalse(credsStr.contains("alice"))
        assertFalse(credsStr.contains(fakePass))
        assertFalse(credsStr.contains("b3BlbnNzaC1rZXktdjE"))
        assertFalse(credsStr.contains(fakePassphrase))
        assertFalse(credsStr.contains("SHA256:pinned"))
        assertTrue(credsStr.contains("hasPrivateKey=true"))
        assertTrue(credsStr.contains("hasKeyPassphrase=true"))
        assertTrue(credsStr.contains("hasPinnedHostKey=true"))

        val rawError = "Failed auth with $fakePass, passphrase=$fakePassphrase, key=$fakePem"
        val redacted = SftpPathHelper.redactSecrets(rawError, listOf(fakePass, fakePassphrase, fakePem))
        assertFalse(redacted.contains(fakePass))
        assertFalse(redacted.contains(fakePassphrase))
        assertFalse(redacted.contains("b3BlbnNzaC1rZXktdjE"))
        assertFalse(redacted.contains("BEGIN OPENSSH PRIVATE KEY"))

        val presetConfig = ProviderPresets.sftp(
            host = "nas.example.com",
            port = 2222,
            username = "alice",
            remotePath = "/CipherSilo/",
            password = fakePass,
            pinnedHostKeyFingerprint = "SHA256:abc123"
        )
        assertEquals(ProviderPreset.SFTP, presetConfig.preset)
        assertEquals("sftp://nas.example.com:2222", presetConfig.endpointUrl)
        assertEquals("/CipherSilo", presetConfig.bucketName)
        assertEquals("ciphersilo:nas.example.com", presetConfig.credentialManagerId())
        assertFalse(presetConfig.toString().contains(fakePass))
    }
}
