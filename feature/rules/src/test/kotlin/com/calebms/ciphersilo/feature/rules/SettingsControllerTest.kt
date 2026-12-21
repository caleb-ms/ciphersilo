package com.calebms.ciphersilo.feature.rules

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.CipherSiloResult
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.FolderDeletionSummary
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

class SettingsControllerTest {

    private class FakeRepo : VaultRepository {
        var rebuildCalled = 0
        override fun observeSyncState(): Flow<SyncState> = MutableStateFlow(SyncState())
        override fun observeFolders(parentId: String?): Flow<List<VaultFolder>> = MutableStateFlow(emptyList())
        override fun observeFiles(folderId: String): Flow<List<VaultFile>> = MutableStateFlow(emptyList())
        override fun observeBackupRules(): Flow<List<BackupRule>> = MutableStateFlow(emptyList())
        override fun observeTransferQueue(): Flow<List<TransferTask>> = MutableStateFlow(emptyList())
        override fun observeUsageSummary(timeframe: UsageTimeframe): Flow<UsageSummary> =
            MutableStateFlow(UsageSummary(timeframe, 4096L, 4200L, 2L, 5L, 3L, 1L, 5000L, 1000L))
        override fun observeConnectedDevices(): Flow<List<DeviceProfile>> = MutableStateFlow(emptyList())
        override suspend fun getMainRootFolder(): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun createFolder(parentId: String, name: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun renameFolder(folderId: String, newName: String): CipherSiloResult<VaultFolder> = error("unused")
        override suspend fun summarizeFolderDeletion(folderId: String): CipherSiloResult<FolderDeletionSummary> = error("unused")
        override suspend fun deleteFolder(folderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun moveFiles(fileIds: List<String>, targetFolderId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteFiles(fileIds: List<String>): CipherSiloResult<Unit> = error("unused")
        override suspend fun upsertBackupRule(rule: BackupRule): CipherSiloResult<Unit> = error("unused")
        override suspend fun deleteBackupRule(ruleId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun enqueueManualUploads(localUris: List<String>, targetFolderId: String): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun enqueueDownloads(fileIds: List<String>): CipherSiloResult<List<TransferTask>> = error("unused")
        override suspend fun pauseTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun cancelTransfer(taskId: String): CipherSiloResult<Unit> = error("unused")
        override suspend fun triggerSyncNow(): CipherSiloResult<Unit> = error("unused")
        override suspend fun rebuildLocalIndexFromBucket(): CipherSiloResult<Unit> {
            rebuildCalled++
            return CipherSiloResult.Success(Unit)
        }
    }

    @Test
    fun passphraseRotationLockRebuildAndRedactedReportWork() = runTest {
        val repo = FakeRepo()
        val prefs = MutableStateFlow(SyncPreferences())
        val prefsGateway = object : SyncPreferencesGateway {
            override fun observePreferences(): Flow<SyncPreferences> = prefs
            override suspend fun updatePreferences(prefs: SyncPreferences) {
                prefs.let { this@runTest; }
                prefsFlow.value = prefs
            }
            val prefsFlow = prefs
        }
        var rotated = false
        var locked = false
        val gateway = object : SettingsGateway {
            override fun bucketSummary(): String = "Cloudflare R2 • my-vault"
            override suspend fun changePassphrase(newPassphrase: CharArray): CipherSiloResult<Unit> {
                rotated = true
                return CipherSiloResult.Success(Unit)
            }
            override suspend fun lockVaultNow() {
                locked = true
            }
            override fun exportRedactedUsageReport(summary: UsageSummary): String =
                "files=${summary.totalFiles},classA=${summary.classAOps},classB=${summary.classBOps}"
        }

        val controller = SettingsController(repo, prefsGateway, gateway)
        controller.changePassphrase("short", "short")
        assertFalse(rotated)

        controller.changePassphrase("new-strong-pass!", "mismatch!")
        assertFalse(rotated)

        controller.changePassphrase("new-strong-pass!", "new-strong-pass!")
        assertTrue(rotated)

        controller.lockNow()
        assertTrue(locked)

        controller.rebuildLocalIndex()
        assertEquals(1, repo.rebuildCalled)

        controller.generateRedactedUsageReport()
        val report = controller.exportedReport.value!!
        assertTrue(report.contains("files=2"))
        assertFalse(report.contains("new-strong-pass"))

        controller.updateSyncFrequency(60L)
        assertEquals(60L, prefs.value.periodicIntervalMinutes)
        controller.updateSyncFrequency(1440L)
        assertEquals(1440L, prefs.value.periodicIntervalMinutes)
        controller.updateSyncFrequency(null)
        assertEquals(null, prefs.value.periodicIntervalMinutes)
    }
}
