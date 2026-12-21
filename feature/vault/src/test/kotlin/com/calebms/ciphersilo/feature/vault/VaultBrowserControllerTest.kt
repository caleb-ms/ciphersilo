package com.calebms.ciphersilo.feature.vault

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.LocalPresenceState
import com.calebms.ciphersilo.core.model.SyncState
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import com.calebms.ciphersilo.core.model.VaultRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultBrowserControllerTest {

    private class FakeVaultRepo : VaultRepository {
        var lastCreated: String? = null
        var lastRenamed: Pair<String, String>? = null
        var deletedFolderId: String? = null
        var movedArgs: Pair<List<String>, String>? = null
        var deletedFiles: List<String>? = null
        var refreshCalls = 0
        var mainRoot = VaultFolder("persisted-root-id", null, "Main", true, 1L, 1L, false, "d")

        override fun observeSyncState(): Flow<SyncState> = MutableStateFlow(SyncState())
        override fun observeFolders(parentId: String?): Flow<List<VaultFolder>> = MutableStateFlow(emptyList())
        override fun observeFiles(folderId: String): Flow<List<VaultFile>> = MutableStateFlow(emptyList())
        override fun observeBackupRules(): Flow<List<BackupRule>> = MutableStateFlow(emptyList())
        override fun observeTransferQueue(): Flow<List<TransferTask>> = MutableStateFlow(emptyList())
        override fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary> = error("unused")
        override fun observeConnectedDevices(): Flow<List<DeviceProfile>> = MutableStateFlow(emptyList())
        override suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder> = CipherSiloResult.Success(mainRoot)
        override suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> {
            lastCreated = name
            return CipherSiloResult.Success(VaultFolder("f-new", parentId, name, false, 1L, 1L, false, "d"))
        }
        override suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder> {
            lastRenamed = folderId to newName
            return CipherSiloResult.Success(VaultFolder(folderId, "main-root", newName, false, 1L, 2L, false, "d"))
        }
        override suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary> =
            CipherSiloResult.Success(FolderDeletionSummary(folderId, "Trips", 1, 5, 10_000L))
        override suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit> {
            deletedFolderId = folderId
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit> {
            movedArgs = fileIds to targetFolderId
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit> {
            deletedFiles = fileIds
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun enqueueManualUploads(localUris: List<String>, targetFolderId: String): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>> = CipherSiloResult.Success(emptyList())
        override suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun triggerSyncNow(): CipherSiloResult<Unit> = error("unused")
        override suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit> = error("unused")
        override suspend fun refreshVaultFromBucket(): CipherSiloResult<Unit> {
            refreshCalls++
            return CipherSiloResult.Success(Unit)
        }
    }

    @Test
    fun smartPresenceRulesHideDownloadForLocalItemsAndShowForCloudOnly() {
        val base = VaultFile("1", "main-root", "a".repeat(32), "dek", "photo.jpg", "image/jpeg", 10L, 58L, 4194304, "0".repeat(64), 1L, 1L, false, "content://1", LocalPresenceState.LOCAL_AND_BACKED_UP, 1L)
        assertTrue(base.shouldShowOpenLocalButton())
        assertFalse(base.shouldShowDownloadButton())
        assertEquals("Saved locally & on cloud", base.presenceLabel())

        val cloudOnly = base.copy(localUri = null, localPresenceState = LocalPresenceState.CLOUD_ONLY)
        assertFalse(cloudOnly.shouldShowOpenLocalButton())
        assertTrue(cloudOnly.shouldShowDownloadButton())
        assertEquals("Cloud only", cloudOnly.presenceLabel())

        val pending = base.copy(localPresenceState = LocalPresenceState.PENDING_UPLOAD)
        assertEquals("Uploading / Pending", pending.presenceLabel())
    }

    @Test
    fun ensureMainRootResolvedAndRefreshFromBucketWork() = runTest {
        val repo = FakeVaultRepo()
        val controller = VaultBrowserController(repo)

        controller.ensureMainRootResolved()
        assertEquals("persisted-root-id", controller.state.value.currentFolderId)
        assertEquals("Main", controller.state.value.currentFolderName)

        controller.refreshFromBucket()
        assertEquals(1, repo.refreshCalls)
        assertFalse(controller.state.value.isRefreshing)
    }

    @Test
    fun folderCrudWarningModalBreadcrumbsAndMultiSelectWork() = runTest {
        val repo = FakeVaultRepo()
        val controller = VaultBrowserController(repo)

        val folder = VaultFolder("f-trips", "main-root", "Trips", false, 1L, 1L, false, "d")
        controller.openFolder(folder)
        assertEquals("f-trips", controller.state.value.currentFolderId)
        assertTrue(controller.state.value.canNavigateUp)

        controller.renameFolder("f-trips", "2026 Trips")
        assertEquals("2026 Trips", controller.state.value.currentFolderName)

        controller.requestDeleteFolder("f-trips")
        assertNotNull(controller.state.value.pendingDeletionWarning)
        assertEquals(5, controller.state.value.pendingDeletionWarning!!.fileCount)

        controller.confirmDeleteFolder()
        assertEquals("f-trips", repo.deletedFolderId)
        assertNull(controller.state.value.pendingDeletionWarning)
        assertEquals("main-root", controller.state.value.currentFolderId)

        controller.toggleSelectFile("x1")
        controller.moveSelectedFiles("f-dest")
        assertEquals(listOf("x1") to "f-dest", repo.movedArgs)

        controller.toggleSelectFile("x2")
        controller.deleteSelectedFiles()
        assertEquals(listOf("x2"), repo.deletedFiles)
    }
}
