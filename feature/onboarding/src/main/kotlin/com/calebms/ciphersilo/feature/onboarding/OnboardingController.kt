package com.calebms.ciphersilo.feature.onboarding

import com.calebms.ciphersilo.core.model.AddressingStyle
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.BucketConfig
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.PassphraseStrength
import com.calebms.ciphersilo.core.model.ProviderPreset
import com.calebms.ciphersilo.core.model.SftpAuthMode
import com.calebms.ciphersilo.core.model.StorageCredentials
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.VaultEnvelopeSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import kotlin.random.Random

enum class OnboardingStep {
    WELCOME,
    CHOOSE_PROVIDER,
    PROVIDER_GUIDE,
    CREDENTIALS_PROBE,
    NEW_VAULT_PASSPHRASE,
    NEW_VAULT_RECOVERY_WORDS,
    NEW_VAULT_VERIFY_WORDS,
    NEW_VAULT_DEFAULTS,
    EXISTING_VAULT_UNLOCK,
    EXISTING_VAULT_NEW_DEVICE_RULES,
    COMPLETE
}

enum class UnlockMode {
    PASSPHRASE,
    RECOVERY_KEY
}

data class PendingSftpHostKey(
    val host: String,
    val port: Int,
    val keyAlgorithm: String,
    val fingerprintSha256: String
)

data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.WELCOME,
    val selectedPreset: ProviderPreset = ProviderPreset.CLOUDFLARE_R2,
    val endpointUrl: String = "",
    val r2AccountId: String = "",
    val useCustomEndpointOverride: Boolean = false,
    val bucketName: String = "",
    val region: String = ProviderPreset.CLOUDFLARE_R2.defaultRegion,
    val addressingStyle: AddressingStyle = ProviderPreset.CLOUDFLARE_R2.defaultAddressingStyle,
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    // SFTP-specific fields
    val sftpHost: String = "",
    val sftpPort: String = "22",
    val sftpAuthMode: SftpAuthMode = SftpAuthMode.PASSWORD,
    val sftpPrivateKeyPem: String = "",
    val sftpPrivateKeyPassphrase: String = "",
    val sftpPinnedHostKeyFingerprint: String? = null,
    val pendingSftpHostKey: PendingSftpHostKey? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val errorActionHint: String? = null,
    val errorDiagnosticDetail: String? = null,
    val infoMessage: String? = null,
    val existingVaultSummary: VaultEnvelopeSummary? = null,
    // Passphrase & creation fields (cleared automatically on COMPLETE)
    val passphrase: String = "",
    val confirmPassphrase: String = "",
    val passphraseStrength: PassphraseStrength = PassphraseStrength.WEAK,
    val passphraseSavedToCredManager: Boolean = false,
    // Recovery key display & 3-word verification
    val generatedMnemonicWords: List<String> = emptyList(),
    val verificationIndices: List<Int> = emptyList(),
    val verificationAnswers: Map<Int, String> = emptyMap(),
    // Unlock fields
    val unlockMode: UnlockMode = UnlockMode.PASSPHRASE,
    val unlockPassphrase: String = "",
    val unlockRecoveryInput: String = "",
    val restoredFileCount: Int = 0,
    // Backup & sync defaults (DCIM/Camera ON, Screenshots OFF, Wi-Fi only)
    val backupCameraEnabled: Boolean = true,
    val backupScreenshotsEnabled: Boolean = false,
    val includeVideos: Boolean = true,
    val networkConstraint: NetworkConstraint = NetworkConstraint.WIFI_ONLY,
    val requireCharging: Boolean = false,
    val periodicIntervalMinutes: Long? = 360L,
    val biometricLockEnabled: Boolean = false,
    val enableAutoBackupOnNewDevice: Boolean = false
) {
    fun credentialManagerId(): String {
        if (selectedPreset == ProviderPreset.SFTP) {
            val cleanHost = sftpHost.trim().ifEmpty { "sftp" }
            return "ciphersilo:$cleanHost"
        }
        val cleanBucket = bucketName.trim()
        if (selectedPreset == ProviderPreset.WEBDAV && cleanBucket.isEmpty()) {
            val normalized = if (endpointUrl.isBlank()) "" else OnboardingController.normalizeEndpointUrl(endpointUrl)
            val host = runCatching { java.net.URI(normalized).host }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: "webdav"
            return "ciphersilo:$host"
        }
        return "ciphersilo:$cleanBucket"
    }
}

