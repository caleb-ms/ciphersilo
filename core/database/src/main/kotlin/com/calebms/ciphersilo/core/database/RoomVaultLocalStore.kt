package com.calebms.ciphersilo.core.database

import androidx.room.withTransaction
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

class RoomVaultLocalStore(
    private val db: CipherSiloDatabase
) : VaultLocalStore {

    override fun observeActiveFolders(parentId: String?): Flow<List<VaultFolder>> =
        db.folderDao().observeActiveChildren(parentId).map { list -> list.map { it.toDomain() } }

    override fun observeAllActiveFolders(): Flow<List<VaultFolder>> =
        db.folderDao().observeAllActive().map { list -> list.map { it.toDomain() } }

    override suspend fun getFolderById(folderId: String): VaultFolder? =
        db.folderDao().getById(folderId)?.toDomain()

    override suspend fun getMainRootFolder(): VaultFolder? =
        db.folderDao().getMainRoot()?.toDomain()

    override suspend fun getAllFoldersIncludingDeleted(): List<VaultFolder> =
        db.folderDao().getAllIncludingDeleted().map { it.toDomain() }

    override suspend fun upsertFolder(folder: VaultFolder) {
        db.folderDao().upsert(folder.toEntity())
    }

    override fun observeActiveFiles(folderId: String): Flow<List<VaultFile>> =
        db.fileDao().observeActiveInFolder(folderId).map { list -> list.map { it.toDomain() } }

    override fun observeAllActiveFiles(): Flow<List<VaultFile>> =
        db.fileDao().observeAllActive().map { list -> list.map { it.toDomain() } }

    override suspend fun getFileRecordById(fileId: String): StoredFileRecord? =
        db.fileDao().getById(fileId)?.let {
            StoredFileRecord(file = it.toDomain(), modifiedByDeviceId = it.modifiedByDeviceId)
        }

    override suspend fun findActiveFileByContentHash(contentHashHex: String): VaultFile? =
        db.fileDao().findActiveByContentHash(contentHashHex)?.toDomain()

    override suspend fun getAllFileRecordsIncludingDeleted(): List<StoredFileRecord> =
        db.fileDao().getAllIncludingDeleted().map {
            StoredFileRecord(file = it.toDomain(), modifiedByDeviceId = it.modifiedByDeviceId)
        }

    override suspend fun countActiveReferencesToBlob(blobId: String): Int =
        db.fileDao().countActiveReferencesToBlob(blobId)

    override suspend fun upsertFileRecord(record: StoredFileRecord) {
        db.fileDao().upsert(record.file.toEntity(record.modifiedByDeviceId))
    }

    override fun observeBackupRules(): Flow<List<BackupRule>> =
        db.backupRuleDao().observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getBackupRules(): List<BackupRule> =
        db.backupRuleDao().getAll().map { it.toDomain() }

    override suspend fun upsertBackupRule(rule: BackupRule) {
        db.backupRuleDao().upsert(rule.toEntity())
    }

    override suspend fun deleteBackupRule(ruleId: String) {
        db.backupRuleDao().deleteById(ruleId)
    }

    override fun observeTransferQueue(): Flow<List<TransferTask>> =
        db.transferQueueDao().observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getTransferTask(taskId: String): TransferTask? =
        db.transferQueueDao().getById(taskId)?.toDomain()

    override suspend fun getPendingTransfers(): List<TransferTask> =
        db.transferQueueDao().getPendingTasks().map { it.toDomain() }

    override suspend fun upsertTransferTask(task: TransferTask) {
        db.transferQueueDao().upsert(task.toEntity())
    }

    override suspend fun deleteTransferTask(taskId: String) {
        db.transferQueueDao().deleteById(taskId)
    }

    override suspend fun appendUsageEvent(event: UsageLedgerEvent) {
        db.usageLedgerDao().insert(event.toEntity())
    }

    override fun observeUsageSummary(timeframe: UsageTimeframe, nowEpochMs: Long): Flow<UsageSummary> {
        val since = timeframe.startEpochMs(nowEpochMs)
        return combine(
            db.fileDao().observeStorageTotals(),
            db.usageLedgerDao().observeTotalsSince(since)
        ) { storage, ledger ->
            UsageSummary(
                timeframe = timeframe,
                totalVaultPlainBytes = storage.totalPlainBytes,
                totalVaultEncryptedBytes = storage.totalEncryptedBytes,
                totalFiles = storage.totalFiles,
                classAOps = ledger.classAOps,
                classBOps = ledger.classBOps,
                freeOps = ledger.freeOps,
                bytesUploaded = ledger.bytesUploaded,
                bytesDownloaded = ledger.bytesDownloaded
            )
        }
    }

    override fun observePendingJournalOpCount(): Flow<Int> =
        db.pendingJournalOpDao().observeCount()

    override suspend fun enqueuePendingJournalOp(op: PendingJournalOutboxOp) {
        db.pendingJournalOpDao().insert(
            PendingJournalOpEntity(
                opId = op.opId,
                entityType = op.entityType,
                entityId = op.entityId,
                payloadJson = op.payloadJson,
                createdAt = op.createdAtEpochMs
            )
        )
    }

    override suspend fun getPendingJournalOps(): List<PendingJournalOutboxOp> =
        db.pendingJournalOpDao().getAllOrdered().map {
            PendingJournalOutboxOp(
                opId = it.opId,
                entityType = it.entityType,
                entityId = it.entityId,
                payloadJson = it.payloadJson,
                createdAtEpochMs = it.createdAt
            )
        }

    override suspend fun removePendingJournalOps(opIds: List<String>) {
        if (opIds.isNotEmpty()) {
            db.pendingJournalOpDao().deleteByIds(opIds)
        }
    }

    override suspend fun getWatermark(deviceId: String): DeviceSyncWatermark? =
        db.syncWatermarkDao().getByDeviceId(deviceId)?.let {
            DeviceSyncWatermark(
                deviceId = it.deviceId,
                lastAppliedSeq = it.lastAppliedSeq,
                lastSnapshotId = it.lastSnapshotId,
                lastSyncedAtEpochMs = it.lastSyncedAt
            )
        }

    override suspend fun getAllWatermarks(): List<DeviceSyncWatermark> =
        db.syncWatermarkDao().getAll().map {
            DeviceSyncWatermark(
                deviceId = it.deviceId,
                lastAppliedSeq = it.lastAppliedSeq,
                lastSnapshotId = it.lastSnapshotId,
                lastSyncedAtEpochMs = it.lastSyncedAt
            )
        }

    override suspend fun upsertWatermark(watermark: DeviceSyncWatermark) {
        db.syncWatermarkDao().upsert(
            SyncWatermarkEntity(
                deviceId = watermark.deviceId,
                lastAppliedSeq = watermark.lastAppliedSeq,
                lastSnapshotId = watermark.lastSnapshotId,
                lastSyncedAt = watermark.lastSyncedAtEpochMs
            )
        )
    }

    override fun observeDeviceProfiles(): Flow<List<DeviceProfile>> =
        db.deviceProfileDao().observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getDeviceProfile(deviceId: String): DeviceProfile? =
        db.deviceProfileDao().getByDeviceId(deviceId)?.toDomain()

    override suspend fun upsertDeviceProfile(profile: DeviceProfile) {
        db.deviceProfileDao().upsert(profile.toEntity())
    }

    override suspend fun deleteDeviceProfile(deviceId: String) {
        db.deviceProfileDao().deleteByDeviceId(deviceId)
    }

    override suspend fun <T> runInTransaction(block: suspend () -> T): T =
        db.withTransaction { block() }

    override suspend fun clearIndexForRebuild() {
        db.withTransaction {
            db.fileDao().clearAll()
            db.folderDao().clearAll()
            db.syncWatermarkDao().clearAll()
        }
    }
}
