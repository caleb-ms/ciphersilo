package com.calebms.ciphersilo.core.sync

import com.calebms.ciphersilo.core.database.DeviceSyncWatermark
import com.calebms.ciphersilo.core.database.PendingJournalOutboxOp
import com.calebms.ciphersilo.core.database.StoredFileRecord
import com.calebms.ciphersilo.core.database.VaultLocalStore
import com.calebms.ciphersilo.core.database.startEpochMs
import com.calebms.ciphersilo.core.model.BackupRule
import com.calebms.ciphersilo.core.model.DeviceProfile
import com.calebms.ciphersilo.core.model.OperationClass
import com.calebms.ciphersilo.core.model.TransferStatus
import com.calebms.ciphersilo.core.model.TransferTask
import com.calebms.ciphersilo.core.model.UsageLedgerEvent
import com.calebms.ciphersilo.core.model.UsageSummary
import com.calebms.ciphersilo.core.model.UsageTimeframe
import com.calebms.ciphersilo.core.model.VaultFile
import com.calebms.ciphersilo.core.model.VaultFolder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

class InMemoryVaultLocalStore : VaultLocalStore {
    private val folders = MutableStateFlow<Map<String, VaultFolder>>(emptyMap())
    private val files = MutableStateFlow<Map<String, StoredFileRecord>>(emptyMap())
    private val rules = MutableStateFlow<Map<String, BackupRule>>(emptyMap())
    private val transfers = MutableStateFlow<Map<String, TransferTask>>(emptyMap())
    private val ledger = MutableStateFlow<List<UsageLedgerEvent>>(emptyList())
    private val outbox = MutableStateFlow<List<PendingJournalOutboxOp>>(emptyList())
    private val watermarks = mutableMapOf<String, DeviceSyncWatermark>()
    private val devices = MutableStateFlow<Map<String, DeviceProfile>>(emptyMap())

    override fun observeActiveFolders(parentId: String?): Flow<List<VaultFolder>> =
        folders.map { map ->
            map.values.filter { !it.isDeleted && it.parentId == parentId }
                .sortedWith(compareByDescending<VaultFolder> { it.isMainRoot }.thenBy { it.name })
        }

    override fun observeAllActiveFolders(): Flow<List<VaultFolder>> =
        folders.map { map ->
            map.values.filter { !it.isDeleted }
                .sortedWith(compareByDescending<VaultFolder> { it.isMainRoot }.thenBy { it.name })
        }

    override suspend fun getFolderById(folderId: String): VaultFolder? = folders.value[folderId]

    override suspend fun getMainRootFolder(): VaultFolder? =
        folders.value.values.firstOrNull { it.isMainRoot && !it.isDeleted }

    override suspend fun getAllFoldersIncludingDeleted(): List<VaultFolder> =
        folders.value.values.toList()

    override suspend fun upsertFolder(folder: VaultFolder) {
        folders.value = folders.value + (folder.folderId to folder)
    }

    override fun observeActiveFiles(folderId: String): Flow<List<VaultFile>> =
        files.map { map ->
            map.values.map { it.file }
                .filter { !it.isDeleted && it.folderId == folderId }
                .sortedWith(compareByDescending<VaultFile> { it.originalCreatedAtEpochMs }.thenBy { it.displayName })
        }

    override fun observeAllActiveFiles(): Flow<List<VaultFile>> =
        files.map { map ->
            map.values.map { it.file }
                .filter { !it.isDeleted }
                .sortedWith(compareByDescending<VaultFile> { it.originalCreatedAtEpochMs }.thenBy { it.displayName })
        }

    override suspend fun getFileRecordById(fileId: String): StoredFileRecord? = files.value[fileId]

    override suspend fun findActiveFileByContentHash(contentHashHex: String): VaultFile? =
        files.value.values.map { it.file }.firstOrNull { !it.isDeleted && it.contentHashHex == contentHashHex }

    override suspend fun getAllFileRecordsIncludingDeleted(): List<StoredFileRecord> =
        files.value.values.toList()

    override suspend fun countActiveReferencesToBlob(blobId: String): Int =
        files.value.values.count { !it.file.isDeleted && it.file.blobId == blobId }

