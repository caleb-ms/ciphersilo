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

data class OnboardingUiState(
    val step: OnboardingStep = OnboardingStep.WELCOME,
    val selectedPreset: ProviderPreset = ProviderPreset.CLOUDFLARE_R2,
    val endpointUrl: String = "",
    val bucketName: String = "",
    val region: String = ProviderPreset.CLOUDFLARE_R2.defaultRegion,
    val addressingStyle: AddressingStyle = ProviderPreset.CLOUDFLARE_R2.defaultAddressingStyle,
    val accessKeyId: String = "",
    val secretAccessKey: String = "",
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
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
    fun credentialManagerId(): String = "ciphersilo:${bucketName.trim()}"
}

class OnboardingController(
    private val gateway: OnboardingGateway,
    private val credentialBridge: PassphraseCredentialBridge? = null,
    private val verificationIndexProvider: () -> List<Int> = {
        (0 until 24).shuffled(Random.Default).take(3).sorted()
    },
    private val clockEpochMs: () -> Long = System::currentTimeMillis
) {
    private val _state = MutableStateFlow(OnboardingUiState())
    val state: StateFlow<OnboardingUiState> = _state.asStateFlow()

    fun startOnboarding() {
        _state.update { it.copy(step = OnboardingStep.CHOOSE_PROVIDER, errorMessage = null) }
    }

    fun selectProvider(preset: ProviderPreset) {
        _state.update {
            it.copy(
                selectedPreset = preset,
                region = preset.defaultRegion,
                addressingStyle = preset.defaultAddressingStyle,
                step = OnboardingStep.PROVIDER_GUIDE,
                errorMessage = null
            )
        }
    }

    fun proceedToCredentials() {
        _state.update { it.copy(step = OnboardingStep.CREDENTIALS_PROBE, errorMessage = null) }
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
            current.copy(step = prev, errorMessage = null, infoMessage = null)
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
        _state.update {
            it.copy(
                endpointUrl = endpointUrl ?: it.endpointUrl,
                bucketName = bucketName ?: it.bucketName,
                region = region ?: it.region,
                addressingStyle = addressingStyle ?: it.addressingStyle,
                accessKeyId = accessKeyId ?: it.accessKeyId,
                secretAccessKey = secretAccessKey ?: it.secretAccessKey,
                errorMessage = null
            )
        }
    }

    suspend fun probeConnection() {
        val current = _state.value
        val config = buildBucketConfig(current) ?: run {
            _state.update { it.copy(errorMessage = "Please fill in endpoint, bucket name, access key, and secret key.") }
            return
        }

        _state.update { it.copy(isLoading = true, errorMessage = null, infoMessage = null) }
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
                _state.update {
                    it.copy(isLoading = false, errorMessage = mapUserError(result.error))
                }
            }
        }
    }

    fun updateNewPassphrase(passphrase: String) {
        val strength = gateway.evaluatePassphraseStrength(passphrase.toCharArray())
        _state.update {
            it.copy(passphrase = passphrase, passphraseStrength = strength, errorMessage = null)
        }
    }

    fun updateConfirmPassphrase(confirm: String) {
        _state.update { it.copy(confirmPassphrase = confirm, errorMessage = null) }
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

        _state.update { it.copy(isLoading = true, errorMessage = null) }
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
                _state.update {
                    it.copy(isLoading = false, errorMessage = mapUserError(result.error))
                }
            }
        }
    }

    fun proceedToWordVerification() {
        _state.update {
            it.copy(
                step = OnboardingStep.NEW_VAULT_VERIFY_WORDS,
                errorMessage = null,
                infoMessage = null
            )
        }
    }

    fun updateVerificationAnswer(wordIndex: Int, value: String) {
        _state.update {
            it.copy(
                verificationAnswers = it.verificationAnswers + (wordIndex to value),
                errorMessage = null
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
            it.copy(step = OnboardingStep.NEW_VAULT_DEFAULTS, errorMessage = null)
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
        _state.update { it.copy(unlockMode = mode, errorMessage = null) }
    }

    fun updateUnlockPassphrase(value: String) {
        _state.update { it.copy(unlockPassphrase = value, errorMessage = null) }
    }

    fun updateUnlockRecoveryInput(value: String) {
        _state.update { it.copy(unlockRecoveryInput = value, errorMessage = null) }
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

        _state.update { it.copy(isLoading = true, errorMessage = null, infoMessage = null) }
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
                        errorMessage = null
                    )
                }
            }
            is CipherSiloResult.Failure -> {
                _state.update {
                    it.copy(isLoading = false, errorMessage = mapUserError(result.error))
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
                passphrase = "",
                confirmPassphrase = "",
                generatedMnemonicWords = emptyList(),
                verificationAnswers = emptyMap(),
                unlockPassphrase = "",
                unlockRecoveryInput = "",
                errorMessage = null
            )
        }
    }

    private fun buildBucketConfig(state: OnboardingUiState): BucketConfig? {
        val endpoint = state.endpointUrl.trim()
        val bucket = state.bucketName.trim()
        val accessKey = state.accessKeyId.trim()
        val secretKey = state.secretAccessKey.trim()
        if (endpoint.isEmpty() || bucket.isEmpty() || accessKey.isEmpty() || secretKey.isEmpty()) {
            return null
        }
        return BucketConfig(
            preset = state.selectedPreset,
            endpointUrl = endpoint.trimEnd('/'),
            bucketName = bucket,
            region = state.region.trim().ifEmpty { state.selectedPreset.defaultRegion },
            addressingStyle = state.addressingStyle,
            credentials = StorageCredentials(accessKeyId = accessKey, secretAccessKey = secretKey)
        )
    }

    private fun buildDefaultRules(state: OnboardingUiState): List<BackupRule> {
        val now = clockEpochMs()
        val rules = mutableListOf<BackupRule>()
        rules.add(
            BackupRule(
                ruleId = "default-dcim-camera",
                sourceType = BackupSourceType.MEDIASTORE_BUCKET,
                sourceIdentifier = "DCIM/Camera",
                sourceLabel = "Camera",
                targetFolderId = "main-root",
                enabled = state.backupCameraEnabled,
                includeVideos = state.includeVideos,
                createdAtEpochMs = now
            )
        )
        rules.add(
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
        return rules
    }

    private fun buildSyncPreferences(state: OnboardingUiState): SyncPreferences = SyncPreferences(
        networkConstraint = state.networkConstraint,
        requireCharging = state.requireCharging,
        periodicIntervalMinutes = state.periodicIntervalMinutes,
        biometricLockEnabled = state.biometricLockEnabled
    )

    private fun mapUserError(error: CipherSiloError): String = when (error) {
        is CipherSiloError.AuthError.ClockSkew ->
            "Check your phone's automatic date & time setting."
        is CipherSiloError.AuthError.InvalidCredentials ->
            "Invalid access key or secret key. Double-check your bucket credentials."
        is CipherSiloError.AuthError.AccessDenied ->
            "Access denied. Confirm your API key has Read & Write access scoped to this bucket."
        is CipherSiloError.StorageError.BucketNotFound ->
            "Bucket not found. Check the bucket name, endpoint URL, and region."
        is CipherSiloError.CryptoError.WrongPassphraseOrKey ->
            "Incorrect passphrase or recovery key."
        is CipherSiloError.CryptoError.InvalidMnemonic ->
            "Invalid 24-word BIP39 recovery key."
        is CipherSiloError.VaultError.AlreadyExists ->
            "An existing vault was detected in this bucket and will not be overwritten."
        else -> error.message
    }
}
