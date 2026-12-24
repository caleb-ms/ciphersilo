package com.calebms.ciphersilo.feature.dashboard

import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update

data class DashboardBannerEvent(
    val message: String,
    val canSyncOnceAnyway: Boolean = false
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DashboardController(
    private val repository: VaultRepository
) {
    private val _selectedTimeframe = MutableStateFlow(UsageTimeframe.LAST_30_DAYS)
    val selectedTimeframe: StateFlow<UsageTimeframe> = _selectedTimeframe.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _bannerEvent = MutableStateFlow<DashboardBannerEvent?>(null)
    val bannerEvent: StateFlow<DashboardBannerEvent?> = _bannerEvent.asStateFlow()

    val syncState: Flow<SyncState> = repository.observeSyncState()

    val transferQueue: Flow<List<TransferTask>> = repository.observeTransferQueue()

    val usageSummary: Flow<UsageSummary> = _selectedTimeframe.flatMapLatest { timeframe ->
        repository.observeUsageSummary(timeframe)
    }

    fun selectTimeframe(timeframe: UsageTimeframe) {
        _selectedTimeframe.value = timeframe
    }

    suspend fun syncNow(ignoreConstraints: Boolean = false) {
        when (val res = repository.triggerSyncNow(ignoreConstraints)) {
            is CipherSiloResult.Success -> emitBanner("Sync cycle finished.")
            is CipherSiloResult.Failure -> {
                val err = res.error
                val canOverride = err is CipherSiloError.NetworkError.ConstraintNotMet && err.canOverrideOnce
                emitBanner(err.message, canSyncOnceAnyway = canOverride)
            }
        }
    }

    suspend fun pauseSync() {
        when (val res = repository.pauseSync()) {
            is CipherSiloResult.Success -> emitBanner("Sync paused.")
            is CipherSiloResult.Failure -> emitBanner(res.error.message)
        }
    }

    suspend fun pauseTransfer(taskId: String) {
        val res = repository.pauseTransfer(taskId)
        if (res is CipherSiloResult.Failure) emitBanner(res.error.message)
    }

    suspend fun resumeTransfer(taskId: String) {
        val res = repository.resumeTransfer(taskId)
        if (res is CipherSiloResult.Failure) emitBanner(res.error.message)
    }

    suspend fun cancelTransfer(taskId: String) {
        val res = repository.cancelTransfer(taskId)
        if (res is CipherSiloResult.Failure) emitBanner(res.error.message)
    }

    suspend fun enqueueManualBackup(localUris: List<String>, targetFolderId: String) {
        if (localUris.isEmpty()) return
        when (val res = repository.enqueueManualUploads(localUris, targetFolderId)) {
            is CipherSiloResult.Success -> emitBanner("Queued ${res.value.size} file(s) for encrypted backup.")
            is CipherSiloResult.Failure -> emitBanner(res.error.message)
        }
    }

    fun dismissBanner() {
        _statusBanner.update { null }
        _bannerEvent.update { null }
    }

    private fun emitBanner(message: String, canSyncOnceAnyway: Boolean = false) {
        _statusBanner.value = message
        _bannerEvent.value = DashboardBannerEvent(message, canSyncOnceAnyway)
    }
}