    override suspend fun upsertFileRecord(record: StoredFileRecord) {
        files.value = files.value + (record.file.fileId to record)
    }

    override fun observeBackupRules(): Flow<List<BackupRule>> =
        rules.map { it.values.sortedBy { r -> r.createdAtEpochMs } }

    override suspend fun getBackupRules(): List<BackupRule> = rules.value.values.toList()

    override suspend fun upsertBackupRule(rule: BackupRule) {
        rules.value = rules.value + (rule.ruleId to rule)
    }

    override suspend fun deleteBackupRule(ruleId: String) {
        rules.value = rules.value - ruleId
    }

    override fun observeTransferQueue(): Flow<List<TransferTask>> =
        transfers.map { it.values.sortedBy { t -> t.createdAtEpochMs } }

    override suspend fun getTransferTask(taskId: String): TransferTask? = transfers.value[taskId]

    override suspend fun getPendingTransfers(): List<TransferTask> =
        transfers.value.values.filter { it.status == TransferStatus.QUEUED || it.status == TransferStatus.RUNNING }

    override suspend fun upsertTransferTask(task: TransferTask) {
        transfers.value = transfers.value + (task.taskId to task)
    }

    override suspend fun deleteTransferTask(taskId: String) {
        transfers.value = transfers.value - taskId
    }

    override suspend fun appendUsageEvent(event: UsageLedgerEvent) {
        ledger.value = ledger.value + event
    }

    override fun observeUsageSummary(timeframe: UsageTimeframe, nowEpochMs: Long): Flow<UsageSummary> {
        val since = timeframe.startEpochMs(nowEpochMs)
        return combine(files, ledger) { fileMap, events ->
            val activeFiles = fileMap.values.map { it.file }.filter { !it.isDeleted }
            val filtered = events.filter { it.timestampEpochMs >= since }
            UsageSummary(
                timeframe = timeframe,
                totalVaultPlainBytes = activeFiles.sumOf { it.plainSizeBytes },
                totalVaultEncryptedBytes = activeFiles.sumOf { it.encryptedSizeBytes },
                totalFiles = activeFiles.size.toLong(),
                classAOps = filtered.count { it.opClass == OperationClass.CLASS_A }.toLong(),
                classBOps = filtered.count { it.opClass == OperationClass.CLASS_B }.toLong(),
                freeOps = filtered.count { it.opClass == OperationClass.FREE }.toLong(),
                bytesUploaded = filtered.sumOf { it.bytesUp },
                bytesDownloaded = filtered.sumOf { it.bytesDown }
            )
        }
    }

    override fun observePendingJournalOpCount(): Flow<Int> = outbox.map { it.size }

    override suspend fun enqueuePendingJournalOp(op: PendingJournalOutboxOp) {
        outbox.value = outbox.value + op
    }

    override suspend fun getPendingJournalOps(): List<PendingJournalOutboxOp> =
        outbox.value.sortedWith(compareBy({ it.createdAtEpochMs }, { it.opId }))

    override suspend fun removePendingJournalOps(opIds: List<String>) {
        val dropSet = opIds.toSet()
        outbox.value = outbox.value.filterNot { it.opId in dropSet }
    }

    override suspend fun getWatermark(deviceId: String): DeviceSyncWatermark? = watermarks[deviceId]

    override suspend fun getAllWatermarks(): List<DeviceSyncWatermark> = watermarks.values.toList()

    override suspend fun upsertWatermark(watermark: DeviceSyncWatermark) {
        watermarks[watermark.deviceId] = watermark
    }

    override fun observeDeviceProfiles(): Flow<List<DeviceProfile>> =
        devices.map { it.values.sortedByDescending { d -> d.lastSyncEpochMs } }

    override suspend fun getDeviceProfile(deviceId: String): DeviceProfile? = devices.value[deviceId]

    override suspend fun upsertDeviceProfile(profile: DeviceProfile) {
        devices.value = devices.value + (profile.deviceId to profile)
    }

    override suspend fun deleteDeviceProfile(deviceId: String) {
        devices.value = devices.value - deviceId
    }

    override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()

    override suspend fun clearIndexForRebuild() {
        files.value = emptyMap()
        folders.value = emptyMap()
        watermarks.clear()
    }
}
