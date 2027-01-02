package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.SyncPreferences

/**
 * Clean module boundary implemented by `:app` wiring `VaultBootstrapper` and `CipherSiloCryptoEngine`.
 * Keeps `:feature:onboarding` strictly independent of `:core:*` implementation modules.
 */
interface OnboardingGateway {
    fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength

    fun validateRecoveryMnemonic(words: List<String>): Boolean

    suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult>

    /** Returns the newly generated 24-word BIP39 recovery mnemonic on success. */
    suspend fun initializeNewVault(
        config: BucketConfig,
        passphrase: CharArray,
        defaultBackupRules: List<BackupRule>,
        syncPreferences: SyncPreferences
    ): CipherSiloResult<List<String>>

    /** Returns the number of hydrated files after unlocking and rebuilding the local index. */
    suspend fun unlockWithPassphrase(
        config: BucketConfig,
        passphrase: CharArray
    ): CipherSiloResult<Int>

    /** Returns the number of hydrated files after unlocking with the 24-word recovery key. */
    suspend fun unlockWithRecoveryKey(
        config: BucketConfig,
        mnemonicWords: List<String>
    ): CipherSiloResult<Int>
}

data class GoogleDriveAuthResult(
    val clientId: String,
    val accessToken: String,
    val refreshToken: String,
    val clientSecret: String? = null
) {
    override fun toString(): String =
        "GoogleDriveAuthResult(clientId=<redacted>, accessToken=<redacted>, hasRefreshToken=${refreshToken.isNotBlank()}, hasClientSecret=${!clientSecret.isNullOrBlank()})"
}

/**
 * Browser-based OAuth 2.0 PKCE bridge implemented by `:app` (zero GMS, zero WebView).
 */
interface GoogleDriveAuthBridge {
    suspend fun signInWithBrowser(
        clientId: String,
        clientSecret: String? = null
    ): CipherSiloResult<GoogleDriveAuthResult>
}
