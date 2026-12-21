package com.calebms.ciphersilo.core.crypto

import kotlinx.serialization.Serializable

/**
 * Wire DTO matching `vault.json` in `docs/CRYPTO.md` Section 3 verbatim.
 */
@Serializable
data class VaultEnvelopeDto(
    val version: Int,
    val vaultId: String,
    val cipherSuite: String,
    val chunkSizeBytes: Int,
    val createdAtEpochMs: Long,
    val kdf: KdfParamsDto,
    val passphraseWrap: PassphraseWrapDto,
    val recoveryWrap: RecoveryWrapDto
)

@Serializable
data class KdfParamsDto(
    val algorithm: String,
    val opsLimit: Long,
    val memLimitBytes: Long,
    val parallelism: Int,
    val saltBase64: String
)

@Serializable
data class PassphraseWrapDto(
    val nonceBase64: String,
    val ciphertextBase64: String
)

@Serializable
data class RecoveryWrapDto(
    val kdf: String,
    val saltBase64: String,
    val nonceBase64: String,
    val ciphertextBase64: String
)
