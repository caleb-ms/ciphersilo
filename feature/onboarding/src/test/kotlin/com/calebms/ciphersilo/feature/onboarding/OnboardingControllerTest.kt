package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.ConnectionProbeResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SftpAuthMode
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
        var lastProbedConfig: BucketConfig? = null

        override fun evaluatePassphraseStrength(passphrase: CharArray): PassphraseStrength =
            if (passphrase.size >= 12) PassphraseStrength.STRONG else PassphraseStrength.WEAK

        override fun validateRecoveryMnemonic(words: List<String>): Boolean =
            words.size == 24 && words == mnemonicToReturn

        override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> {
            lastProbedConfig = config
            return probeResult
        }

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
        assertTrue(controller.state.value.errorMessage!!.contains("clock", ignoreCase = true))
        assertTrue(controller.state.value.errorActionHint!!.contains("date & time", ignoreCase = true))
        assertEquals("Code: RequestTimeTooSkewed · Region: us-west-004", controller.state.value.errorDiagnosticDetail)
    }

    @Test
    fun backblazeB2AutoDerivesRegionAndNormalizesSchemelessEndpoint() = runTest {
        var capturedConfig: BucketConfig? = null
        val gateway = object : OnboardingGateway by FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        ) {
            override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> {
                capturedConfig = config
                return CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
            }
        }
        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.BACKBLAZE_B2)
        controller.proceedToCredentials()
        controller.updateCredentials(
            endpointUrl = "s3.eu-central-003.backblazeb2.com/",
            bucketName = "my-b2-bucket",
            accessKeyId = "003abc",
            secretAccessKey = "K003secret"
        )
        assertEquals("eu-central-003", controller.state.value.region)
        controller.probeConnection()
        assertEquals("https://s3.eu-central-003.backblazeb2.com", capturedConfig!!.endpointUrl)
        assertEquals("eu-central-003", capturedConfig!!.region)
    }

    @Test
    fun cloudflareR2DerivesEndpointFromAccountIdOrFullUrlAndLocksRegionAuto() = runTest {
        var capturedConfig: BucketConfig? = null
        val gateway = object : OnboardingGateway by FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        ) {
            override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> {
                capturedConfig = config
                return CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
            }
        }
        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.CLOUDFLARE_R2)
        controller.proceedToCredentials()
        controller.updateR2AccountId("https://abcdef123456.r2.cloudflarestorage.com/")
        assertEquals("abcdef123456", controller.state.value.r2AccountId)
        assertEquals("auto", controller.state.value.region)
        assertEquals("https://abcdef123456.r2.cloudflarestorage.com", controller.state.value.endpointUrl)

        controller.updateCredentials(
            bucketName = "r2-vault",
            accessKeyId = "ak-r2",
            secretAccessKey = "sk-r2"
        )
        controller.probeConnection()
        assertEquals("https://abcdef123456.r2.cloudflarestorage.com", capturedConfig!!.endpointUrl)
        assertEquals("auto", capturedConfig!!.region)
    }

    @Test
    fun awsS3AutoDerivesEndpointWhenRegionChanges() {
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        )
        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.AWS_S3)
        controller.proceedToCredentials()
        assertEquals("https://s3.us-east-1.amazonaws.com", controller.state.value.endpointUrl)
        controller.updateCredentials(region = "eu-west-1")
        assertEquals("https://s3.eu-west-1.amazonaws.com", controller.state.value.endpointUrl)
    }

    @Test
    fun allSevenS3ErrorCodesMapToFriendlyMessageActionHintAndDiagnostics() = runTest {
        val cases = listOf(
            CipherSiloError.AuthError.InvalidCredentials("bad sig", "SignatureDoesNotMatch") to
                Triple("Secret key or region doesn't match.", "applicationKey", "Code: SignatureDoesNotMatch · Region: eu-central-003"),
            CipherSiloError.AuthError.RegionMismatch("mismatch", "AuthorizationHeaderMalformed") to
                Triple("Region mismatch detected.", "don't match", "Code: AuthorizationHeaderMalformed · Region: eu-central-003"),
            CipherSiloError.AuthError.InvalidCredentials("bad key", "InvalidAccessKeyId") to
                Triple("Key ID not recognized.", "keyID", "Code: InvalidAccessKeyId · Region: eu-central-003"),
            CipherSiloError.AuthError.AccessDenied("denied", "AccessDenied") to
                Triple("This key doesn't have permission for this bucket.", "Read & Write", "Code: AccessDenied · Region: eu-central-003"),
            CipherSiloError.StorageError.BucketNotFound("missing", "NoSuchBucket") to
                Triple("Bucket not found.", "spelling", "Code: NoSuchBucket · Region: eu-central-003"),
            CipherSiloError.AuthError.ClockSkew() to
                Triple("Phone clock is out of sync.", "Automatic date & time", "Code: RequestTimeTooSkewed · Region: eu-central-003"),
            CipherSiloError.NetworkError.Offline("unreachable", "UnknownHostException") to
                Triple("Could not reach the endpoint URL.", "endpoint URL format", "Code: UnknownHostException · Region: eu-central-003")
        )

        for ((error, expected) in cases) {
            val controller = OnboardingController(FakeGateway(probeResult = CipherSiloResult.Failure(error)))
            controller.selectProvider(ProviderPreset.BACKBLAZE_B2)
            controller.proceedToCredentials()
            controller.updateCredentials(
                endpointUrl = "https://s3.eu-central-003.backblazeb2.com",
                bucketName = "my-b2",
                accessKeyId = "003abc",
                secretAccessKey = "K003secret"
            )
            controller.probeConnection()
            assertEquals(expected.first, controller.state.value.errorMessage)
            assertTrue(
                "Expected hint '${controller.state.value.errorActionHint}' to contain '${expected.second}'",
                controller.state.value.errorActionHint!!.contains(expected.second, ignoreCase = true)
            )
            assertEquals(expected.third, controller.state.value.errorDiagnosticDetail)
        }
    }

    @Test
    fun cloudflareR2AccountIdFormatValidationChecks32HexChars() {
        assertTrue(OnboardingController.isValidR2AccountIdFormat("0123456789abcdef0123456789abcdef"))
        assertTrue(OnboardingController.isValidR2AccountIdFormat("  0123456789ABCDEF0123456789abcdef  "))
        assertFalse(OnboardingController.isValidR2AccountIdFormat(""))
        assertFalse(OnboardingController.isValidR2AccountIdFormat("0123456789abcdef0123456789abcde")) // 31 chars
        assertFalse(OnboardingController.isValidR2AccountIdFormat("0123456789abcdef0123456789abcdef0")) // 33 chars
        assertFalse(OnboardingController.isValidR2AccountIdFormat("0123456789abcdef0123456789abcdeg")) // non-hex
    }

    @Test
    fun tlsHandshakeFailureOnR2ShowsFriendlyAccountIdAndEuHint() = runTest {
        val error = CipherSiloError.NetworkError.TlsHandshakeFailure(
            message = "TLS handshake failed (SSLHandshakeException)",
            diagnosticCode = "SSLHandshakeException"
        )
        val controller = OnboardingController(FakeGateway(probeResult = CipherSiloResult.Failure(error)))
        controller.selectProvider(ProviderPreset.CLOUDFLARE_R2)
        controller.proceedToCredentials()
        controller.updateR2AccountId("0123456789abcdef0123456789abcdef")
        controller.updateCredentials(
            bucketName = "my-r2-bucket",
            accessKeyId = "ak-r2",
            secretAccessKey = "sk-r2"
        )
        controller.probeConnection()

        assertEquals("TLS handshake failed.", controller.state.value.errorMessage)
        assertTrue(controller.state.value.errorActionHint!!.contains("32-character Account ID", ignoreCase = true))
        assertTrue(controller.state.value.errorActionHint!!.contains(".eu.", ignoreCase = true))
        assertEquals("Code: SSLHandshakeException · Region: auto", controller.state.value.errorDiagnosticDetail)
    }

    @Test
    fun gcsPresetBuildsPathStyleConfigWithDefaultEndpointAndGuide() = runTest {
        val gateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        )
        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.GCS)

        assertEquals(OnboardingStep.PROVIDER_GUIDE, controller.state.value.step)
        assertEquals("https://storage.googleapis.com", controller.state.value.endpointUrl)
        assertEquals("auto", controller.state.value.region)
        assertEquals(5, ProviderGuides.forPreset(ProviderPreset.GCS).cards.size)

        controller.proceedToCredentials()
        controller.updateCredentials(
            bucketName = "my-gcs-vault",
            region = "europe-west1",
            accessKeyId = "GOOG1ETEST",
            secretAccessKey = "SECRET"
        )
        controller.probeConnection()

        assertEquals(OnboardingStep.NEW_VAULT_PASSPHRASE, controller.state.value.step)
        val probed = gateway.lastProbedConfig!!
        assertEquals(ProviderPreset.GCS, probed.preset)
        assertEquals("https://storage.googleapis.com", probed.endpointUrl)
        assertEquals("my-gcs-vault", probed.bucketName)
        assertEquals("europe-west1", probed.region)
    }

    @Test
    fun webDavEnforcesHttpsInReleaseAllowsLocalHttpInDebugAndSupportsOptionalSubfolder() = runTest {
        assertEquals(5, ProviderGuides.forPreset(ProviderPreset.WEBDAV).cards.size)

        // Release mode blocks HTTP even on localhost
        val releaseGateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        )
        val releaseController = OnboardingController(releaseGateway, allowInsecureWebDavHttp = false)
        releaseController.selectProvider(ProviderPreset.WEBDAV)
        releaseController.proceedToCredentials()
        releaseController.updateCredentials(
            endpointUrl = "http://127.0.0.1:8088",
            accessKeyId = "tester",
            secretAccessKey = "secretpass"
        )
        releaseController.probeConnection()
        assertTrue(releaseController.state.value.errorMessage!!.contains("HTTPS", ignoreCase = true))
        assertEquals(null, releaseGateway.lastProbedConfig)

        // Debug mode allows localhost HTTP and blank optional subfolder
        val debugGateway = FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        )
        val debugController = OnboardingController(debugGateway, allowInsecureWebDavHttp = true)
        debugController.selectProvider(ProviderPreset.WEBDAV)
        debugController.proceedToCredentials()
        debugController.updateCredentials(
            endpointUrl = "http://127.0.0.1:8088/",
            bucketName = "",
            accessKeyId = "tester",
            secretAccessKey = "secretpass"
        )
        debugController.probeConnection()
        assertEquals(OnboardingStep.NEW_VAULT_PASSPHRASE, debugController.state.value.step)
        val probed = debugGateway.lastProbedConfig!!
        assertEquals(ProviderPreset.WEBDAV, probed.preset)
        assertEquals("http://127.0.0.1:8088", probed.endpointUrl)
        assertEquals("", probed.bucketName)
        assertEquals("ciphersilo:127.0.0.1", probed.credentialManagerId())

        // WebDAV 507 maps to full remote storage message
        val fullGateway = FakeGateway(
            probeResult = CipherSiloResult.Failure(CipherSiloError.StorageError.InsufficientRemoteStorage())
        )
        val fullController = OnboardingController(fullGateway)
        fullController.selectProvider(ProviderPreset.WEBDAV)
        fullController.proceedToCredentials()
        fullController.updateCredentials(
            endpointUrl = "https://cloud.example.com/remote.php/dav/files/alice/",
            bucketName = "CipherSilo",
            accessKeyId = "alice",
            secretAccessKey = "app-pass"
        )
        fullController.probeConnection()
        assertTrue(fullController.state.value.errorMessage!!.contains("full", ignoreCase = true))
    }

    @Test
    fun sftpTofuConfirmationFlowPinsFingerprintAndSupportsPrivateKeyAuth() = runTest {
        assertEquals(5, ProviderGuides.forPreset(ProviderPreset.SFTP).cards.size)

        var callCount = 0
        val gateway = object : OnboardingGateway by FakeGateway(
            probeResult = CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
        ) {
            var lastConfig: BucketConfig? = null
            override suspend fun probeBucket(config: BucketConfig): CipherSiloResult<ConnectionProbeResult> {
                lastConfig = config
                callCount++
                return if (config.credentials.sftpPinnedHostKeyFingerprint.isNullOrBlank()) {
                    CipherSiloResult.Failure(
                        CipherSiloError.AuthError.UntrustedHostKey(
                            host = "vps.example.com",
                            port = 2222,
                            keyAlgorithm = "ssh-ed25519",
                            fingerprintSha256 = "SHA256:testServerFingerprint123"
                        )
                    )
                } else {
                    CipherSiloResult.Success(ConnectionProbeResult(true, existingVaultDetected = false))
                }
            }
        }

        val controller = OnboardingController(gateway)
        controller.selectProvider(ProviderPreset.SFTP)
        controller.proceedToCredentials()
        controller.updateSftpHost("vps.example.com")
        controller.updateSftpPort("2222")
        controller.updateCredentials(accessKeyId = "backup", bucketName = "/CipherSilo/")
        controller.selectSftpAuthMode(SftpAuthMode.PRIVATE_KEY)
        controller.updateSftpPrivateKeyPem("-----BEGIN OPENSSH PRIVATE KEY-----\nTEST\n-----END OPENSSH PRIVATE KEY-----")
        controller.updateSftpPrivateKeyPassphrase("pw")

        // First probe triggers TOFU confirmation prompt
        controller.probeConnection()
        assertEquals(1, callCount)
        assertEquals("SHA256:testServerFingerprint123", controller.state.value.pendingSftpHostKey?.fingerprintSha256)
        assertEquals(OnboardingStep.CREDENTIALS_PROBE, controller.state.value.step)
        assertEquals(null, controller.state.value.errorMessage)

        // Confirming pins fingerprint and re-probes into NEW_VAULT_PASSPHRASE
        controller.confirmSftpHostKeyAndProbe()
        assertEquals(2, callCount)
        assertEquals("SHA256:testServerFingerprint123", controller.state.value.sftpPinnedHostKeyFingerprint)
        assertEquals(null, controller.state.value.pendingSftpHostKey)
        assertEquals(OnboardingStep.NEW_VAULT_PASSPHRASE, controller.state.value.step)

        val pinned = gateway.lastConfig!!
        assertEquals(ProviderPreset.SFTP, pinned.preset)
        assertEquals("sftp://vps.example.com:2222", pinned.endpointUrl)
        assertEquals("/CipherSilo", pinned.bucketName)
        assertEquals(SftpAuthMode.PRIVATE_KEY, pinned.credentials.sftpAuthMode)
        assertEquals("SHA256:testServerFingerprint123", pinned.credentials.sftpPinnedHostKeyFingerprint)

        // Changing host clears pinned fingerprint so user must re-verify new host
        controller.updateSftpHost("other.example.com")
        assertEquals(null, controller.state.value.sftpPinnedHostKeyFingerprint)
    }

    @Test
    fun sftpHostKeyMismatchShowsBlockedSecurityWarning() = runTest {
        val mismatch = CipherSiloError.AuthError.HostKeyMismatch(
            host = "vps.example.com",
            port = 22,
            expectedFingerprint = "SHA256:old",
            actualFingerprint = "SHA256:new"
        )
        val controller = OnboardingController(FakeGateway(probeResult = CipherSiloResult.Failure(mismatch)))
        controller.selectProvider(ProviderPreset.SFTP)
        controller.proceedToCredentials()
        controller.updateSftpHost("vps.example.com")
        controller.updateCredentials(
            accessKeyId = "backup",
            secretAccessKey = "secret",
            bucketName = "/vault"
        )
        controller.probeConnection()
        assertTrue(controller.state.value.errorMessage!!.contains("host key changed", ignoreCase = true))
        assertTrue(controller.state.value.errorActionHint!!.contains("SHA256:old"))
        assertTrue(controller.state.value.errorActionHint!!.contains("SHA256:new"))
    }
}
