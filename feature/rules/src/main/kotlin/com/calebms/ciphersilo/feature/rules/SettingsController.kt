package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.SyncPreferences
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

enum class SyncFrequencyOption(
    val label: String,
    val intervalMinutes: Long?,
    val note: String?
) {
    HOURLY("Every 1 hour", 60L, "Uses more battery & data"),
    EVERY_6_HOURS("Every 6 hours", 360L, "Recommended default"),
    DAILY("Every 24 hours", 1440L, null),
    MANUAL("Manual only", null, "Disables scheduled background sync")
}

interface SettingsGateway {
    fun bucketSummary(): String
    suspend fun changePassphrase(newPassphrase: CharArray): CipherSiloResult<Unit>
    suspend fun lockVaultNow()
    suspend fun disconnectBucket() {}
    fun exportRedactedUsageReport(summary: UsageSummary): String
    fun clearThumbnailCache() {}
    suspend fun backfillMissingThumbnails(
        onProgress: (processed: Int, total: Int, generated: Int) -> Unit
    ): CipherSiloResult<String> = CipherSiloResult.Success("No missing thumbnails found.")
}

class SettingsController(
    private val repository: VaultRepository,
    private val prefsGateway: SyncPreferencesGateway,
    private val settingsGateway: SettingsGateway
) {
    val connectedDevices: Flow<List<DeviceProfile>> = repository.observeConnectedDevices()
    val preferences: Flow<SyncPreferences> = prefsGateway.observePreferences()
    val allTimeUsage: Flow<UsageSummary> = repository.observeUsageSummary(UsageTimeframe.ALL_TIME)
    val bucketSummary: String get() = settingsGateway.bucketSummary()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _exportedReport = MutableStateFlow<String?>(null)
    val exportedReport: StateFlow<String?> = _exportedReport.asStateFlow()

    private val _backfillProgressText = MutableStateFlow<String?>(null)
    val backfillProgressText: StateFlow<String?> = _backfillProgressText.asStateFlow()

    private val _isRefreshingDevices = MutableStateFlow(false)
    val isRefreshingDevices: StateFlow<Boolean> = _isRefreshingDevices.asStateFlow()

    private val _isScanningDevice = MutableStateFlow(false)
    val isScanningDevice: StateFlow<Boolean> = _isScanningDevice.asStateFlow()

    suspend fun scanDeviceForLocalMatches(fromPickedFolder: Boolean = false) {
        if (_isScanningDevice.value) return
        _isScanningDevice.value = true
        try {
            when (val res = repository.reconcileLocalMedia()) {
                is CipherSiloResult.Success -> {
                    val s = res.value
                    _statusMessage.value = if (fromPickedFolder) {
                        if (s.matchedCount > 0) {
                            val noun = if (s.matchedCount == 1) "file" else "files"
                            "Matched ${s.matchedCount} $noun in selected folder"
                        } else {
                            "No new local matches found"
                        }
                    } else {
                        when {
                            s.matchedCount > 0 -> {
                                val noun = if (s.matchedCount == 1) "file" else "files"
                                "Matched ${s.matchedCount} $noun on this device."
                            }
                            s.remainingCloudOnlyCount == 0 -> "All files are already saved on this device."
                            else -> "No matching files found on this device."
                        }
                    }
                }
                is CipherSiloResult.Failure -> _statusMessage.value = res.error.message
            }
        } finally {
            _isScanningDevice.value = false
        }
    }

    suspend fun refreshConnectedDevices(silent: Boolean = false) {
        if (_isRefreshingDevices.value) return
        _isRefreshingDevices.value = true
        try {
            when (val res = repository.refreshConnectedDevices()) {
                is CipherSiloResult.Success -> if (!silent) {
                    _statusMessage.value = "Connected devices updated."
                }
                is CipherSiloResult.Failure -> if (!silent) {
                    _statusMessage.value = res.error.message
                }
            }
        } finally {
            _isRefreshingDevices.value = false
        }
    }

    suspend fun removeConnectedDevice(device: DeviceProfile): Boolean =
        when (val res = repository.removeConnectedDevice(device.deviceId)) {
            is CipherSiloResult.Success -> {
                _statusMessage.value = "Removed ${device.friendlyName} from list"
                true
            }
            is CipherSiloResult.Failure -> {
                _statusMessage.value = res.error.message
                false
            }
        }

    suspend fun changePassphrase(newPassphrase: String, confirmPassphrase: String) {
        if (newPassphrase.length < 8) {
            _statusMessage.value = "New passphrase must be at least 8 characters."
            return
        }
        if (newPassphrase != confirmPassphrase) {
            _statusMessage.value = "Passphrases do not match."
            return
        }
        val chars = newPassphrase.toCharArray()
        val result = try {
            settingsGateway.changePassphrase(chars)
        } finally {
            chars.fill('\u0000')
        }
        _statusMessage.value = when (result) {
            is CipherSiloResult.Success -> "Passphrase rotated in vault.json (zero blobs re-encrypted)."
            is CipherSiloResult.Failure -> result.error.message
        }
    }

    suspend fun toggleBiometricLock(enabled: Boolean) {
        val current = prefsGateway.observePreferences().first()
        prefsGateway.updatePreferences(current.copy(biometricLockEnabled = enabled))
    }

    suspend fun updateSyncFrequency(intervalMinutes: Long?) {
        val current = prefsGateway.observePreferences().first()
        prefsGateway.updatePreferences(current.copy(periodicIntervalMinutes = intervalMinutes))
        val label = SyncFrequencyOption.entries.firstOrNull { it.intervalMinutes == intervalMinutes }?.label
            ?: "Custom"
        _statusMessage.value = "Sync frequency updated: $label."
    }

    suspend fun lockNow() {
        settingsGateway.lockVaultNow()
        _statusMessage.value = "Vault locked."
    }

    suspend fun disconnectBucket() {
        settingsGateway.disconnectBucket()
    }

    suspend fun rebuildLocalIndex() {
        _statusMessage.value = when (val res = repository.rebuildLocalIndexFromBucket()) {
            is CipherSiloResult.Success -> "Local index rebuilt from bucket."
            is CipherSiloResult.Failure -> res.error.message
        }
    }

    suspend fun generateRedactedUsageReport() {
        val summary = repository.observeUsageSummary(UsageTimeframe.ALL_TIME).first()
        _exportedReport.value = settingsGateway.exportRedactedUsageReport(summary)
    }

    fun clearThumbnailCache() {
        settingsGateway.clearThumbnailCache()
        _statusMessage.value = "Thumbnail cache cleared."
    }

    suspend fun generateMissingThumbnails() {
        _backfillProgressText.value = "Scanning local photos & videos…"
        try {
            when (
                val res = settingsGateway.backfillMissingThumbnails { processed, total, generated ->
                    _backfillProgressText.value = if (total == 0) {
                        "No missing thumbnails found."
                    } else {
                        "Processing $processed / $total ($generated uploaded)…"
                    }
                }
            ) {
                is CipherSiloResult.Success -> _statusMessage.value = res.value
                is CipherSiloResult.Failure -> _statusMessage.value = res.error.message
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            _statusMessage.value = "Thumbnail generation cancelled."
            throw ce
        } finally {
            _backfillProgressText.value = null
        }
    }

    fun reportStatus(message: String) {
        _statusMessage.value = message
    }

    fun dismissStatus() {
        _statusMessage.value = null
    }
}
