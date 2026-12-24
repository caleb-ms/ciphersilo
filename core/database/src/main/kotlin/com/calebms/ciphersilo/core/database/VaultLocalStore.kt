package com.calebms.ciphersilo.core.database

import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.flow.Flow

data class StoredFileRecord(
    val file: VaultFile,
    val modifiedByDeviceId: String
)

data class PendingJournalOutboxOp(
    val opId: String,
    val entityType: String,
    val entityId: String,
    val payloadJson: String,
    val createdAtEpochMs: Long
)

data class DeviceSyncWatermark(
    val deviceId: String,
    val lastAppliedSeq: Long,
    val lastSnapshotId: String?,
    val lastSyncedAtEpochMs: Long
)

/**
 * Local persistence contract implemented by Room in production ([RoomVaultLocalStore]) and
 * lightweight fakes in pure-JVM sync tests.
 */
interface VaultLocalStore {
    fun observeActiveFolders(parentId: String?): Flow<List<VaultFolder>>
    fun observeAllActiveFolders(): Flow<List<VaultFolder>>
    suspend fun getFolderById(folderId: String): VaultFolder?
    suspend fun getMainRootFolder(): VaultFolder?
    suspend fun getAllFoldersIncludingDeleted(): List<VaultFolder>
    suspend fun upsertFolder(folder: VaultFolder)

    fun observeActiveFiles(folderId: String): Flow<List<VaultFile>>
    fun observeAllActiveFiles(): Flow<List<VaultFile>>
    suspend fun getFileRecordById(fileId: String): StoredFileRecord?
    suspend fun findActiveFileByContentHash(contentHashHex: String): VaultFile?
    suspend fun getAllFileRecordsIncludingDeleted(): List<StoredFileRecord>
    suspend fun countActiveReferencesToBlob(blobId: String): Int
    suspend fun upsertFileRecord(record: StoredFileRecord)

    fun observeBackupRules(): Flow<List<BackupRule>>
    suspend fun getBackupRules(): List<BackupRule>
    suspend fun upsertBackupRule(rule: BackupRule)
    suspend fun deleteBackupRule(ruleId: String)

    fun observeTransferQueue(): Flow<List<TransferTask>>
    suspend fun getTransferTask(taskId: String): TransferTask?
    suspend fun getPendingTransfers(): List<TransferTask>
    suspend fun upsertTransferTask(task: TransferTask)
    suspend fun deleteTransferTask(taskId: String)

    suspend fun appendUsageEvent(event: UsageLedgerEvent)
    fun observeUsageSummary(timeframe: UsageTimeframe, nowEpochMs: Long): Flow<UsageSummary>

    fun observePendingJournalOpCount(): Flow<Int>
    suspend fun enqueuePendingJournalOp(op: PendingJournalOutboxOp)
    suspend fun getPendingJournalOps(): List<PendingJournalOutboxOp>
    suspend fun removePendingJournalOps(opIds: List<String>)

    suspend fun getWatermark(deviceId: String): DeviceSyncWatermark?
    suspend fun getAllWatermarks(): List<DeviceSyncWatermark>
    suspend fun upsertWatermark(watermark: DeviceSyncWatermark)

    fun observeDeviceProfiles(): Flow<List<DeviceProfile>>
    suspend fun getDeviceProfile(deviceId: String): DeviceProfile? = null
    suspend fun upsertDeviceProfile(profile: DeviceProfile)
    suspend fun deleteDeviceProfile(deviceId: String) {}

    /** Executes [block] atomically when backed by Room. */
    suspend fun <T> runInTransaction(block: suspend () -> T): T

    /** Clears index caches (folders, files, watermarks) prior to full bucket rebuild. */
    suspend fun clearIndexForRebuild()
}

fun UsageTimeframe.startEpochMs(nowEpochMs: Long): Long = when (this) {
    UsageTimeframe.TODAY -> (nowEpochMs - 24L * 60L * 60L * 1000L).coerceAtLeast(0L)
    UsageTimeframe.LAST_7_DAYS -> (nowEpochMs - 7L * 24L * 60L * 60L * 1000L).coerceAtLeast(0L)
    UsageTimeframe.LAST_30_DAYS -> (nowEpochMs - 30L * 24L * 60L * 60L * 1000L).coerceAtLeast(0L)
    UsageTimeframe.ALL_TIME -> 0L
}
