package com.calebms.ciphersilo.core.storage

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Collections

internal class SftpUntrustedHostKeyException(
    val host: String,
    val port: Int,
    val keyAlgorithm: String,
    val fingerprintSha256: String
) : RuntimeException("Server SSH host key requires verification")

internal class SftpHostKeyMismatchException(
    val host: String,
    val port: Int,
    val expectedFingerprint: String,
    val actualFingerprint: String
) : RuntimeException("Server SSH host key mismatch")

/**
 * Computes the SSH algorithm name and OpenSSH SHA-256 fingerprint (`SHA256:<unpadded-base64>`)
 * from a server's [PublicKey].
 */
internal fun computeSshPublicKeyFingerprint(key: PublicKey): Pair<String, String> {
    val algorithm = runCatching { KeyType.fromKey(key).toString() }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: key.algorithm
    val wireBytes = Buffer.PlainBuffer().putPublicKey(key).compactData
    val fingerprint = SftpPathHelper.formatSha256Fingerprint(wireBytes)
    return algorithm to fingerprint
}

/**
 * Strict TOFU host-key pinning verifier.
 *
 * Compares the server's SHA-256 host-key fingerprint against [expectedFingerprint] using
 * constant-time byte comparison. If it does not match, records the observed fingerprint and
 * returns `false` so SSH handshake aborts strictly before any credentials are transmitted.
 */
internal class PinnedSftpHostKeyVerifier(
    expectedFingerprint: String
) : HostKeyVerifier {
    val expected: String = SftpPathHelper.normalizeFingerprint(expectedFingerprint)

    @Volatile
    var observedAlgorithm: String? = null
        private set

    @Volatile
    var observedFingerprint: String? = null
        private set

    @Volatile
    var mismatched: Boolean = false
        private set

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val (algo, actual) = computeSshPublicKeyFingerprint(key)
        observedAlgorithm = algo
        observedFingerprint = actual
        val matches = MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.UTF_8),
            actual.toByteArray(StandardCharsets.UTF_8)
        )
        mismatched = !matches
        return matches
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
        Collections.emptyList()
}

/**
 * First-contact host-key discovery verifier used strictly during onboarding when no fingerprint
 * has been pinned yet.
 *
 * Security invariant: ALWAYS returns `false` so SSH handshake terminates BEFORE any password or
 * public-key authentication message is ever sent.
 */
internal class CapturingSftpHostKeyVerifier : HostKeyVerifier {
    @Volatile
    var observedAlgorithm: String? = null
        private set

    @Volatile
    var observedFingerprint: String? = null
        private set

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val (algo, actual) = computeSshPublicKeyFingerprint(key)
        observedAlgorithm = algo
        observedFingerprint = actual
        return false
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
        Collections.emptyList()
}
