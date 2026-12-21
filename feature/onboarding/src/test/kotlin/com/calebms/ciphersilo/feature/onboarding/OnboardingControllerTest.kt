package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultEnvelopeSummary
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingControllerTest {

    private val sampleMnemonic = (0 until 24).map { "word$it" }

    private class FakeGateway(
        var probeResult: CipherSiloResult<ConnectionProbeResult>,
        var mnemonicToReturn: List<String> = (0 until 24).map { "word$it" },
        var unlockPassResult: CipherSiloResult<Int> = CipherSiloResult.Success(12),
        var unlockRecoveryResult: CipherSiloResult<Int> = CipherSiloResult.Success(12)
    ) : OnboardingGateway {
        var lastInitRules: List<BackupRule> = emptyList()
        var lastInitPrefs: SyncPreferences? = null

        override fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength =
            if (passphrase.size >= 12) PassphraseStrength.STRONG else PassphraseStrength.WEAK

        override fun validateRecoveryMnemonic(words: List<String>): Boolean =
            words.size == 24 && words == mnemonicToReturn

        override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> =
            probeResult

        override suspend fun initializeNewVault(
            config: BucketConfig,
            passphrase: CharArray,
            defaultBackupRules: List<BackupRule>,
            syncPreferences: SyncPreferences
        ): CipherSiloResult<List<String>> {
            lastInitRules = defaultBackupRules
            lastInitPrefs = syncPreferences
            return CipherSiloResult.Success(mnemonicToReturn)
        }

        override suspend fun unlockWithPassphrase(config: BucketConfig, passphrase: CharArray): CipherSiloResult<Int> =
            unlockPassResult

        override suspend fun unlockWithRecoveryKey(config: BucketConfig, mnemonicWords: List<String>): CipherSiloResult<Int> =
            unlockRecoveryResult
    }

    private class FakeCredentialBridge(
        var saveReturns: Boolean = true,
        var savedToReturn: SavedPassphrase? = null
    ) : PassphraseCredentialBridge {
        var lastSavedBucket: String? = null
        var lastSavedPassword: String? = null

        override suspend fun saveVaultPassphrase(bucketName: String, passphrase: String): Boolean {
            lastSavedBucket = bucketName
            lastSavedPassword = passphrase
            return saveReturns
        }

        override suspend fun getSavedPassphrase(): SavedPassphrase? = savedToReturn
    }

    @Test
    fun newUserFlowSavesPassphraseOnlyVerifiesThreeWordsAndClearsSecretsOnComplete() = runTest {
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false)),
            mnemonicToReturn = sampleMnemonic
        )
        val credBridge = FakeCredentialBridge(saveReturns = true)
        val controller = OnboardingController(
            gateway = gateway,
            credentialBridge = credBridge,
            verificationIndexProvider = { listOf(0, 11, 23) }
        )

        controller.startOnboarding()
        controller.selectProvider(ProviderPreset.CLOUDFLARE_R2)
        controller.proceedToCredentials()
        controller.updateCredentials(
            endpointUrl = "https://acct.r2.cloudflarestorage.com",
            bucketName = "my-photos",
            accessKeyId = "ak",
            secretAccessKey = "sk"
        )
        controller.probeConnection()
        assertEquals(OnboardingStep.NEW_VAULT_PASSPHRASE, controller.state.value.step)

        controller.updateNewPassphrase("super-strong-passphrase!")
        controller.updateConfirmPassphrase("super-strong-passphrase!")
        controller.createNewVault()

        // Guardrail #7: Credential Manager saved ONLY the vault passphrase, NEVER BIP39 words.
        assertEquals("my-photos", credBridge.lastSavedBucket)
        assertEquals("super-strong-passphrase!", credBridge.lastSavedPassword)
        assertFalse(credBridge.lastSavedPassword!!.contains("word0"))
        assertEquals(OnboardingStep.NEW_VAULT_RECOVERY_WORDS, controller.state.value.step)

        // Default rules: Camera ON, Screenshots OFF, Wi-Fi only.
        assertTrue(gateway.lastInitRules.first { it.sourceIdentifier == "DCIM/Camera" }.enabled)
        assertFalse(gateway.lastInitRules.first { it.sourceIdentifier == "Pictures/Screenshots" }.enabled)
        assertEquals(NetworkConstraint.WIFI_ONLY, gateway.lastInitPrefs!!.networkConstraint)

        // 3-word verification rejects mismatch and accepts exact match.
        controller.proceedToWordVerification()
        controller.updateVerificationAnswer(0, "wrong")
        controller.updateVerificationAnswer(11, "word11")
        controller.updateVerificationAnswer(23, "word23")
        controller.verifySelectedRecoveryWords()
        assertEquals(OnboardingStep.NEW_VAULT_VERIFY_WORDS, controller.state.value.step)
        assertNotNull(controller.state.value.errorMessage)

        controller.updateVerificationAnswer(0, " WORD0 ")
        controller.verifySelectedRecoveryWords()
        assertEquals(OnboardingStep.NEW_VAULT_DEFAULTS, controller.state.value.step)

        controller.finishNewVaultOnboarding()
        assertEquals(OnboardingStep.COMPLETE, controller.state.value.step)
        assertEquals("", controller.state.value.passphrase)
        assertTrue(controller.state.value.generatedMnemonicWords.isEmpty())
    }

    @Test
    fun returningUserUnlocksViaSavedPassphraseAndExplicitNewDeviceConfirmation() = runTest {
        val summary = VaultEnvelopeSummary(1, "vault-1", "xchacha20poly1305-argon2id-blake3-v1", 4_194_304, 100L, "argon2id13", 3L, 67_108_864L, 1)
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = true, summary))
        )
        val credBridge = FakeCredentialBridge(
            savedToReturn = SavedPassphrase("ciphersilo:my-photos", "saved-pass-2026")
        )
        val controller = OnboardingController(gateway, credBridge)

        controller.selectProvider(ProviderPreset.AWS_S3)
        controller.proceedToCredentials()
        controller.updateCredentials(
            endpointUrl = "https://s3.us-east-1.amazonaws.com",
            bucketName = "my-photos",
            accessKeyId = "ak",
            secretAccessKey = "sk"
        )
        controller.probeConnection()
        assertEquals(OnboardingStep.EXISTING_VAULT_UNLOCK, controller.state.value.step)
        assertEquals(summary, controller.state.value.existingVaultSummary)

        controller.loadSavedPassphraseFromCredentialManager()
        assertEquals("saved-pass-2026", controller.state.value.unlockPassphrase)

        controller.unlockExistingVault()
        assertEquals(OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES, controller.state.value.step)
        assertEquals(12, controller.state.value.restoredFileCount)
        assertFalse(controller.state.value.enableAutoBackupOnNewDevice)

        controller.finishExistingVaultOnboarding()
        assertEquals(OnboardingStep.COMPLETE, controller.state.value.step)
        assertEquals("", controller.state.value.unlockPassphrase)
    }

    @Test
    fun returningUserUnlocksViaRecoveryKeyAndFossCredManFailureNeverBlocks() = runTest {
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = true)),
            mnemonicToReturn = sampleMnemonic
        )
        val unsupportedCredMan = FakeCredentialBridge(saveReturns = false, savedToReturn = null)
        val controller = OnboardingController(gateway, unsupportedCredMan)

        controller.updateCredentials(
            endpointUrl = "http://127.0.0.1:9000",
            bucketName = "minio",
            accessKeyId = "minioadmin",
            secretAccessKey = "minioadmin"
        )
        controller.probeConnection()
        controller.setUnlockMode(UnlockMode.RECOVERY_KEY)

        controller.updateUnlockRecoveryInput("bad words")
        controller.unlockExistingVault()
        assertEquals(OnboardingStep.EXISTING_VAULT_UNLOCK, controller.state.value.step)
        assertNotNull(controller.state.value.errorMessage)

        controller.updateUnlockRecoveryInput(sampleMnemonic.joinToString(" "))
        controller.unlockExistingVault()
        assertEquals(OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES, controller.state.value.step)
        assertNull(controller.state.value.errorMessage)
    }

    @Test
    fun clockSkewErrorSurfacesActionableMessageWithoutAdvancing() = runTest {
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Failure(CipherSiloError.AuthError.ClockSkew())
        )
        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.BACKBLAZE_B2)
        controller.proceedToCredentials()
        controller.updateCredentials(
            endpointUrl = "https://s3.us-west-004.backblazeb2.com",
            bucketName = "b2-vault",
            accessKeyId = "ak",
            secretAccessKey = "sk"
        )
        controller.probeConnection()
        assertEquals(OnboardingStep.CREDENTIALS_PROBE, controller.state.value.step)
        assertTrue(controller.state.value.errorMessage!!.contains("date & time", ignoreCase = true))
    }
}
