package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.BackupSourceType
import com.calebms.ciphersilo.core.model.CipherSiloError
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
import com.calebms.ciphersilo.core.model.NetworkConstraint
import com.calebms.ciphersilo.core.model.SyncPreferences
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
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesControllerTest {

    private class FakeRulesRepo : VaultRepository {
        val rules = MutableStateFlow<List<BackupRule>>(emptyList())
        override fun observeSyncState(): Flow<SyncState> = MutableStateFlow(SyncState())
        override fun observeFolders(parentId: String?): Flow<List<VaultFolder>> = MutableStateFlow(emptyList())
        override fun observeFiles(folderId: String): Flow<List<VaultFile>> = MutableStateFlow(emptyList())
        override fun observeBackupRules(): Flow<List<BackupRule>> = rules
        override fun observeTransferQueue(): Flow<List<TransferTask>> = MutableStateFlow(emptyList())
        override fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary> = error("unused")
        override fun observeConnectedDevices(): Flow<List<DeviceProfile>> = MutableStateFlow(emptyList())
        override suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary> = error("unused")
        override suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit> = error("unused")
        override suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit> {
            rules.value = rules.value.filterNot { it.ruleId == rule.ruleId } + rule
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit> {
            rules.value = rules.value.filterNot { it.ruleId == ruleId }
            return CipherSiloResult.Success(Unit)
        }
        override suspend fun enqueueManualUploads(localUris: List<String>, targetFolderId: String): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun triggerSyncNow(): CipherSiloResult<Unit> = error("unused")
        override suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit> = error("unused")
    }

    private class FakePrefsGateway : SyncPreferencesGateway {
        val prefs = MutableStateFlow(SyncPreferences())
        override fun observePreferences(): Flow<SyncPreferences> = prefs
        override suspend fun updatePreferences(prefs: SyncPreferences) {
            this.prefs.value = prefs
        }
    }

    @Test
    fun playFlavorRejectsFsPathWhileFossAllowsIt() = runTest {
        val repo = FakeRulesRepo()
        val prefs = FakePrefsGateway()

        val playController = RulesController(repo, prefs, allowAllFilesAccess = false)
        val blocked = playController.addCustomRule(BackupSourceType.FS_PATH, "/sdcard/Download", "Downloads", "main-root")
        assertTrue(blocked.errorOrNull() is CipherSiloError.SyncError.SourceUnavailable)

        val safOk = playController.addCustomRule(BackupSourceType.SAF_TREE, "content://tree/1", "Docs", "main-root")
        assertTrue(safOk is CipherSiloResult.Success)

        val fossController = RulesController(repo, prefs, allowAllFilesAccess = true)
        val fossOk = fossController.addCustomRule(BackupSourceType.FS_PATH, "/sdcard/Download", "Downloads", "main-root")
        assertTrue(fossOk is CipherSiloResult.Success)

        val added = (fossOk as CipherSiloResult.Success).value
        fossController.toggleRuleEnabled(added, false)
        fossController.toggleIncludeVideos(added.copy(enabled = false), false)
        fossController.remapTargetFolder(added.copy(enabled = false, includeVideos = false), "folder-x")
        val updated = repo.rules.value.first { it.ruleId == added.ruleId }
        assertFalse(updated.enabled)
        assertFalse(updated.includeVideos)
        assertEquals("folder-x", updated.targetFolderId)

        fossController.updateSyncPreferences(SyncPreferences(NetworkConstraint.WIFI_AND_MOBILE, requireCharging = true))
        assertEquals(NetworkConstraint.WIFI_AND_MOBILE, prefs.prefs.value.networkConstraint)
        assertTrue(prefs.prefs.value.requireCharging)
    }

    @Test
    fun reEnablingRuleOrEnablingVideosResetsScanCursor() = runTest {
        val repo = FakeRulesRepo()
        val prefs = FakePrefsGateway()
        val controller = RulesController(repo, prefs, allowAllFilesAccess = false)

        val ruleWithCursor = BackupRule(
            ruleId = "r-cam",
            sourceType = BackupSourceType.MEDIASTORE_BUCKET,
            sourceIdentifier = "DCIM/Camera",
            sourceLabel = "Camera",
            targetFolderId = "main-root",
            enabled = false,
            includeVideos = false,
            createdAtEpochMs = 1L,
            lastScanCursor = "1700000000"
        )
        repo.upsertBackupRule(ruleWithCursor)

        // Enabling a disabled rule resets lastScanCursor so missed files are caught.
        controller.toggleRuleEnabled(ruleWithCursor, enabled = true)
        assertEquals(null, repo.rules.value.first { it.ruleId == "r-cam" }.lastScanCursor)

        // Turning includeVideos from false -> true resets lastScanCursor so existing videos are caught.
        val enabledWithoutVideos = ruleWithCursor.copy(enabled = true, includeVideos = false, lastScanCursor = "1700000100")
        repo.upsertBackupRule(enabledWithoutVideos)
        controller.toggleIncludeVideos(enabledWithoutVideos, includeVideos = true)
        assertEquals(null, repo.rules.value.first { it.ruleId == "r-cam" }.lastScanCursor)

        // Turning includeVideos OFF keeps the cursor intact.
        val enabledWithVideos = enabledWithoutVideos.copy(includeVideos = true, lastScanCursor = "1700000200")
        repo.upsertBackupRule(enabledWithVideos)
        controller.toggleIncludeVideos(enabledWithVideos, includeVideos = false)
        assertEquals("1700000200", repo.rules.value.first { it.ruleId == "r-cam" }.lastScanCursor)
    }
}
