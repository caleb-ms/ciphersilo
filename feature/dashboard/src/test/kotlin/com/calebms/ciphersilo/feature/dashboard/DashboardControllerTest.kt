package com.calebms.ciphersilo.feature.dashboard

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferDirection
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardControllerTest {

    private class FakeVaultRepository : VaultRepository {
        var syncTriggered = 0
        var pausedId: String? = null
        var cancelledId: String? = null
        var manualUris: List<String> = emptyList()

        override fun observeSyncState(): Flow<SyncState> = MutableStateFlow(SyncState())
        override fun observeFolders(parentId: String?): Flow<List<VaultFolder>> = MutableStateFlow(emptyList())
        override fun observeFiles(folderId: String): Flow<List<VaultFile>> = MutableStateFlow(emptyList())
        override fun observeBackupRules(): Flow<List<BackupRule>> = MutableStateFlow(emptyList())
        override fun observeTransferQueue(): Flow<List<TransferTask>> = MutableStateFlow(emptyList())
        override fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary> =
            MutableStateFlow(
                UsageSummary(timeframe, 2048L, 2100L, 2L, 10L, 4L, 1L, 5000L, 1000L)
            )
        override fun observeConnectedDevices(): Flow<List<DeviceProfile>> = MutableStateFlow(emptyList())
        override suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary> = error("unused")
        override suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit> = error("unused")
        override suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)
        override suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)
        override suspend fun enqueueManualUploads(localUris: List<String>, targetFolderId: String): CipherSiloResult<List<TransferTask>> {
            manualUris = localUris
            return CipherSiloResult.Success(
                localUris.map {
                    TransferTask("t-$it", TransferDirection.UPLOAD, null, it, targetFolderId, TransferStatus.QUEUED, 0L, 100L, 0, createdAtEpochMs = 1L)
                }
            )
        }
        override suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit> {
            pausedId = taskId
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit> {
            cancelledId = taskId
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun triggerSyncNow(): CipherSiloResult<Unit> {
            syncTriggered++
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit> = CipherSiloResult.Success(Unit)
    }

    @Test
    fun timeframeSyncTransferAndManualBackupControlsWork() = runTest {
        val repo = FakeVaultRepository()
        val controller = DashboardController(repo)

        controller.selectTimeframe(UsageTimeframe.TODAY)
        assertEquals(UsageTimeframe.TODAY, controller.usageSummary.first().timeframe)

        controller.syncNow()
        assertEquals(1, repo.syncTriggered)

        controller.pauseTransfer("task-1")
        assertEquals("task-1", repo.pausedId)

        controller.cancelTransfer("task-2")
        assertEquals("task-2", repo.cancelledId)

        controller.enqueueManualBackup(listOf("uri1", "uri2"), "main-root")
        assertEquals(listOf("uri1", "uri2"), repo.manualUris)
        assertEquals("2.0 KiB", formatBytes(2048L))
    }
}