class OnboardingController(
    private val gateway: OnboardingGateway,
    private val credentialBridge: PassphraseCredentialBridge? = null,
    private val verificationIndexProvider: () -> List<Int> = {
        (0 until 24).shuffled(Random.Default).take(3).sorted()
    },
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val allowInsecureWebDavHttp: Boolean = false
) {
    private val _state = MutableStateFlow(OnboardingUiState())
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()

    fun startOnboarding() {
        _state.update {
            it.copy(
                step = OnboardingStep.CHOOSE_PROVIDER,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun selectProvider(preset: ProviderPreset) {
        _state.update { current ->
            val newRegion: String
            val newEndpoint: String
            val newOverride: Boolean
            when (preset) {
                ProviderPreset.CLOUDFLARE_R2 -> {
                    newRegion = "auto"
                    newEndpoint = buildR2Endpoint(current.r2AccountId)
                    newOverride = false
                }
                ProviderPreset.AWS_S3 -> {
                    newRegion = preset.defaultRegion
                    newEndpoint = buildAwsEndpoint(newRegion)
                    newOverride = false
                }
                ProviderPreset.BACKBLAZE_B2 -> {
                    newRegion = ""
                    newEndpoint = ""
                    newOverride = false
                }
                ProviderPreset.GCS -> {
                    newRegion = "auto"
                    newEndpoint = GCS_DEFAULT_ENDPOINT
                    newOverride = false
                }
                ProviderPreset.WEBDAV -> {
                    newRegion = "webdav"
                    newEndpoint = ""
                    newOverride = false
                }
                ProviderPreset.SFTP -> {
                    newRegion = "sftp"
                    newEndpoint = ""
                    newOverride = false
                }
                ProviderPreset.CUSTOM_S3 -> {
                    newRegion = preset.defaultRegion
                    newEndpoint = ""
                    newOverride = true
                }
            }
            current.copy(
                selectedPreset = preset,
                region = newRegion,
                endpointUrl = newEndpoint,
                useCustomEndpointOverride = newOverride,
                addressingStyle = preset.defaultAddressingStyle,
                step = OnboardingStep.PROVIDER_GUIDE,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun proceedToCredentials() {
        _state.update {
            it.copy(
                step = OnboardingStep.CREDENTIALS_PROBE,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun goBack() {
        _state.update { current ->
            val prev = when (current.step) {
                OnboardingStep.WELCOME -> OnboardingStep.WELCOME
                OnboardingStep.CHOOSE_PROVIDER -> OnboardingStep.WELCOME
                OnboardingStep.PROVIDER_GUIDE -> OnboardingStep.CHOOSE_PROVIDER
                OnboardingStep.CREDENTIALS_PROBE -> OnboardingStep.PROVIDER_GUIDE
                OnboardingStep.NEW_VAULT_PASSPHRASE -> OnboardingStep.CREDENTIALS_PROBE
                OnboardingStep.NEW_VAULT_RECOVERY_WORDS -> OnboardingStep.NEW_VAULT_RECOVERY_WORDS
                OnboardingStep.NEW_VAULT_VERIFY_WORDS -> OnboardingStep.NEW_VAULT_RECOVERY_WORDS
                OnboardingStep.NEW_VAULT_DEFAULTS -> OnboardingStep.NEW_VAULT_DEFAULTS
                OnboardingStep.EXISTING_VAULT_UNLOCK -> OnboardingStep.CREDENTIALS_PROBE
                OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES -> OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES
                OnboardingStep.COMPLETE -> OnboardingStep.COMPLETE
            }
            current.copy(
                step = prev,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null,
                infoMessage = null
            )
        }
    }

    fun updateR2AccountId(rawInput: String) {
        val trimmed = rawInput.trim()
        val extracted = parseR2AccountIdFromUrl(trimmed) ?: trimmed
        _state.update { current ->
            current.copy(
                r2AccountId = extracted,
                region = "auto",
                endpointUrl = if (!current.useCustomEndpointOverride) buildR2Endpoint(extracted) else current.endpointUrl,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun toggleCustomEndpointOverride(enabled: Boolean) {
        _state.update { current ->
            val updatedEndpoint = if (!enabled) {
                when (current.selectedPreset) {
                    ProviderPreset.CLOUDFLARE_R2 -> buildR2Endpoint(current.r2AccountId)
                    ProviderPreset.AWS_S3 -> buildAwsEndpoint(current.region)
                    ProviderPreset.GCS -> GCS_DEFAULT_ENDPOINT
                    else -> current.endpointUrl
                }
            } else {
                current.endpointUrl
            }
            current.copy(
                useCustomEndpointOverride = enabled,
                endpointUrl = updatedEndpoint,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateCredentials(
        endpointUrl: String? = null,
        bucketName: String? = null,
        region: String? = null,
        addressingStyle: AddressingStyle? = null,
        accessKeyId: String? = null,
        secretAccessKey: String? = null
    ) {
        _state.update { current ->
            val nextEndpointRaw = endpointUrl ?: current.endpointUrl
            var nextRegion = region ?: current.region
            var nextEndpoint = nextEndpointRaw
            var nextR2AccountId = current.r2AccountId

            when (current.selectedPreset) {
                ProviderPreset.BACKBLAZE_B2 -> {
                    if (endpointUrl != null) {
                        nextRegion = parseBackblazeRegion(endpointUrl).orEmpty()
                    }
                }
                ProviderPreset.CLOUDFLARE_R2 -> {
                    nextRegion = "auto"
                    if (endpointUrl != null && nextR2AccountId.isBlank()) {
                        parseR2AccountIdFromUrl(endpointUrl)?.let { nextR2AccountId = it }
                    }
                }
                ProviderPreset.AWS_S3 -> {
                    if (region != null && !current.useCustomEndpointOverride) {
                        nextEndpoint = buildAwsEndpoint(region)
                    }
                }
                ProviderPreset.GCS -> {
                    if (!current.useCustomEndpointOverride && nextEndpoint.isBlank()) {
                        nextEndpoint = GCS_DEFAULT_ENDPOINT
                    }
                }
                ProviderPreset.WEBDAV -> {
                    nextRegion = "webdav"
                }
                ProviderPreset.SFTP -> {
                    nextRegion = "sftp"
                }
                ProviderPreset.CUSTOM_S3 -> Unit
            }

            current.copy(
                endpointUrl = nextEndpoint,
                r2AccountId = nextR2AccountId,
                bucketName = bucketName ?: current.bucketName,
                region = nextRegion,
                addressingStyle = addressingStyle ?: current.addressingStyle,
                accessKeyId = accessKeyId ?: current.accessKeyId,
                secretAccessKey = secretAccessKey ?: current.secretAccessKey,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateSftpHost(host: String) {
        _state.update { current ->
            val hostChanged = host.trim() != current.sftpHost.trim()
            current.copy(
                sftpHost = host,
                sftpPinnedHostKeyFingerprint = if (hostChanged) null else current.sftpPinnedHostKeyFingerprint,
                pendingSftpHostKey = if (hostChanged) null else current.pendingSftpHostKey,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateSftpPort(port: String) {
        val filtered = port.filter { it.isDigit() }.take(5)
        _state.update { current ->
            val portChanged = filtered != current.sftpPort
            current.copy(
                sftpPort = filtered,
                sftpPinnedHostKeyFingerprint = if (portChanged) null else current.sftpPinnedHostKeyFingerprint,
                pendingSftpHostKey = if (portChanged) null else current.pendingSftpHostKey,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun selectSftpAuthMode(mode: SftpAuthMode) {
        _state.update {
            it.copy(
                sftpAuthMode = mode,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateSftpPrivateKeyPem(pem: String) {
        _state.update {
            it.copy(
                sftpPrivateKeyPem = pem,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateSftpPrivateKeyPassphrase(passphrase: String) {
        _state.update {
            it.copy(
                sftpPrivateKeyPassphrase = passphrase,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun dismissSftpHostKeyPrompt() {
        _state.update {
            it.copy(
                pendingSftpHostKey = null,
                infoMessage = "Connection cancelled — server fingerprint was not trusted."
            )
        }
    }

    suspend fun confirmSftpHostKeyAndProbe() {
        val pending = _state.value.pendingSftpHostKey ?: return
        _state.update {
            it.copy(
                sftpPinnedHostKeyFingerprint = pending.fingerprintSha256,
                pendingSftpHostKey = null,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null,
                infoMessage = null
            )
        }
        probeConnection()
    }

    suspend fun probeConnection() {
        val current = _state.value
        if (current.selectedPreset == ProviderPreset.WEBDAV) {
            val validationError = validateWebDavBaseUrl(current.endpointUrl, allowInsecureWebDavHttp)
            if (validationError != null) {
                _state.update {
                    it.copy(
                        errorMessage = validationError,
                        errorActionHint = null,
                        errorDiagnosticDetail = null
                    )
                }
                return
            }
        }
        if (current.selectedPreset == ProviderPreset.SFTP) {
            val validationError = validateSftpInputs(current)
            if (validationError != null) {
                _state.update {
                    it.copy(
                        errorMessage = validationError,
                        errorActionHint = null,
                        errorDiagnosticDetail = null
                    )
                }
                return
            }
        }
        val config = buildBucketConfig(current) ?: run {
            val missingMsg = when (current.selectedPreset) {
                ProviderPreset.BACKBLAZE_B2 -> "Please fill in Endpoint, Bucket Name, keyID, and applicationKey."
                ProviderPreset.CLOUDFLARE_R2 -> "Please fill in Account ID (or Endpoint), Bucket Name, Access Key ID, and Secret Access Key."
                ProviderPreset.AWS_S3 -> "Please fill in Region, Bucket Name, Access Key ID, and Secret Access Key."
                ProviderPreset.GCS -> "Please fill in Bucket Name, HMAC Access Key, and HMAC Secret."
                ProviderPreset.WEBDAV -> "Please fill in WebDAV URL, Username, and App Password."
                ProviderPreset.SFTP -> "Please fill in Host, Port, Username, and Password or SSH Private Key."
                ProviderPreset.CUSTOM_S3 -> "Please fill in Endpoint URL, Bucket Name, Access Key ID, and Secret Access Key."
            }
            _state.update {
                it.copy(
                    errorMessage = missingMsg,
                    errorActionHint = null,
                    errorDiagnosticDetail = null
                )
            }
            return
        }

        _state.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null,
                infoMessage = null
            )
        }
        when (val result = gateway.probeBucket(config)) {
            is CipherSiloResult.Success -> {
                val probe = result.value
                if (probe.existingVaultDetected) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            existingVaultSummary = probe.vaultEnvelopeSummary,
                            step = OnboardingStep.EXISTING_VAULT_UNLOCK,
                            infoMessage = "Existing vault detected — your vault will never be overwritten."
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            existingVaultSummary = null,
                            step = OnboardingStep.NEW_VAULT_PASSPHRASE
                        )
                    }
                }
            }
            is CipherSiloResult.Failure -> {
                val err = result.error
                if (err is CipherSiloError.AuthError.UntrustedHostKey) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            pendingSftpHostKey = PendingSftpHostKey(
                                host = err.host,
                                port = err.port,
                                keyAlgorithm = err.keyAlgorithm,
                                fingerprintSha256 = err.fingerprintSha256
                            ),
                            errorMessage = null,
                            errorActionHint = null,
                            errorDiagnosticDetail = null,
                            infoMessage = null
                        )
                    }
                    return
                }
                val (msg, hint, diag) = mapUserError(err, current, config.region)
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = msg,
                        errorActionHint = hint,
                        errorDiagnosticDetail = diag
                    )
                }
            }
        }
    }

    fun updateNewPassphrase(passphrase: String) {
        val strength = gateway.evaluatePassphraseStrength(passphrase.toCharArray())
        _state.update {
            it.copy(
                passphrase = passphrase,
                passphraseStrength = strength,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateConfirmPassphrase(confirm: String) {
        _state.update {
            it.copy(
                confirmPassphrase = confirm,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    suspend fun createNewVault() {
        val current = _state.value
        if (current.passphrase.length < 8) {
            _state.update { it.copy(errorMessage = "Use a passphrase of at least 8 characters.") }
            return
        }
        if (current.passphrase != current.confirmPassphrase) {
            _state.update { it.copy(errorMessage = "Passphrases do not match.") }
            return
        }
        val config = buildBucketConfig(current) ?: run {
            _state.update { it.copy(errorMessage = "Missing bucket configuration.") }
            return
        }

        _state.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
        val passChars = current.passphrase.toCharArray()
        val result = try {
            gateway.initializeNewVault(
                config = config,
                passphrase = passChars,
                defaultBackupRules = buildDefaultRules(current),
                syncPreferences = buildSyncPreferences(current)
            )
        } finally {
            passChars.fill('\u0000')
        }

        when (result) {
            is CipherSiloResult.Success -> {
                // Hard Guardrail #7: save ONLY the Vault Passphrase (NEVER the 24-word BIP39 key).
                // Swallow/handle unsupported Credential Manager on de-Googled foss builds gracefully.
                val saved = credentialBridge?.saveVaultPassphrase(
                    bucketName = config.bucketName,
                    passphrase = current.passphrase
                ) ?: false

                val indices = verificationIndexProvider().distinct().take(3).sorted()
                _state.update {
                    it.copy(
                        isLoading = false,
                        passphraseSavedToCredManager = saved,
                        generatedMnemonicWords = result.value,
                        verificationIndices = indices,
                        verificationAnswers = emptyMap(),
                        step = OnboardingStep.NEW_VAULT_RECOVERY_WORDS,
                        infoMessage = if (saved) {
                            "Passphrase saved to your password manager."
                        } else {
                            null
                        }
                    )
                }
            }
            is CipherSiloResult.Failure -> {
                val err = result.error
                if (err is CipherSiloError.AuthError.UntrustedHostKey) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            pendingSftpHostKey = PendingSftpHostKey(
                                host = err.host,
                                port = err.port,
                                keyAlgorithm = err.keyAlgorithm,
                                fingerprintSha256 = err.fingerprintSha256
                            ),
                            errorMessage = null,
                            errorActionHint = null,
                            errorDiagnosticDetail = null,
                            infoMessage = null
                        )
                    }
                    return
                }
                val (msg, hint, diag) = mapUserError(err, current, config.region)
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = msg,
                        errorActionHint = hint,
                        errorDiagnosticDetail = diag
                    )
                }
            }
        }
    }

    fun proceedToWordVerification() {
        _state.update {
            it.copy(
                step = OnboardingStep.NEW_VAULT_VERIFY_WORDS,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null,
                infoMessage = null
            )
        }
    }

    fun updateVerificationAnswer(wordIndex: Int, value: String) {
        _state.update {
            it.copy(
                verificationAnswers = it.verificationAnswers + (wordIndex to value),
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun verifySelectedRecoveryWords() {
        val current = _state.value
        val words = current.generatedMnemonicWords
        val allMatch = current.verificationIndices.all { idx ->
            val expected = words.getOrNull(idx)?.trim()?.lowercase(Locale.ROOT) ?: return@all false
            val entered = current.verificationAnswers[idx]?.trim()?.lowercase(Locale.ROOT).orEmpty()
            entered == expected
        }
        if (!allMatch) {
            _state.update {
                it.copy(errorMessage = "One or more recovery words do not match. Please double-check your backup.")
            }
            return
        }
        _state.update {
            it.copy(
                step = OnboardingStep.NEW_VAULT_DEFAULTS,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateDefaults(
        backupCameraEnabled: Boolean? = null,
        backupScreenshotsEnabled: Boolean? = null,
        includeVideos: Boolean? = null,
        networkConstraint: NetworkConstraint? = null,
        requireCharging: Boolean? = null,
        periodicIntervalMinutes: Long? = _state.value.periodicIntervalMinutes,
        biometricLockEnabled: Boolean? = null,
        enableAutoBackupOnNewDevice: Boolean? = null
    ) {
        _state.update {
            it.copy(
                backupCameraEnabled = backupCameraEnabled ?: it.backupCameraEnabled,
                backupScreenshotsEnabled = backupScreenshotsEnabled ?: it.backupScreenshotsEnabled,
                includeVideos = includeVideos ?: it.includeVideos,
                networkConstraint = networkConstraint ?: it.networkConstraint,
                requireCharging = requireCharging ?: it.requireCharging,
                periodicIntervalMinutes = periodicIntervalMinutes,
                biometricLockEnabled = biometricLockEnabled ?: it.biometricLockEnabled,
                enableAutoBackupOnNewDevice = enableAutoBackupOnNewDevice ?: it.enableAutoBackupOnNewDevice
            )
        }
    }

    fun finishNewVaultOnboarding() {
        clearSensitiveInputsAndComplete()
    }

    fun setUnlockMode(mode: UnlockMode) {
        _state.update {
            it.copy(
                unlockMode = mode,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateUnlockPassphrase(value: String) {
        _state.update {
            it.copy(
                unlockPassphrase = value,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    fun updateUnlockRecoveryInput(value: String) {
        _state.update {
            it.copy(
                unlockRecoveryInput = value,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    suspend fun loadSavedPassphraseFromCredentialManager() {
        val saved = credentialBridge?.getSavedPassphrase()
        if (saved == null) {
            _state.update { it.copy(infoMessage = "No saved CipherSilo passphrase found on this device.") }
        } else {
            _state.update {
                it.copy(
                    unlockMode = UnlockMode.PASSPHRASE,
                    unlockPassphrase = saved.passphrase,
                    infoMessage = "Loaded saved passphrase for ${saved.id}."
                )
            }
        }
    }

    suspend fun unlockExistingVault() {
        val current = _state.value
        val config = buildBucketConfig(current) ?: run {
            _state.update { it.copy(errorMessage = "Missing bucket configuration.") }
            return
        }

        _state.update {
            it.copy(
                isLoading = true,
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null,
                infoMessage = null
            )
        }
        val result = when (current.unlockMode) {
            UnlockMode.PASSPHRASE -> {
                val passChars = current.unlockPassphrase.toCharArray()
                try {
                    gateway.unlockWithPassphrase(config, passChars)
                } finally {
                    passChars.fill('\u0000')
                }
            }
            UnlockMode.RECOVERY_KEY -> {
                val words = current.unlockRecoveryInput
                    .trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }
                if (!gateway.validateRecoveryMnemonic(words)) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = "Invalid 24-word BIP39 recovery key. Check spelling and word order."
                        )
                    }
                    return
                }
                gateway.unlockWithRecoveryKey(config, words)
            }
        }

        when (result) {
            is CipherSiloResult.Success -> {
                _state.update {
                    it.copy(
                        isLoading = false,
                        restoredFileCount = result.value,
                        step = OnboardingStep.EXISTING_VAULT_NEW_DEVICE_RULES,
                        errorMessage = null,
                        errorActionHint = null,
                        errorDiagnosticDetail = null
                    )
                }
            }
            is CipherSiloResult.Failure -> {
                val err = result.error
                if (err is CipherSiloError.AuthError.UntrustedHostKey) {
                    _state.update {
                        it.copy(
                            isLoading = false,
                            pendingSftpHostKey = PendingSftpHostKey(
                                host = err.host,
                                port = err.port,
                                keyAlgorithm = err.keyAlgorithm,
                                fingerprintSha256 = err.fingerprintSha256
                            ),
                            errorMessage = null,
                            errorActionHint = null,
                            errorDiagnosticDetail = null,
                            infoMessage = null
                        )
                    }
                    return
                }
                val (msg, hint, diag) = mapUserError(err, current, config.region)
                _state.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = msg,
                        errorActionHint = hint,
                        errorDiagnosticDetail = diag
                    )
                }
            }
        }
    }

    fun finishExistingVaultOnboarding() {
        clearSensitiveInputsAndComplete()
    }

    private fun clearSensitiveInputsAndComplete() {
        _state.update {
            it.copy(
                step = OnboardingStep.COMPLETE,
                secretAccessKey = "",
                sftpPrivateKeyPem = "",
                sftpPrivateKeyPassphrase = "",
                pendingSftpHostKey = null,
                passphrase = "",
                confirmPassphrase = "",
                generatedMnemonicWords = emptyList(),
                verificationAnswers = emptyMap(),
                unlockPassphrase = "",
                unlockRecoveryInput = "",
                errorMessage = null,
                errorActionHint = null,
                errorDiagnosticDetail = null
            )
        }
    }

    private fun buildBucketConfig(state: OnboardingUiState): BucketConfig? {
        if (state.selectedPreset == ProviderPreset.SFTP) {
            val host = state.sftpHost.trim().trim('[', ']')
            val port = state.sftpPort.toIntOrNull() ?: return null
            val username = state.accessKeyId.trim()
            if (host.isEmpty() || port !in 1..65535 || username.isEmpty()) return null
            val password = state.secretAccessKey
            val privateKey = state.sftpPrivateKeyPem.trim()
            val keyPassphrase = state.sftpPrivateKeyPassphrase
            when (state.sftpAuthMode) {
                SftpAuthMode.PASSWORD -> if (password.isEmpty()) return null
                SftpAuthMode.PRIVATE_KEY -> if (privateKey.isEmpty()) return null
            }
            val formattedHost = if (host.contains(':')) "[$host]" else host
            val cleanRoot = normalizeSftpRemotePath(state.bucketName)
            return BucketConfig(
                preset = ProviderPreset.SFTP,
                endpointUrl = "sftp://$formattedHost:$port",
                bucketName = cleanRoot,
                region = "sftp",
                addressingStyle = AddressingStyle.PATH_STYLE,
                credentials = StorageCredentials(
                    accessKeyId = username,
                    secretAccessKey = if (state.sftpAuthMode == SftpAuthMode.PASSWORD) password else "",
                    sftpAuthMode = state.sftpAuthMode,
                    sftpPrivateKeyPem = if (state.sftpAuthMode == SftpAuthMode.PRIVATE_KEY) privateKey else null,
                    sftpPrivateKeyPassphrase = if (state.sftpAuthMode == SftpAuthMode.PRIVATE_KEY && keyPassphrase.isNotEmpty()) {
                        keyPassphrase
                    } else {
                        null
                    },
                    sftpPinnedHostKeyFingerprint = state.sftpPinnedHostKeyFingerprint?.takeIf { it.isNotBlank() }
                )
            )
        }

        val rawEndpoint = when {
            state.selectedPreset == ProviderPreset.CLOUDFLARE_R2 &&
                !state.useCustomEndpointOverride &&
                state.endpointUrl.isBlank() &&
                state.r2AccountId.isNotBlank() -> buildR2Endpoint(state.r2AccountId)
            state.selectedPreset == ProviderPreset.AWS_S3 &&
                !state.useCustomEndpointOverride &&
                state.endpointUrl.isBlank() -> buildAwsEndpoint(state.region)
            state.selectedPreset == ProviderPreset.GCS &&
                !state.useCustomEndpointOverride &&
                state.endpointUrl.isBlank() -> GCS_DEFAULT_ENDPOINT
            else -> state.endpointUrl
        }.trim()

        val accessKey = state.accessKeyId.trim()
        val secretKey = if (state.selectedPreset == ProviderPreset.WEBDAV) {
            state.secretAccessKey
        } else {
            state.secretAccessKey.trim()
        }
        val bucket = if (state.selectedPreset == ProviderPreset.WEBDAV) {
            state.bucketName.trim().split('/').filter { it.isNotEmpty() }.joinToString("/")
        } else {
            state.bucketName.trim()
        }
        val requiresBucket = state.selectedPreset != ProviderPreset.WEBDAV
        if (rawEndpoint.isEmpty() || (requiresBucket && bucket.isEmpty()) || accessKey.isEmpty() || secretKey.isEmpty()) {
            return null
        }

        val normalizedEndpoint = if (state.selectedPreset == ProviderPreset.WEBDAV) {
            rawEndpoint.trimEnd('/')
        } else {
            normalizeEndpointUrl(rawEndpoint)
        }
        val effectiveRegion = when (state.selectedPreset) {
            ProviderPreset.CLOUDFLARE_R2 -> "auto"
            ProviderPreset.GCS -> state.region.trim().ifEmpty { "auto" }
            ProviderPreset.WEBDAV -> "webdav"
            ProviderPreset.BACKBLAZE_B2 -> state.region.trim()
                .ifEmpty { parseBackblazeRegion(normalizedEndpoint).orEmpty() }
                .ifEmpty { state.selectedPreset.defaultRegion }
            else -> state.region.trim().ifEmpty { state.selectedPreset.defaultRegion }
        }

        return BucketConfig(
            preset = state.selectedPreset,
            endpointUrl = normalizedEndpoint,
            bucketName = bucket,
            region = effectiveRegion,
            addressingStyle = if (state.selectedPreset == ProviderPreset.WEBDAV) {
                AddressingStyle.PATH_STYLE
            } else {
                state.addressingStyle
            },
            credentials = StorageCredentials(accessKeyId = accessKey, secretAccessKey = secretKey)
        )
    }

    private fun buildDefaultRules(state: OnboardingUiState): List<BackupRule> {
        val now = clockEpochMs()
        return listOf(
            BackupRule(
                ruleId = "default-dcim-camera",
                sourceType = BackupSourceType.MEDIASTORE_BUCKET,
                sourceIdentifier = "DCIM/Camera",
                sourceLabel = "Camera",
                targetFolderId = "main-root",
                enabled = state.backupCameraEnabled,
                includeVideos = state.includeVideos,
                createdAtEpochMs = now
            ),
            BackupRule(
                ruleId = "default-screenshots",
                sourceType = BackupSourceType.MEDIASTORE_BUCKET,
                sourceIdentifier = "Pictures/Screenshots",
                sourceLabel = "Screenshots",
                targetFolderId = "main-root",
                enabled = state.backupScreenshotsEnabled,
                includeVideos = false,
                createdAtEpochMs = now
            )
        )
    }

    private fun buildSyncPreferences(state: OnboardingUiState): SyncPreferences = SyncPreferences(
        networkConstraint = state.networkConstraint,
        requireCharging = state.requireCharging,
        periodicIntervalMinutes = state.periodicIntervalMinutes,
        biometricLockEnabled = state.biometricLockEnabled
    )

    private fun mapUserError(
        error: CipherSiloError,
        state: OnboardingUiState,
        effectiveRegion: String
    ): Triple<String, String?, String?> {
        val isB2 = state.selectedPreset == ProviderPreset.BACKBLAZE_B2
        val keyIdLabel = if (isB2) "keyID" else "Access Key ID"
        val secretLabel = if (isB2) "applicationKey" else "Secret Access Key"
        val code = error.diagnosticCode
        val diagnostic = if (!code.isNullOrBlank()) {
            "Code: $code · Region: ${effectiveRegion.ifBlank { "auto" }}"
        } else {
            null
        }

        return when {
            code == "SignatureDoesNotMatch" -> Triple(
                "Secret key or region doesn't match.",
                "Re-check $secretLabel and confirm the region matches your bucket endpoint.",
                diagnostic
            )
            code == "AuthorizationHeaderMalformed" || error is CipherSiloError.AuthError.RegionMismatch -> Triple(
                "Region mismatch detected.",
                "Your endpoint region and signing region don't match.",
                diagnostic
            )
            code == "InvalidAccessKeyId" || code == "InvalidSecurity" -> Triple(
                "Key ID not recognized.",
                "Double-check $keyIdLabel (no leading or trailing spaces).",
                diagnostic
            )
            error is CipherSiloError.AuthError.InvalidCredentials && state.selectedPreset == ProviderPreset.WEBDAV -> Triple(
                "WebDAV authentication failed.",
                "Double-check your Username and dedicated App Password.",
                diagnostic
            )
            error is CipherSiloError.AuthError.HostKeyMismatch -> Triple(
                "Server SSH host key changed!",
                "Expected ${error.expectedFingerprint} but received ${error.actualFingerprint}. Connection was blocked to protect your data.",
                diagnostic
            )
            error is CipherSiloError.AuthError.InvalidCredentials && state.selectedPreset == ProviderPreset.SFTP -> Triple(
                "SFTP authentication failed.",
                if (state.sftpAuthMode == SftpAuthMode.PRIVATE_KEY) {
                    "Verify your username, OpenSSH private key, and optional key passphrase."
                } else {
                    "Double-check your SSH username and password."
                },
                diagnostic
            )
            error is CipherSiloError.StorageError.InsufficientRemoteStorage -> Triple(
                if (state.selectedPreset == ProviderPreset.SFTP) {
                    "Remote SFTP server storage is full."
                } else {
                    "Remote WebDAV storage is full."
                },
                "Free up space or increase your storage quota before uploading.",
                diagnostic
            )
            error is CipherSiloError.AuthError.AccessDenied || code == "AccessDenied" -> Triple(
                when (state.selectedPreset) {
                    ProviderPreset.SFTP -> "This account doesn't have permission for that SFTP path."
                    ProviderPreset.WEBDAV -> "This account doesn't have permission for that WebDAV path."
                    else -> "This key doesn't have permission for this bucket."
                },
                when (state.selectedPreset) {
                    ProviderPreset.SFTP -> "Confirm the remote vault path exists and your SSH user can read and write there."
                    ProviderPreset.WEBDAV -> "Verify the WebDAV URL and confirm your App Password has read/write access."
                    else -> "Confirm the key has Read & Write access scoped to this exact bucket."
                },
                diagnostic
            )
            error is CipherSiloError.StorageError.BucketNotFound || code == "NoSuchBucket" -> Triple(
                "Bucket not found.",
                "Check spelling and make sure the endpoint region matches where the bucket lives.",
                diagnostic
            )
            error is CipherSiloError.AuthError.ClockSkew || code == "RequestTimeTooSkewed" -> Triple(
                "Phone clock is out of sync.",
                "Enable Automatic date & time in Android Settings.",
                diagnostic
            )
            error is CipherSiloError.NetworkError.TlsHandshakeFailure ||
                code == "SSLHandshakeException" ||
                code == "SSLException" -> Triple(
                "TLS handshake failed.",
                if (state.selectedPreset == ProviderPreset.CLOUDFLARE_R2) {
                    "Double-check your 32-character Account ID for typos (or include .eu. via Custom endpoint override if your bucket uses EU jurisdiction)."
                } else {
                    "Verify the endpoint hostname and TLS certificate (HTTPS)."
                },
                diagnostic
            )
            error is CipherSiloError.NetworkError.Offline || code == "UnknownHostException" -> Triple(
                "Could not reach the endpoint URL.",
                "Check your internet connection and verify the endpoint URL format.",
                diagnostic
            )
            error is CipherSiloError.CryptoError.WrongPassphraseOrKey -> Triple(
                "Incorrect passphrase or recovery key.",
                null,
                diagnostic
            )
            error is CipherSiloError.CryptoError.InvalidMnemonic -> Triple(
                "Invalid 24-word BIP39 recovery key.",
                null,
                diagnostic
            )
            error is CipherSiloError.VaultError.AlreadyExists -> Triple(
                "An existing vault was detected in this bucket and will not be overwritten.",
                null,
                diagnostic
            )
            else -> Triple(error.message, null, diagnostic)
        }
    }

    companion object {
        const val GCS_DEFAULT_ENDPOINT = "https://storage.googleapis.com"
        private val BACKBLAZE_REGION_REGEX = Regex("""(?i)s3\.([a-z0-9-]+)\.backblazeb2\.com""")
        private val R2_URL_ACCOUNT_REGEX = Regex("""(?i)^https?://([a-z0-9-]+)\.r2\.cloudflarestorage\.com/?.*$""")
        private val R2_ACCOUNT_ID_REGEX = Regex("^[0-9a-fA-F]{32}$")
        private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        fun validateWebDavBaseUrl(rawUrl: String, allowInsecureHttp: Boolean): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return "Please enter your WebDAV server URL."
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
                ?: return "Invalid WebDAV URL."
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
                ?: return "WebDAV URL must start with https://."
            if (uri.host.isNullOrBlank()) return "Invalid WebDAV URL — missing hostname."
            if (!uri.rawUserInfo.isNullOrEmpty()) {
                return "Do not embed credentials in the WebDAV URL. Use the Username and Password fields."
            }
            if (uri.rawQuery != null || uri.rawFragment != null) {
                return "WebDAV URL must not contain query parameters or fragments."
            }
            return when (scheme) {
                "https" -> null
                "http" -> when {
                    !allowInsecureHttp -> "HTTPS is required for WebDAV connections."
                    !isLocalOrPrivateHost(uri.host) ->
                        "Insecure HTTP is only permitted for localhost or local LAN hosts in debug builds."
                    else -> null
                }
                else -> "WebDAV URL must use https://."
            }
        }

        private fun isLocalOrPrivateHost(host: String): Boolean {
            val lower = host.trim().trim('[', ']').lowercase(Locale.ROOT)
            if (lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "10.0.2.2") {
                return true
            }
            if (lower.endsWith(".local")) return true
            val match = IPV4_REGEX.matchEntire(lower) ?: return false
            val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: return false }
            if (octets.any { it !in 0..255 }) return false
            val (a, b) = octets[0] to octets[1]
            return a == 127 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
        }

        fun validateSftpInputs(state: OnboardingUiState): String? {
            val host = state.sftpHost.trim().trim('[', ']')
            if (host.isEmpty()) return "Please enter the SFTP server host or IP address."
            if (host.any { it.isWhitespace() || it == '/' || it == '@' || it == '\\' }) {
                return "SFTP host must be a hostname or IP address (without sftp:// or path)."
            }
            val port = state.sftpPort.toIntOrNull()
            if (port == null || port !in 1..65535) {
                return "SFTP port must be a number between 1 and 65535."
            }
            if (state.accessKeyId.trim().isEmpty()) {
                return "Please enter your SSH / SFTP username."
            }
            val remotePath = state.bucketName.trim()
            if (remotePath.contains('\\') || remotePath.split('/').any { it == ".." }) {
                return "Remote vault path must not contain '..' or backslashes."
            }
            return when (state.sftpAuthMode) {
                SftpAuthMode.PASSWORD -> {
                    if (state.secretAccessKey.isEmpty()) "Please enter your SFTP password." else null
                }
                SftpAuthMode.PRIVATE_KEY -> {
                    if (state.sftpPrivateKeyPem.isBlank()) {
                        "Please paste or import your SSH private key."
                    } else {
                        null
                    }
                }
            }
        }

        fun normalizeSftpRemotePath(raw: String): String {
            val trimmed = raw.trim().replace(Regex("/+"), "/")
            if (trimmed.isEmpty()) return ""
            return if (trimmed == "/") "/" else trimmed.trimEnd('/')
        }

        fun isValidR2AccountIdFormat(accountId: String): Boolean =
            R2_ACCOUNT_ID_REGEX.matches(accountId.trim())

        fun parseBackblazeRegion(endpoint: String): String? =
            BACKBLAZE_REGION_REGEX.find(endpoint.trim())?.groupValues?.getOrNull(1)?.lowercase(Locale.ROOT)

        fun parseR2AccountIdFromUrl(input: String): String? =
            R2_URL_ACCOUNT_REGEX.find(input.trim())?.groupValues?.getOrNull(1)

        fun buildR2Endpoint(accountId: String): String {
            val clean = accountId.trim()
            return if (clean.isEmpty()) "" else "https://$clean.r2.cloudflarestorage.com"
        }

        fun buildAwsEndpoint(region: String): String {
            val clean = region.trim()
            return if (clean.isEmpty()) "" else "https://s3.$clean.amazonaws.com"
        }

        fun normalizeEndpointUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }
    }
}
